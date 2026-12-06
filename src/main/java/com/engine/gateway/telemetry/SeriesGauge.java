package com.engine.gateway.telemetry;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * A family of gauges sharing one name, one per tag set, whose values are replaced in place.
 *
 * <p>Each series is registered once and keeps its meter for as long as its tag set is
 * published; only series that disappear are removed. Unlike re-registering a
 * {@code MultiGauge} on every update, a scrape can never observe a series as missing
 * while its values are being refreshed.
 */
public final class SeriesGauge {

    private static final class Cell {
        volatile double value;
    }

    private final MeterRegistry registry;
    private final String name;
    private final String description;
    private final String unit;
    private final Map<Tags, Cell> cells = new HashMap<>();
    private final Map<Tags, Gauge> gauges = new HashMap<>();

    public SeriesGauge(MeterRegistry registry, String name, String description, String unit) {
        this.registry = registry;
        this.name = name;
        this.description = description;
        this.unit = unit;
    }

    /** Publishes the given series (NaN is exported as 0) and removes series not in it. */
    public synchronized void set(Map<Tags, Double> values) {
        for (Map.Entry<Tags, Double> e : values.entrySet()) {
            Cell cell = cells.get(e.getKey());
            if (cell == null) {
                cell = new Cell();
                cells.put(e.getKey(), cell);
                Gauge.Builder<Cell> b = Gauge.builder(name, cell, c -> c.value)
                        .description(description).tags(e.getKey()).strongReference(true);
                if (unit != null) {
                    b.baseUnit(unit);
                }
                gauges.put(e.getKey(), b.register(registry));
            }
            double v = e.getValue();
            cell.value = Double.isNaN(v) ? 0.0 : v;
        }
        Iterator<Map.Entry<Tags, Gauge>> it = gauges.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Tags, Gauge> e = it.next();
            if (!values.containsKey(e.getKey())) {
                registry.remove(e.getValue());
                cells.remove(e.getKey());
                it.remove();
            }
        }
    }
}
