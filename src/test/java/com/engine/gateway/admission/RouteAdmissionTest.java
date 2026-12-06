package com.engine.gateway.admission;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class RouteAdmissionTest {

    private static RouteAdmission route(AdmissionMode mode, double initialLimit) {
        AdaptiveLimiter.Config config = new AdaptiveLimiter.Config(initialLimit, 5, 1000, 1.5, 0.5, 0.05, 0.7, 0.9, 60, 10);
        return new RouteAdmission("r", new RouteAdmission.Settings(mode, 1000, 0.5), config);
    }

    private static void offer(RouteAdmission r, String client, int n, double weight) {
        for (int i = 0; i < n; i++) {
            if (r.tryAdmit(client, weight) == RouteAdmission.Verdict.ADMITTED) {
                r.onComplete(10, false);
            }
        }
    }

    @Test
    void fairModeReservesCapacityForLightClients() {
        RouteAdmission r = route(AdmissionMode.ADAPTIVE_FAIR, 100);
        offer(r, "light", 10, 1);
        offer(r, "heavy", 500, 1);
        RouteAdmission.State state = r.tick(1.0);

        Map<String, RouteAdmission.ClientState> byId = state.clients().stream()
                .collect(Collectors.toMap(RouteAdmission.ClientState::clientId, Function.identity()));
        double total = byId.values().stream().mapToDouble(RouteAdmission.ClientState::shareRps).sum();
        assertThat(total).isCloseTo(state.limitRps(), org.assertj.core.api.Assertions.within(1e-6));
        assertThat(byId.get("light").shareRps()).isGreaterThanOrEqualTo(10 * 1.25);
        assertThat(byId.get("heavy").shareRps()).isLessThan(state.limitRps());
    }

    @Test
    void weightedClientsGetProportionalSharesUnderOverload() {
        RouteAdmission r = route(AdmissionMode.ADAPTIVE_FAIR, 100);
        offer(r, "gold", 1000, 3);
        offer(r, "free", 1000, 1);
        RouteAdmission.State state = r.tick(1.0);
        Map<String, Double> shares = state.clients().stream()
                .collect(Collectors.toMap(RouteAdmission.ClientState::clientId, RouteAdmission.ClientState::shareRps));
        assertThat(shares.get("gold") / shares.get("free")).isCloseTo(3.0, org.assertj.core.api.Assertions.within(1e-6));
    }

    @Test
    void offModeAdmitsEverything() {
        RouteAdmission r = route(AdmissionMode.OFF, 10);
        for (int i = 0; i < 1000; i++) {
            assertThat(r.tryAdmit("c", 1)).isEqualTo(RouteAdmission.Verdict.ADMITTED);
        }
    }

    @Test
    void fixedModeEnforcesConfiguredRateNotTheEstimate() {
        AdaptiveLimiter.Config config = new AdaptiveLimiter.Config(10, 5, 1000, 1.5, 0.5, 0.05, 0.7, 0.9, 60, 10);
        RouteAdmission r = new RouteAdmission("r", new RouteAdmission.Settings(AdmissionMode.FIXED, 40, 0.5), config);
        RouteAdmission.State state = r.tick(1.0);
        assertThat(state.limitRps()).isEqualTo(40);
        assertThat(state.reason()).isEqualTo(AdaptiveLimiter.Reason.FIXED);
    }

    @Test
    void shedsOnceBurstIsExhausted() {
        RouteAdmission r = route(AdmissionMode.ADAPTIVE, 20);
        int admitted = 0;
        for (int i = 0; i < 100; i++) {
            if (r.tryAdmit("c", 1) == RouteAdmission.Verdict.ADMITTED) {
                admitted++;
            }
        }
        assertThat(admitted).isBetween(10, 15); // burst = 0.5 s of 20 rps, plus refill during the loop
        assertThat(r.retryAfterSeconds("c")).isGreaterThan(0);
    }
}
