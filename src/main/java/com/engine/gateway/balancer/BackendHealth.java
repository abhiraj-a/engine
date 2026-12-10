package com.engine.gateway.balancer;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * Live state of one backend instance: in-flight requests, a peak-sensitive moving
 * average of latency, and a health state driven by consecutive failures.
 *
 * <p>After {@code ejectAfter} consecutive failures the instance is ejected for
 * {@code ejectMillis}; it then returns as DEGRADED and the next success restores it.
 */
public final class BackendHealth {

    public enum State {
        HEALTHY(0), DEGRADED(1), EJECTED(2);

        public final int code;

        State(int code) {
            this.code = code;
        }
    }

    /** Time constant of the latency average, in milliseconds. */
    private static final double EWMA_TAU_MILLIS = 5_000;

    private final int degradedAfter;
    private final int ejectAfter;
    private final long ejectMillis;

    private final AtomicInteger inflight = new AtomicInteger();
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicReference<State> state = new AtomicReference<>(State.HEALTHY);
    private final LongAdder requests = new LongAdder();
    private final LongAdder failures = new LongAdder();
    private volatile long ejectedUntilMillis;
    private volatile long lastFailureMillis;

    private double ewmaMillis = Double.NaN;
    private long ewmaStampNanos;

    /** Moving average of outcomes (1 = failure), same time constant as latency. */
    private double errorEwma;
    private long errorStampNanos;

    /** Report is ignored when older than this. */
    static final long REPORT_MAX_AGE_MILLIS = 5_000;
    private volatile HealthScore.Report report;
    private volatile long reportMillis;
    private volatile double probeMillis = Double.NaN;

    public BackendHealth(int degradedAfter, int ejectAfter, long ejectMillis) {
        this.degradedAfter = degradedAfter;
        this.ejectAfter = ejectAfter;
        this.ejectMillis = ejectMillis;
    }

    public void acquire() {
        inflight.incrementAndGet();
        requests.increment();
    }

    public void release() {
        inflight.updateAndGet(v -> Math.max(0, v - 1));
    }

    public void recordSuccess(double latencyMillis) {
        observeLatency(latencyMillis);
        observeOutcome(false);
        consecutiveFailures.set(0);
        state.set(State.HEALTHY);
    }

    public void recordFailure(double latencyMillis) {
        if (latencyMillis >= 0) {
            observeLatency(latencyMillis);
        }
        observeOutcome(true);
        failures.increment();
        lastFailureMillis = System.currentTimeMillis();
        int n = consecutiveFailures.incrementAndGet();
        if (n >= ejectAfter) {
            if (state.getAndSet(State.EJECTED) != State.EJECTED) {
                ejectedUntilMillis = System.currentTimeMillis() + ejectMillis;
            }
        } else if (n >= degradedAfter) {
            state.compareAndSet(State.HEALTHY, State.DEGRADED);
        }
    }

    /**
     * An active probe succeeded: an ejected instance may take traffic again (as DEGRADED).
     * A DEGRADED instance whose last failure is older than the ejection period is marked
     * HEALTHY again, so it does not stay degraded just because no traffic arrives to prove it.
     */
    public void recordProbeSuccess() {
        if (state.get() == State.EJECTED) {
            consecutiveFailures.set(Math.max(0, degradedAfter - 1));
            state.compareAndSet(State.EJECTED, State.DEGRADED);
        } else if (state.get() == State.DEGRADED
                && System.currentTimeMillis() - lastFailureMillis >= ejectMillis) {
            consecutiveFailures.set(0);
            state.compareAndSet(State.DEGRADED, State.HEALTHY);
        }
    }

    public boolean isRoutable() {
        if (state.get() != State.EJECTED) {
            return true;
        }
        if (System.currentTimeMillis() >= ejectedUntilMillis) {
            state.compareAndSet(State.EJECTED, State.DEGRADED);
            return true;
        }
        return false;
    }

    /**
     * Peak EWMA: a sample above the average replaces it at once, a sample below decays
     * it gradually. A backend that turns slow is penalised immediately and must prove
     * itself fast again over several requests.
     */
    private synchronized void observeLatency(double millis) {
        long now = System.nanoTime();
        if (Double.isNaN(ewmaMillis) || millis > ewmaMillis) {
            ewmaMillis = millis;
        } else {
            double elapsedMillis = (now - ewmaStampNanos) / 1_000_000.0;
            double w = Math.exp(-elapsedMillis / EWMA_TAU_MILLIS);
            ewmaMillis = ewmaMillis * w + millis * (1 - w);
        }
        ewmaStampNanos = now;
    }

    private synchronized void observeOutcome(boolean failed) {
        long now = System.nanoTime();
        double elapsedMillis = errorStampNanos == 0 ? 0 : (now - errorStampNanos) / 1_000_000.0;
        // Per-event weight that makes the average cover roughly the last EWMA_TAU seconds,
        // but never less than 2% so a quiet backend still reacts.
        double w = Math.max(0.02, 1 - Math.exp(-elapsedMillis / EWMA_TAU_MILLIS));
        errorEwma = errorEwma * (1 - w) + (failed ? 1 : 0) * w;
        errorStampNanos = now;
    }

    /** A health probe returned: its round trip and, if the server sent one, its resource report. */
    public void recordProbe(double roundTripMillis, HealthScore.Report serverReport) {
        this.probeMillis = roundTripMillis;
        if (serverReport != null) {
            this.report = serverReport;
            this.reportMillis = System.currentTimeMillis();
        }
    }

    /** The server's latest resource report, or null when it has none or it is stale. */
    public HealthScore.Report report() {
        HealthScore.Report r = report;
        return r != null && System.currentTimeMillis() - reportMillis <= REPORT_MAX_AGE_MILLIS ? r : null;
    }

    public synchronized double errorRatio() {
        return errorEwma;
    }

    public double probeMillis() {
        return probeMillis;
    }

    /** Multi-parameter health score, see {@link HealthScore}. */
    public HealthScore.Breakdown healthScore() {
        return HealthScore.compute(report(), latencyEwmaMillis(), errorRatio(), probeMillis);
    }

    /** Expected cost of sending one more request: latency scaled by queue length. */
    public synchronized double cost() {
        double latency = Double.isNaN(ewmaMillis) ? 0 : ewmaMillis;
        return latency * (inflight.get() + 1);
    }

    public int inflight() { return inflight.get(); }
    public int consecutiveFailures() { return consecutiveFailures.get(); }
    public State state() { return state.get(); }
    public long totalRequests() { return requests.sum(); }
    public long totalFailures() { return failures.sum(); }
    public long lastFailureMillis() { return lastFailureMillis; }

    public synchronized double latencyEwmaMillis() {
        return ewmaMillis;
    }
}
