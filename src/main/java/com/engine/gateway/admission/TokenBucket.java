package com.engine.gateway.admission;

import java.util.function.LongSupplier;

/**
 * Thread-safe token bucket whose refill rate and burst size can be changed at runtime.
 * The admission controller retunes rates every control period, so reconfiguration keeps
 * the current balance (clamped to the new burst) instead of resetting it.
 */
public final class TokenBucket {

    private static final double NANOS_PER_SECOND = 1_000_000_000d;

    private final LongSupplier clock;
    private double ratePerSecond;
    private double burst;
    private double tokens;
    private long lastRefillNanos;

    public TokenBucket(double ratePerSecond, double burst) {
        this(ratePerSecond, burst, System::nanoTime);
    }

    TokenBucket(double ratePerSecond, double burst, LongSupplier clock) {
        this.clock = clock;
        this.ratePerSecond = Math.max(0, ratePerSecond);
        this.burst = Math.max(1, burst);
        this.tokens = this.burst;
        this.lastRefillNanos = clock.getAsLong();
    }

    /** Takes one token if available. */
    public synchronized boolean tryAcquire() {
        refill();
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return true;
        }
        return false;
    }

    /** Changes rate and burst, keeping the accumulated balance. */
    public synchronized void reconfigure(double newRatePerSecond, double newBurst) {
        refill();
        this.ratePerSecond = Math.max(0, newRatePerSecond);
        this.burst = Math.max(1, newBurst);
        this.tokens = Math.min(tokens, this.burst);
    }

    public synchronized double available() {
        refill();
        return tokens;
    }

    /** Seconds until one token is available; 0 if one is available now. */
    public synchronized double secondsUntilToken() {
        refill();
        if (tokens >= 1.0) {
            return 0;
        }
        if (ratePerSecond <= 0) {
            return Double.POSITIVE_INFINITY;
        }
        return (1.0 - tokens) / ratePerSecond;
    }

    public synchronized double rate() {
        return ratePerSecond;
    }

    public synchronized double burst() {
        return burst;
    }

    private void refill() {
        long now = clock.getAsLong();
        long elapsed = now - lastRefillNanos;
        if (elapsed > 0) {
            tokens = Math.min(burst, tokens + ratePerSecond * (elapsed / NANOS_PER_SECOND));
            lastRefillNanos = now;
        }
    }
}
