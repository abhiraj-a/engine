package com.engine.gateway.admission;

import com.engine.gateway.config.EngineProperties;
import com.engine.gateway.persistence.GatewayRoute;
import com.engine.gateway.routing.RouteRegistry;
import com.engine.gateway.telemetry.SeriesGauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.ToDoubleFunction;

/**
 * Owns one {@link RouteAdmission} per route and runs the control loop: every period it
 * closes each route's measurement window, updates the limit, re-divides it between
 * clients, and publishes the result as metrics.
 */
@Service
public class AdmissionController {

    private static final Logger log = LoggerFactory.getLogger(AdmissionController.class);
    private static final int HISTORY_LENGTH = 180;

    /** One control period of a route, kept for the terminal dashboard's sparklines. */
    public record HistoryPoint(long t, double limit, double offered, double admitted,
                               double p50, double baseline, double fairness) { }

    private final RouteRegistry registry;
    private final EngineProperties.Admission config;
    private final Map<String, RouteAdmission> routes = new ConcurrentHashMap<>();
    /** clientId -> display name, used as a metric label so dashboards can show names. */
    private final Map<String, String> clientNames = new ConcurrentHashMap<>();
    private final Map<String, Deque<HistoryPoint>> history = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "admission-control");
        t.setDaemon(true);
        return t;
    });
    private final Gauges gauges;
    private long lastTickNanos;

    /** Records the display name of a client seen on the request path (cheap when unchanged). */
    public void rememberName(String clientId, String name) {
        if (name != null && !name.equals(clientNames.get(clientId))) {
            clientNames.put(clientId, name);
        }
    }

    private final MlAdvice ml;

    public AdmissionController(RouteRegistry registry, EngineProperties properties, MeterRegistry meters,
                               MlAdvice ml) {
        this.registry = registry;
        this.config = properties.admission();
        this.ml = ml;
        this.gauges = new Gauges(meters);
    }

    @PostConstruct
    void start() {
        registry.onChange(this::syncSettings);
        lastTickNanos = System.nanoTime();
        scheduler.scheduleAtFixedRate(this::tickSafely, config.periodMillis(), config.periodMillis(),
                TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
    }

    public RouteAdmission forRoute(String routeId) {
        RouteAdmission existing = routes.get(routeId);
        if (existing != null) {
            return existing;
        }
        return routes.computeIfAbsent(routeId, id -> {
            RouteAdmission.Settings settings = settingsFor(registry.get(id));
            return new RouteAdmission(id, settings, config.limiterConfig(settings.maxRps()));
        });
    }

    public Collection<RouteAdmission> all() {
        return routes.values();
    }

    public List<HistoryPoint> history(String routeId) {
        Deque<HistoryPoint> points = history.get(routeId);
        if (points == null) {
            return List.of();
        }
        synchronized (points) {
            return List.copyOf(points);
        }
    }

    private void syncSettings(Collection<RouteRegistry.RouteEntry> entries) {
        Set<String> live = new HashSet<>();
        for (RouteRegistry.RouteEntry entry : entries) {
            live.add(entry.routeId());
            RouteAdmission admission = routes.get(entry.routeId());
            if (admission == null) {
                continue;
            }
            RouteAdmission.Settings next = settingsFor(entry);
            RouteAdmission.Settings current = admission.settings();
            if (next.maxRps() != current.maxRps()) {
                // The limiter's bounds changed: start a fresh estimate within them.
                routes.put(entry.routeId(), new RouteAdmission(entry.routeId(), next, config.limiterConfig(next.maxRps())));
            } else if (!next.equals(current)) {
                admission.updateSettings(next);
            }
            if (!next.equals(current)) {
                log.info("Admission for route [{}]: mode={} maxRps={}", entry.routeId(), next.mode(), next.maxRps());
            }
        }
        routes.keySet().retainAll(live);
        history.keySet().retainAll(live);
    }

    private RouteAdmission.Settings settingsFor(RouteRegistry.RouteEntry entry) {
        AdmissionMode mode = config.defaultMode();
        double maxRps = config.defaultMaxRps();
        if (entry != null) {
            GatewayRoute route = entry.route();
            if (route.getAdmissionMode() != null && !route.getAdmissionMode().isBlank()) {
                mode = AdmissionMode.parse(route.getAdmissionMode());
            }
            if (route.getMaxRps() != null && route.getMaxRps() > 0) {
                maxRps = route.getMaxRps();
            }
        }
        return new RouteAdmission.Settings(mode, maxRps, config.burstSeconds());
    }

    private void tickSafely() {
        try {
            tick();
        } catch (RuntimeException e) {
            log.error("Admission control tick failed", e);
        }
    }

    void tick() {
        long now = System.nanoTime();
        double seconds = Math.max(0.001, (now - lastTickNanos) / 1e9);
        lastTickNanos = now;

        List<RouteAdmission.State> states = new ArrayList<>();
        for (RouteAdmission admission : routes.values()) {
            RouteAdmission.State state = admission.tick(seconds);
            states.add(state);
            Deque<HistoryPoint> points = history.computeIfAbsent(state.routeId(), k -> new ArrayDeque<>());
            synchronized (points) {
                points.addLast(new HistoryPoint(state.timestampMillis(), state.limitRps(), state.offeredRps(),
                        state.admittedRps(), state.p50Millis(), state.baselineMillis(), state.fairness()));
                while (points.size() > HISTORY_LENGTH) {
                    points.removeFirst();
                }
            }
        }
        gauges.publish(states, clientNames);
        gauges.publishMl(ml, clientNames);
    }

    /** Admission state as Prometheus gauges, rebuilt every period so stale series disappear. */
    private static final class Gauges {
        private final SeriesGauge limit;
        private final SeriesGauge shadowLimit;
        private final SeriesGauge offered;
        private final SeriesGauge admitted;
        private final SeriesGauge shed;
        private final SeriesGauge completed;
        private final SeriesGauge errorRate;
        private final SeriesGauge latency;
        private final SeriesGauge baseline;
        private final SeriesGauge gradient;
        private final SeriesGauge fairness;
        private final SeriesGauge mode;
        private final SeriesGauge clientShare;
        private final SeriesGauge clientDemand;
        private final SeriesGauge clientAdmitted;
        private final SeriesGauge clientShed;
        private final SeriesGauge mlTrust;
        private final SeriesGauge mlFactor;
        private final SeriesGauge mlForecast;
        private final SeriesGauge mlOverloadEta;
        private final SeriesGauge mlEnabled;

        Gauges(MeterRegistry meters) {
            limit = new SeriesGauge(meters, "engine.admission.limit.rps", "Enforced admission limit", null);
            shadowLimit = new SeriesGauge(meters, "engine.admission.limit.estimate.rps", "Adaptive capacity estimate (also computed when not enforced)", null);
            offered = new SeriesGauge(meters, "engine.admission.offered.rps", "Request arrival rate", null);
            admitted = new SeriesGauge(meters, "engine.admission.admitted.rps", "Admitted request rate", null);
            shed = new SeriesGauge(meters, "engine.admission.shed.rps", "Shed request rate", null);
            completed = new SeriesGauge(meters, "engine.admission.completed.rps", "Completed request rate", null);
            errorRate = new SeriesGauge(meters, "engine.admission.error.ratio", "Fraction of admitted requests that failed", null);
            latency = new SeriesGauge(meters, "engine.admission.latency", "Upstream latency quantiles in the last period", "seconds");
            baseline = new SeriesGauge(meters, "engine.admission.latency.baseline", "Estimated no-queueing latency", "seconds");
            gradient = new SeriesGauge(meters, "engine.admission.gradient", "Latency gradient (1 = no queueing)", null);
            fairness = new SeriesGauge(meters, "engine.admission.fairness", "Jain's index of admitted rates vs weighted max-min shares", null);
            mode = new SeriesGauge(meters, "engine.admission.mode", "Admission mode of the route (value 1 on the active mode)", null);
            clientShare = new SeriesGauge(meters, "engine.client.share.rps", "Client's allotted share of route capacity", null);
            clientDemand = new SeriesGauge(meters, "engine.client.demand.rps", "Client's smoothed demand", null);
            clientAdmitted = new SeriesGauge(meters, "engine.client.admitted.rps", "Client's admitted rate", null);
            clientShed = new SeriesGauge(meters, "engine.client.shed.rps", "Client's shed rate", null);
            mlTrust = new SeriesGauge(meters, "engine.ml.client.trust", "Trust score from the ML service (0 = untrusted, 1 = trusted)", null);
            mlFactor = new SeriesGauge(meters, "engine.ml.client.weight.factor", "Weight multiplier applied from ML advice", null);
            mlForecast = new SeriesGauge(meters, "engine.ml.forecast.rps", "Traffic predicted by the ML service", null);
            mlOverloadEta = new SeriesGauge(meters, "engine.ml.overload.eta.seconds", "Predicted seconds until demand exceeds capacity (-1 = not expected)", null);
            mlEnabled = new SeriesGauge(meters, "engine.ml.enabled", "1 when ML advice is applied", null);
        }

        void publish(List<RouteAdmission.State> states, Map<String, String> names) {
            route(limit, states, RouteAdmission.State::limitRps);
            route(shadowLimit, states, RouteAdmission.State::shadowLimitRps);
            route(offered, states, RouteAdmission.State::offeredRps);
            route(admitted, states, RouteAdmission.State::admittedRps);
            route(shed, states, RouteAdmission.State::shedRps);
            route(completed, states, RouteAdmission.State::completedRps);
            route(errorRate, states, RouteAdmission.State::errorRate);
            route(baseline, states, s -> s.baselineMillis() / 1000.0);
            route(gradient, states, RouteAdmission.State::gradient);
            route(fairness, states, RouteAdmission.State::fairness);

            Map<Tags, Double> latencyRows = new HashMap<>();
            Map<Tags, Double> modeRows = new HashMap<>();
            Map<Tags, Double> share = new HashMap<>();
            Map<Tags, Double> demand = new HashMap<>();
            Map<Tags, Double> adm = new HashMap<>();
            Map<Tags, Double> sh = new HashMap<>();
            for (RouteAdmission.State s : states) {
                latencyRows.put(Tags.of("route", s.routeId(), "percentile", "p50"), s.p50Millis() / 1000.0);
                latencyRows.put(Tags.of("route", s.routeId(), "percentile", "p95"), s.p95Millis() / 1000.0);
                latencyRows.put(Tags.of("route", s.routeId(), "percentile", "p99"), s.p99Millis() / 1000.0);
                modeRows.put(Tags.of("route", s.routeId(), "mode", s.mode().name()), 1.0);
                for (RouteAdmission.ClientState c : s.clients()) {
                    Tags tags = Tags.of("route", s.routeId(), "client", c.clientId(),
                            "name", names.getOrDefault(c.clientId(), c.clientId()));
                    share.put(tags, c.shareRps());
                    demand.put(tags, c.demandRps());
                    adm.put(tags, c.admittedRps());
                    sh.put(tags, c.shedRps());
                }
            }
            latency.set(latencyRows);
            mode.set(modeRows);
            clientShare.set(share);
            clientDemand.set(demand);
            clientAdmitted.set(adm);
            clientShed.set(sh);
        }

        void publishMl(MlAdvice ml, Map<String, String> names) {
            Map<Tags, Double> trustMap = new HashMap<>();
            Map<Tags, Double> factor = new HashMap<>();
            for (MlAdvice.Trust r : ml.trust().values()) {
                Tags tags = Tags.of("client", r.clientId(), "name", names.getOrDefault(r.clientId(), r.clientId()));
                trustMap.put(tags, r.trust());
                factor.put(tags, ml.enabled() ? r.factor() : 1.0);
            }
            mlTrust.set(trustMap);
            mlFactor.set(factor);
            Map<Tags, Double> forecast = new HashMap<>();
            Map<Tags, Double> eta = new HashMap<>();
            for (MlAdvice.Forecast f : ml.forecasts().values()) {
                Tags tags = Tags.of("route", f.routeId());
                forecast.put(tags, f.predictedRps());
                eta.put(tags, f.overloadInSeconds());
            }
            mlForecast.set(forecast);
            mlOverloadEta.set(eta);
            mlEnabled.set(Map.of(Tags.empty(), ml.enabled() ? 1.0 : 0.0));
        }

        private static void route(SeriesGauge gauge, List<RouteAdmission.State> states,
                                  ToDoubleFunction<RouteAdmission.State> value) {
            Map<Tags, Double> rows = new HashMap<>();
            for (RouteAdmission.State s : states) {
                rows.put(Tags.of("route", s.routeId()), value.applyAsDouble(s));
            }
            gauge.set(rows);
        }
    }
}
