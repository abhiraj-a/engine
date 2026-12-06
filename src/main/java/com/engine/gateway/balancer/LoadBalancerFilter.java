package com.engine.gateway.balancer;

import com.engine.gateway.persistence.BackendInstance;
import com.engine.gateway.support.RequestAttributes;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.filter.RouteToRequestUrlFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

import java.net.URI;
import java.util.Optional;

/**
 * Rewrites the target URL computed by {@link RouteToRequestUrlFilter} to the backend
 * chosen by {@link LoadBalancer}, keeping path and query, and feeds the outcome back
 * into that backend's health. In-flight accounting is released on every terminal
 * signal, including client cancellation.
 */
@Component
public class LoadBalancerFilter implements GlobalFilter, Ordered {

    private static final Logger log = LoggerFactory.getLogger(LoadBalancerFilter.class);
    public static final int ORDER = RouteToRequestUrlFilter.ROUTE_TO_URL_FILTER_ORDER + 1;

    private final LoadBalancer balancer;

    public LoadBalancerFilter(LoadBalancer balancer) {
        this.balancer = balancer;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        URI target = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR);
        if (route == null || target == null) {
            return chain.filter(exchange);
        }
        Optional<BackendInstance> selected = balancer.select(route.getId());
        if (selected.isEmpty()) {
            return chain.filter(exchange);
        }

        BackendInstance instance = selected.get();
        BackendHealth health = balancer.health(instance);
        URI rewritten = rewrite(target, URI.create(instance.getUrl()));
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_REQUEST_URL_ATTR, rewritten);
        exchange.getAttributes().put(RequestAttributes.BACKEND_URL, instance.getUrl());
        exchange.getResponse().getHeaders().set(RequestAttributes.HEADER_BACKEND,
                instance.getId().toString().substring(0, 8));

        long start = System.nanoTime();
        health.acquire();
        boolean[] failed = {false};
        return chain.filter(exchange)
                .doOnError(e -> {
                    failed[0] = true;
                    health.recordFailure(elapsedMillis(start));
                    log.debug("Backend {} failed for route {}: {}", instance.getUrl(), route.getId(), e.toString());
                })
                .doFinally(signal -> {
                    health.release();
                    if (signal == SignalType.ON_COMPLETE && !failed[0]) {
                        HttpStatusCode status = exchange.getResponse().getStatusCode();
                        if (status != null && status.is5xxServerError()) {
                            health.recordFailure(elapsedMillis(start));
                        } else {
                            health.recordSuccess(elapsedMillis(start));
                        }
                    }
                });
    }

    /** Scheme, host, port and base path from the backend; path and query from the request. */
    static URI rewrite(URI original, URI backend) {
        StringBuilder sb = new StringBuilder();
        sb.append(backend.getScheme()).append("://").append(backend.getRawAuthority());
        String basePath = backend.getRawPath();
        if (basePath != null && !basePath.isEmpty() && !"/".equals(basePath)) {
            sb.append(basePath.endsWith("/") ? basePath.substring(0, basePath.length() - 1) : basePath);
        }
        if (original.getRawPath() != null) {
            sb.append(original.getRawPath());
        }
        if (original.getRawQuery() != null) {
            sb.append('?').append(original.getRawQuery());
        }
        return URI.create(sb.toString());
    }

    private static double elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000.0;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
