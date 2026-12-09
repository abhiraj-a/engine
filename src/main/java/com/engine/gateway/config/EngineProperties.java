package com.engine.gateway.config;

import com.engine.gateway.admission.AdaptiveLimiter;
import com.engine.gateway.admission.AdmissionMode;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * All gateway settings under the {@code engine.*} prefix.
 */
@ConfigurationProperties(prefix = "engine")
public record EngineProperties(
        @DefaultValue Security security,
        @DefaultValue Admission admission,
        @DefaultValue Upstream upstream,
        @DefaultValue Health health,
        @DefaultValue Circuit circuit,
        @DefaultValue Cors cors) {

    public record Security(
            /* Key required on every /admin request (X-Admin-Key or Authorization: Bearer). */
            String adminKey,
            /* Whether requests without an API key are served (as the "anonymous" client). */
            @DefaultValue("false") boolean allowAnonymous,
            @DefaultValue("1.0") double anonymousWeight,
            /* Hosted mode: the admin API answers over the public URL (key still required)
               and the metrics endpoint needs the admin key too. Off on the laptop setup. */
            @DefaultValue("false") boolean adminPublic) { }

    public record Admission(
            @DefaultValue("1000") long periodMillis,
            @DefaultValue("0.5") double burstSeconds,
            @DefaultValue("ADAPTIVE_FAIR") AdmissionMode defaultMode,
            @DefaultValue("2000") double defaultMaxRps,
            @DefaultValue("50") double initialRps,
            @DefaultValue("5") double minRps,
            @DefaultValue("2.0") double latencyTolerance,
            @DefaultValue("0.5") double minGradient,
            @DefaultValue("0.05") double errorThreshold,
            @DefaultValue("0.7") double errorBackoff,
            @DefaultValue("0.9") double utilizationThreshold,
            @DefaultValue("60") int baselineWindow,
            @DefaultValue("10") int minSamples) {

        public AdaptiveLimiter.Config limiterConfig(double maxRps) {
            double max = Math.max(minRps, maxRps);
            return new AdaptiveLimiter.Config(Math.min(initialRps, max), Math.min(minRps, max), max,
                    latencyTolerance, minGradient, errorThreshold, errorBackoff, utilizationThreshold,
                    baselineWindow, minSamples);
        }
    }

    public record Upstream(
            @DefaultValue("5000") int responseTimeoutMillis,
            @DefaultValue("2000") int connectTimeoutMillis) { }

    public record Health(
            /* Active probing interval; 0 disables active checks (passive checks always run). */
            @DefaultValue("5000") long probeIntervalMillis,
            @DefaultValue("1500") long probeTimeoutMillis,
            @DefaultValue("/") String probePath,
            @DefaultValue("3") int degradedAfterFailures,
            @DefaultValue("5") int ejectAfterFailures,
            @DefaultValue("15") long ejectSeconds) { }

    public record Circuit(
            @DefaultValue("50") int windowSize,
            @DefaultValue("20") int minimumCalls,
            @DefaultValue("0.5") double failureRateThreshold,
            @DefaultValue("10") long openSeconds,
            @DefaultValue("3") int halfOpenProbes) { }

    public record Cors(
            /* Comma-separated origins allowed to call the admin API from a browser. */
            @DefaultValue("http://localhost:5173") String allowedOrigins) { }
}
