package com.engine.gateway.persistence;

import org.springframework.data.repository.reactive.ReactiveCrudRepository;
import reactor.core.publisher.Mono;

import java.util.UUID;

public interface ApiClientRepository extends ReactiveCrudRepository<ApiClient, UUID> {

    Mono<ApiClient> findByClientId(String clientId);

    Mono<ApiClient> findByKeyHash(String keyHash);
}
