package com.engine.gateway.balancer;

/**
 * Multi-parameter health score of a backend, 0 (unusable) to 100 (idle and perfect).
 *
 * <p>Each signal is turned into a penalty between 0 and 1 and the penalties are combined
 * with fixed weights:
 * <pre>
 *   CPU utilisation      0.30   reported by the server
 *   queue length         0.20   reported by the server (waiting requests per worker)
 *   response time        0.20   measured by the gateway (peak EWMA)
 *   error rate           0.15   measured by the gateway (moving average)
 *   memory usage         0.10   reported by the server
 *   network latency      0.05   measured by the gateway (health-probe round trip)
 * </pre>
 * If a server does not report its resources (or the report is stale), the score uses only
 * what the gateway measures itself and the weights are renormalised.
 */
public final class HealthScore {

    public static final double W_CPU = 0.30;
    public static final double W_QUEUE = 0.20;
    public static final double W_LATENCY = 0.20;
    public static final double W_ERRORS = 0.15;
    public static final double W_MEMORY = 0.10;
    public static final double W_NETWORK = 0.05;

    /** Response time at which the latency penalty reaches one half. */
    public static final double LATENCY_HALF_MILLIS = 250;
    /** Probe round trip at which the network penalty reaches one half. */
    public static final double NETWORK_HALF_MILLIS = 50;
    /** Waiting requests per worker at which the queue penalty saturates. */
    public static final double QUEUE_FULL_PER_WORKER = 2;

    private HealthScore() { }

    /** A server's own report of its resources. Fractions are 0..1. */
    public record Report(double cpu, double memory, int queued, int workers) { }

    /** Penalties (0..1) per signal, plus the resulting score. */
    public record Breakdown(double cpu, double memory, double queue, double latency, double errors,
                            double network, double score) { }

    /**
     * @param report         the server's resource report, or null when none is fresh
     * @param latencyMillis  peak-EWMA response time, NaN if unknown
     * @param errorRatio     recent failure ratio 0..1
     * @param probeMillis    last probe round trip, NaN if unknown
     */
    public static Breakdown compute(Report report, double latencyMillis, double errorRatio, double probeMillis) {
        double lat = half(latencyMillis, LATENCY_HALF_MILLIS);
        double err = clamp(errorRatio);
        double net = half(probeMillis, NETWORK_HALF_MILLIS);
        double penalty;
        double cpu = Double.NaN;
        double mem = Double.NaN;
        double queue = Double.NaN;
        if (report != null) {
            cpu = clamp(report.cpu());
            mem = clamp(report.memory());
            queue = clamp(report.queued() / (QUEUE_FULL_PER_WORKER * Math.max(1, report.workers())));
            penalty = W_CPU * cpu + W_MEMORY * mem + W_QUEUE * queue
                    + W_LATENCY * lat + W_ERRORS * err + W_NETWORK * net;
        } else {
            double w = W_LATENCY + W_ERRORS + W_NETWORK;
            penalty = (W_LATENCY * lat + W_ERRORS * err + W_NETWORK * net) / w;
        }
        return new Breakdown(cpu, mem, queue, lat, err, net, 100.0 * (1.0 - clamp(penalty)));
    }

    /** x / (x + half): 0 at 0, 0.5 at {@code half}, approaching 1. Unknown counts as 0. */
    static double half(double x, double half) {
        if (Double.isNaN(x) || x <= 0) {
            return 0;
        }
        return x / (x + half);
    }

    static double clamp(double v) {
        if (Double.isNaN(v)) {
            return 0;
        }
        return Math.max(0, Math.min(1, v));
    }
}
