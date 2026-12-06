package com.engine.gateway.admission;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Weighted max-min fair division of a route's capacity between its clients.
 *
 * <p>Water-filling: clients are visited in increasing order of demand per unit weight.
 * A client asking for less than its weighted share of what is left gets everything it
 * asked for, and the rest is shared among the others in proportion to weight. No client
 * can raise its allocation without lowering that of a client that already has less per
 * unit weight.
 */
public final class FairShare {

    private FairShare() { }

    public record Demand(double rate, double weight) {
        public Demand {
            if (weight <= 0) {
                throw new IllegalArgumentException("weight must be > 0");
            }
            rate = Math.max(0, rate);
        }
    }

    /**
     * Weighted max-min allocation of {@code capacity}. The sum of allocations is
     * {@code min(capacity, sum of demands)}.
     */
    public static <K> Map<K, Double> allocate(double capacity, Map<K, Demand> demands) {
        Map<K, Double> result = new HashMap<>();
        if (demands.isEmpty()) {
            return result;
        }
        List<Map.Entry<K, Demand>> order = new ArrayList<>(demands.entrySet());
        order.sort(Comparator.comparingDouble(e -> e.getValue().rate() / e.getValue().weight()));

        double remaining = Math.max(0, capacity);
        double remainingWeight = order.stream().mapToDouble(e -> e.getValue().weight()).sum();
        for (Map.Entry<K, Demand> entry : order) {
            Demand d = entry.getValue();
            double share = remaining * d.weight() / remainingWeight;
            double granted = Math.min(d.rate(), share);
            result.put(entry.getKey(), granted);
            remaining -= granted;
            remainingWeight -= d.weight();
        }
        return result;
    }

    /**
     * Allocation used for enforcement. Demands are inflated by {@code headroom} so a client
     * whose traffic is growing is not capped at last period's rate, and any capacity left
     * over is handed out by weight so the allocation is work-conserving.
     */
    public static <K> Map<K, Double> allocateWithHeadroom(double capacity, Map<K, Demand> demands,
                                                          double headroom, double floor) {
        Map<K, Demand> inflated = new HashMap<>();
        demands.forEach((k, d) -> inflated.put(k, new Demand(Math.max(floor, d.rate() * headroom), d.weight())));
        Map<K, Double> shares = allocate(capacity, inflated);

        double used = shares.values().stream().mapToDouble(Double::doubleValue).sum();
        double spare = Math.max(0, capacity - used);
        if (spare > 0) {
            double totalWeight = demands.values().stream().mapToDouble(Demand::weight).sum();
            demands.forEach((k, d) -> shares.merge(k, spare * d.weight() / totalWeight, Double::sum));
        }
        shares.replaceAll((k, v) -> Math.max(floor, v));
        return shares;
    }

    /**
     * Jain's fairness index of the admitted rates, each normalised by the max-min fair
     * allocation of the admitted total under the clients' actual demands. 1.0 means the
     * traffic that got through was split exactly as weighted max-min fairness prescribes;
     * 1/n means a single client took everything.
     */
    public static <K> double jainIndex(Map<K, Double> admitted, Map<K, Demand> demands) {
        double total = admitted.values().stream().mapToDouble(Double::doubleValue).sum();
        if (total <= 0 || demands.isEmpty()) {
            return 1.0;
        }
        Map<K, Double> ideal = allocate(total, demands);
        double sum = 0;
        double sumSq = 0;
        int n = 0;
        for (Map.Entry<K, Double> e : ideal.entrySet()) {
            double fair = e.getValue();
            if (fair <= 1e-9) {
                continue;
            }
            double x = admitted.getOrDefault(e.getKey(), 0.0) / fair;
            sum += x;
            sumSq += x * x;
            n++;
        }
        if (n == 0 || sumSq == 0) {
            return 1.0;
        }
        return (sum * sum) / (n * sumSq);
    }
}
