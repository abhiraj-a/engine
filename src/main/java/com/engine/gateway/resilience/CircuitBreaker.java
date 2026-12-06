package com.engine.gateway.resilience;

import java.util.function.LongSupplier;

/**
 * Count-based circuit breaker for one route.
 *
 * <ul>
 *   <li>CLOSED: outcomes go into a sliding window of the last {@code windowSize} calls.
 *       Once at least {@code minimumCalls} are recorded and the failure rate reaches the
 *       threshold, the breaker opens.</li>
 *   <li>OPEN: calls are rejected until {@code openMillis} have passed.</li>
 *   <li>HALF_OPEN: up to {@code halfOpenProbes} calls are let through. If all succeed the
 *       breaker closes with a fresh window; any failure reopens it.</li>
 * </ul>
 * All transitions happen under the instance monitor; the critical sections are a few
 * field updates.
 */
public final class CircuitBreaker {

    public enum State {
        CLOSED(0), HALF_OPEN(1), OPEN(2);

        public final int code;

        State(int code) {
            this.code = code;
        }
    }

    public record Config(int windowSize, int minimumCalls, double failureRateThreshold,
                         long openMillis, int halfOpenProbes) { }

    private final Config config;
    private final LongSupplier clock;
    private final boolean[] failures;
    private int position;
    private int recorded;
    private int failureCount;
    private State state = State.CLOSED;
    private long openedAt;
    private int probesIssued;
    private int probesSucceeded;
    private long timesOpened;

    public CircuitBreaker(Config config) {
        this(config, System::currentTimeMillis);
    }

    CircuitBreaker(Config config, LongSupplier clock) {
        this.config = config;
        this.clock = clock;
        this.failures = new boolean[config.windowSize()];
    }

    /** Whether a call may proceed. In HALF_OPEN this reserves one probe slot. */
    public synchronized boolean tryAcquire() {
        switch (state) {
            case CLOSED:
                return true;
            case OPEN:
                if (clock.getAsLong() - openedAt < config.openMillis()) {
                    return false;
                }
                state = State.HALF_OPEN;
                probesIssued = 0;
                probesSucceeded = 0;
                // fall through
            case HALF_OPEN:
            default:
                if (probesIssued < config.halfOpenProbes()) {
                    probesIssued++;
                    return true;
                }
                return false;
        }
    }

    /** Records a successful call; returns true if this closed the breaker. */
    public synchronized boolean onSuccess() {
        if (state == State.HALF_OPEN) {
            probesSucceeded++;
            if (probesSucceeded >= config.halfOpenProbes()) {
                close();
                return true;
            }
            return false;
        }
        if (state == State.CLOSED) {
            record(false);
        }
        return false;
    }

    /** Records a failed call; returns true if this opened the breaker. */
    public synchronized boolean onFailure() {
        if (state == State.HALF_OPEN) {
            open();
            return true;
        }
        if (state == State.CLOSED) {
            record(true);
            if (recorded >= config.minimumCalls() && failureRate() >= config.failureRateThreshold()) {
                open();
                return true;
            }
        }
        return false;
    }

    /** A call that was let through ended without a verdict (e.g. cancelled by the client). */
    public synchronized void onIgnored() {
        if (state == State.HALF_OPEN && probesIssued > probesSucceeded) {
            probesIssued--;
        }
    }

    public synchronized State state() {
        if (state == State.OPEN && clock.getAsLong() - openedAt >= config.openMillis()) {
            return State.HALF_OPEN;
        }
        return state;
    }

    public synchronized double failureRate() {
        return recorded == 0 ? 0 : (double) failureCount / recorded;
    }

    public synchronized long timesOpened() {
        return timesOpened;
    }

    private void record(boolean failure) {
        if (recorded == failures.length) {
            if (failures[position]) {
                failureCount--;
            }
        } else {
            recorded++;
        }
        failures[position] = failure;
        if (failure) {
            failureCount++;
        }
        position = (position + 1) % failures.length;
    }

    private void open() {
        state = State.OPEN;
        openedAt = clock.getAsLong();
        timesOpened++;
    }

    private void close() {
        state = State.CLOSED;
        position = 0;
        recorded = 0;
        failureCount = 0;
        java.util.Arrays.fill(failures, false);
    }
}
