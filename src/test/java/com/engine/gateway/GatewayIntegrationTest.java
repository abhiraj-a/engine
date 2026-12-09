package com.engine.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("local")
class GatewayIntegrationTest {

    private static final String ADMIN_KEY = "integration-admin-key";
    private static DisposableServer backend;

    @Autowired
    private WebTestClient web;

    @BeforeAll
    static void startBackend() {
        backend = HttpServer.create().port(0)
                .route(routes -> routes.get("/echo/**", (req, res) -> {
                    String body = "{\"path\":\"" + req.uri() + "\","
                            + "\"client\":\"" + req.requestHeaders().get("X-Engine-Client") + "\","
                            + "\"apiKeyForwarded\":" + req.requestHeaders().contains("X-Api-Key") + ","
                            + "\"correlationId\":\"" + req.requestHeaders().get("X-Correlation-Id") + "\"}";
                    return res.header("Content-Type", "application/json").sendString(Mono.just(body));
                }).get("/", (req, res) -> res.sendString(Mono.just("ok"))))
                .bindNow();
    }

    @AfterAll
    static void stopBackend() {
        backend.disposeNow();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("engine.security.admin-key", () -> ADMIN_KEY);
        registry.add("engine.health.probe-interval-millis", () -> "0");
        registry.add("management.server.port", () -> "0");
    }

    @Test
    void endToEnd() throws Exception {
        // The bare address says what it is instead of an error page.
        web.get().uri("/").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("running");

        // The admin API is closed without the key.
        web.get().uri("/admin/routes").exchange().expectStatus().isUnauthorized();
        web.get().uri("/admin/routes").header("X-Admin-Key", "wrong").exchange().expectStatus().isUnauthorized();

        // Bad input is rejected.
        admin(web.post().uri("/admin/routes")).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("routeId", "bad", "uri", "file:///etc/passwd", "predicates", new String[] {"Path=/x/**"}))
                .exchange().expectStatus().isBadRequest();

        // Create a route and a client.
        String backendUrl = "http://localhost:" + backend.port();
        admin(web.post().uri("/admin/routes")).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("routeId", "echo", "uri", backendUrl,
                        "predicates", new String[] {"Path=/echo/**"}, "admissionMode", "OFF"))
                .exchange().expectStatus().isCreated();
        admin(web.post().uri("/admin/routes/echo/backends")).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("url", backendUrl)).exchange().expectStatus().isCreated();

        JsonNode client = admin(web.post().uri("/admin/clients")).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("name", "tester")).exchange()
                .expectStatus().isCreated().expectBody(JsonNode.class).returnResult().getResponseBody();
        String clientId = client.get("clientId").asText();
        String apiKey = client.get("apiKey").asText();
        assertThat(apiKey).startsWith("eng_");

        // The key is never listed again.
        admin(web.get().uri("/admin/clients/" + clientId)).exchange()
                .expectBody().jsonPath("$.apiKey").doesNotExist();

        // Proxied traffic requires a key.
        awaitRoute("/echo/ping", apiKey);
        web.get().uri("/echo/ping").exchange().expectStatus().isUnauthorized();
        web.get().uri("/echo/ping").header("X-Api-Key", "eng_notarealkey000000000").exchange()
                .expectStatus().isUnauthorized();

        // With a key: the key is stripped, the verified client id replaces a spoofed one.
        JsonNode echo = web.get().uri("/echo/ping?q=1")
                .header("X-Api-Key", apiKey)
                .header("X-Engine-Client", "spoofed")
                .exchange().expectStatus().isOk()
                .expectHeader().exists("X-Correlation-Id")
                .expectHeader().exists("X-Engine-Backend")
                .expectBody(JsonNode.class).returnResult().getResponseBody();
        assertThat(echo.get("client").asText()).isEqualTo(clientId);
        assertThat(echo.get("apiKeyForwarded").asBoolean()).isFalse();
        assertThat(echo.get("path").asText()).isEqualTo("/echo/ping?q=1");

        // X-Client-Id is accepted in place of X-Api-Key and is not forwarded either.
        JsonNode byClientId = web.get().uri("/echo/ping")
                .header("X-Client-Id", apiKey)
                .exchange().expectStatus().isOk()
                .expectBody(JsonNode.class).returnResult().getResponseBody();
        assertThat(byClientId.get("client").asText()).isEqualTo(clientId);

        // Every handled request is in the live request list, with client, result and caller.
        admin(web.get().uri("/admin/telemetry/requests/recent?after=0")).exchange().expectStatus().isOk()
                .expectBody()
                .jsonPath("$[?(@.path == '/echo/ping?q=1')].client").isEqualTo(java.util.List.of("tester"))
                .jsonPath("$[?(@.path == '/echo/ping?q=1')].result").isEqualTo(java.util.List.of("ok"))
                .jsonPath("$[?(@.status == 401)].result").value(r -> assertThat(r.toString()).contains("denied"));

        // The admin API is refused for requests that came through the public tunnel.
        admin(web.get().uri("/admin/routes")).header("CF-Connecting-IP", "203.0.113.7").exchange()
                .expectStatus().isForbidden();

        // Plan quota answers 429.
        admin(web.patch().uri("/admin/clients/" + clientId)).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("quotaRps", 0.5, "quotaBurst", 1)).exchange().expectStatus().isOk();
        web.get().uri("/echo/a").header("X-Api-Key", apiKey).exchange().expectStatus().isOk();
        web.get().uri("/echo/b").header("X-Api-Key", apiKey).exchange()
                .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS)
                .expectHeader().exists("Retry-After");

        // Suspension answers 403.
        admin(web.patch().uri("/admin/clients/" + clientId)).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("suspended", true, "quotaRps", 0)).exchange().expectStatus().isOk();
        web.get().uri("/echo/c").header("X-Api-Key", apiKey).exchange().expectStatus().isForbidden();

        // Telemetry describes the route.
        admin(web.get().uri("/admin/telemetry")).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.routes[0].routeId").isEqualTo("echo")
                .jsonPath("$.routes[0].backends.length()").isEqualTo(1);

        // ML advice: admin only, validated, visible in telemetry.
        web.put().uri("/admin/ml/trust").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("trust", java.util.List.of())).exchange().expectStatus().isUnauthorized();
        admin(web.put().uri("/admin/ml/trust")).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("trust", java.util.List.of(Map.of("clientId", clientId)))).exchange()
                .expectStatus().isBadRequest();
        admin(web.put().uri("/admin/ml/trust")).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("ttlSeconds", 30, "trust", java.util.List.of(
                        Map.of("clientId", clientId, "trust", 0.07, "factor", 0.25, "reason", "test"))))
                .exchange().expectStatus().isOk();
        admin(web.put().uri("/admin/ml/forecast")).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("forecasts", java.util.List.of(Map.of("routeId", "echo", "currentRps", 10.0,
                        "predictedRps", 50.0, "horizonSeconds", 60, "limitRps", 40.0, "overloadInSeconds", 20.0))))
                .exchange().expectStatus().isOk();
        admin(web.get().uri("/admin/telemetry")).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.ml.enabled").isEqualTo(true)
                .jsonPath("$.ml.trust[0].factor").isEqualTo(0.25)
                .jsonPath("$.routes[0].forecast.predictedRps").isEqualTo(50.0);
        admin(web.put().uri("/admin/ml/enabled?value=false")).exchange().expectStatus().isOk();
        admin(web.get().uri("/admin/ml")).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.enabled").isEqualTo(false);
    }

    private WebTestClient.RequestHeadersSpec<?> admin(WebTestClient.RequestHeadersSpec<?> spec) {
        return spec.header("X-Admin-Key", ADMIN_KEY);
    }

    private WebTestClient.RequestBodySpec admin(WebTestClient.RequestBodySpec spec) {
        return spec.header("X-Admin-Key", ADMIN_KEY);
    }

    /** Route refresh is asynchronous; wait until the gateway serves the new route. */
    private void awaitRoute(String path, String apiKey) throws InterruptedException {
        long deadline = System.currentTimeMillis() + Duration.ofSeconds(10).toMillis();
        while (System.currentTimeMillis() < deadline) {
            int status = web.get().uri(path).header("X-Api-Key", apiKey)
                    .exchange().returnResult(String.class).getStatus().value();
            if (status != HttpStatus.NOT_FOUND.value()) {
                return;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("route did not become active");
    }
}
