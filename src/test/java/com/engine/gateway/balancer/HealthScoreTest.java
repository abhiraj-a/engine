package com.engine.gateway.balancer;

import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class HealthScoreTest {

    private static final Offset<Double> EPS = Offset.offset(1e-6);

    @Test
    void idleServerScoresHundred() {
        var b = HealthScore.compute(new HealthScore.Report(0, 0, 0, 4), Double.NaN, 0, Double.NaN);
        assertThat(b.score()).isCloseTo(100.0, EPS);
    }

    @Test
    void weightsCombineAsDocumented() {
        // CPU 50%, memory 20%, 4 queued on 4 workers (queue penalty 0.5), latency at the
        // half point (0.5), 10% errors, probe at the half point (0.5).
        var b = HealthScore.compute(new HealthScore.Report(0.5, 0.2, 4, 4), 250, 0.10, 50);
        double penalty = 0.30 * 0.5 + 0.10 * 0.2 + 0.20 * 0.5 + 0.20 * 0.5 + 0.15 * 0.10 + 0.05 * 0.5;
        assertThat(b.score()).isCloseTo(100 * (1 - penalty), EPS);
        assertThat(b.queue()).isCloseTo(0.5, EPS);
    }

    @Test
    void saturatedServerScoresLowerThanIdleOne() {
        var busy = HealthScore.compute(new HealthScore.Report(0.98, 0.6, 40, 4), 900, 0.02, 3);
        var idle = HealthScore.compute(new HealthScore.Report(0.10, 0.3, 0, 4), 40, 0, 3);
        assertThat(busy.score()).isLessThan(30);
        assertThat(idle.score()).isGreaterThan(80);
    }

    @Test
    void withoutReportOnlyGatewaySignalsCount() {
        var b = HealthScore.compute(null, 250, 0, Double.NaN);
        double penalty = (0.20 * 0.5) / (0.20 + 0.15 + 0.05);
        assertThat(b.score()).isCloseTo(100 * (1 - penalty), EPS);
        assertThat(b.cpu()).isNaN();
    }

    @Test
    void parsesServerReports() {
        var r = HealthProber.parseReport("{\"cpu\":0.42,\"memory\":0.31,\"queued\":3,\"workers\":4,\"x\":1}");
        assertThat(r).isEqualTo(new HealthScore.Report(0.42, 0.31, 3, 4));
        assertThat(HealthProber.parseReport("ok")).isNull();
        assertThat(HealthProber.parseReport("{\"status\":\"UP\"}")).isNull();
        assertThat(HealthProber.parseReport("{broken")).isNull();
    }

    @Test
    void healthRoutingPrefersHealthierServerAtEqualLoad() {
        BackendHealth sick = new BackendHealth(3, 5, 15_000);
        BackendHealth fine = new BackendHealth(3, 5, 15_000);
        sick.recordProbe(2, new HealthScore.Report(0.95, 0.5, 20, 4));
        fine.recordProbe(2, new HealthScore.Report(0.20, 0.3, 0, 4));
        assertThat(LoadBalancer.healthCost(fine)).isLessThan(LoadBalancer.healthCost(sick));
        // Requests already waiting on the healthy server eventually make the other one cheaper.
        for (int i = 0; i < 20; i++) {
            fine.acquire();
        }
        assertThat(LoadBalancer.healthCost(fine)).isGreaterThan(LoadBalancer.healthCost(sick));
    }

    @Test
    void errorRatioRisesWithFailuresAndDecaysWithSuccesses() {
        BackendHealth h = new BackendHealth(100, 200, 15_000);
        for (int i = 0; i < 50; i++) {
            h.recordFailure(10);
        }
        double high = h.errorRatio();
        assertThat(high).isGreaterThan(0.5);
        for (int i = 0; i < 200; i++) {
            h.recordSuccess(10);
        }
        assertThat(h.errorRatio()).isLessThan(high / 2);
    }
}
