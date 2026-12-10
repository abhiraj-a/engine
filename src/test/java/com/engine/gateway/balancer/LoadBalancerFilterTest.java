package com.engine.gateway.balancer;

import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

class LoadBalancerFilterTest {

    @Test
    void keepsPathAndQueryAndTakesHostFromBackend() {
        URI out = LoadBalancerFilter.rewrite(URI.create("http://default:80/users/7?x=1&y=%20"),
                URI.create("https://b1.internal:8443"));
        assertThat(out.toString()).isEqualTo("https://b1.internal:8443/users/7?x=1&y=%20");
    }

    @Test
    void prependsBackendBasePath() {
        URI out = LoadBalancerFilter.rewrite(URI.create("http://default/items"), URI.create("http://b:9000/v2/"));
        assertThat(out.toString()).isEqualTo("http://b:9000/v2/items");
    }

    @Test
    void backendIsEjectedAfterConsecutiveFailuresAndReadmittedByProbe() {
        BackendHealth h = new BackendHealth(3, 5, 60_000);
        for (int i = 0; i < 3; i++) {
            h.recordFailure(10);
        }
        assertThat(h.state()).isEqualTo(BackendHealth.State.DEGRADED);
        h.recordFailure(10);
        h.recordFailure(10);
        assertThat(h.state()).isEqualTo(BackendHealth.State.EJECTED);
        assertThat(h.isRoutable()).isFalse();
        h.recordProbeSuccess();
        assertThat(h.isRoutable()).isTrue();
        h.recordSuccess(5);
        assertThat(h.state()).isEqualTo(BackendHealth.State.HEALTHY);
    }

    @Test
    void idleDegradedBackendRecoversThroughProbes() throws Exception {
        BackendHealth h = new BackendHealth(3, 5, 50);
        for (int i = 0; i < 3; i++) {
            h.recordFailure(10);
        }
        h.recordProbeSuccess();   // the failures are recent: stays degraded
        assertThat(h.state()).isEqualTo(BackendHealth.State.DEGRADED);
        Thread.sleep(80);
        h.recordProbeSuccess();   // quiet for longer than the ejection period: healthy again
        assertThat(h.state()).isEqualTo(BackendHealth.State.HEALTHY);
    }

    @Test
    void peakEwmaReactsToSlowSamplesImmediately() {
        BackendHealth h = new BackendHealth(3, 5, 1000);
        h.recordSuccess(10);
        h.recordSuccess(200);
        assertThat(h.latencyEwmaMillis()).isEqualTo(200);
        h.acquire();
        assertThat(h.cost()).isEqualTo(400);
    }
}
