package com.engine.gateway.admission;

import java.util.Arrays;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Collects request outcomes for one control period: completions, errors and a bounded
 * uniform sample of latencies (reservoir sampling), from which quantiles are taken.
 */
public final class LatencyWindow {

    private final double[] reservoir;
    private long seen;
    private long errors;

    public LatencyWindow(int capacity) {
        this.reservoir = new double[capacity];
    }

    public synchronized void record(double latencyMillis, boolean error) {
        if (error) {
            errors++;
        }
        if (seen < reservoir.length) {
            reservoir[(int) seen] = latencyMillis;
        } else {
            long slot = ThreadLocalRandom.current().nextLong(seen + 1);
            if (slot < reservoir.length) {
                reservoir[(int) slot] = latencyMillis;
            }
        }
        seen++;
    }

    /** Returns the period's statistics and starts a new period. */
    public synchronized Snapshot drain() {
        int n = (int) Math.min(seen, reservoir.length);
        double[] sorted = Arrays.copyOf(reservoir, n);
        Arrays.sort(sorted);
        Snapshot snapshot = new Snapshot(seen, errors,
                quantile(sorted, 0.50), quantile(sorted, 0.95), quantile(sorted, 0.99));
        seen = 0;
        errors = 0;
        return snapshot;
    }

    static double quantile(double[] sorted, double q) {
        if (sorted.length == 0) {
            return Double.NaN;
        }
        double pos = q * (sorted.length - 1);
        int lo = (int) Math.floor(pos);
        int hi = (int) Math.ceil(pos);
        double frac = pos - lo;
        return sorted[lo] + (sorted[hi] - sorted[lo]) * frac;
    }

    public record Snapshot(long completed, long errors, double p50, double p95, double p99) {
        public double errorRate() {
            return completed == 0 ? 0 : (double) errors / completed;
        }
    }
}
