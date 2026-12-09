package com.engine.gateway.admin;

import com.engine.gateway.admission.AdmissionController;
import com.engine.gateway.admission.RouteAdmission;
import com.engine.gateway.balancer.BackendHealth;
import com.engine.gateway.balancer.LoadBalancer;
import com.engine.gateway.persistence.BackendInstance;
import com.engine.gateway.resilience.CircuitBreaker;
import com.engine.gateway.resilience.CircuitBreakerFilter;
import com.engine.gateway.routing.RouteRegistry;
import com.engine.gateway.telemetry.ResilienceMetrics;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One JSON document with everything the terminal dashboard shows: per route, the
 * admission state and its recent history, the circuit breaker, and every backend.
 */
@RestController
@RequestMapping("/admin/telemetry")
public class TelemetryController {

    private final RouteRegistry registry;
    private final AdmissionController admission;
    private final CircuitBreakerFilter circuits;
    private final LoadBalancer balancer;
    private final com.engine.gateway.admission.MlAdvice ml;
    private final com.engine.gateway.telemetry.RecentRequests recent;

    public TelemetryController(RouteRegistry registry, AdmissionController admission,
                               CircuitBreakerFilter circuits, LoadBalancer balancer,
                               com.engine.gateway.admission.MlAdvice ml,
                               com.engine.gateway.telemetry.RecentRequests recent) {
        this.recent = recent;
        this.registry = registry;
        this.admission = admission;
        this.circuits = circuits;
        this.balancer = balancer;
        this.ml = ml;
    }

    @GetMapping
    public Map<String, Object> snapshot() {
        List<Map<String, Object>> routes = new ArrayList<>();
        for (RouteRegistry.RouteEntry entry : registry.all()) {
            routes.add(route(entry, false));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("timestamp", System.currentTimeMillis());
        out.put("uptimeSeconds", ManagementFactory.getRuntimeMXBean().getUptime() / 1000);
        out.put("routes", routes);
        out.put("ml", mlState());
        return out;
    }

    private Map<String, Object> mlState() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", ml.enabled());
        m.put("trust", ml.trust().values());
        m.put("forecasts", ml.forecasts().values());
        return m;
    }

    /** Requests the gateway handled with an id greater than {@code after}, oldest first. */
    @GetMapping("/requests/recent")
    public List<com.engine.gateway.telemetry.RecentRequests.Entry> recentRequests(
            @org.springframework.web.bind.annotation.RequestParam(defaultValue = "0") long after) {
        return recent.after(after);
    }

    @GetMapping("/{routeId}")
    public Map<String, Object> route(@PathVariable String routeId) {
        RouteRegistry.RouteEntry entry = registry.get(routeId);
        if (entry == null) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.NOT_FOUND, "Route not found");
        }
        return route(entry, true);
    }

    private Map<String, Object> route(RouteRegistry.RouteEntry entry, boolean withHistory) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("routeId", entry.routeId());
        r.put("uri", entry.route().getUri());
        r.put("lbStrategy", entry.route().getLbStrategy());

        RouteAdmission.State state = admission.forRoute(entry.routeId()).lastState();
        r.put("admission", state);
        r.put("forecast", ml.forecasts().get(entry.routeId()));
        if (withHistory) {
            r.put("history", admission.history(entry.routeId()));
        }

        CircuitBreaker breaker = circuits.breaker(entry.routeId());
        r.put("circuit", Map.of("state", breaker.state().name(), "failureRatio", breaker.failureRate(),
                "timesOpened", breaker.timesOpened()));

        List<Map<String, Object>> backends = new ArrayList<>();
        for (BackendInstance b : entry.backends()) {
            BackendHealth h = balancer.health(b);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", b.getId().toString());
            m.put("label", ResilienceMetrics.label(b));
            m.put("weight", b.getWeight());
            m.put("state", h.state().name());
            m.put("inflight", h.inflight());
            double ewma = h.latencyEwmaMillis();
            m.put("latencyEwmaMillis", Double.isNaN(ewma) ? 0 : ewma);
            m.put("requests", h.totalRequests());
            m.put("failures", h.totalFailures());
            var score = h.healthScore();
            m.put("healthScore", score.score());
            m.put("errorRatio", h.errorRatio());
            var report = h.report();
            if (report != null) {
                m.put("cpu", report.cpu());
                m.put("memory", report.memory());
                m.put("queued", report.queued());
                m.put("workers", report.workers());
            }
            backends.add(m);
        }
        r.put("backends", backends);
        return r;
    }
}
