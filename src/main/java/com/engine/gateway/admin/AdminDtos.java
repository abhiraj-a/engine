package com.engine.gateway.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/**
 * Request and response bodies of the admin API.
 */
public final class AdminDtos {

    private AdminDtos() { }

    public static final String ID_PATTERN = "[A-Za-z0-9._-]{1,64}";

    public record RouteRequest(
            @NotBlank @Pattern(regexp = ID_PATTERN) String routeId,
            @NotBlank @Size(max = 512) String uri,
            /* JSON array; elements are "Path=/x/**" strings or {"name":..,"args":{..}} objects. */
            @NotNull JsonNode predicates,
            JsonNode filters,
            Integer order,
            String lbStrategy,
            String admissionMode,
            @DecimalMin("1") @DecimalMax("1000000") Double maxRps) { }

    /** Partial update: only non-null fields change. */
    public record RoutePatch(
            String lbStrategy,
            String admissionMode,
            @DecimalMin("1") @DecimalMax("1000000") Double maxRps,
            Boolean active) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RouteView(String routeId, String uri, JsonNode predicates, JsonNode filters, int order,
                            boolean active, String lbStrategy, String admissionMode, Double maxRps,
                            List<BackendView> backends) { }

    public record BackendRequest(
            @NotBlank @Size(max = 512) String url,
            @Min(1) @Max(1000) Integer weight) { }

    public record BackendView(String id, String url, int weight, boolean active, Instant createdAt) { }

    public record BackendHealthView(String id, String url, String state, int inflight, double latencyEwmaMillis,
                                    int consecutiveFailures, long requests, long failures) { }

    public record ClientRequest(
            @NotBlank @Size(max = 255) String name,
            @DecimalMin("0.01") @DecimalMax("1000") Double weight,
            @DecimalMin("0.01") Double quotaRps,
            @DecimalMin("1") Double quotaBurst) { }

    public record ClientPatch(
            @Size(min = 1, max = 255) String name,
            @DecimalMin("0.01") @DecimalMax("1000") Double weight,
            /* 0 removes the quota. */
            @DecimalMin("0") Double quotaRps,
            @DecimalMin("0") Double quotaBurst,
            Boolean suspended) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ClientView(String clientId, String name, double weight, Double quotaRps, Double quotaBurst,
                             boolean suspended, String keyPrefix, Instant createdAt,
                             /* Present only in the response that creates or rotates the key. */
                             String apiKey) { }
}
