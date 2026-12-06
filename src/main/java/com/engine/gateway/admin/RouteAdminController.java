package com.engine.gateway.admin;

import com.engine.gateway.admin.AdminDtos.BackendHealthView;
import com.engine.gateway.admin.AdminDtos.BackendRequest;
import com.engine.gateway.admin.AdminDtos.BackendView;
import com.engine.gateway.admin.AdminDtos.RoutePatch;
import com.engine.gateway.admin.AdminDtos.RouteRequest;
import com.engine.gateway.admin.AdminDtos.RouteView;
import com.engine.gateway.admission.AdmissionMode;
import com.engine.gateway.balancer.BackendHealth;
import com.engine.gateway.balancer.LoadBalancer;
import com.engine.gateway.balancer.Strategy;
import com.engine.gateway.persistence.BackendInstance;
import com.engine.gateway.persistence.BackendInstanceRepository;
import com.engine.gateway.persistence.GatewayRoute;
import com.engine.gateway.persistence.GatewayRouteRepository;
import com.engine.gateway.routing.RouteDefinitions;
import com.engine.gateway.routing.RouteRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/admin/routes")
public class RouteAdminController {

    private static final Logger log = LoggerFactory.getLogger(RouteAdminController.class);

    private final GatewayRouteRepository routes;
    private final BackendInstanceRepository backends;
    private final RouteRegistry registry;
    private final LoadBalancer balancer;
    private final ObjectMapper mapper;

    public RouteAdminController(GatewayRouteRepository routes, BackendInstanceRepository backends,
                                RouteRegistry registry, LoadBalancer balancer, ObjectMapper mapper) {
        this.routes = routes;
        this.backends = backends;
        this.registry = registry;
        this.balancer = balancer;
        this.mapper = mapper;
    }

    // ------------------------------------------------------------------ routes

    @GetMapping
    public Flux<RouteView> list() {
        return routes.findAll()
                .concatMap(r -> backends.findByRouteId(r.getRouteId()).collectList().map(b -> view(r, b)));
    }

    @GetMapping("/{routeId}")
    public Mono<RouteView> get(@PathVariable String routeId) {
        return find(routeId).flatMap(r -> backends.findByRouteId(routeId).collectList().map(b -> view(r, b)));
    }

    @PostMapping
    public Mono<ResponseEntity<RouteView>> create(@Valid @RequestBody RouteRequest request) {
        GatewayRoute route = new GatewayRoute();
        route.setOwnerId("default");
        apply(route, request);
        return routes.findByRouteId(request.routeId())
                .flatMap(existing -> Mono.<GatewayRoute>error(new ResponseStatusException(HttpStatus.CONFLICT,
                        "Route '" + request.routeId() + "' already exists")))
                .switchIfEmpty(Mono.defer(() -> routes.save(route)))
                .flatMap(saved -> registry.reload().thenReturn(saved))
                .doOnNext(saved -> log.info("Route created: {} -> {}", saved.getRouteId(), saved.getUri()))
                .map(saved -> ResponseEntity.status(HttpStatus.CREATED).body(view(saved, List.of())));
    }

    @PutMapping("/{routeId}")
    public Mono<RouteView> replace(@PathVariable String routeId, @Valid @RequestBody RouteRequest request) {
        if (!routeId.equals(request.routeId())) {
            throw new IllegalArgumentException("routeId in the path and the body differ");
        }
        return find(routeId)
                .flatMap(route -> {
                    apply(route, request);
                    return routes.save(route);
                })
                .flatMap(saved -> registry.reload().then(get(routeId)));
    }

    @PatchMapping("/{routeId}")
    public Mono<RouteView> patch(@PathVariable String routeId, @Valid @RequestBody RoutePatch patch) {
        return find(routeId)
                .flatMap(route -> {
                    if (patch.lbStrategy() != null) {
                        route.setLbStrategy(parseStrategy(patch.lbStrategy()).name());
                    }
                    if (patch.admissionMode() != null) {
                        route.setAdmissionMode(parseMode(patch.admissionMode()).name());
                    }
                    if (patch.maxRps() != null) {
                        route.setMaxRps(patch.maxRps());
                    }
                    if (patch.active() != null) {
                        route.setActive(patch.active());
                    }
                    return routes.save(route);
                })
                .flatMap(saved -> registry.reload().then(get(routeId)));
    }

    /** Kept for existing clients; equivalent to PATCH with lbStrategy. */
    @PutMapping("/{routeId}/lb-strategy")
    public Mono<RouteView> updateStrategy(@PathVariable String routeId, @RequestParam String strategy) {
        return patch(routeId, new RoutePatch(strategy, null, null, null));
    }

    @DeleteMapping("/{routeId}")
    public Mono<ResponseEntity<Void>> delete(@PathVariable String routeId) {
        return find(routeId)
                .flatMap(route -> backends.deleteByRouteId(routeId).then(routes.deleteByRouteId(routeId)))
                .flatMap(n -> registry.reload())
                .doOnSuccess(v -> log.info("Route deleted: {}", routeId))
                .thenReturn(ResponseEntity.noContent().build());
    }

    // ---------------------------------------------------------------- backends

    @GetMapping("/{routeId}/backends")
    public Flux<BackendView> listBackends(@PathVariable String routeId) {
        return find(routeId).flatMapMany(r -> backends.findByRouteId(routeId)).map(RouteAdminController::view);
    }

    @PostMapping("/{routeId}/backends")
    public Mono<ResponseEntity<BackendView>> addBackend(@PathVariable String routeId,
                                                        @Valid @RequestBody BackendRequest request) {
        validateHttpUrl(request.url(), "url");
        BackendInstance instance = new BackendInstance();
        instance.setRouteId(routeId);
        instance.setUrl(request.url().trim());
        instance.setWeight(request.weight() != null ? request.weight() : 1);
        instance.setActive(true);
        instance.setCreatedAt(Instant.now());
        return find(routeId)
                .flatMap(r -> backends.save(instance))
                .flatMap(saved -> registry.reload().thenReturn(saved))
                .doOnNext(saved -> log.info("Backend added to {}: {}", routeId, saved.getUrl()))
                .map(saved -> ResponseEntity.status(HttpStatus.CREATED).body(view(saved)));
    }

    @DeleteMapping("/{routeId}/backends/{instanceId}")
    public Mono<ResponseEntity<Void>> removeBackend(@PathVariable String routeId, @PathVariable UUID instanceId) {
        return backends.findById(instanceId)
                .filter(b -> b.getRouteId().equals(routeId))
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "Backend not found")))
                .flatMap(b -> backends.delete(b))
                .then(registry.reload())
                .thenReturn(ResponseEntity.noContent().build());
    }

    @GetMapping("/{routeId}/backends/health")
    public Flux<BackendHealthView> backendHealth(@PathVariable String routeId) {
        return find(routeId).flatMapMany(r -> backends.findByRouteId(routeId)).map(b -> {
            BackendHealth h = balancer.health(b);
            double ewma = h.latencyEwmaMillis();
            return new BackendHealthView(b.getId().toString(), b.getUrl(), h.state().name(), h.inflight(),
                    Double.isNaN(ewma) ? 0 : ewma, h.consecutiveFailures(), h.totalRequests(), h.totalFailures());
        });
    }

    // ----------------------------------------------------------------- helpers

    private Mono<GatewayRoute> find(String routeId) {
        return routes.findByRouteId(routeId)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "Route '" + routeId + "' not found")));
    }

    private void apply(GatewayRoute route, RouteRequest request) {
        validateHttpUrl(request.uri(), "uri");
        String predicates = json(request.predicates());
        String filters = request.filters() == null || request.filters().isNull() ? null : json(request.filters());
        if (RouteDefinitions.predicates(mapper, predicates).isEmpty()) {
            throw new IllegalArgumentException("predicates must contain at least one predicate");
        }
        RouteDefinitions.filters(mapper, filters);

        route.setRouteId(request.routeId());
        route.setUri(request.uri().trim());
        route.setPredicatesJson(predicates);
        route.setFiltersJson(filters);
        route.setRouteOrder(request.order() != null ? request.order() : 0);
        route.setActive(true);
        route.setLbStrategy(parseStrategy(request.lbStrategy()).name());
        route.setAdmissionMode(request.admissionMode() != null ? parseMode(request.admissionMode()).name() : null);
        route.setMaxRps(request.maxRps());
    }

    private String json(JsonNode node) {
        if (!node.isArray()) {
            throw new IllegalArgumentException("predicates and filters must be JSON arrays");
        }
        try {
            return mapper.writeValueAsString(node);
        } catch (Exception e) {
            throw new IllegalArgumentException("invalid JSON", e);
        }
    }

    static void validateHttpUrl(String value, String field) {
        try {
            URI uri = URI.create(value.trim());
            String scheme = uri.getScheme();
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                    || uri.getHost() == null) {
                throw new IllegalArgumentException(field + " must be an absolute http(s) URL");
            }
            if (uri.getRawUserInfo() != null) {
                throw new IllegalArgumentException(field + " must not contain credentials");
            }
        } catch (IllegalArgumentException e) {
            throw e.getMessage() != null && e.getMessage().startsWith(field) ? e
                    : new IllegalArgumentException(field + " is not a valid URL");
        }
    }

    private static Strategy parseStrategy(String value) {
        try {
            return Strategy.parse(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("lbStrategy must be one of " + List.of(Strategy.values()));
        }
    }

    private static AdmissionMode parseMode(String value) {
        try {
            return AdmissionMode.parse(value);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("admissionMode must be one of " + List.of(AdmissionMode.values()));
        }
    }

    private RouteView view(GatewayRoute r, List<BackendInstance> list) {
        return new RouteView(r.getRouteId(), r.getUri(), tree(r.getPredicatesJson()), tree(r.getFiltersJson()),
                r.getRouteOrder(), r.isActive(), r.getLbStrategy(), r.getAdmissionMode(), r.getMaxRps(),
                list.stream().map(RouteAdminController::view).toList());
    }

    private JsonNode tree(String json) {
        if (json == null) {
            return null;
        }
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            return mapper.getNodeFactory().textNode(json);
        }
    }

    private static BackendView view(BackendInstance b) {
        return new BackendView(b.getId().toString(), b.getUrl(), b.getWeight(), b.isActive(), b.getCreatedAt());
    }
}
