package com.engine.gateway.routing;

import com.engine.gateway.persistence.BackendInstance;
import com.engine.gateway.persistence.BackendInstanceRepository;
import com.engine.gateway.persistence.GatewayRoute;
import com.engine.gateway.persistence.GatewayRouteRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.cloud.gateway.event.RefreshRoutesEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * In-memory snapshot of the active routes and their backends. The request path reads
 * only this snapshot. It is reloaded after every admin change and every 30 seconds, so
 * several gateway nodes sharing one database converge without coordination.
 */
@Component
public class RouteRegistry {

    private static final Logger log = LoggerFactory.getLogger(RouteRegistry.class);

    public record RouteEntry(GatewayRoute route, List<BackendInstance> backends) {
        public String routeId() {
            return route.getRouteId();
        }
    }

    private final GatewayRouteRepository routes;
    private final BackendInstanceRepository backends;
    private final ApplicationEventPublisher events;
    private final List<Consumer<Collection<RouteEntry>>> listeners = new CopyOnWriteArrayList<>();
    private volatile Map<String, RouteEntry> snapshot = Map.of();
    private volatile String fingerprint = "";

    public RouteRegistry(GatewayRouteRepository routes, BackendInstanceRepository backends,
                         ApplicationEventPublisher events) {
        this.routes = routes;
        this.backends = backends;
        this.events = events;
    }

    public RouteEntry get(String routeId) {
        return snapshot.get(routeId);
    }

    public Collection<RouteEntry> all() {
        return snapshot.values();
    }

    /** Registers a callback run after every reload that changed the snapshot. */
    public void onChange(Consumer<Collection<RouteEntry>> listener) {
        listeners.add(listener);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void loadOnStartup() {
        reload().block();
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
    public void periodicReload() {
        reload().subscribe(null, e -> log.warn("Route reload failed: {}", e.getMessage()));
    }

    /** Reloads from the database; publishes a gateway refresh if anything changed. */
    public Mono<Void> reload() {
        return Mono.zip(routes.findAllActive().collectList(), backends.findAllActive().collectList())
                .doOnNext(tuple -> apply(tuple.getT1(), tuple.getT2()))
                .then();
    }

    private void apply(List<GatewayRoute> routeList, List<BackendInstance> backendList) {
        Map<String, List<BackendInstance>> byRoute = backendList.stream()
                .collect(Collectors.groupingBy(BackendInstance::getRouteId));
        Map<String, RouteEntry> next = new LinkedHashMap<>();
        for (GatewayRoute r : routeList) {
            List<BackendInstance> list = new ArrayList<>(byRoute.getOrDefault(r.getRouteId(), List.of()));
            next.put(r.getRouteId(), new RouteEntry(r, List.copyOf(list)));
        }
        String nextFingerprint = fingerprint(next);
        snapshot = Map.copyOf(next);
        if (!nextFingerprint.equals(fingerprint)) {
            fingerprint = nextFingerprint;
            log.info("Route table loaded: {} route(s), {} backend(s)", next.size(), backendList.size());
            listeners.forEach(l -> l.accept(snapshot.values()));
            events.publishEvent(new RefreshRoutesEvent(this));
        }
    }

    private static String fingerprint(Map<String, RouteEntry> entries) {
        StringBuilder sb = new StringBuilder();
        entries.values().forEach(e -> {
            GatewayRoute r = e.route();
            sb.append(r.getRouteId()).append('|').append(r.getUri()).append('|')
                    .append(r.getPredicatesJson()).append('|').append(r.getFiltersJson()).append('|')
                    .append(r.getRouteOrder()).append('|').append(r.getLbStrategy()).append('|')
                    .append(r.getAdmissionMode()).append('|').append(Objects.toString(r.getMaxRps())).append(';');
            e.backends().forEach(b -> sb.append(b.getId()).append('@').append(b.getUrl())
                    .append('w').append(b.getWeight()).append(','));
            sb.append('\n');
        });
        return sb.toString();
    }
}
