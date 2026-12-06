package com.engine.gateway.security;

import com.engine.gateway.persistence.ApiClientRepository;
import com.github.benmanes.caffeine.cache.AsyncCache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.Optional;

/**
 * Resolves API keys to clients with a short-lived cache, so authentication costs one
 * hash and one map lookup per request. Negative results are cached too, which stops a
 * flood of invalid keys from reaching the database. Admin changes invalidate the cache.
 */
@Component
public class ClientDirectory {

    private final ApiClientRepository repository;
    private final AsyncCache<String, Optional<ClientIdentity>> byKeyHash = Caffeine.newBuilder()
            .maximumSize(100_000)
            .expireAfterWrite(Duration.ofSeconds(30))
            .buildAsync();

    public ClientDirectory(ApiClientRepository repository) {
        this.repository = repository;
    }

    public Mono<Optional<ClientIdentity>> resolve(String apiKey) {
        String hash = ApiKeys.hash(apiKey);
        return Mono.fromFuture(() -> byKeyHash.get(hash, (key, executor) ->
                repository.findByKeyHash(key)
                        .map(ClientIdentity::of)
                        .map(Optional::of)
                        .defaultIfEmpty(Optional.empty())
                        .toFuture()));
    }

    public void invalidateAll() {
        byKeyHash.synchronous().invalidateAll();
    }
}
