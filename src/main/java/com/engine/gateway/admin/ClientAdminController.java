package com.engine.gateway.admin;

import com.engine.gateway.admin.AdminDtos.ClientPatch;
import com.engine.gateway.admin.AdminDtos.ClientRequest;
import com.engine.gateway.admin.AdminDtos.ClientView;
import com.engine.gateway.admission.AdmissionController;
import com.engine.gateway.admission.QuotaFilter;
import com.engine.gateway.admission.RouteAdmission;
import com.engine.gateway.persistence.ApiClient;
import com.engine.gateway.persistence.ApiClientRepository;
import com.engine.gateway.security.ApiKeys;
import com.engine.gateway.security.ClientDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import jakarta.validation.Valid;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/admin/clients")
public class ClientAdminController {

    private static final Logger log = LoggerFactory.getLogger(ClientAdminController.class);

    private final ApiClientRepository clients;
    private final ClientDirectory directory;
    private final QuotaFilter quotas;
    private final AdmissionController admission;

    public ClientAdminController(ApiClientRepository clients, ClientDirectory directory, QuotaFilter quotas,
                                 AdmissionController admission) {
        this.clients = clients;
        this.directory = directory;
        this.quotas = quotas;
        this.admission = admission;
    }

    @PostMapping
    public Mono<ResponseEntity<ClientView>> create(@Valid @RequestBody ClientRequest request) {
        String key = ApiKeys.newKey();
        ApiClient client = new ApiClient();
        client.setClientId(ApiKeys.newClientId());
        client.setClientName(request.name().trim());
        client.setKeyHash(ApiKeys.hash(key));
        client.setKeyPrefix(ApiKeys.displayPrefix(key));
        client.setWeight(request.weight() != null ? request.weight() : 1.0);
        client.setQuotaRps(request.quotaRps());
        client.setQuotaBurst(request.quotaBurst());
        client.setCreatedAt(Instant.now());
        return clients.save(client)
                .doOnNext(saved -> log.info("Client registered: {} ({})", saved.getClientId(), saved.getClientName()))
                .map(saved -> ResponseEntity.status(HttpStatus.CREATED).body(view(saved, key)));
    }

    @GetMapping
    public Flux<ClientView> list() {
        return clients.findAll().map(c -> view(c, null));
    }

    @GetMapping("/{clientId}")
    public Mono<ClientView> get(@PathVariable String clientId) {
        return find(clientId).map(c -> view(c, null));
    }

    @PatchMapping("/{clientId}")
    public Mono<ClientView> patch(@PathVariable String clientId, @Valid @RequestBody ClientPatch patch) {
        return find(clientId)
                .flatMap(c -> {
                    if (patch.name() != null) {
                        c.setClientName(patch.name().trim());
                    }
                    if (patch.weight() != null) {
                        c.setWeight(patch.weight());
                    }
                    if (patch.quotaRps() != null) {
                        c.setQuotaRps(patch.quotaRps() == 0 ? null : patch.quotaRps());
                    }
                    if (patch.quotaBurst() != null) {
                        c.setQuotaBurst(patch.quotaBurst() == 0 ? null : patch.quotaBurst());
                    }
                    if (patch.suspended() != null) {
                        c.setSuspended(patch.suspended());
                    }
                    return clients.save(c);
                })
                .doOnNext(saved -> changed(saved.getClientId()))
                .map(saved -> view(saved, null));
    }

    @PostMapping("/{clientId}/rotate-key")
    public Mono<ClientView> rotateKey(@PathVariable String clientId) {
        String key = ApiKeys.newKey();
        return find(clientId)
                .flatMap(c -> {
                    c.setKeyHash(ApiKeys.hash(key));
                    c.setKeyPrefix(ApiKeys.displayPrefix(key));
                    return clients.save(c);
                })
                .doOnNext(saved -> {
                    changed(saved.getClientId());
                    log.info("API key rotated for client {}", saved.getClientId());
                })
                .map(saved -> view(saved, key));
    }

    @DeleteMapping("/{clientId}")
    public Mono<ResponseEntity<Void>> delete(@PathVariable String clientId) {
        return find(clientId)
                .flatMap(clients::delete)
                .doOnSuccess(v -> changed(clientId))
                .thenReturn(ResponseEntity.noContent().build());
    }

    /**
     * Server-sent events, one per second: the client's demand, share and admitted rate on
     * every route it is using.
     */
    @GetMapping(value = "/{clientId}/metrics/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<Map<String, Object>> stream(@PathVariable String clientId) {
        return find(clientId).flatMapMany(c -> Flux.interval(Duration.ZERO, Duration.ofSeconds(1)).map(tick -> {
            List<Map<String, Object>> perRoute = new ArrayList<>();
            for (RouteAdmission route : admission.all()) {
                RouteAdmission.State state = route.lastState();
                if (state == null) {
                    continue;
                }
                state.clients().stream().filter(s -> s.clientId().equals(clientId)).findFirst().ifPresent(s ->
                        perRoute.add(Map.of("route", state.routeId(), "demandRps", s.demandRps(),
                                "shareRps", s.shareRps(), "admittedRps", s.admittedRps(), "shedRps", s.shedRps())));
            }
            return Map.<String, Object>of("clientId", clientId, "timestamp", System.currentTimeMillis(),
                    "routes", perRoute);
        }));
    }

    private Mono<ApiClient> find(String clientId) {
        return clients.findByClientId(clientId)
                .switchIfEmpty(Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND, "Client not found")));
    }

    private void changed(String clientId) {
        directory.invalidateAll();
        quotas.forget(clientId);
    }

    private static ClientView view(ApiClient c, String key) {
        return new ClientView(c.getClientId(), c.getClientName(), c.getWeight(), c.getQuotaRps(), c.getQuotaBurst(),
                c.isSuspended(), c.getKeyPrefix(), c.getCreatedAt(), key);
    }
}
