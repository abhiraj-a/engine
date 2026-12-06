package com.engine.gateway.telemetry;

import com.engine.gateway.balancer.BackendHealth;
import com.engine.gateway.balancer.HealthScore;
import com.engine.gateway.balancer.LoadBalancer;
import com.engine.gateway.persistence.BackendInstance;
import com.engine.gateway.resilience.CircuitBreaker;
import com.engine.gateway.resilience.CircuitBreakerFilter;
import com.engine.gateway.routing.RouteRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.HashMap;
import java.util.Map;

/**
 * Publishes backend health and circuit breaker state as gauges once per second.
 */
@Component
public class ResilienceMetrics {

    private final RouteRegistry registry;
    private final LoadBalancer balancer;
    private final CircuitBreakerFilter circuits;

    private final SeriesGauge backendState;
    private final SeriesGauge backendInflight;
    private final SeriesGauge backendLatency;
    private final SeriesGauge backendRequests;
    private final SeriesGauge backendFailures;
    private final SeriesGauge backendScore;
    private final SeriesGauge backendCpu;
    private final SeriesGauge backendMemory;
    private final SeriesGauge backendQueued;
    private final SeriesGauge backendErrorRatio;
    private final SeriesGauge circuitState;
    private final SeriesGauge circuitFailureRatio;
    private final SeriesGauge circuitOpened;

    public ResilienceMetrics(RouteRegistry registry, LoadBalancer balancer, CircuitBreakerFilter circuits,
                             MeterRegistry meters) {
        this.registry = registry;
        this.balancer = balancer;
        this.circuits = circuits;
        backendState = new SeriesGauge(meters, "engine.backend.state",
                "Backend health: 0 healthy, 1 degraded, 2 ejected", null);
        backendInflight = new SeriesGauge(meters, "engine.backend.inflight",
                "Requests in flight to the backend", null);
        backendLatency = new SeriesGauge(meters, "engine.backend.latency.ewma",
                "Peak-EWMA latency of the backend", "seconds");
        backendRequests = new SeriesGauge(meters, "engine.backend.requests",
                "Requests sent to the backend since start", null);
        backendScore = new SeriesGauge(meters, "engine.backend.health.score",
                "Multi-parameter health score 0-100", null);
        backendCpu = new SeriesGauge(meters, "engine.backend.cpu",
                "CPU utilisation reported by the backend (0-1)", null);
        backendMemory = new SeriesGauge(meters, "engine.backend.memory",
                "Memory usage reported by the backend (0-1)", null);
        backendQueued = new SeriesGauge(meters, "engine.backend.queued",
                "Requests waiting in the backend's queue", null);
        backendErrorRatio = new SeriesGauge(meters, "engine.backend.error.ratio",
                "Recent failure ratio of the backend", null);
        backendFailures = new SeriesGauge(meters, "engine.backend.failures",
                "Failed requests and probes since start", null);
        circuitState = new SeriesGauge(meters, "engine.circuit.state",
                "Circuit breaker: 0 closed, 1 half-open, 2 open", null);
        circuitFailureRatio = new SeriesGauge(meters, "engine.circuit.failure.ratio",
                "Failure ratio in the breaker's sliding window", null);
        circuitOpened = new SeriesGauge(meters, "engine.circuit.opened",
                "Times the breaker has opened since start", null);
    }

    @Scheduled(fixedRate = 1000)
    public void publish() {
        Map<Tags, Double> state = new HashMap<>();
        Map<Tags, Double> inflight = new HashMap<>();
        Map<Tags, Double> latency = new HashMap<>();
        Map<Tags, Double> requests = new HashMap<>();
        Map<Tags, Double> failures = new HashMap<>();
        Map<Tags, Double> score = new HashMap<>();
        Map<Tags, Double> cpu = new HashMap<>();
        Map<Tags, Double> memory = new HashMap<>();
        Map<Tags, Double> queued = new HashMap<>();
        Map<Tags, Double> errors = new HashMap<>();
        for (RouteRegistry.RouteEntry entry : registry.all()) {
            for (BackendInstance b : entry.backends()) {
                BackendHealth h = balancer.health(b);
                Tags tags = Tags.of("route", entry.routeId(), "backend", label(b));
                state.put(tags, (double) h.state().code);
                inflight.put(tags, (double) h.inflight());
                latency.put(tags, h.latencyEwmaMillis() / 1000.0);
                requests.put(tags, (double) h.totalRequests());
                failures.put(tags, (double) h.totalFailures());
                score.put(tags, h.healthScore().score());
                errors.put(tags, h.errorRatio());
                HealthScore.Report r = h.report();
                if (r != null) {
                    cpu.put(tags, r.cpu());
                    memory.put(tags, r.memory());
                    queued.put(tags, (double) r.queued());
                }
            }
        }
        backendState.set(state);
        backendInflight.set(inflight);
        backendLatency.set(latency);
        backendRequests.set(requests);
        backendFailures.set(failures);
        backendScore.set(score);
        backendCpu.set(cpu);
        backendMemory.set(memory);
        backendQueued.set(queued);
        backendErrorRatio.set(errors);

        Map<Tags, Double> cState = new HashMap<>();
        Map<Tags, Double> cRatio = new HashMap<>();
        Map<Tags, Double> cOpened = new HashMap<>();
        for (Map.Entry<String, CircuitBreaker> e : circuits.breakers().entrySet()) {
            Tags tags = Tags.of("route", e.getKey());
            cState.put(tags, (double) e.getValue().state().code);
            cRatio.put(tags, e.getValue().failureRate());
            cOpened.put(tags, (double) e.getValue().timesOpened());
        }
        circuitState.set(cState);
        circuitFailureRatio.set(cRatio);
        circuitOpened.set(cOpened);
    }

    /** host:port of a backend, readable on dashboards. */
    public static String label(BackendInstance b) {
        try {
            URI uri = URI.create(b.getUrl());
            return uri.getPort() > 0 ? uri.getHost() + ":" + uri.getPort() : uri.getHost();
        } catch (IllegalArgumentException e) {
            return b.getUrl();
        }
    }
}
