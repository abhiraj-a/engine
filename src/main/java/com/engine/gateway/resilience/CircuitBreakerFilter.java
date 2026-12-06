package com.engine.gateway.resilience;

import com.engine.gateway.config.EngineProperties;
import com.engine.gateway.support.JsonResponses;
import com.engine.gateway.support.Outcome;
import com.engine.gateway.support.RequestAttributes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * One circuit breaker per route. While a route's breaker is open the gateway answers
 * 503 immediately instead of queueing requests behind a failing upstream.
 */
@Component
public class CircuitBreakerFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(CircuitBreakerFilter.class);
    public static final int ORDER = -150;

    private final CircuitBreaker.Config config;
    private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();

    public CircuitBreakerFilter(EngineProperties properties) {
        EngineProperties.Circuit c = properties.circuit();
        this.config = new CircuitBreaker.Config(c.windowSize(), c.minimumCalls(), c.failureRateThreshold(),
                c.openSeconds() * 1000, c.halfOpenProbes());
    }

    public Map<String, CircuitBreaker> breakers() {
        return breakers;
    }

    public CircuitBreaker breaker(String routeId) {
        return breakers.computeIfAbsent(routeId, id -> new CircuitBreaker(config));
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        if (route == null) {
            return chain.filter(exchange);
        }
        CircuitBreaker breaker = breaker(route.getId());
        if (!breaker.tryAcquire()) {
            exchange.getAttributes().put(RequestAttributes.OUTCOME, Outcome.CIRCUIT_OPEN);
            exchange.getResponse().getHeaders().set("Retry-After", String.valueOf(Math.max(1, config.openMillis() / 1000)));
            return JsonResponses.error(exchange, HttpStatus.SERVICE_UNAVAILABLE, "circuit_open",
                    "The upstream for this route is failing; requests are paused briefly.");
        }
        String routeId = route.getId();
        boolean[] errored = {false};
        return chain.filter(exchange)
                .doOnError(e -> {
                    errored[0] = true;
                    if (breaker.onFailure()) {
                        log.warn("Circuit for route [{}] opened (failure ratio {})", routeId,
                                String.format("%.2f", breaker.failureRate()));
                    }
                })
                .doFinally(signal -> {
                    if (signal == SignalType.ON_COMPLETE && !errored[0]) {
                        Object outcome = exchange.getAttribute(RequestAttributes.OUTCOME);
                        HttpStatusCode status = exchange.getResponse().getStatusCode();
                        if (outcome == Outcome.SHED || outcome == Outcome.QUOTA_EXCEEDED) {
                            // Rejected by the gateway itself: says nothing about the upstream.
                            breaker.onIgnored();
                        } else if (status != null && status.is5xxServerError()) {
                            if (breaker.onFailure()) {
                                log.warn("Circuit for route [{}] opened (failure ratio {})", routeId,
                                        String.format("%.2f", breaker.failureRate()));
                            }
                        } else if (breaker.onSuccess()) {
                            log.info("Circuit for route [{}] closed", routeId);
                        }
                    } else if (signal == SignalType.CANCEL) {
                        breaker.onIgnored();
                    }
                });
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
