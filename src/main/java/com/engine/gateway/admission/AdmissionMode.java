package com.engine.gateway.admission;

/**
 * How a route decides whether to let a request through to its upstream.
 */
public enum AdmissionMode {
    /** No route-level limit. The adaptive estimate still runs in shadow mode for telemetry. */
    OFF,
    /** A fixed route-wide rate limit ({@code max_rps}), first come first served. */
    FIXED,
    /** Adaptive route-wide limit, first come first served. */
    ADAPTIVE,
    /** Adaptive route-wide limit divided between clients by weighted max-min fairness. */
    ADAPTIVE_FAIR;

    public static AdmissionMode parse(String value) {
        if (value == null || value.isBlank()) {
            return ADAPTIVE_FAIR;
        }
        return AdmissionMode.valueOf(value.trim().toUpperCase());
    }

    public boolean enforcesLimit() {
        return this != OFF;
    }
}
