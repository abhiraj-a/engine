# Engine

**AI-based intelligent load balancer with adaptive rate limiting: an API gateway that discovers how much load its servers can take, routes by a multi-parameter health score, predicts overload before it happens, and limits each client by how much it can be trusted.**

Rate limits are usually fixed numbers chosen by hand. When an upstream slows down (a bad
deploy, a lost node, a saturated database), a fixed limit keeps admitting traffic the
upstream can no longer serve. Queues grow, latency climbs into seconds, clients time out
and retry, and goodput collapses even though the upstream is still working at full speed.

Engine replaces the fixed number with a **feedback controller**. Every second it compares
upstream latency with its no-queueing baseline, estimates how much traffic the upstream is
really completing, and adjusts the admission limit. The same idea underlies delay-based
TCP congestion control, applied here at the request level. It then divides the limit
between API clients by **weighted max-min fairness**, so one heavy client cannot starve
the rest.

Around that controller, a hybrid of learned models and explicit rules:

- **Health-score routing** - every server reports CPU, memory and queue length each second;
  the gateway adds response time, error rate and network latency and computes a 0-100
  health score that the load balancer routes by.
- **Trust-based rate limiting** - an Isolation Forest learns what normal client behaviour
  looks like from live traffic (no labels). A client whose behaviour turns abnormal *and*
  that takes more than its share gets a lower trust score, and its share of capacity shrinks.
- **Traffic prediction and pre-scaling** - Holt's damped-trend forecasting predicts demand
  30 s ahead against the capacity measured from the servers' CPU cost per request; on a
  predicted overload a standby server is brought online before users are affected.

The models only advise. Their advice expires on its own, so if the ML service stops, the
gateway carries on with adaptive, fair admission control.

### Results

Measured with an open-loop load generator against simulated upstreams (3 repetitions, mean
± standard deviation; full tables in [docs/EVALUATION.md](docs/EVALUATION.md)).

| Scenario | Without Engine's controller | With adaptive fair admission |
|---|---|---|
| Upstream capacity drops to 40 % for 40 s | 13 ± 4 req/s answered within 500 ms, p50 2.7 s, 56 req/s failing | **154 ± 12 req/s** within 500 ms, p50 55 ms, **no failures** |
| One client floods at 10× the others | Light clients get 21 of 60 req/s (Jain 0.52) | Light clients get **60 of 60 req/s** (Jain 1.00) while the rest of the capacity stays in use |
| Weights 3 : 1 under overload | 226 : 232 req/s | **321 : 107 req/s** (3.0 : 1) |
| One slow backend among three (P2C peak-EWMA vs round robin) | p99 4.6 s, 8 % failures | **p99 165 ms**, no failures |
| Gateway overhead at 300 req/s | – | +1.1 ms p50, +1.4 ms p99 |

![Capacity drop](bench/results/figures/capacity_drop.png)

## Features

| Area | What it does |
|---|---|
| **Adaptive admission control** | Latency-gradient capacity estimation with slow start, fast recovery and CUBIC-style probing; sheds excess load with `503` + `Retry-After` before it reaches the upstream |
| **Fair sharing** | Weighted max-min (water-filling) division of capacity across clients, per-client token buckets, Jain fairness index exported live |
| **Load balancing** | Round robin, weighted round robin, least connections, random, power-of-two-choices peak-EWMA, and **health-score routing** (CPU 30 %, queue 20 %, response time 20 %, errors 15 %, memory 10 %, network 5 %) |
| **Trust scores (ML)** | Isolation Forest over relative surge, peer ratio and traffic share; trust falls fast and recovers slowly; tightened limits only for clients that are abnormal *and* over their share |
| **Prediction and pre-scaling (ML)** | Holt's damped-trend forecast of demand, accuracy tracked against a no-change baseline; standby server added on predicted overload, released after demand stays low |
| **Resilience** | Per-route circuit breaker, passive outlier ejection, active health probes, upstream timeouts |
| **Security** | Hashed API keys (shown once), key rotation, suspension, plan quotas (`429`), admin key, credential stripping, verified client header |
| **Dynamic configuration** | Routes, backends and clients in PostgreSQL, changed at runtime through the admin API without restarts |
| **Observability** | Prometheus metrics for every controller decision, a live React dashboard, alert rules with email notification (Alertmanager), correlation ids, structured access log |
| **Terminal UI** | `enginectl top`: live view of limit, latency, per-client shares and backend health in the terminal |
| **Evaluation harness** | Open-loop Poisson load generator, controllable upstream simulator, scripted fault scenarios, analysis and figures |
| **Live demo** | Four CPU-limited application servers doing real work, real HTTP clients that send nothing until asked, a React dashboard, a Load test page (per-client rates, single requests, spike / attack / degraded server / protection on-off) and a live log of every request |

## Architecture

```mermaid
flowchart LR
    C([Clients]) --> GW
    subgraph GW[Engine gateway]
        direction LR
        A[API key auth] --> CB[Circuit breaker] --> Q[Plan quota] --> AD[Adaptive fair<br/>admission] --> LB[Load balancer]
        CTL[[Controller<br/>every 1 s]] -. limit + shares .-> AD
        LB -. latency, errors .-> CTL
    end
    LB --> U1([Upstream 1])
    LB --> U2([Upstream 2])
    LB --> U3([Upstream 3])
    GW -- R2DBC --> DB[(PostgreSQL<br/>routes, backends, clients,<br/>AI decisions)]
    GW -- /actuator/prometheus --> P[(Prometheus)] --> G[React dashboard]
    P --> AM[Alertmanager] --> E([Email])
    T[enginectl] -- admin API --> GW
    ML[ML service<br/>trust model + forecaster] -- telemetry --> GW
    ML -- trust scores, forecasts,<br/>standby server --> GW
    ML --> DB
```

The controller in one paragraph: let *b* be the lowest median latency seen recently (the
latency with empty queues) and *m* the current median. If *m* exceeds τ·*b* (τ = 2), queues
are building, and the limit is set to the completion rate actually measured times
τ·*b*/*m*. Anchoring to the measured rate rather than to the previous limit is what
prevents collapse. If errors exceed 5 %, the limit is cut multiplicatively. While demand
presses against the limit and latency is healthy, the limit grows: exponentially at
start-up, quickly back to the last known capacity after a cut, cautiously around it, and
faster again once beyond it. The details and the reasoning behind each choice are in
[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Quick start

### Docker Compose (gateway, ML service, PostgreSQL, Prometheus, React dashboard, Alertmanager, four application servers, demo traffic)

```bash
cp .env.example .env              # set ENGINE_ADMIN_KEY
docker compose up -d --build
```

| Service | URL |
|---|---|
| Gateway | http://localhost:8080 |
| Live dashboard (React) | http://localhost:3000 |
| Prometheus | http://localhost:9090 |
| Load test page | http://localhost:3000/#/load-test |
| Live request log | http://localhost:3000/#/requests |
| Alert inbox (Mailpit) | http://localhost:8025 |
| Alertmanager | http://localhost:9093 |

Prometheus evaluates the alert rules in `deploy/prometheus/alerts.yml` and Alertmanager emails the
team when users are not being served (< 90 % for 10 s), when the AI predicts overload, adds the
standby server or restricts a client, and when a server's health score drops below 60, plus a
"resolved" email when each clears (template: `deploy/alertmanager/email.tmpl`). By default the
mail goes to Mailpit, a local test inbox; set `ALERT_EMAIL` and `SMTP_*` in `.env` to send real mail.

The stack starts with no traffic. Route `shop` is served by servers 1-3 (1, 1 and 0.5 CPU;
each request costs ~40 ms of real CPU, so together they handle ~55-60 req/s); server 4 is a
standby. The numbers are kept small so every request can be followed on the Requests page.
The Load test page sets each client's rate (or sends single requests) and has presets: normal
users (web-app 8, mobile-app 6, partner-api 4 req/s), a traffic spike (3.5x over 40 s, to
~63 req/s), an attack (scraper-bot at 60 req/s), a degraded server (CPU hog + slow disk), and
protection off (round robin + circuit breaker only) and on again.

Measured on the demo stack (16-core laptop):

| Situation | Protection ON | Protection OFF |
|---|---|---|
| Spike, 18 -> 63 req/s | server 4 added before the peak; 90-100 % of users served, p95 < 0.2 s | 80-97 % served, p95 2-7.5 s, ~10 failures/s |
| Attack, one client at 60 req/s | 100 % of users served, p95 0.2-0.4 s | 2-49 % served, p95 up to 7.7 s, up to 43 failures/s |
| Server 2 degraded | its health score ~90 -> 68, traffic steered away; 100 % served, p95 ~0.1-0.2 s | 100 % served, p95 ~0.9 s |

The Docker setup sets `ENGINE_ADMISSION_MINSAMPLES=5` and `ENGINE_ADMISSION_BURSTSECONDS=1.0`
(defaults 10 and 0.5) so the limiter judges latency and absorbs bursts at a few requests per
second.

Check the whole stack end to end (routing, security, quotas, persistence across a restart,
backend ejection, overload shedding, circuit breaker, every dashboard query, ML service,
server reports, load test page and request log); prints PASS/FAIL per check:

```bash
python deploy/verify_stack.py
```

Create a route over the simulated upstreams and a client:

```bash
pip install -r tools/enginectl/requirements.txt
export ENGINE_ADMIN_KEY=change-me-local-admin-key
alias enginectl="python tools/enginectl/enginectl.py"

enginectl route add orders --uri http://backend-1:9000 --path "/orders/**" --lb PEAK_EWMA
enginectl backend add orders http://backend-1:9000
enginectl backend add orders http://backend-2:9000
enginectl backend add orders http://backend-3:9000
enginectl client add web-app --weight 1        # prints the API key once

curl -H "X-Api-Key: eng_..." http://localhost:8080/orders/42
enginectl top
```

### Without Docker

Requires JDK 21+. The `local` profile uses an in-memory H2 database.

```bash
./mvnw spring-boot:run -Dspring-boot.run.profiles=local      # admin key: local-admin-key
```

For PostgreSQL, set `ENGINE_DB_URL`, `ENGINE_DB_USERNAME`, `ENGINE_DB_PASSWORD` and
`ENGINE_ADMIN_KEY` (see `.env.example`). The schema is created or upgraded on start.

### Requests from another computer

Anyone with a client key can send real requests through the gateway, from any machine that can reach
it (on the same network, or through a public HTTPS link such as a Cloudflare tunnel to port 8080).
Each request appears in the dashboard's request list with its client name, result and the server
that answered.

```bash
# create a key (admin API, on the gateway's machine; the key is shown once)
curl -X POST localhost:8080/admin/clients -H "X-Admin-Key: $ENGINE_ADMIN_KEY" \
     -H "Content-Type: application/json" -d '{"name":"orders-service"}'

# from the other computer: a public API through the gateway ...
curl https://<gateway-link>/posts/1 -H "X-Client-Id: eng_..."
# ... or the demo servers, at high rate (standard-library Python, nothing to install)
python tools/flood.py --url https://<gateway-link>/shop/item --key eng_... --rps 60 --seconds 60
```

Public-API routes created at start: `/posts/**` (jsonplaceholder), `/quotes/**` (dummyjson),
`/api/breeds/**` (dog.ceo), `/test/**` (httpbin, prefix stripped). Requests that come through the
Cloudflare tunnel (they carry `CF-Connecting-IP`) cannot use the admin API or the load test controls.

## Hosting on Render

`render.yaml` is a Render Blueprint that runs the whole system on Render's free plan, one web
service per part: `engine-lb-gateway`, `engine-lb-server-1` to `-4`, `engine-lb-ml`,
`engine-lb-traffic` and `engine-lb-dashboard` (the React dashboard with Prometheus inside).
The database is Neon (a separate database from the laptop setup).

1. On Render: **New > Blueprint**, pick this repository and the `ai-load-balancer` branch.
2. Fill in the values it asks for: `ENGINE_DB_URL`, `ENGINE_DB_USERNAME`, `ENGINE_DB_PASSWORD`
   (gateway) and `DB_DSN` (ML service). The admin key and the server control token are generated.
3. Open `https://engine-lb-dashboard.onrender.com`. Requests from anywhere go to
   `https://engine-lb-gateway.onrender.com`, for example:

```powershell
curl.exe "https://engine-lb-gateway.onrender.com/posts/1" -H "X-Client-Id: <client key>"
```

Differences from the laptop setup: free services have 0.1 CPU and 512 MB each, so the load test
presets are scaled down; services sleep after 15 minutes without requests and take about a
minute to wake (opening the dashboard wakes them all); alert e-mails are not sent (the rules still
show on the Alerts page). The services reach each other over their public HTTPS addresses, so the
gateway's admin API and metrics there need the generated admin key, and the servers' control
endpoint needs the generated control token.

## Terminal UI

```
enginectl top [--route ID]          live dashboard
enginectl routes | clients          list
enginectl route add|set|rm ...      manage routes (mode, max rps, load-balancing strategy)
enginectl backend add|rm ...        manage backend pools
enginectl client add|set|rotate|rm  manage API clients, weights, quotas, keys
enginectl load --key KEY --rps N    generate traffic as one client
enginectl sim URL --workers N       change a simulated upstream's capacity / latency / error rate
enginectl demo live                 hands-on: flood, halve server capacity, switch protection off/on
enginectl demo setup | run          scripted story: normal load → noisy client → capacity loss → recovery
                                    (Docker: demo setup --backends http://backend-1:9000,http://backend-2:9000
                                                        --control  http://localhost:9101,http://localhost:9102)
```

`ENGINE_URL` and `ENGINE_ADMIN_KEY` configure the target gateway.

## Admin API

All endpoints need `X-Admin-Key: <key>` (or `Authorization: Bearer <key>`).

| Method | Path | Purpose |
|---|---|---|
| `GET` `POST` | `/admin/routes` | List / create routes |
| `GET` `PUT` `PATCH` `DELETE` | `/admin/routes/{id}` | Read / replace / change (`admissionMode`, `maxRps`, `lbStrategy`, `active`) / delete |
| `GET` `POST` | `/admin/routes/{id}/backends` | List / add backend instances |
| `DELETE` | `/admin/routes/{id}/backends/{instanceId}` | Remove a backend |
| `GET` | `/admin/routes/{id}/backends/health` | Health, in-flight, latency per backend |
| `GET` `POST` | `/admin/clients` | List / create clients (the API key is returned once) |
| `GET` `PATCH` `DELETE` | `/admin/clients/{id}` | Read / change (`weight`, `quotaRps`, `suspended`) / delete |
| `POST` | `/admin/clients/{id}/rotate-key` | Issue a new key, invalidating the old one |
| `GET` | `/admin/clients/{id}/metrics/stream` | Server-sent events with the client's live share |
| `GET` | `/admin/telemetry` | Controller state of every route |
| `GET` | `/admin/telemetry/{routeId}` | Controller state plus the last 3 minutes of history |

Example route:

```json
{
  "routeId": "orders",
  "uri": "http://orders.internal:8080",
  "predicates": ["Path=/orders/**"],
  "filters": ["StripPrefix=1"],
  "admissionMode": "ADAPTIVE_FAIR",
  "lbStrategy": "PEAK_EWMA"
}
```

Admission modes: `OFF`, `FIXED` (uses `maxRps`), `ADAPTIVE` (adaptive limit, first come
first served), `ADAPTIVE_FAIR` (adaptive limit, weighted fair shares; the default).

### Status codes produced by the gateway

| Status | Meaning |
|---|---|
| `401` | Missing or unknown API key |
| `403` | Client suspended |
| `429` + `Retry-After` | Client exceeded its plan quota |
| `503` + `Retry-After` | Overload shedding, or circuit open |
| `502` / `504` | Upstream connection error / timeout |

Each response carries `X-Correlation-Id`. Upstreams receive `X-Engine-Client` with the
verified client id and never see the API key.

## Observability

Metrics are served on the management port (`8081`) at `/actuator/prometheus`.

| Metric | Labels | Meaning |
|---|---|---|
| `engine_admission_limit_rps` | route | Enforced limit |
| `engine_admission_limit_estimate_rps` | route | Capacity estimate (computed even when not enforced) |
| `engine_admission_{offered,admitted,shed,completed}_rps` | route | Traffic per control period |
| `engine_admission_latency_seconds` | route, percentile | Upstream p50 / p95 / p99 |
| `engine_admission_latency_baseline_seconds` | route | No-queueing latency estimate |
| `engine_admission_gradient` | route | Congestion signal (1 = no queueing) |
| `engine_admission_fairness` | route | Jain index against weighted max-min shares |
| `engine_client_{share,demand,admitted,shed}_rps` | route, client, name | Per-client allocation |
| `engine_requests_total` | route, client, name, outcome, status | Every request and how it ended |
| `engine_request_duration_seconds` | route, outcome | End-to-end latency histogram |
| `engine_backend_{state,inflight,latency_ewma_seconds}` | route, backend | Load-balancer view of each instance |
| `engine_circuit_{state,failure_ratio,opened}` | route | Circuit breaker |

![Live dashboard: one client asks for 100 req/s, more than the servers can take; the excess is asked to retry and nothing fails](docs/images/dashboard-live.png)

The live dashboard (`ui/`, React + Recharts, served by nginx) has a sidebar with Dashboard,
Requests, Servers, Clients, AI decisions, Alerts and the Load test page (its own tab). The
Dashboard follows the request path: headline numbers (requests per second, requests since
start, users served, p95 response time, failures, protection on/off); the flow clients -> rate
limiter -> AI predictor -> load balancer with live numbers; graphs of traffic against measured
capacity and the 30 s forecast, server CPU, what normal users get, response time, trust per
client, health per server and requests per server; the latest requests with the server that
answered each; a servers table with the health score and its inputs; and the AI decision log
from PostgreSQL. Panels and their PromQL are defined in `ui/src/dashboard.json`. nginx proxies
only read-only Prometheus queries and rules, the traffic service (load test and request log)
and the decision log, so the browser needs no credentials. Alert rules for
sustained shedding, capacity drops, open circuits, ejected backends and unfair allocation
are in `deploy/prometheus/alerts.yml`.

## Evaluation

The `bench/` directory reproduces every result:

```bash
python bench/calibrate.py           # measures the simulator's real capacity on this machine
python bench/experiments.py --reps 3
python bench/analyze.py             # results/summary.md, results/figures/*.png|pdf
```

| Scenario | Question |
|---|---|
| `capacity_drop` | Upstream capacity falls from ~415 to ~170 req/s for 40 s under 300 req/s of load. Does the gateway keep serving? |
| `noisy_neighbor` | One client jumps to 600 req/s next to three 60 req/s clients. Are the small clients protected? |
| `weighted` | Two clients with weights 3 and 1 both overload the route. Is capacity split 3:1? |
| `heterogeneous_backends` | One of three backends is 4× slower. Which balancing strategy keeps tail latency low? |
| `overhead` | What latency does the gateway itself add? |

The load generator is open-loop (Poisson arrivals at a fixed rate whatever the response
times), so overload is measured as it happens rather than hidden by coordinated omission.

## Project layout

```
src/main/java/com/engine/gateway/
  admission/    adaptive limiter, fair share, token buckets, controller, filters
  balancer/     load-balancing strategies, backend health, active probes
  resilience/   circuit breaker
  security/     API keys, client directory, auth filters
  routing/      database-backed route registry and locator
  telemetry/    request metrics, access log, resilience metrics
  admin/        admin REST API
  persistence/  R2DBC entities and repositories
src/main/resources/db/   PostgreSQL and H2 schemas
ml/             ML service: trust model (Isolation Forest), forecaster (Holt), pre-scaling
traffic/        demo clients, the API behind the Load test page and the request log
bench/          load generator, upstream simulator, experiments, analysis
ui/             live dashboard (React), nginx config
deploy/         application server, Prometheus config + alerts, Alertmanager config + email template
tools/enginectl terminal UI and CLI
docs/           architecture and algorithm
```

## Tests

```bash
./mvnw test
```

Unit tests cover the limiter's control law (slow start, decrease anchored to the measured
rate, recovery, plateau and probing), max-min fair division and the Jain index, token
buckets and windowed minima, the circuit breaker's state machine, and URL rewriting.
An integration test starts the gateway against a real HTTP upstream and checks
authentication, key stripping, header spoofing, quotas, suspension, ML advice and telemetry
end to end. Health-score tests cover the weights, missing reports and routing preference.

```bash
pip install -r ml/requirements.txt -r ml/requirements-dev.txt
cd ml && python -m pytest tests
```

ML tests check that normal traffic and a global spike are not flagged, that a flooding client
is, that a client suddenly standing out is not planned for, that trust falls fast and recovers slowly, that the rules only restrict clients over their
share, and that the forecaster sees a ramp coming and beats a no-change guess.
