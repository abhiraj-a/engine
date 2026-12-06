package com.engine.gateway.admission;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class FairShareTest {

    private static FairShare.Demand d(double rate) {
        return new FairShare.Demand(rate, 1);
    }

    @Test
    void equalDemandsSplitEqually() {
        Map<String, Double> a = FairShare.allocate(300, Map.of("a", d(500), "b", d(500), "c", d(500)));
        assertThat(a.get("a")).isCloseTo(100, within(1e-9));
        assertThat(a.get("b")).isCloseTo(100, within(1e-9));
        assertThat(a.get("c")).isCloseTo(100, within(1e-9));
    }

    @Test
    void smallDemandsAreMetInFullAndTheRestGoesToTheGreedy() {
        Map<String, Double> a = FairShare.allocate(300, Map.of("small", d(20), "medium", d(80), "greedy", d(1000)));
        assertThat(a.get("small")).isCloseTo(20, within(1e-9));
        assertThat(a.get("medium")).isCloseTo(80, within(1e-9));
        assertThat(a.get("greedy")).isCloseTo(200, within(1e-9));
    }

    @Test
    void weightsSkewTheSplit() {
        Map<String, Double> a = FairShare.allocate(400, Map.of(
                "gold", new FairShare.Demand(1000, 3), "free", new FairShare.Demand(1000, 1)));
        assertThat(a.get("gold")).isCloseTo(300, within(1e-9));
        assertThat(a.get("free")).isCloseTo(100, within(1e-9));
    }

    @Test
    void neverAllocatesMoreThanCapacityOrDemand() {
        Map<String, Double> under = FairShare.allocate(1000, Map.of("a", d(10), "b", d(20)));
        assertThat(under.values().stream().mapToDouble(Double::doubleValue).sum()).isCloseTo(30, within(1e-9));
        Map<String, Double> over = FairShare.allocate(50, Map.of("a", d(100), "b", d(100), "c", d(5)));
        assertThat(over.values().stream().mapToDouble(Double::doubleValue).sum()).isCloseTo(50, within(1e-9));
    }

    @Test
    void headroomAllocationIsWorkConserving() {
        Map<String, Double> a = FairShare.allocateWithHeadroom(300, Map.of("a", d(10), "b", d(20)), 1.25, 1);
        assertThat(a.values().stream().mapToDouble(Double::doubleValue).sum()).isCloseTo(300, within(1e-6));
        assertThat(a.get("a")).isGreaterThanOrEqualTo(12.5);
        assertThat(a.get("b")).isGreaterThanOrEqualTo(25);
    }

    @Test
    void jainIndexIsOneWhenAllocationMatchesMaxMin() {
        Map<String, FairShare.Demand> demands = Map.of("small", d(20), "greedy", d(1000));
        double j = FairShare.jainIndex(Map.of("small", 20.0, "greedy", 280.0), demands);
        assertThat(j).isCloseTo(1.0, within(1e-9));
    }

    @Test
    void jainIndexDropsWhenOneClientStarvesOthers() {
        Map<String, FairShare.Demand> demands = Map.of("a", d(100), "b", d(100), "c", d(1000));
        double starved = FairShare.jainIndex(Map.of("a", 0.0, "b", 0.0, "c", 300.0), demands);
        assertThat(starved).isCloseTo(1.0 / 3, within(1e-9));
        double fair = FairShare.jainIndex(Map.of("a", 100.0, "b", 100.0, "c", 100.0), demands);
        assertThat(fair).isCloseTo(1.0, within(1e-9));
    }
}
