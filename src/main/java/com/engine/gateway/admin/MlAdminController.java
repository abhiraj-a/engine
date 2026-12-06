package com.engine.gateway.admin;

import com.engine.gateway.admission.MlAdvice;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Interface for the ML service: it posts client trust scores and traffic forecasts
 * here (admin key required). Advice lives in memory and expires on its own.
 */
@RestController
@RequestMapping("/admin/ml")
public class MlAdminController {

    public record TrustItem(@NotBlank @Size(max = 64) String clientId,
                           @NotNull Double trust,
                           @NotNull Double factor,
                           @Size(max = 200) String reason) { }

    public record TrustUpdate(@NotNull @Size(max = 10000) List<@Valid TrustItem> trust,
                             @Min(1) @Max(300) Integer ttlSeconds) { }

    public record ForecastItem(@NotBlank @Size(max = 128) String routeId,
                               @NotNull Double currentRps,
                               @NotNull Double predictedRps,
                               @NotNull @Min(1) @Max(3600) Integer horizonSeconds,
                               @NotNull Double limitRps,
                               Double overloadInSeconds) { }

    public record ForecastUpdate(@NotNull @Size(max = 1000) List<@Valid ForecastItem> forecasts,
                                 @Min(1) @Max(300) Integer ttlSeconds) { }

    private final MlAdvice ml;

    public MlAdminController(MlAdvice ml) {
        this.ml = ml;
    }

    @PutMapping("/trust")
    public Map<String, Object> putTrust(@Valid @RequestBody TrustUpdate update) {
        int ttl = update.ttlSeconds() == null ? 30 : update.ttlSeconds();
        for (TrustItem r : update.trust()) {
            ml.putTrust(r.clientId(), r.trust(), r.factor(), r.reason(), ttl);
        }
        return Map.of("accepted", update.trust().size());
    }

    @PutMapping("/forecast")
    public Map<String, Object> putForecast(@Valid @RequestBody ForecastUpdate update) {
        int ttl = update.ttlSeconds() == null ? 30 : update.ttlSeconds();
        for (ForecastItem f : update.forecasts()) {
            ml.putForecast(f.routeId(), f.currentRps(), f.predictedRps(), f.horizonSeconds(), f.limitRps(),
                    f.overloadInSeconds() == null ? -1 : f.overloadInSeconds(), ttl);
        }
        return Map.of("accepted", update.forecasts().size());
    }

    /** Turns the effect of ML advice on or off (advice is still accepted and shown). */
    @PutMapping("/enabled")
    public Map<String, Object> setEnabled(@RequestParam boolean value) {
        ml.setEnabled(value);
        return Map.of("enabled", value);
    }

    @GetMapping
    public Map<String, Object> state() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", ml.enabled());
        m.put("trust", ml.trust().values());
        m.put("forecasts", ml.forecasts().values());
        return m;
    }
}
