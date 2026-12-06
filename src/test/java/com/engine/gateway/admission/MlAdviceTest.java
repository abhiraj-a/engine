package com.engine.gateway.admission;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class MlAdviceTest {

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final MlAdvice ml = new MlAdvice(now::get);

    @Test
    void unknownClientsKeepTheirWeight() {
        assertThat(ml.weightFactor("cl_x")).isEqualTo(1.0);
    }

    @Test
    void flaggedClientGetsReducedWeightUntilAdviceExpires() {
        ml.putTrust("cl_x", 0.1, 0.25, "surge", 30);
        assertThat(ml.weightFactor("cl_x")).isEqualTo(0.25);

        now.addAndGet(29_000);
        assertThat(ml.weightFactor("cl_x")).isEqualTo(0.25);

        now.addAndGet(2_000);
        assertThat(ml.weightFactor("cl_x")).isEqualTo(1.0);
        assertThat(ml.trust()).isEmpty();
    }

    @Test
    void valuesAreClampedToSafeRanges() {
        ml.putTrust("cl_x", 7.0, 0.0, "x", 10_000);
        MlAdvice.Trust r = ml.trust().get("cl_x");
        assertThat(r.trust()).isEqualTo(1.0);
        assertThat(r.factor()).isEqualTo(MlAdvice.MIN_FACTOR);
        assertThat(r.expiresAtMillis() - now.get()).isEqualTo(MlAdvice.MAX_TTL_SECONDS * 1000);

        ml.putTrust("cl_y", 0.5, 3.0, "x", 10);
        assertThat(ml.weightFactor("cl_y")).isEqualTo(1.0);
    }

    @Test
    void disablingMlIgnoresAdviceButKeepsIt() {
        ml.putTrust("cl_x", 0.1, 0.25, "surge", 30);
        ml.setEnabled(false);
        assertThat(ml.weightFactor("cl_x")).isEqualTo(1.0);
        assertThat(ml.trust()).containsKey("cl_x");
        ml.setEnabled(true);
        assertThat(ml.weightFactor("cl_x")).isEqualTo(0.25);
    }

    @Test
    void forecastsExpire() {
        ml.putForecast("orders", 100, 400, 60, 300, 25, 10);
        assertThat(ml.forecasts()).containsKey("orders");
        now.addAndGet(11_000);
        assertThat(ml.forecasts()).isEmpty();
    }

    @Test
    void reducedWeightShrinksTheClientsFairShare() {
        // Two clients with equal demand over a 100 rps limit: an ML factor of 0.25 turns a
        // 50/50 split into 20/80.
        ml.putTrust("flagged", 0.1, 0.25, "surge", 30);
        java.util.Map<String, FairShare.Demand> demands = java.util.Map.of(
                "flagged", new FairShare.Demand(200, 1.0 * ml.weightFactor("flagged")),
                "normal", new FairShare.Demand(200, 1.0 * ml.weightFactor("normal")));
        java.util.Map<String, Double> shares = FairShare.allocate(100, demands);
        assertThat(shares.get("flagged")).isCloseTo(20.0, org.assertj.core.data.Offset.offset(0.01));
        assertThat(shares.get("normal")).isCloseTo(80.0, org.assertj.core.data.Offset.offset(0.01));
    }
}
