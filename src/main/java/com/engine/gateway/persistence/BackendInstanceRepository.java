package com.engine.gateway.persistence;

import org.springframework.data.r2dbc.repository.Modifying;
import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.reactive.ReactiveCrudRepository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.UUID;

public interface BackendInstanceRepository extends ReactiveCrudRepository<BackendInstance, UUID> {

    @Query("SELECT * FROM backend_instances WHERE is_active = true")
    Flux<BackendInstance> findAllActive();

    @Query("SELECT * FROM backend_instances WHERE route_id = :routeId ORDER BY created_at")
    Flux<BackendInstance> findByRouteId(String routeId);

    @Modifying
    @Query("DELETE FROM backend_instances WHERE route_id = :routeId")
    Mono<Integer> deleteByRouteId(String routeId);
}
