package com.engine.gateway.admission;

/**
 * Estimates how many requests per second a route's upstream can absorb, from the
 * latency and errors it observes. Runs once per control period.
 *
 * <p>The controller treats queueing delay as the congestion signal, the way delay-based
 * TCP congestion control does:
 * <ul>
 *   <li><b>Baseline</b> - the lowest median latency over the last {@code baselineWindow}
 *       periods approximates the service time with no queueing.</li>
 *   <li><b>Confidence</b> - a period with fewer than {@code minSamples} completions never
 *       triggers a decrease; it may still allow a cautious increase.</li>
 *   <li><b>Gradient</b> - {@code g = clamp(tolerance * baseline / observed, minGradient, 1)}.
 *       While observed latency stays within {@code tolerance} times the baseline,
 *       {@code g = 1}; once queues build, {@code g < 1}.</li>
 *   <li><b>Decrease</b> - when {@code g < 1} the limit becomes
 *       {@code min(limit, completedRate * g)}; when the error rate exceeds
 *       {@code errorThreshold} it becomes {@code min(limit, completedRate) * errorBackoff}.
 *       While a queue exists the upstream is saturated, so its completion rate is a direct
 *       measurement of its capacity (as BBR uses delivery rate). Anchoring the decrease to
 *       that measurement, rather than to the previous limit, means repeated congestion
 *       signals while a backlog drains do not compound into a collapse.</li>
 *   <li><b>Increase</b> - only while demand presses against the limit (requests were shed,
 *       or utilisation exceeds {@code utilizationThreshold}) does the limit grow: by a factor
 *       of 1.5 per period until the first congestion signal (slow start). After that, growth
 *       is shaped around the capacity C measured at the last congestion signal, in the spirit
 *       of TCP CUBIC: x1.25 per period below 0.9C (fast recovery), small steps of
 *       {@code 0.5 * sqrt(limit)} between 0.9C and 1.1C (plateau), and
 *       {@code max(sqrt(limit), 0.1 * limit)} beyond (probing for new capacity). Before any
 *       congestion has been seen, growth past slow start is {@code sqrt(limit)}. An idle
 *       route never accumulates headroom that a sudden burst could exploit.</li>
 * </ul>
 */
public final class AdaptiveLimiter {

    public enum Reason { WARMUP, HOLD, SLOW_START, RECOVERY, PLATEAU, INCREASE, LATENCY, ERRORS, FIXED }

    public record Config(
            double initialLimit,
            double minLimit,
            double maxLimit,
            double tolerance,
            double minGradient,
            double errorThreshold,
            double errorBackoff,
            double utilizationThreshold,
            int baselineWindow,
            int minSamples) {

        public Config {
            if (minLimit <= 0 || maxLimit < minLimit) {
                throw new IllegalArgumentException("require 0 < minLimit <= maxLimit");
            }
            if (tolerance < 1) {
                throw new IllegalArgumentException("tolerance must be >= 1");
            }
            if (minGradient <= 0 || minGradient > 1 || errorBackoff <= 0 || errorBackoff >= 1) {
                throw new IllegalArgumentException("minGradient in (0,1], errorBackoff in (0,1)");
            }
        }
    }

    /** What happened during one control period. */
    public record Period(double seconds, long offered, long admitted, LatencyWindow.Snapshot latency) {
        double admittedRate() {
            return seconds <= 0 ? 0 : admitted / seconds;
        }
    }

    public record Decision(double limit, double previousLimit, double gradient,
                           double baselineMillis, double observedMillis, Reason reason) { }

    /** Multiplicative growth per period until the first congestion signal. */
    private static final double SLOW_START_FACTOR = 1.5;
    /** Multiplicative growth per period while below the last measured capacity. */
    private static final double RECOVERY_FACTOR = 1.25;
    /** Fraction of the last measured capacity that fast recovery climbs back to. */
    private static final double RECOVERY_TARGET = 0.9;
    /** Upper edge of the band around the last measured capacity where growth is cautious. */
    private static final double PLATEAU_END = 1.1;
    /** Relative growth per period once well past the last measured capacity. */
    private static final double CONVEX_FRACTION = 0.1;

    private final Config config;
    private final WindowedMin baseline;
    private double limit;
    private boolean slowStart = true;
    /** Completion rate measured at the last congestion signal; NaN until one occurs. */
    private double lastCapacity = Double.NaN;

    public AdaptiveLimiter(Config config) {
        this.config = config;
        this.baseline = new WindowedMin(config.baselineWindow());
        this.limit = clamp(config.initialLimit());
    }

    public Decision update(Period period) {
        double previous = limit;
        LatencyWindow.Snapshot latency = period.latency();
        if (latency.completed() == 0 || Double.isNaN(latency.p50())) {
            return decision(previous, 1.0, latency, Reason.WARMUP);
        }

        boolean pressed = period.offered() > period.admitted()
                || period.admittedRate() >= config.utilizationThreshold() * limit;
        double completedRate = latency.completed() / period.seconds();
        boolean confident = latency.completed() >= config.minSamples();
        if (confident) {
            baseline.offer(latency.p50());
        }
        double gradient = baseline.isEmpty() ? 1.0 : clamp01(config.tolerance() * baseline.min() / latency.p50());

        if (!confident) {
            // Too few samples to judge congestion. Grow cautiously while nothing looks wrong,
            // so a route whose limit fell to the floor can always climb back.
            if (pressed && latency.errors() == 0 && gradient >= 1.0) {
                limit = clamp(limit + Math.max(1.0, Math.sqrt(limit)));
                return decision(previous, gradient, latency, Reason.INCREASE);
            }
            return decision(previous, gradient, latency, Reason.WARMUP);
        }
        if (latency.errorRate() > config.errorThreshold()) {
            slowStart = false;
            lastCapacity = completedRate * (1 - latency.errorRate());
            limit = clamp(Math.min(limit, completedRate) * config.errorBackoff());
            return decision(previous, gradient, latency, Reason.ERRORS);
        }
        if (gradient < 1.0) {
            slowStart = false;
            lastCapacity = completedRate;
            limit = clamp(Math.min(limit, completedRate * gradient));
            return decision(previous, gradient, latency, Reason.LATENCY);
        }
        if (pressed) {
            if (slowStart) {
                limit = clamp(limit * SLOW_START_FACTOR);
                return decision(previous, gradient, latency, Reason.SLOW_START);
            }
            if (!Double.isNaN(lastCapacity)) {
                double target = RECOVERY_TARGET * lastCapacity;
                if (limit < target) {
                    limit = clamp(Math.min(target, limit * RECOVERY_FACTOR));
                    return decision(previous, gradient, latency, Reason.RECOVERY);
                }
                if (limit < PLATEAU_END * lastCapacity) {
                    limit = clamp(limit + Math.max(1.0, 0.5 * Math.sqrt(limit)));
                    return decision(previous, gradient, latency, Reason.PLATEAU);
                }
                // Clean growth well past the old capacity: it has evidently increased.
                limit = clamp(limit + Math.max(Math.sqrt(limit), CONVEX_FRACTION * limit));
                return decision(previous, gradient, latency, Reason.INCREASE);
            }
            limit = clamp(limit + Math.max(1.0, Math.sqrt(limit)));
            return decision(previous, gradient, latency, Reason.INCREASE);
        }
        return decision(previous, gradient, latency, Reason.HOLD);
    }

    public double limit() {
        return limit;
    }

    public double baselineMillis() {
        return baseline.min();
    }

    public Config config() {
        return config;
    }

    private Decision decision(double previous, double gradient, LatencyWindow.Snapshot latency, Reason reason) {
        return new Decision(limit, previous, gradient, baseline.min(), latency.p50(), reason);
    }

    private double clamp01(double g) {
        if (Double.isNaN(g)) {
            return 1.0;
        }
        return Math.max(config.minGradient(), Math.min(1.0, g));
    }

    private double clamp(double value) {
        return Math.max(config.minLimit(), Math.min(config.maxLimit(), value));
    }
}
