package com.engine.gateway.admission;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AdaptiveLimiterTest {

    private static final AdaptiveLimiter.Config CONFIG =
            new AdaptiveLimiter.Config(100, 5, 1000, 1.5, 0.5, 0.05, 0.7, 0.9, 60, 10);

    private static AdaptiveLimiter.Period period(long offered, long admitted, long completed, long errors, double p50) {
        return new AdaptiveLimiter.Period(1.0, offered, admitted,
                new LatencyWindow.Snapshot(completed, errors, p50, p50 * 1.5, p50 * 2));
    }

    @Test
    void holdsDuringWarmupWhenTooFewSamples() {
        AdaptiveLimiter limiter = new AdaptiveLimiter(CONFIG);
        AdaptiveLimiter.Decision d = limiter.update(period(3, 3, 3, 0, 10));
        assertThat(d.reason()).isEqualTo(AdaptiveLimiter.Reason.WARMUP);
        assertThat(limiter.limit()).isEqualTo(100);
    }

    @Test
    void growsWhileDemandPressesAndLatencyIsAtBaseline() {
        AdaptiveLimiter limiter = new AdaptiveLimiter(CONFIG);
        double before = limiter.limit();
        for (int i = 0; i < 10; i++) {
            limiter.update(period(500, (long) limiter.limit(), (long) limiter.limit(), 0, 10));
        }
        assertThat(limiter.limit()).isGreaterThan(before + 50);
    }

    @Test
    void slowStartGrowsMultiplicativelyUntilFirstCongestionSignal() {
        AdaptiveLimiter limiter = new AdaptiveLimiter(CONFIG);
        AdaptiveLimiter.Decision d = limiter.update(period(500, 100, 100, 0, 10));
        assertThat(d.reason()).isEqualTo(AdaptiveLimiter.Reason.SLOW_START);
        assertThat(limiter.limit()).isEqualTo(150);
        limiter.update(period(500, 150, 150, 0, 40));          // congestion: leaves slow start
        double afterCut = limiter.limit();
        d = limiter.update(period(500, (long) afterCut, (long) afterCut, 0, 10));
        assertThat(d.reason()).isEqualTo(AdaptiveLimiter.Reason.RECOVERY);
        assertThat(limiter.limit()).isEqualTo(afterCut * 1.25);
    }

    @Test
    void doesNotGrowWhenIdle() {
        AdaptiveLimiter limiter = new AdaptiveLimiter(CONFIG);
        for (int i = 0; i < 20; i++) {
            AdaptiveLimiter.Decision d = limiter.update(period(20, 20, 20, 0, 10));
            assertThat(d.reason()).isEqualTo(AdaptiveLimiter.Reason.HOLD);
        }
        assertThat(limiter.limit()).isEqualTo(100);
    }

    @Test
    void cutsToAdmittedRateTimesGradientWhenLatencyInflates() {
        AdaptiveLimiter limiter = new AdaptiveLimiter(CONFIG);
        limiter.update(period(80, 80, 80, 0, 10));             // baseline 10 ms
        AdaptiveLimiter.Decision d = limiter.update(period(80, 80, 80, 0, 30)); // 3x slower
        assertThat(d.reason()).isEqualTo(AdaptiveLimiter.Reason.LATENCY);
        assertThat(d.gradient()).isEqualTo(0.5);               // 1.5*10/30, clamped at 0.5
        assertThat(limiter.limit()).isEqualTo(40);             // min(100, 80) * 0.5
    }

    @Test
    void toleratesModerateLatencyIncrease() {
        AdaptiveLimiter limiter = new AdaptiveLimiter(CONFIG);
        limiter.update(period(80, 80, 80, 0, 10));
        AdaptiveLimiter.Decision d = limiter.update(period(80, 80, 80, 0, 14));
        assertThat(d.gradient()).isEqualTo(1.0);
        assertThat(d.reason()).isNotEqualTo(AdaptiveLimiter.Reason.LATENCY);
    }

    @Test
    void backsOffOnErrors() {
        AdaptiveLimiter limiter = new AdaptiveLimiter(CONFIG);
        AdaptiveLimiter.Decision d = limiter.update(period(100, 100, 100, 20, 10));
        assertThat(d.reason()).isEqualTo(AdaptiveLimiter.Reason.ERRORS);
        assertThat(limiter.limit()).isEqualTo(70);
    }

    @Test
    void growsCautiouslyWithFewSamplesUnderPressure() {
        AdaptiveLimiter limiter = new AdaptiveLimiter(CONFIG);
        AdaptiveLimiter.Decision d = limiter.update(period(500, 5, 5, 0, 10));
        assertThat(d.reason()).isEqualTo(AdaptiveLimiter.Reason.INCREASE);
        assertThat(limiter.limit()).isEqualTo(110);
        d = limiter.update(period(500, 5, 5, 1, 10));
        assertThat(d.reason()).isEqualTo(AdaptiveLimiter.Reason.WARMUP);
    }

    @Test
    void decreaseIsAnchoredToCompletionRateAndDoesNotCompound() {
        AdaptiveLimiter limiter = new AdaptiveLimiter(CONFIG);
        limiter.update(period(300, 100, 100, 0, 10));          // slow start: 150
        limiter.update(period(300, 150, 60, 0, 200));          // saturated at 60 rps: 60 * 0.5
        assertThat(limiter.limit()).isEqualTo(30);
        for (int i = 0; i < 5; i++) {                           // backlog still draining
            limiter.update(period(300, 30, 60, 0, 200));
        }
        assertThat(limiter.limit()).isEqualTo(30);
    }

    @Test
    void fastRecoveryClimbsBackTowardsLastMeasuredCapacity() {
        AdaptiveLimiter limiter = new AdaptiveLimiter(CONFIG);
        limiter.update(period(300, 100, 100, 0, 10));          // slow start: 150
        limiter.update(period(300, 150, 120, 0, 200));         // capacity measured at 120 -> limit 60
        assertThat(limiter.limit()).isEqualTo(60);
        AdaptiveLimiter.Decision d = limiter.update(period(300, 60, 60, 0, 10));
        assertThat(d.reason()).isEqualTo(AdaptiveLimiter.Reason.RECOVERY);
        assertThat(limiter.limit()).isEqualTo(75);
        for (int i = 0; i < 5; i++) {
            limiter.update(period(300, (long) limiter.limit(), (long) limiter.limit(), 0, 10));
        }
        assertThat(limiter.limit()).isGreaterThanOrEqualTo(108);  // reached 0.9 * 120, then probes
    }

    @Test
    void growthIsCautiousNearLastCapacityAndFasterBeyondIt() {
        AdaptiveLimiter limiter = new AdaptiveLimiter(CONFIG);
        limiter.update(period(300, 100, 100, 0, 10));          // slow start: 150
        limiter.update(period(300, 150, 100, 0, 200));         // capacity measured at 100 -> limit 50
        while (limiter.limit() < 90) {
            limiter.update(period(300, (long) limiter.limit(), (long) limiter.limit(), 0, 10));
        }
        AdaptiveLimiter.Decision d = limiter.update(period(300, 90, 90, 0, 10));
        assertThat(d.reason()).isEqualTo(AdaptiveLimiter.Reason.PLATEAU);
        assertThat(d.limit() - d.previousLimit()).isCloseTo(0.5 * Math.sqrt(90), org.assertj.core.api.Assertions.within(1e-9));
        while (limiter.limit() < 110) {
            limiter.update(period(300, (long) limiter.limit(), (long) limiter.limit(), 0, 10));
        }
        d = limiter.update(period(300, 115, 115, 0, 10));
        assertThat(d.reason()).isEqualTo(AdaptiveLimiter.Reason.INCREASE);
    }

    @Test
    void staysWithinBounds() {
        AdaptiveLimiter limiter = new AdaptiveLimiter(CONFIG);
        for (int i = 0; i < 50; i++) {
            limiter.update(period(10, 10, 10, 10, 10));
        }
        assertThat(limiter.limit()).isEqualTo(5);
        AdaptiveLimiter fast = new AdaptiveLimiter(CONFIG);
        for (int i = 0; i < 2000; i++) {
            fast.update(period(5000, (long) fast.limit(), (long) fast.limit(), 0, 10));
        }
        assertThat(fast.limit()).isEqualTo(1000);
    }

    @Test
    void recoversAfterCapacityReturns() {
        AdaptiveLimiter limiter = new AdaptiveLimiter(CONFIG);
        limiter.update(period(300, 100, 100, 0, 10));
        limiter.update(period(300, 100, 100, 0, 40));
        double low = limiter.limit();
        for (int i = 0; i < 30; i++) {
            limiter.update(period(300, (long) limiter.limit(), (long) limiter.limit(), 0, 10));
        }
        assertThat(limiter.limit()).isGreaterThan(low * 3);
    }
}
