package com.engine.gateway.balancer;

public enum Strategy {
    ROUND_ROBIN,
    WEIGHTED_ROUND_ROBIN,
    LEAST_CONNECTIONS,
    RANDOM,
    /** Power of two random choices, comparing peak-EWMA latency x (in-flight + 1). */
    PEAK_EWMA,
    /** Power of two random choices, comparing (in-flight + 1) / health^2 (health = score / 100). */
    HEALTH_SCORE;

    public static Strategy parse(String value) {
        if (value == null || value.isBlank()) {
            return ROUND_ROBIN;
        }
        return Strategy.valueOf(value.trim().toUpperCase());
    }
}
