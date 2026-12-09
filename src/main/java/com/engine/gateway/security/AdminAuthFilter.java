package com.engine.gateway.security;

import com.engine.gateway.config.EngineProperties;
import com.engine.gateway.support.JsonResponses;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Requires the admin key on every {@code /admin/**} request, sent as {@code X-Admin-Key}
 * or {@code Authorization: Bearer <key>}. The gateway refuses to start without a key.
 *
 * <p>Requests that arrive through the public Cloudflare tunnel (they carry
 * {@code CF-Connecting-IP}) are refused outright: the admin API is only reachable from the
 * machine and network the gateway runs on.
 *
 * <p>In hosted mode ({@code engine.security.admin-public}) every request comes through the
 * host's proxy, so the tunnel rule is off; instead the key is also required for
 * {@code /actuator/**} (health excepted), which then shares the public port.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AdminAuthFilter implements WebFilter {

    private static final Logger log = LoggerFactory.getLogger(AdminAuthFilter.class);
    public static final String ADMIN_KEY_HEADER = "X-Admin-Key";
    public static final String TUNNEL_HEADER = "CF-Connecting-IP";

    private final String adminKey;
    private final boolean adminPublic;

    public AdminAuthFilter(EngineProperties properties) {
        String key = properties.security().adminKey();
        if (key == null || key.isBlank()) {
            throw new IllegalStateException(
                    "engine.security.admin-key is not set. Set ENGINE_ADMIN_KEY before starting the gateway.");
        }
        if (key.length() < 12) {
            log.warn("The admin key is shorter than 12 characters; use a long random value in production.");
        }
        this.adminKey = key;
        this.adminPublic = properties.security().adminPublic();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().pathWithinApplication().value();
        boolean admin = path.equals("/admin") || path.startsWith("/admin/");
        boolean metrics = adminPublic && path.startsWith("/actuator/") && !path.startsWith("/actuator/health");
        if (!admin && !metrics) {
            return chain.filter(exchange);
        }
        if (exchange.getRequest().getMethod() == HttpMethod.OPTIONS) {
            return chain.filter(exchange);
        }
        if (!adminPublic && exchange.getRequest().getHeaders().containsKey(TUNNEL_HEADER)) {
            return JsonResponses.error(exchange, HttpStatus.FORBIDDEN, "admin_not_public",
                    "The admin API is not available over the public link.");
        }
        String presented = exchange.getRequest().getHeaders().getFirst(ADMIN_KEY_HEADER);
        if (presented == null) {
            String auth = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
            if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
                presented = auth.substring(7).trim();
            }
        }
        if (!ApiKeys.constantTimeEquals(adminKey, presented)) {
            return JsonResponses.error(exchange, HttpStatus.UNAUTHORIZED, "unauthorized",
                    "A valid admin key is required.");
        }
        return chain.filter(exchange);
    }
}
