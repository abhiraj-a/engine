package com.engine.gateway.admission;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class PrimitivesTest {

    @Test
    void tokenBucketRefillsAtItsRateUpToBurst() {
        AtomicLong now = new AtomicLong();
        TokenBucket bucket = new TokenBucket(10, 5, now::get);
        for (int i = 0; i < 5; i++) {
            assertThat(bucket.tryAcquire()).isTrue();
        }
        assertThat(bucket.tryAcquire()).isFalse();
        assertThat(bucket.secondsUntilToken()).isCloseTo(0.1, within(1e-9));

        now.addAndGet(300_000_000L); // 0.3 s -> 3 tokens
        assertThat(bucket.available()).isCloseTo(3, within(1e-9));

        now.addAndGet(10_000_000_000L);
        assertThat(bucket.available()).isCloseTo(5, within(1e-9));
    }

    @Test
    void tokenBucketKeepsBalanceWhenReconfigured() {
        AtomicLong now = new AtomicLong();
        TokenBucket bucket = new TokenBucket(10, 10, now::get);
        bucket.tryAcquire();
        bucket.reconfigure(100, 4);
        assertThat(bucket.available()).isCloseTo(4, within(1e-9));
        bucket.reconfigure(100, 50);
        assertThat(bucket.available()).isCloseTo(4, within(1e-9));
    }

    @Test
    void windowedMinTracksMinimumOfRecentObservations() {
        WindowedMin min = new WindowedMin(3);
        min.offer(5);
        min.offer(2);
        min.offer(7);
        assertThat(min.min()).isEqualTo(2);
        min.offer(8);
        min.offer(9);
        assertThat(min.min()).isEqualTo(7);
        min.offer(1);
        assertThat(min.min()).isEqualTo(1);
    }

    @Test
    void latencyWindowComputesQuantilesAndResets() {
        LatencyWindow window = new LatencyWindow(1000);
        for (int i = 1; i <= 100; i++) {
            window.record(i, i > 95);
        }
        LatencyWindow.Snapshot s = window.drain();
        assertThat(s.completed()).isEqualTo(100);
        assertThat(s.errorRate()).isCloseTo(0.05, within(1e-9));
        assertThat(s.p50()).isCloseTo(50.5, within(1e-9));
        assertThat(window.drain().completed()).isZero();
    }
}
