package com.engine.gateway.admission;

import com.engine.gateway.security.ClientIdentity;
import com.engine.gateway.support.JsonResponses;
import com.engine.gateway.support.Outcome;
import com.engine.gateway.support.RequestAttributes;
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

/**
 * Overload protection. Asks the route's {@link RouteAdmission} whether the request fits
 * the current capacity estimate (and, in fair mode, the client's share of it). Rejected
 * requests get 503 with a Retry-After hint; admitted ones report their latency and
 * success back to the controller when they complete.
 */
@Component
public class AdmissionFilter implements GlobalFilter, Ordered {

    public static final int ORDER = -50;

    private final AdmissionController controller;
    private final MlAdvice ml;

    public AdmissionFilter(AdmissionController controller, MlAdvice ml) {
        this.controller = controller;
        this.ml = ml;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
        ClientIdentity client = exchange.getAttribute(RequestAttributes.CLIENT);
        if (route == null || client == null) {
            return chain.filter(exchange);
        }
        RouteAdmission admission = controller.forRoute(route.getId());
        controller.rememberName(client.clientId(), client.name());
        // Hybrid: the ML service may lower the weight of clients it flags as anomalous.
        double weight = client.weight() * ml.weightFactor(client.clientId());
        if (admission.tryAdmit(client.clientId(), weight) == RouteAdmission.Verdict.SHED) {
            double wait = admission.retryAfterSeconds(client.clientId());
            exchange.getAttributes().put(RequestAttributes.OUTCOME, Outcome.SHED);
            exchange.getResponse().getHeaders().set("Retry-After", String.valueOf((long) Math.max(1, Math.ceil(wait))));
            return JsonResponses.error(exchange, HttpStatus.SERVICE_UNAVAILABLE, "overloaded",
                    "The service is at capacity; retry after the indicated delay.");
        }

        long start = System.nanoTime();
        boolean[] errored = {false};
        return chain.filter(exchange)
                .doOnError(e -> {
                    errored[0] = true;
                    admission.onComplete(elapsedMillis(start), true);
                })
                .doFinally(signal -> {
                    if (signal == SignalType.ON_COMPLETE && !errored[0]) {
                        HttpStatusCode status = exchange.getResponse().getStatusCode();
                        boolean error = status != null && status.is5xxServerError();
                        admission.onComplete(elapsedMillis(start), error);
                    }
                });
    }

    private static double elapsedMillis(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000.0;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }
}
