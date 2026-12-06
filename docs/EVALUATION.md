# Evaluation

## Setup

Gateway, upstream simulators and load generator run on one machine (16 logical cores,
AMD Ryzen, Windows 11, JDK 26, gateway heap 512 MB–1 GB). Each configuration of each scenario is
run 3 times from a fresh gateway with an in-memory database.

**Upstream simulator** (`bench/src/BackendSim.java`). An HTTP server with *k* workers and
Gamma-distributed service times (shape 4, given mean), with a bounded queue in front. Its
capacity can be changed at runtime, which is how faults are injected. Capacities are
*measured*, not assumed (`bench/calibrate.py`). For example, 10 workers at 40 ms deliver 208 req/s
rather than the nominal 250, and 4 workers deliver 84 req/s.

**Load generator** (`bench/src/LoadGen.java`). Open loop: each client issues requests as a
Poisson process at its configured rate whatever the response times, with a 5 s client
timeout. Every request is logged with its send time, status, latency and whether an
upstream produced the response. Closed-loop generators slow down when the system does,
which hides overload (coordinated omission).

**Request classes.** *Goodput* = 2xx responses per second. *SLO goodput* = 2xx within
500 ms. *Rejected* = answered by the gateway without touching an upstream (`429`, or a
`503` from shedding / an open circuit). *Failed* = everything else (upstream errors,
gateway timeouts, client timeouts). Fairness = Jain's index of per-client goodput
normalised by each client's weighted max-min fair share.

**Configurations compared**

| Name | Description |
|---|---|
| No admission control | Gateway with circuit breaker and load balancer only |
| Fixed limit | Static route limit of 400 req/s (the healthy capacity), first come first served |
| Per-client quota | No route limit; each client has a static plan quota of 100 req/s |
| Adaptive (FCFS) | Adaptive limit, no per-client division |
| Adaptive + fair | Adaptive limit divided by weighted max-min fairness (proposed) |

## Upstream capacity drop (~415 → ~170 → ~415 rps, 300 rps offered)

Window: `fault`

| Configuration | goodput_rps | slo_goodput_rps | failed_rps | p50_ms | p99_ms |
|---|---:|---:|---:|---:|---:|
| No admission control | 144.0 ± 45.7 | 13.3 ± 4.3 | 56.1 ± 19.3 | 2675.2 ± 242.1 | 4949.5 ± 17.1 |
| Fixed limit | 144.1 ± 48.6 | 11.5 ± 3.9 | 53.2 ± 17.3 | 2823.9 ± 234.9 | 4963.5 ± 1.8 |
| Adaptive (FCFS) | 158.4 ± 11.9 | 151.5 ± 17.1 | 0.0 ± 0.0 | 61.6 ± 12.1 | 875.4 ± 432.6 |
| Adaptive + fair (ours) | 157.6 ± 13.3 | 154.1 ± 11.5 | 0.0 ± 0.0 | 55.4 ± 5.1 | 584.5 ± 72.3 |

Window: `recovery`

| Configuration | goodput_rps | p99_ms | recovery_s |
|---|---:|---:|---:|
| No admission control | 272.4 ± 33.8 | 946.2 ± 1448.0 | 4.0 ± 4.6 |
| Fixed limit | 252.5 ± 32.1 | 108.7 ± 9.2 | 7.0 ± 4.4 |
| Adaptive (FCFS) | 274.4 ± 10.2 | 103.8 ± 2.3 | 9.3 ± 2.3 |
| Adaptive + fair (ours) | 282.2 ± 12.0 | 102.1 ± 0.4 | 7.7 ± 4.2 |

Window: `all`

| Configuration | goodput_rps | slo_goodput_rps | failed_rps | p99_ms |
|---|---:|---:|---:|---:|
| No admission control | 233.5 ± 21.1 | 180.8 ± 8.3 | 20.4 ± 7.0 | 4772.7 ± 90.3 |
| Fixed limit | 227.0 ± 6.6 | 178.8 ± 9.7 | 19.3 ± 6.3 | 4800.6 ± 152.6 |
| Adaptive (FCFS) | 239.9 ± 6.8 | 237.4 ± 8.8 | 0.0 ± 0.0 | 586.8 ± 367.0 |
| Adaptive + fair (ours) | 241.8 ± 5.6 | 240.5 ± 5.4 | 0.0 ± 0.0 | 351.1 ± 100.0 |

## Noisy neighbour (3 × 60 rps clients + one 600 rps client, ~415 rps capacity)

Window: `contention`

| Configuration | goodput_rps[c1] | goodput_rps[c2] | goodput_rps[c3] | goodput_rps[noisy] | goodput_rps | jain | p99_ms |
|---|---:|---:|---:|---:|---:|---:|---:|
| No admission control | 21.4 ± 0.3 | 21.2 ± 0.1 | 21.2 ± 0.1 | 216.1 ± 2.7 | 279.9 ± 2.7 | 0.522 ± 0.004 | 4958.2 ± 6.5 |
| Fixed limit | 30.8 ± 0.4 | 30.1 ± 0.3 | 29.9 ± 1.3 | 309.1 ± 1.0 | 400.0 ± 0.0 | 0.783 ± 0.009 | 103.8 ± 0.5 |
| Per-client quota | 58.8 ± 1.0 | 60.5 ± 0.8 | 60.2 ± 0.3 | 100.0 ± 0.0 | 279.5 ± 0.9 | 1.000 ± 0.000 | 102.9 ± 0.3 |
| Adaptive (FCFS) | 32.1 ± 3.8 | 32.0 ± 2.5 | 32.6 ± 3.3 | 326.2 ± 30.4 | 422.8 ± 39.8 | 0.814 ± 0.063 | 194.3 ± 70.0 |
| Adaptive + fair (ours) | 60.3 ± 1.6 | 59.8 ± 1.0 | 60.3 ± 0.6 | 185.5 ± 12.6 | 366.0 ± 12.2 | 1.000 ± 0.000 | 207.9 ± 50.4 |

## Weighted shares (premium w=3 and free w=1, each 400 rps, ~415 rps capacity)

Window: `overload`

| Configuration | goodput_rps[premium] | goodput_rps[free] | goodput_rps | jain | p99_ms |
|---|---:|---:|---:|---:|---:|
| Adaptive (FCFS) | 226.3 ± 1.6 | 232.0 ± 2.1 | 458.2 ± 3.1 | 0.794 ± 0.002 | 158.0 ± 17.6 |
| Adaptive + fair (ours) | 321.5 ± 7.4 | 107.2 ± 2.4 | 428.6 ± 9.8 | 1.000 ± 0.000 | 183.1 ± 10.4 |

## Load balancing across heterogeneous backends (300 rps)

Window: `steady`

| Configuration | goodput_rps | failed_rps | p50_ms | p95_ms | p99_ms |
|---|---:|---:|---:|---:|---:|
| Round robin | 275.1 ± 5.3 | 23.6 ± 0.6 | 33.0 ± 0.4 | 3027.2 ± 240.0 | 4581.3 ± 62.2 |
| Least connections | 300.2 ± 3.7 | 0.0 ± 0.0 | 32.3 ± 0.1 | 126.4 ± 1.3 | 215.2 ± 2.4 |
| P2C peak-EWMA | 300.2 ± 3.1 | 0.0 ± 0.0 | 30.8 ± 0.3 | 75.5 ± 0.6 | 164.9 ± 0.9 |

## Gateway overhead (300 rps, fast upstream)

Window: `steady`

| Configuration | goodput_rps | p50_ms | p95_ms | p99_ms |
|---|---:|---:|---:|---:|
| Direct | 299.5 ± 3.4 | 5.9 ± 0.1 | 11.0 ± 0.1 | 13.9 ± 0.3 |
| Through gateway | 299.3 ± 5.8 | 7.0 ± 0.1 | 12.2 ± 0.2 | 15.3 ± 0.1 |

## Figures

### Capacity drop

![Capacity drop](../bench/results/figures/capacity_drop.png)

Repetition 1. Top: successful requests per second (3 s moving average). Middle: p99
latency of successful requests per second; gaps mean no request succeeded in that second.
Bottom: the enforced admission limit against the measured upstream capacity.

Two upstreams with ~208 req/s each serve 300 req/s from three clients. From t = 50 s to
t = 90 s both lose 60 % of their workers (~168 req/s in total).

* **Without admission control** (and with a fixed limit, which still admits 300 req/s),
  the queues in front of the upstreams fill within seconds. Latency rises to the 5 s
  client timeout and almost every request either fails or arrives too late. Throughput
  even drops to zero for stretches of more than 10 s while the circuit breaker opens, probes and
  reopens. Only 13 req/s are answered within 500 ms.
* **With the adaptive limit**, the controller sees the median latency exceed twice the
  baseline within one or two control periods. It cuts the limit to the measured completion rate and
  then tracks the reduced capacity. It serves 154 req/s within the SLO, 92 % of the
  remaining capacity, with no failed requests. The excess is rejected immediately with
  `503` and `Retry-After`, which a client can act on, instead of timing out after 5 s.
* **After recovery** the limit returns to the healthy level in 7.7 ± 4.2 s (time until
  goodput reaches 95 % of offered load for 3 s).

### Noisy neighbour

![Noisy neighbour](../bench/results/figures/noisy_neighbor.png)

![Noisy neighbour timeline](../bench/results/figures/noisy_neighbor_timeline.png)

Three clients send 60 req/s each. From t = 40 s to t = 100 s a fourth client sends
600 req/s. Combined demand (780 req/s) is nearly twice the capacity (~415 req/s).

* Every first-come-first-served configuration (no control, fixed limit, adaptive FCFS)
  gives each client the same *fraction* of its demand, so the light clients lose half or
  more of their traffic to a client they have nothing to do with.
* Static per-client quotas protect the light clients but waste capacity: the heavy client
  is capped at 100 req/s while ~135 req/s of capacity sit idle (279 req/s served).
* **Adaptive + fair** gives the light clients their full demand and the heavy client the
  rest (366 req/s served, Jain 1.00), with no per-client configuration at all.

### Weighted shares

![Weighted shares](../bench/results/figures/weighted.png)

Two clients with weights 3 and 1 each send 400 req/s, about twice the capacity. The fair
controller splits the admitted traffic 321 : 107 (3.0 : 1). Without per-client
division the split follows the arrival rates (1 : 1).

### Load balancing

![Heterogeneous backends](../bench/results/figures/heterogeneous_backends.png)

Two fast backends (~215 req/s each) and one slow one (~63 req/s, 120 ms service time) at
300 req/s. Round robin sends a third of the traffic (100 req/s) to the slow backend, which
cannot keep up, so its queue grows without bound. Least connections and P2C peak-EWMA both
adapt; peak-EWMA also accounts for latency directly and gives the lowest tail (p95 76 ms
vs 126 ms, p99 165 ms vs 215 ms).

### Overhead

![Overhead](../bench/results/figures/overhead.png)

At 300 req/s against a fast upstream (64 workers, 5 ms), going through the gateway, with
authentication, quota, adaptive fair admission, circuit breaker, load balancer and
metrics all active, adds 1.1 ms at the median and 1.4 ms at p99.

## Limitations and trade-offs

* **Recovery is slower than with no control.** Without admission control, goodput returns
  as soon as capacity does (4.0 ± 4.6 s, measured while the backlog drains), whereas the
  controller re-probes cautiously (7.7 ± 4.2 s). This is the price of not overshooting a
  capacity it has just seen fail. The plateau step around the last known capacity is the
  main contributor.
* **Fault onset.** The controller acts once per 1 s period, so the first second of a sudden
  drop is admitted at the old limit; p99 briefly exceeds the SLO at onset (visible in the
  middle panel). A shorter period reacts faster at the cost of noisier estimates.
* **Fair sharing trades a little total throughput.** Under the noisy neighbour, fair
  division serves 366 req/s against 423 req/s for FCFS, and the heavy client's goodput
  oscillates (timeline figure). All of the difference is traffic from the heavy client;
  the light clients are unaffected. Smoothing the interaction between per-client buckets
  and the global limit is future work.
* **Single node, single machine.** The load generator, simulators and gateway share one
  host, and capacity is per gateway node. With several nodes each estimates the capacity
  available to its own traffic. Cross-node coordination is not evaluated.
* **Simulated upstreams.** Service times are synthetic (Gamma). Real services add effects
  such as caches and garbage-collection pauses that are not modelled.

## Reproducing

```bash
./mvnw -q package -DskipTests
python bench/calibrate.py               # measure simulator capacities on this machine
python bench/experiments.py --reps 3    # ~90 min; --only capacity_drop for one scenario
python bench/analyze.py
```
