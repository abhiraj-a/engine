package com.engine.gateway.security;

import com.engine.gateway.config.EngineProperties;
import com.engine.gateway.support.JsonResponses;
import com.engine.gateway.support.Outcome;
import com.engine.gateway.support.RequestAttributes;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Authenticates proxied requests by API key ({@code X-Api-Key}, {@code X-Client-Id}, or
 * {@code Authorization: Bearer eng_...}).
 *
 * <p>The credential is removed before the request is forwarded, so upstream services
 * never see client secrets, and the verified client id is passed on as
 * {@code X-Engine-Client}. Any {@code X-Engine-Client} header sent by the caller is
 * discarded first so it cannot be spoofed.
 */
@Component
public class ClientAuthFilter implements GlobalFilter, Ordered {

    public static final int ORDER = -200;

    private final ClientDirectory directory;
    private final EngineProperties.Security security;

    public ClientAuthFilter(ClientDirectory directory, EngineProperties properties) {
        this.directory = directory;
        this.security = properties.security();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        HttpHeaders headers = exchange.getRequest().getHeaders();
        String key = headers.getFirst(RequestAttributes.HEADER_API_KEY);
        if (key == null) {
            key = headers.getFirst(RequestAttributes.HEADER_CLIENT_ID);
        }
        boolean keyInAuthorization = false;
        if (key == null) {
            String auth = headers.getFirst(HttpHeaders.AUTHORIZATION);
            if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)
                    && ApiKeys.looksLikeKey(auth.substring(7).trim())) {
                key = auth.substring(7).trim();
                keyInAuthorization = true;
            }
        }

        if (key == null || key.isBlank()) {
            if (security.allowAnonymous()) {
                return proceed(exchange, chain, ClientIdentity.anonymous(security.anonymousWeight()), false);
            }
            return reject(exchange, HttpStatus.UNAUTHORIZED, Outcome.UNAUTHORIZED, "missing_api_key",
                    "Send your API key in the X-Api-Key (or X-Client-Id) header.");
        }
        if (!ApiKeys.looksLikeKey(key)) {
            return reject(exchange, HttpStatus.UNAUTHORIZED, Outcome.UNAUTHORIZED, "invalid_api_key",
                    "The API key is not valid.");
        }

        boolean stripAuthorization = keyInAuthorization;
        return directory.resolve(key).flatMap(found -> {
            if (found.isEmpty()) {
                return reject(exchange, HttpStatus.UNAUTHORIZED, Outcome.UNAUTHORIZED, "invalid_api_key",
                        "The API key is not valid.");
            }
            ClientIdentity client = found.get();
            if (client.suspended()) {
                return reject(exchange, HttpStatus.FORBIDDEN, Outcome.FORBIDDEN, "client_suspended",
                        "This client has been suspended.");
            }
            return proceed(exchange, chain, client, stripAuthorization);
        });
    }

    private Mono<Void> proceed(ServerWebExchange exchange, GatewayFilterChain chain, ClientIdentity client,
                               boolean stripAuthorization) {
        exchange.getAttributes().put(RequestAttributes.CLIENT, client);
        ServerHttpRequest request = exchange.getRequest().mutate()
                .headers(h -> {
                    h.remove(RequestAttributes.HEADER_API_KEY);
                    h.remove(RequestAttributes.HEADER_CLIENT_ID);
                    h.remove(RequestAttributes.HEADER_CLIENT);
                    if (stripAuthorization) {
                        h.remove(HttpHeaders.AUTHORIZATION);
                    }
                    h.set(RequestAttributes.HEADER_CLIENT, client.clientId());
                })
                .build();
        return chain.filter(exchange.mutate().request(request).build());
    }

    private Mono<Void> reject(ServerWebExchange exchange, HttpStatus status, Outcome outcome,
                              String code, String message) {
        exchange.getAttributes().put(RequestAttributes.OUTCOME, outcome);
        return JsonResponses.error(exchange, status, code, message);
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
