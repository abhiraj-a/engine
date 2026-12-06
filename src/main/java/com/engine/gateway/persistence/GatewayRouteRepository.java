package com.engine.gateway.persistence;

import org.springframework.data.r2dbc.repository.Modifying;
import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.reactive.ReactiveCrudRepository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

public interface GatewayRouteRepository extends ReactiveCrudRepository<GatewayRoute, UUID> {

    @Query("SELECT * FROM gateway_routes WHERE is_active = true ORDER BY route_order ASC")
    Flux<GatewayRoute> findAllActive();

    Mono<GatewayRoute> findByRouteId(String routeId);

    @Modifying
    @Query("DELETE FROM gateway_routes WHERE route_id = :routeId")
    Mono<Integer> deleteByRouteId(String routeId);
}
