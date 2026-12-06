package com.engine.gateway.balancer;

import com.engine.gateway.config.EngineProperties;
import com.engine.gateway.persistence.BackendInstance;
import com.engine.gateway.routing.RouteRegistry;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Picks a backend instance for a route according to the route's strategy, skipping
 * ejected instances. When a route has no instances, or all are ejected, the caller
 * falls back to the route's own URI.
 */
@Service
public class LoadBalancer {

    private final RouteRegistry registry;
    private final EngineProperties.Health healthConfig;
    private final Map<String, BackendHealth> health = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> counters = new ConcurrentHashMap<>();

    public LoadBalancer(RouteRegistry registry, EngineProperties properties) {
        this.registry = registry;
        this.healthConfig = properties.health();
    }

    public Optional<BackendInstance> select(String routeId) {
        RouteRegistry.RouteEntry entry = registry.get(routeId);
        if (entry == null || entry.backends().isEmpty()) {
            return Optional.empty();
        }
        List<BackendInstance> candidates = entry.backends().stream()
                .filter(b -> health(b).isRoutable())
                .toList();
        if (candidates.isEmpty()) {
            return Optional.empty();
        }
        Strategy strategy = Strategy.parse(entry.route().getLbStrategy());
        return Optional.of(switch (strategy) {
            case ROUND_ROBIN -> roundRobin(routeId, candidates);
            case WEIGHTED_ROUND_ROBIN -> weightedRoundRobin(routeId, candidates);
            case LEAST_CONNECTIONS -> leastConnections(candidates);
            case RANDOM -> candidates.get(ThreadLocalRandom.current().nextInt(candidates.size()));
            case PEAK_EWMA -> twoChoices(candidates, h -> h.cost());
            case HEALTH_SCORE -> twoChoices(candidates, LoadBalancer::healthCost);
        });
    }

    public BackendHealth health(BackendInstance instance) {
        return health(instance.getId().toString());
    }

    public BackendHealth health(String instanceId) {
        return health.computeIfAbsent(instanceId, id -> new BackendHealth(
                healthConfig.degradedAfterFailures(), healthConfig.ejectAfterFailures(),
                healthConfig.ejectSeconds() * 1000));
    }

    /** Drops state for instances that no longer exist. */
    public void retain(java.util.Set<String> instanceIds) {
        health.keySet().retainAll(instanceIds);
    }

    private BackendInstance roundRobin(String routeId, List<BackendInstance> candidates) {
        long n = counter(routeId).getAndIncrement();
        return candidates.get((int) Math.floorMod(n, (long) candidates.size()));
    }

    private BackendInstance weightedRoundRobin(String routeId, List<BackendInstance> candidates) {
        long total = candidates.stream().mapToLong(b -> Math.max(1, b.getWeight())).sum();
        long position = Math.floorMod(counter(routeId).getAndIncrement(), total);
        long cumulative = 0;
        for (BackendInstance b : candidates) {
            cumulative += Math.max(1, b.getWeight());
            if (position < cumulative) {
                return b;
            }
        }
        return candidates.getLast();
    }

    private BackendInstance leastConnections(List<BackendInstance> candidates) {
        BackendInstance best = candidates.getFirst();
        int min = health(best).inflight();
        for (int i = 1; i < candidates.size(); i++) {
            int n = health(candidates.get(i)).inflight();
            if (n < min) {
                min = n;
                best = candidates.get(i);
            }
        }
        return best;
    }

    /**
     * Health-score routing cost: requests already waiting on the backend divided by the
     * square of its health (as a fraction). Squaring makes the penalty grow quickly as a
     * server gets sicker: at score 50 a server must have a quarter of the queue of a
     * perfect one to be chosen. The health score changes once per probe; the live in-flight
     * count keeps routing responsive between probes and stops a briefly "best" server from
     * receiving every request.
     */
    static double healthCost(BackendHealth h) {
        double health = Math.max(0.01, h.healthScore().score() / 100.0);
        return (h.inflight() + 1) / (health * health);
    }

    /**
     * Power of two choices: sample two distinct instances and take the cheaper one.
     * Comparing only two keeps the choice O(1) and avoids every gateway thread piling on
     * the single "best" instance at once (herding).
     */
    private BackendInstance twoChoices(List<BackendInstance> candidates,
                                       java.util.function.ToDoubleFunction<BackendHealth> cost) {
        if (candidates.size() == 1) {
            return candidates.getFirst();
        }
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int i = rnd.nextInt(candidates.size());
        int j = rnd.nextInt(candidates.size() - 1);
        if (j >= i) {
            j++;
        }
        BackendInstance a = candidates.get(i);
        BackendInstance b = candidates.get(j);
        return cost.applyAsDouble(health(a)) <= cost.applyAsDouble(health(b)) ? a : b;
    }

    private AtomicLong counter(String routeId) {
        return counters.computeIfAbsent(routeId, k -> new AtomicLong());
    }
}
