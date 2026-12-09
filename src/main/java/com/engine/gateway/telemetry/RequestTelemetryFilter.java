package com.engine.gateway.telemetry;

import com.engine.gateway.security.ClientIdentity;
import com.engine.gateway.support.Outcome;
import com.engine.gateway.support.RequestAttributes;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Outermost gateway filter: assigns a correlation id, then records every request's
 * outcome, status class and end-to-end latency as metrics and as an access log line
 * (logger {@code engine.access}, DEBUG level).
 */
@Component
public class RequestTelemetryFilter implements GlobalFilter, Ordered {

    private static final Logger access = LoggerFactory.getLogger("engine.access");
    private static final Pattern VALID_ID = Pattern.compile("[A-Za-z0-9-]{8,64}");

    private final MeterRegistry meters;
    private final RecentRequests recent;
    private final Map<String, Counter> counters = new ConcurrentHashMap<>();
    private final Map<String, Timer> timers = new ConcurrentHashMap<>();

    public RequestTelemetryFilter(MeterRegistry meters, RecentRequests recent) {
        this.meters = meters;
        this.recent = recent;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        long start = System.nanoTime();
        String incoming = exchange.getRequest().getHeaders().getFirst(RequestAttributes.HEADER_CORRELATION_ID);
        String correlationId = incoming != null && VALID_ID.matcher(incoming).matches()
                ? incoming
                : UUID.randomUUID().toString();
        exchange.getAttributes().put(RequestAttributes.CORRELATION_ID, correlationId);
        exchange.getAttributes().put(RequestAttributes.START_NANOS, start);
        exchange.getResponse().getHeaders().set(RequestAttributes.HEADER_CORRELATION_ID, correlationId);

        ServerHttpRequest request = exchange.getRequest().mutate()
                .headers(h -> h.set(RequestAttributes.HEADER_CORRELATION_ID, correlationId))
                .build();
        ServerWebExchange mutated = exchange.mutate().request(request).build();

        Throwable[] failure = {null};
        return chain.filter(mutated)
                .doOnError(e -> failure[0] = e)
                .doFinally(signal -> record(mutated, start, signal, failure[0]));
    }

    private void record(ServerWebExchange exchange, long start, SignalType signal, Throwable failure) {
        long nanos = System.nanoTime() - start;
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        String routeId = route != null ? route.getId() : "none";
        ClientIdentity client = exchange.getAttribute(RequestAttributes.CLIENT);
        String clientId = client != null ? client.clientId() : "unknown";
        String clientName = client != null && client.name() != null ? client.name() : clientId;

        int status;
        Outcome outcome = exchange.getAttribute(RequestAttributes.OUTCOME);
        if (failure != null) {
            status = failure instanceof ResponseStatusException rse ? rse.getStatusCode().value() : 502;
            if (outcome == null) {
                outcome = status == 504 ? Outcome.UPSTREAM_TIMEOUT : Outcome.UPSTREAM_ERROR;
            }
        } else {
            HttpStatusCode code = exchange.getResponse().getStatusCode();
            status = code != null ? code.value() : (signal == SignalType.CANCEL ? 499 : 200);
            if (outcome == null) {
                outcome = status >= 500 ? Outcome.UPSTREAM_ERROR : Outcome.FORWARDED;
            }
        }
        String statusClass = (status / 100) + "xx";
        String outcomeTag = outcome.tag();

        counters.computeIfAbsent(routeId + '|' + clientId + '|' + clientName + '|' + outcomeTag + '|' + statusClass,
                k -> Counter.builder("engine.requests")
                        .description("Requests handled by the gateway")
                        .tags("route", routeId, "client", clientId, "name", clientName,
                                "outcome", outcomeTag, "status", statusClass)
                        .register(meters))
                .increment();
        timers.computeIfAbsent(routeId + '|' + outcomeTag,
                k -> Timer.builder("engine.request.duration")
                        .description("End-to-end latency through the gateway")
                        .tags("route", routeId, "outcome", outcomeTag)
                        .register(meters))
                .record(nanos, TimeUnit.NANOSECONDS);

        String backendUrl = exchange.getAttribute(RequestAttributes.BACKEND_URL);
        ServerHttpRequest req = exchange.getRequest();
        String query = req.getURI().getRawQuery();
        String path = req.getURI().getRawPath() + (query != null ? "?" + query : "");
        recent.add(System.currentTimeMillis(), req.getMethod().name(),
                path.length() > 200 ? path.substring(0, 200) : path, routeId, clientName, status,
                result(outcome, status, signal), RecentRequests.serverLabel(backendUrl),
                Math.round(nanos / 1e6), callerAddress(req));

        if (access.isDebugEnabled()) {
            access.debug("{} {} {} route={} client={} status={} outcome={} backend={} {}ms",
                    exchange.getAttribute(RequestAttributes.CORRELATION_ID),
                    exchange.getRequest().getMethod(), exchange.getRequest().getURI().getRawPath(),
                    routeId, clientId, status, outcomeTag,
                    exchange.getAttributeOrDefault(RequestAttributes.BACKEND_URL, "-"),
                    String.format("%.1f", nanos / 1e6));
        }
    }

    /** The result shown in the live request list. */
    static String result(Outcome outcome, int status, SignalType signal) {
        return switch (outcome) {
            case QUOTA_EXCEEDED, SHED, CIRCUIT_OPEN -> "limited";
            case UNAUTHORIZED, FORBIDDEN, NO_ROUTE -> "denied";
            case UPSTREAM_TIMEOUT -> "timeout";
            case UPSTREAM_ERROR -> "failed";
            case FORWARDED -> signal == SignalType.CANCEL ? "timeout" : status >= 500 ? "failed" : "ok";
        };
    }

    /** The original caller: the public tunnel and proxies put it in a header. */
    static String callerAddress(ServerHttpRequest req) {
        String cf = req.getHeaders().getFirst("CF-Connecting-IP");
        if (cf != null && !cf.isBlank()) {
            return cf.trim();
        }
        String xff = req.getHeaders().getFirst("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            return xff.split(",")[0].trim();
        }
        return req.getRemoteAddress() != null && req.getRemoteAddress().getAddress() != null
                ? req.getRemoteAddress().getAddress().getHostAddress() : "-";
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
