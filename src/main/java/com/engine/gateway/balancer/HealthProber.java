package com.engine.gateway.balancer;

import com.engine.gateway.config.DnsConfig;
import com.engine.gateway.config.EngineProperties;
import com.engine.gateway.persistence.BackendInstance;
import com.engine.gateway.routing.RouteRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.stereotype.Component;
import reactor.netty.http.client.HttpClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.HashSet;
import java.util.Set;

/**
 * Active health checks. Every probe interval each backend gets a GET on the probe path;
 * a response below 500 counts as alive. Failed probes count like failed requests, so a
 * dead backend is ejected even when no traffic reaches it, and a successful probe lets an
 * ejected backend back in before its ejection timer runs out.
 */
@Component
public class HealthProber {

    private static final Logger log = LoggerFactory.getLogger(HealthProber.class);

    private final RouteRegistry registry;
    private final LoadBalancer balancer;
    private final EngineProperties.Health config;
    private final WebClient client;
    private Disposable task;

    public HealthProber(RouteRegistry registry, LoadBalancer balancer, EngineProperties properties,
                        WebClient.Builder builder) {
        this.registry = registry;
        this.balancer = balancer;
        this.config = properties.health();
        this.client = builder
                // A fresh connection per probe: a pooled connection could outlive a container
                // restart and keep probing whichever container now owns the old address.
                .clientConnector(new ReactorClientHttpConnector(
                        DnsConfig.shortDnsCache(HttpClient.create().keepAlive(false))))
                .build();
    }

    @PostConstruct
    void start() {
        registry.onChange(entries -> {
            Set<String> ids = new HashSet<>();
            entries.forEach(e -> e.backends().forEach(b -> ids.add(b.getId().toString())));
            balancer.retain(ids);
        });
        if (config.probeIntervalMillis() <= 0) {
            log.info("Active health checks disabled");
            return;
        }
        task = Flux.interval(Duration.ofMillis(config.probeIntervalMillis()))
                .onBackpressureDrop()
                .concatMap(tick -> probeAll())
                .subscribe();
    }

    @PreDestroy
    void stop() {
        if (task != null) {
            task.dispose();
        }
    }

    private Mono<Void> probeAll() {
        return Flux.fromIterable(registry.all())
                .flatMapIterable(RouteRegistry.RouteEntry::backends)
                .flatMap(this::probe, 32)
                .then();
    }

    private Mono<Void> probe(BackendInstance instance) {
        BackendHealth health = balancer.health(instance);
        String url = instance.getUrl().replaceAll("/+$", "") + config.probePath();
        long start = System.nanoTime();
        return client.get().uri(url)
                .exchangeToMono(response -> response.bodyToMono(String.class).defaultIfEmpty("")
                        .map(body -> new ProbeResult(response.statusCode().value(), body)))
                .timeout(Duration.ofMillis(config.probeTimeoutMillis()))
                .onErrorReturn(new ProbeResult(599, ""))
                .doOnNext(result -> {
                    boolean alive = result.status() < 500;
                    if (alive) {
                        health.recordProbe((System.nanoTime() - start) / 1_000_000.0, parseReport(result.body()));
                        health.recordProbeSuccess();
                    } else {
                        health.recordFailure(-1);
                        log.debug("Probe failed for {}", url);
                    }
                })
                .then();
    }

    private record ProbeResult(int status, String body) { }

    /**
     * Reads a server's resource report from a JSON probe response such as
     * {"cpu":0.42,"memory":0.31,"queued":3,"workers":4}; anything else means "no report".
     */
    static HealthScore.Report parseReport(String body) {
        if (body == null || body.length() > 4096 || !body.stripLeading().startsWith("{")) {
            return null;
        }
        try {
            JsonNode n = JSON.readTree(body);
            if (!n.hasNonNull("cpu") || !n.hasNonNull("workers")) {
                return null;
            }
            return new HealthScore.Report(n.path("cpu").asDouble(), n.path("memory").asDouble(),
                    n.path("queued").asInt(), Math.max(1, n.path("workers").asInt(1)));
        } catch (Exception e) {
            return null;
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
}
