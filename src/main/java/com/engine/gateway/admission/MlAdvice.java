package com.engine.gateway.admission;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Advice from the ML service, held in memory with an expiry.
 *
 * <p>Each client's trust score comes with a weight factor that scales the client's weight in
 * fair sharing, so a client the model distrusts gets a smaller share when capacity is short
 * (its rate limit tightens) while trusted clients are protected. Forecasts are advisory
 * (dashboards, alerts, autoscaling hints). Every entry expires: if the ML service stops,
 * the gateway falls back to plain weighted fair sharing within one TTL.
 */
@Component
public class MlAdvice {

    public static final double MIN_FACTOR = 0.05;
    public static final long MAX_TTL_SECONDS = 300;

    public record Trust(String clientId, double trust, double factor, String reason, long expiresAtMillis) { }

    public record Forecast(String routeId, double currentRps, double predictedRps, int horizonSeconds,
                           double limitRps, double overloadInSeconds, long expiresAtMillis) { }

    private final Map<String, Trust> trustByClient = new ConcurrentHashMap<>();
    private final Map<String, Forecast> forecasts = new ConcurrentHashMap<>();
    private final LongSupplier clock;
    private volatile boolean enabled = true;

    public MlAdvice() {
        this(System::currentTimeMillis);
    }

    MlAdvice(LongSupplier clock) {
        this.clock = clock;
    }

    /** Multiplier for the client's weight; 1 when there is no live, enabled advice. */
    public double weightFactor(String clientId) {
        if (!enabled) {
            return 1.0;
        }
        Trust r = trustByClient.get(clientId);
        if (r == null) {
            return 1.0;
        }
        if (r.expiresAtMillis() <= clock.getAsLong()) {
            trustByClient.remove(clientId, r);
            return 1.0;
        }
        return r.factor();
    }

    public void putTrust(String clientId, double trust, double factor, String reason, long ttlSeconds) {
        long ttl = Math.max(1, Math.min(MAX_TTL_SECONDS, ttlSeconds));
        double f = Double.isNaN(factor) ? 1.0 : Math.max(MIN_FACTOR, Math.min(1.0, factor));
        double s = Double.isNaN(trust) ? 1.0 : Math.max(0.0, Math.min(1.0, trust));
        String why = reason == null ? "" : reason.length() > 200 ? reason.substring(0, 200) : reason;
        trustByClient.put(clientId, new Trust(clientId, s, f, why, clock.getAsLong() + ttl * 1000));
    }

    public void putForecast(String routeId, double currentRps, double predictedRps, int horizonSeconds,
                            double limitRps, double overloadInSeconds, long ttlSeconds) {
        long ttl = Math.max(1, Math.min(MAX_TTL_SECONDS, ttlSeconds));
        forecasts.put(routeId, new Forecast(routeId, currentRps, predictedRps, horizonSeconds, limitRps,
                overloadInSeconds, clock.getAsLong() + ttl * 1000));
    }

    /** Live (unexpired) trust entries. */
    public Map<String, Trust> trust() {
        long now = clock.getAsLong();
        trustByClient.values().removeIf(r -> r.expiresAtMillis() <= now);
        return Map.copyOf(trustByClient);
    }

    /** Live (unexpired) forecasts. */
    public Map<String, Forecast> forecasts() {
        long now = clock.getAsLong();
        forecasts.values().removeIf(f -> f.expiresAtMillis() <= now);
        return Map.copyOf(forecasts);
    }

    public boolean enabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }
}
