package com.engine.gateway.routing;

import com.engine.gateway.config.EngineProperties;
import com.engine.gateway.persistence.GatewayRoute;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.cloud.gateway.route.RouteDefinitionLocator;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.net.URI;
import java.util.Map;
import java.util.Optional;

import static org.springframework.cloud.gateway.support.RouteMetadataUtils.CONNECT_TIMEOUT_ATTR;
import static org.springframework.cloud.gateway.support.RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR;

/**
 * Supplies Spring Cloud Gateway with the routes held in {@link RouteRegistry}.
 * A route whose stored JSON cannot be parsed is skipped rather than half-applied.
 */
@Component
public class DatabaseRouteLocator implements RouteDefinitionLocator {

    private static final Logger log = LoggerFactory.getLogger(DatabaseRouteLocator.class);

    private final RouteRegistry registry;
    private final ObjectMapper mapper;
    private final EngineProperties.Upstream upstream;

    public DatabaseRouteLocator(RouteRegistry registry, ObjectMapper mapper, EngineProperties properties) {
        this.registry = registry;
        this.mapper = mapper;
        this.upstream = properties.upstream();
    }

    @Override
    public Flux<RouteDefinition> getRouteDefinitions() {
        return Flux.fromIterable(registry.all())
                .map(RouteRegistry.RouteEntry::route)
                .flatMap(route -> Flux.fromStream(toDefinition(route).stream()));
    }

    private Optional<RouteDefinition> toDefinition(GatewayRoute route) {
        try {
            RouteDefinition definition = new RouteDefinition();
            definition.setId(route.getRouteId());
            definition.setUri(URI.create(route.getUri()));
            definition.setOrder(route.getRouteOrder());
            definition.setPredicates(RouteDefinitions.predicates(mapper, route.getPredicatesJson()));
            definition.setFilters(RouteDefinitions.filters(mapper, route.getFiltersJson()));
            definition.setMetadata(Map.of(
                    RESPONSE_TIMEOUT_ATTR, upstream.responseTimeoutMillis(),
                    CONNECT_TIMEOUT_ATTR, upstream.connectTimeoutMillis()));
            return Optional.of(definition);
        } catch (RuntimeException e) {
            log.error("Route [{}] skipped: {}", route.getRouteId(), e.getMessage());
            return Optional.empty();
        }
    }
}
