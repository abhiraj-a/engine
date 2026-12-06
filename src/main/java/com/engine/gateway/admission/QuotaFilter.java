package com.engine.gateway.admission;

import com.engine.gateway.security.ClientIdentity;
import com.engine.gateway.support.JsonResponses;
import com.engine.gateway.support.Outcome;
import com.engine.gateway.support.RequestAttributes;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * Enforces each client's plan quota (a token bucket of {@code quota_rps} with burst
 * {@code quota_burst}) across all routes. This is the contractual limit and answers 429;
 * it is independent of the adaptive overload protection, which answers 503.
 */
@Component
public class QuotaFilter implements GlobalFilter, Ordered {

    public static final int ORDER = -100;

    private final Cache<String, TokenBucket> buckets = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(30))
            .maximumSize(100_000)
            .build();

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ClientIdentity client = exchange.getAttribute(RequestAttributes.CLIENT);
        if (client == null || client.quotaRps() == null || client.quotaRps() <= 0) {
            return chain.filter(exchange);
        }
        double rate = client.quotaRps();
        double burst = client.quotaBurst() != null && client.quotaBurst() > 0 ? client.quotaBurst() : rate;
        TokenBucket bucket = buckets.get(client.clientId(), id -> new TokenBucket(rate, burst));
        if (bucket.rate() != rate || bucket.burst() != burst) {
            bucket.reconfigure(rate, burst);
        }

        var headers = exchange.getResponse().getHeaders();
        headers.set("X-RateLimit-Limit", String.valueOf((long) rate));
        if (bucket.tryAcquire()) {
            headers.set("X-RateLimit-Remaining", String.valueOf((long) bucket.available()));
            return chain.filter(exchange);
        }
        headers.set("X-RateLimit-Remaining", "0");
        headers.set("Retry-After", String.valueOf((long) Math.ceil(Math.min(60, bucket.secondsUntilToken()))));
        exchange.getAttributes().put(RequestAttributes.OUTCOME, Outcome.QUOTA_EXCEEDED);
        return JsonResponses.error(exchange, HttpStatus.TOO_MANY_REQUESTS, "quota_exceeded",
                "Request quota for this client exceeded.");
    }

    public void forget(String clientId) {
        buckets.invalidate(clientId);
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
