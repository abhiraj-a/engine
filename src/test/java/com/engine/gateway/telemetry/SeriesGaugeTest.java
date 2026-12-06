package com.engine.gateway.telemetry;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SeriesGaugeTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final SeriesGauge gauge = new SeriesGauge(registry, "test.limit", "test", null);
    private final Tags a = Tags.of("route", "a");
    private final Tags b = Tags.of("route", "b");

    @Test
    void updatesValuesInPlaceWithoutReRegistering() {
        gauge.set(Map.of(a, 10.0));
        Gauge first = registry.get("test.limit").tags(a).gauge();

        gauge.set(Map.of(a, 25.0));
        Gauge second = registry.get("test.limit").tags(a).gauge();

        assertThat(second).isSameAs(first);
        assertThat(second.value()).isEqualTo(25.0);
    }

    @Test
    void removesSeriesThatAreNoLongerPublished() {
        gauge.set(Map.of(a, 1.0, b, 2.0));
        gauge.set(Map.of(b, 3.0));

        assertThat(registry.find("test.limit").tags(a).gauge()).isNull();
        assertThat(registry.get("test.limit").tags(b).gauge().value()).isEqualTo(3.0);
    }

    @Test
    void exportsNaNAsZero() {
        gauge.set(Map.of(a, Double.NaN));
        assertThat(registry.get("test.limit").tags(a).gauge().value()).isZero();
    }
}
