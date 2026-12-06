package com.engine.gateway.resilience;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

class CircuitBreakerTest {

    private final AtomicLong now = new AtomicLong();
    private final CircuitBreaker breaker = new CircuitBreaker(
            new CircuitBreaker.Config(10, 5, 0.5, 1000, 2), now::get);

    @Test
    void staysClosedBelowMinimumCalls() {
        for (int i = 0; i < 4; i++) {
            breaker.onFailure();
        }
        assertThat(breaker.state()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void opensAtThresholdThenProbesAndCloses() {
        breaker.onSuccess();
        breaker.onSuccess();
        breaker.onFailure();
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        breaker.onFailure(); // 3 of 5 failed
        assertThat(breaker.state()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(breaker.tryAcquire()).isFalse();

        now.addAndGet(1000);
        assertThat(breaker.tryAcquire()).isTrue();
        assertThat(breaker.tryAcquire()).isTrue();
        assertThat(breaker.tryAcquire()).isFalse(); // only two probes
        breaker.onSuccess();
        breaker.onSuccess();
        assertThat(breaker.state()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(breaker.failureRate()).isZero();
    }

    @Test
    void failedProbeReopens() {
        for (int i = 0; i < 5; i++) {
            breaker.onFailure();
        }
        now.addAndGet(1000);
        assertThat(breaker.tryAcquire()).isTrue();
        breaker.onFailure();
        assertThat(breaker.state()).isEqualTo(CircuitBreaker.State.OPEN);
        assertThat(breaker.timesOpened()).isEqualTo(2);
    }

    @Test
    void cancelledProbeReleasesItsSlot() {
        for (int i = 0; i < 5; i++) {
            breaker.onFailure();
        }
        now.addAndGet(1000);
        breaker.tryAcquire();
        breaker.tryAcquire();
        breaker.onIgnored();
        assertThat(breaker.tryAcquire()).isTrue();
    }

    @Test
    void slidingWindowForgetsOldFailures() {
        for (int i = 0; i < 4; i++) {
            breaker.onFailure();
        }
        for (int i = 0; i < 10; i++) {
            breaker.onSuccess();
        }
        assertThat(breaker.failureRate()).isZero();
    }
}
