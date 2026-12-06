package com.engine.gateway.admission;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * Admission state of one route: the adaptive limiter, the route-wide bucket used by the
 * first-come-first-served modes, and one lane (bucket + demand estimate) per client used
 * by {@link AdmissionMode#ADAPTIVE_FAIR}.
 *
 * <p>{@link #tryAdmit} and {@link #onComplete} are on the request path and lock-free apart
 * from the bucket's short critical section. {@link #tick} runs once per control period on
 * the controller thread and retunes every bucket.
 */
public final class RouteAdmission {

    /** Smoothing factor of the per-client demand estimate. */
    private static final double DEMAND_EWMA = 0.5;
    /** Demand is inflated by this factor before division so growing clients are not pinned. */
    private static final double DEMAND_HEADROOM = 1.25;
    /** Lowest rate any active client is allotted, in requests per second. */
    private static final double SHARE_FLOOR = 1.0;
    /** Periods without traffic after which a client lane is dropped. */
    private static final int IDLE_PERIODS_BEFORE_EVICTION = 30;

    public record Settings(AdmissionMode mode, double maxRps, double burstSeconds) { }

    public enum Verdict { ADMITTED, SHED }

    public record ClientState(String clientId, double weight, double demandRps, double shareRps,
                              double offeredRps, double admittedRps, double shedRps) { }

    public record State(String routeId, AdmissionMode mode, double limitRps, double shadowLimitRps,
                        double offeredRps, double admittedRps, double shedRps, double completedRps,
                        double errorRate, double p50Millis, double p95Millis, double p99Millis,
                        double baselineMillis, double gradient, AdaptiveLimiter.Reason reason,
                        double fairness, List<ClientState> clients, long timestampMillis) { }

    private static final class Lane {
        final String clientId;
        volatile double weight;
        final TokenBucket bucket;
        final LongAdder offered = new LongAdder();
        final LongAdder admitted = new LongAdder();
        double demand;
        double share;
        int idlePeriods;

        Lane(String clientId, double weight, double initialRate, double burst) {
            this.clientId = clientId;
            this.weight = weight;
            this.bucket = new TokenBucket(initialRate, burst);
        }
    }

    private final String routeId;
    private final AdaptiveLimiter limiter;
    private final TokenBucket routeBucket;
    private final Map<String, Lane> lanes = new ConcurrentHashMap<>();
    private final LatencyWindow window = new LatencyWindow(4096);
    private final LongAdder offered = new LongAdder();
    private final LongAdder admitted = new LongAdder();
    private volatile Settings settings;
    private volatile State lastState;

    public RouteAdmission(String routeId, Settings settings, AdaptiveLimiter.Config limiterConfig) {
        this.routeId = routeId;
        this.settings = settings;
        this.limiter = new AdaptiveLimiter(limiterConfig);
        double rate = enforcedLimit(settings);
        this.routeBucket = new TokenBucket(rate, burst(rate, settings));
    }

    public String routeId() {
        return routeId;
    }

    public Settings settings() {
        return settings;
    }

    public void updateSettings(Settings newSettings) {
        this.settings = newSettings;
        double rate = enforcedLimit(newSettings);
        routeBucket.reconfigure(rate, burst(rate, newSettings));
    }

    /** Request path: decides whether one request from {@code clientId} may proceed. */
    public Verdict tryAdmit(String clientId, double weight) {
        offered.increment();
        Settings s = settings;
        Lane lane = lanes.computeIfAbsent(clientId, id -> newLane(id, weight, s));
        lane.weight = weight;
        lane.offered.increment();

        boolean ok = switch (s.mode()) {
            case OFF -> true;
            case FIXED, ADAPTIVE -> routeBucket.tryAcquire();
            case ADAPTIVE_FAIR -> lane.bucket.tryAcquire();
        };
        if (ok) {
            admitted.increment();
            lane.admitted.increment();
            return Verdict.ADMITTED;
        }
        return Verdict.SHED;
    }

    /** Seconds a shed client should wait before retrying. */
    public double retryAfterSeconds(String clientId) {
        Settings s = settings;
        TokenBucket bucket = s.mode() == AdmissionMode.ADAPTIVE_FAIR && lanes.containsKey(clientId)
                ? lanes.get(clientId).bucket
                : routeBucket;
        double wait = bucket.secondsUntilToken();
        return Double.isInfinite(wait) ? 1.0 : Math.max(wait, 0.05);
    }

    /** Request path: records the outcome of an admitted request. */
    public void onComplete(double latencyMillis, boolean error) {
        window.record(latencyMillis, error);
    }

    /** Control path: closes the period, updates the limit and re-divides it between clients. */
    public synchronized State tick(double periodSeconds) {
        Settings s = settings;
        long offeredCount = offered.sumThenReset();
        long admittedCount = admitted.sumThenReset();
        LatencyWindow.Snapshot latency = window.drain();

        AdaptiveLimiter.Decision decision = limiter.update(
                new AdaptiveLimiter.Period(periodSeconds, offeredCount, admittedCount, latency));
        double limit = enforcedLimit(s);
        routeBucket.reconfigure(limit, burst(limit, s));

        Map<String, FairShare.Demand> smoothed = new HashMap<>();
        Map<String, FairShare.Demand> instantaneous = new HashMap<>();
        Map<String, Double> admittedRates = new HashMap<>();
        Map<String, double[]> perClient = new HashMap<>();

        List<String> evict = new ArrayList<>();
        for (Lane lane : lanes.values()) {
            long o = lane.offered.sumThenReset();
            long a = lane.admitted.sumThenReset();
            double offeredRate = o / periodSeconds;
            double admittedRate = a / periodSeconds;
            lane.demand = lane.demand == 0 ? offeredRate : DEMAND_EWMA * offeredRate + (1 - DEMAND_EWMA) * lane.demand;
            lane.idlePeriods = o == 0 ? lane.idlePeriods + 1 : 0;
            if (lane.idlePeriods >= IDLE_PERIODS_BEFORE_EVICTION) {
                evict.add(lane.clientId);
                continue;
            }
            smoothed.put(lane.clientId, new FairShare.Demand(lane.demand, lane.weight));
            if (o > 0) {
                instantaneous.put(lane.clientId, new FairShare.Demand(offeredRate, lane.weight));
                admittedRates.put(lane.clientId, admittedRate);
            }
            perClient.put(lane.clientId, new double[] {offeredRate, admittedRate});
        }
        evict.forEach(lanes::remove);

        Map<String, Double> shares = FairShare.allocateWithHeadroom(limit, smoothed, DEMAND_HEADROOM, SHARE_FLOOR);
        List<ClientState> clients = new ArrayList<>();
        for (Lane lane : lanes.values()) {
            Double share = shares.get(lane.clientId);
            if (share == null) {
                continue;
            }
            lane.share = share;
            if (s.mode() == AdmissionMode.ADAPTIVE_FAIR) {
                lane.bucket.reconfigure(share, burst(share, s));
            }
            double[] rates = perClient.getOrDefault(lane.clientId, new double[2]);
            clients.add(new ClientState(lane.clientId, lane.weight, lane.demand, share,
                    rates[0], rates[1], Math.max(0, rates[0] - rates[1])));
        }
        clients.sort((x, y) -> x.clientId().compareTo(y.clientId()));

        double fairness = FairShare.jainIndex(admittedRates, instantaneous);
        State state = new State(routeId, s.mode(), limit, limiter.limit(),
                offeredCount / periodSeconds, admittedCount / periodSeconds,
                (offeredCount - admittedCount) / periodSeconds, latency.completed() / periodSeconds,
                latency.errorRate(), latency.p50(), latency.p95(), latency.p99(),
                decision.baselineMillis(), decision.gradient(),
                s.mode() == AdmissionMode.FIXED ? AdaptiveLimiter.Reason.FIXED : decision.reason(),
                fairness, List.copyOf(clients), System.currentTimeMillis());
        lastState = state;
        return state;
    }

    public State lastState() {
        return lastState;
    }

    /** The limit actually enforced in the current mode. */
    private double enforcedLimit(Settings s) {
        return switch (s.mode()) {
            case FIXED -> s.maxRps();
            case OFF -> Math.max(limiter.limit(), s.maxRps());
            case ADAPTIVE, ADAPTIVE_FAIR -> limiter.limit();
        };
    }

    private Lane newLane(String clientId, double weight, Settings s) {
        double rate = Math.max(SHARE_FLOOR, enforcedLimit(s) / (lanes.size() + 1));
        return new Lane(clientId, weight, rate, burst(rate, s));
    }

    private static double burst(double rate, Settings s) {
        return Math.max(2.0, rate * s.burstSeconds());
    }
}
