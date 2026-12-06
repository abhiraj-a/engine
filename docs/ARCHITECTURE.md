# Architecture

Engine is a reactive API gateway built on Spring Cloud Gateway (WebFlux, Netty). Routes,
upstream instances and API clients live in PostgreSQL (R2DBC); everything on the request
path is served from memory.

## Request pipeline

Every proxied request passes through these global filters, in order:

```mermaid
flowchart LR
    C([Client]) --> T[Telemetry<br/>correlation id, metrics]
    T --> A[Client auth<br/>API key → client]
    A --> CB[Circuit breaker<br/>per route]
    CB --> Q[Plan quota<br/>token bucket, 429]
    Q --> AD[Adaptive admission<br/>limit + fair share, 503]
    AD --> R[Route to URL]
    R --> LB[Load balancer<br/>P2C peak-EWMA, …]
    LB --> U([Upstream])
```

| Order | Filter | Rejects with | Purpose |
|---:|---|---|---|
| highest | `RequestTelemetryFilter` | – | Correlation id (`X-Correlation-Id`), outcome counters, latency histogram, access log |
| -200 | `ClientAuthFilter` | 401 / 403 | Resolves `X-Api-Key` to a client; strips the key and sets a verified `X-Engine-Client` |
| -150 | `CircuitBreakerFilter` | 503 | Fails fast while a route's upstream is failing |
| -100 | `QuotaFilter` | 429 + `Retry-After` | Contractual per-client plan limit |
| -50 | `AdmissionFilter` | 503 + `Retry-After` | Overload protection: adaptive limit, divided fairly between clients |
| 10000 | `RouteToRequestUrlFilter` (gateway) | – | Builds the target URL from the route |
| 10001 | `LoadBalancerFilter` | – | Rewrites the target to a backend instance and feeds back its health |

The admin API (`/admin/**`) is a separate WebFlux controller tree guarded by
`AdminAuthFilter`. Metrics and health are served on a separate management port.

## Adaptive fair admission control

The central component. It answers two questions every control period (1 s):

1. **How much traffic can the upstream absorb right now?** (`AdaptiveLimiter`)
2. **How should that capacity be divided between clients?** (`FairShare`)

### Capacity estimation

Queueing delay is the congestion signal, as in delay-based TCP congestion control.
Let *L* be the limit (requests/s), *b* the baseline latency, *m* the median latency of
the period, *r* the completion rate, and *e* the error ratio.

```
every period:
    if too few completions:                      # low confidence
        if pressed and no errors and m ≤ τ·b:  L ← L + √L
        return
    b ← min of the last W period medians          # no-queueing latency (BBR-style min filter)
    g ← clamp(τ·b / m, g_min, 1)                  # latency gradient

    if e > e_max:      C ← r(1−e);  L ← min(L, r) · β          # errors: multiplicative decrease
    elif g < 1:        C ← r;       L ← min(L, r · g)          # queueing: cut to measured capacity
    elif pressed:                                               # demand at the limit
        if slow_start:           L ← 1.5 · L
        elif L < 0.9 C:          L ← min(0.9 C, 1.25 · L)       # fast recovery
        elif L < 1.1 C:          L ← L + ½√L                    # plateau near known capacity
        elif C known:            L ← L + max(√L, 0.1 · L)       # capacity has grown: probe faster
        else:                    L ← L + √L
    L ← clamp(L, L_min, L_max)
```

*pressed* means requests were shed in the period or utilisation exceeded 90 % of *L*.
Defaults: τ = 2.0, g_min = 0.5, e_max = 5 %, β = 0.7, W = 60 periods, 10 samples minimum.

Design decisions:

| Decision | Reason |
|---|---|
| Decrease to *r · g*, not *L · g* | While a backlog drains, latency stays high for several periods. The completion rate *r* of a saturated upstream *is* its capacity, so anchoring to it makes repeated signals idempotent instead of compounding the limit towards zero. |
| Grow only when *pressed* | An idle route never builds up headroom that a sudden burst could use to overrun the upstream. |
| Growth shaped around *C* | Recovery is fast up to the last known capacity, careful around it (where overshooting causes queueing) and fast again once well past it (capacity has evidently grown), in the spirit of TCP CUBIC. |
| Median, not mean or p99, as the signal | Robust to a few slow outliers within a period; the tolerance τ absorbs normal queueing at high utilisation. |
| Rate limit, not concurrency limit | Maps directly onto per-client token buckets and onto the units operators reason about (requests per second). |

### Fair division

The route limit is divided between the clients active on the route by **weighted max-min
fairness** (water-filling). Each client's demand is an exponentially smoothed arrival rate
(shed requests included). Clients asking for less than their weighted share get all they
ask for; what remains is split among the others in proportion to weight. Demands are
inflated by 25 % before division so growing clients are not pinned to last period's rate,
and any unallocated capacity is handed out by weight, so the allocation is
work-conserving. Each client then gets a token bucket refilled at its share.

The **Jain fairness index** of the admitted rates, each normalised by its ideal max-min
share, is computed every period and exported (`engine_admission_fairness`).

### Modes

| Mode | Limit | Division |
|---|---|---|
| `OFF` | none (estimate still computed for telemetry) | – |
| `FIXED` | `max_rps` | first come, first served |
| `ADAPTIVE` | adaptive | first come, first served |
| `ADAPTIVE_FAIR` (default) | adaptive | weighted max-min per client |

Plan quotas (429) and overload shedding (503) are deliberately separate: a quota is a
contract with the client, shedding protects the upstream.

## Load balancing

Strategies per route: `ROUND_ROBIN`, `WEIGHTED_ROUND_ROBIN`, `LEAST_CONNECTIONS`, `RANDOM`
and `PEAK_EWMA`. The last samples two instances at random and picks the one with the lower
`latency_ewma × (in_flight + 1)`; the moving average jumps up on a slow response and
decays with a 5 s time constant, so a backend that slows down loses traffic immediately.

Health is tracked passively (consecutive failures: degraded after 3, ejected after 5 for
15 s) and actively (a probe every 5 s re-admits an ejected instance early or ejects a dead
one that receives no traffic).

## Circuit breaker

Count-based sliding window per route (50 calls, at least 20 before judging, 50 % failure
threshold), open for 10 s, then three probe calls in half-open state. Responses produced
by the gateway itself (shedding, quotas) are not counted as upstream failures.

## Security

* Admin API requires `X-Admin-Key` (or `Authorization: Bearer`); constant-time comparison;
  the gateway refuses to start without a key.
* Client API keys are 238-bit random secrets shown once; only their SHA-256 digest is
  stored. Lookups are cached for 30 s (including negative results) so invalid keys cannot
  be used to load the database.
* Credentials are stripped before forwarding; `X-Engine-Client` is overwritten with the
  verified identity so upstreams can trust it.
* Route and backend URLs must be absolute `http(s)` URLs without embedded credentials.
* Metrics and health are on a separate management port; CORS is limited to configured
  origins and the admin API.

## Data model

| Table | Key columns |
|---|---|
| `gateway_routes` | `route_id`, `uri`, `predicates_json`, `filters_json`, `lb_strategy`, `admission_mode`, `max_rps` |
| `backend_instances` | `route_id`, `url`, `weight`, `is_active` |
| `api_clients` | `client_id`, `key_hash`, `key_prefix`, `weight`, `quota_rps`, `quota_burst`, `is_suspended` |

The PostgreSQL schema script is idempotent and upgrades databases created by earlier
versions in place.

## Multi-node operation

Configuration is shared through the database and every node reloads it every 30 s (and
immediately after its own admin changes). Admission state is per node: each node
estimates the capacity left for its own traffic from what it observes, which needs no
coordination; with *n* nodes behind a balancer each node converges to roughly 1/n of the
upstream capacity.

## Health-score routing

Each backend answers the gateway's once-per-second probe (`GET /health`) with its own CPU
utilisation, memory usage and queue length, read from its container's cgroup. The gateway adds
what it measures itself and turns every signal into a penalty in [0, 1]:

| Signal | Penalty | Weight |
|---|---|---|
| CPU utilisation *c* | *c* | 0.30 |
| Queue *q* on *w* workers | min(1, *q* / 2*w*) | 0.20 |
| Response time *r* (peak EWMA) | *r* / (*r* + 250 ms) | 0.20 |
| Error ratio *e* (moving average) | *e* | 0.15 |
| Memory *m* | *m* | 0.10 |
| Probe round trip *n* | *n* / (*n* + 50 ms) | 0.05 |

Score = 100 · (1 − Σ weight · penalty). Without a fresh report (older than 5 s) only the
gateway-side signals are used, with their weights renormalised. `HEALTH_SCORE` routing samples
two backends and takes the one with the lower (in-flight + 1) / (score/100)²: the score changes
once per probe, the in-flight count keeps the choice responsive between probes, and squaring
makes a sick server lose quickly. Probes use a fresh connection and DNS answers are cached for at
most 5 s, so a restarted container that comes back under a different address is never confused
with another.

## ML service (`ml/`)

A separate process that reads `/admin/telemetry` every 2 s and writes advice back through
`/admin/ml/*`. Advice carries a TTL (10 s); if the service stops, it expires and the gateway runs
on adaptive, fair admission alone. `PUT /admin/ml/enabled?value=false` makes the gateway ignore it.

**Trust model.** Per client and tick, three scale-free features: *relative surge* (log of the
client's rate over its usual rate, minus the median of that across clients, so a global spike
moves nobody), *peer ratio* (log of rate over the median client's) and *traffic share*. An
Isolation Forest (200 trees, 256 samples) is retrained every 15 ticks on rows the model already
considers normal from established, trusted clients, so a flood is never learned as normal; a
client's "usual rate" is likewise built only from trusted samples. Scores are calibrated per
training: the 98th percentile of normal behaviour maps to abnormality 0, the score of a point far
outside the training data to 1. Trust moves towards 1 − abnormality, falling at 50 % and
recovering at 8 % of the gap per tick. A client is restricted only if trust < 0.5 *and* it sends
≥ 2× the median client *and* ≥ 1.2× an equal share of the limit; its weight in fair sharing is
then multiplied by its trust (min 0.1).

**Forecast and pre-scaling.** Demand from trusted clients (an untrusted client counts at the
median client's rate) is smoothed over 6 s and forecast 30 s ahead with Holt's damped-trend
exponential smoothing, capped at twice the window's maximum. Capacity is measured, not
configured: per server, requests served divided by CPU used over the last 40 s. When the forecast
crosses 85 % of capacity within 30 s on two consecutive ticks, the standby server is added to the
route; after 60 s with the forecast below 55 % of the remaining capacity it is removed. The
10 s-ahead error of the forecast and of a no-change guess are both exported
(`ml_forecast_mae_rps`). Every decision is written to the `ml_decisions` table.
