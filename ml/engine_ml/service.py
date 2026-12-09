"""
Engine ML service: the "traffic monitor + AI predictor" next to the gateway.

Every tick (2 s) it
  1. reads live telemetry from the gateway (per-client demand, per-server CPU and health),
  2. updates each client's trust score (Isolation Forest + rules) and sends the gateway a
     weight factor that tightens the rate limit of untrusted clients,
  3. forecasts the route's trusted demand 30 s ahead (Holt's damped trend) and compares it with
     the capacity measured from the servers' CPU cost per request,
  4. on predicted overload brings a standby server into the route (pre-scaling) and takes it
     out again once demand has stayed low for a while,
  5. records every decision in PostgreSQL and exposes its state as Prometheus metrics.

If this service stops, its advice expires in the gateway after its TTL and the gateway keeps
working with plain adaptive, fair admission control.
"""
from __future__ import annotations

import json
import logging
import os
import statistics
import time
import threading
import urllib.error
from collections import deque
import urllib.request

from prometheus_client import Counter, Gauge, start_http_server

from .models import (MIN_FACTOR, ClientHistory, Forecaster, TrustModel, decide_trust, features,
                     plannable_demand, surge, update_trust)

log = logging.getLogger("engine-ml")

GATEWAY = os.environ.get("GATEWAY_URL", "http://gateway:8080").rstrip("/")
ADMIN_KEY = os.environ.get("ENGINE_ADMIN_KEY", "change-me-local-admin-key")
ROUTE = os.environ.get("ROUTE", "shop")
STANDBY_URL = os.environ.get("STANDBY_URL", "http://backend-4:9000")
DB_DSN = os.environ.get("DB_DSN", "postgresql://engine:engine@postgres:5432/engine")
TICK = float(os.environ.get("TICK_SECONDS", "2"))
TTL = int(os.environ.get("ADVICE_TTL_SECONDS", "10"))
SCALE_UP_ETA = float(os.environ.get("SCALE_UP_ETA_SECONDS", "30"))
SCALE_UP_UTIL = 0.85      # act when predicted demand exceeds 85% of capacity
SCALE_DOWN_UTIL = 0.55    # release the standby when demand fits in 55% of the remaining capacity
SCALE_DOWN_TICKS = 30     # ...for this many consecutive ticks (60 s)

# --------------------------------------------------------------------------- metrics

M_TRUST = Gauge("ml_client_trust", "Trust score 0 (untrusted) .. 1 (trusted)", ["client", "name"])
M_ABNORMAL = Gauge("ml_client_abnormality", "Isolation Forest abnormality 0..1", ["client", "name"])
M_RESTRICTED = Gauge("ml_client_restricted", "1 when the client's rate limit is tightened", ["client", "name"])
M_FACTOR = Gauge("ml_client_weight_factor", "Weight factor sent to the gateway", ["client", "name"])
M_DEMAND = Gauge("ml_demand_rps", "Route demand", ["kind"])
M_FORECAST = Gauge("ml_forecast_rps", "Predicted demand", ["horizon"])
M_CAPACITY = Gauge("ml_capacity_rps", "Capacity measured from the servers' CPU cost per request")
M_SERVER_CAP = Gauge("ml_server_capacity_rps", "Capacity of one server", ["backend"])
M_ETA = Gauge("ml_overload_eta_seconds", "Predicted seconds until overload (-1 = not expected)")
M_RISK = Gauge("ml_overload_predicted", "1 when overload is predicted within the horizon")
M_MAE = Gauge("ml_forecast_mae_rps", "Mean absolute error of 10 s-ahead forecasts", ["model"])
M_READY = Gauge("ml_model_ready", "1 once the trust model has been trained")
M_FITS = Gauge("ml_model_trainings", "Times the trust model has been (re)trained")
M_ROWS = Gauge("ml_training_rows", "Behaviour samples the trust model learns from")
M_PRESCALED = Gauge("ml_prescaled", "1 while the standby server is in the route")
M_ACTIVE = Gauge("ml_actions_enabled", "1 when the gateway applies ML advice")
M_DECISIONS = Counter("ml_decisions", "Decisions taken", ["kind"])
M_TICK = Gauge("ml_tick_seconds", "Time spent in the last tick")


# --------------------------------------------------------------------------- I/O

def call(method: str, path: str, body=None, timeout: float = 3.0):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(GATEWAY + path, data=data, method=method,
                                 headers={"X-Admin-Key": ADMIN_KEY, "Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        raw = r.read()
        return json.loads(raw) if raw else None


class DecisionLog:
    """Decisions table in PostgreSQL (shown on the live dashboard). Never blocks the loop."""

    def __init__(self, dsn: str):
        self.dsn = dsn
        self.conn = None

    def _connect(self):
        if self.conn is None or self.conn.closed:
            import psycopg
            self.conn = psycopg.connect(self.dsn, autocommit=True, connect_timeout=3)
            self.conn.execute("""
                CREATE TABLE IF NOT EXISTS ml_decisions (
                    id BIGSERIAL PRIMARY KEY,
                    at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    kind TEXT NOT NULL,
                    subject TEXT NOT NULL,
                    detail TEXT NOT NULL)""")

    def write(self, kind: str, subject: str, detail: str) -> None:
        log.info("%-18s %-12s %s", kind, subject, detail)
        M_DECISIONS.labels(kind).inc()
        try:
            self._connect()
            self.conn.execute("INSERT INTO ml_decisions (kind, subject, detail) VALUES (%s, %s, %s)",
                              (kind, subject, detail[:500]))
        except Exception as e:   # the log is for people; never let it stop the controller
            log.warning("decision log unavailable: %s", e)
            self.conn = None


def serve_decisions(dsn: str, port: int) -> None:
    """Read-only HTTP endpoint for the dashboard: GET /decisions -> the latest 30 decisions as JSON."""
    import psycopg
    from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path.split("?")[0] == "/metrics":
                # Also served here so a host that exposes a single port (Render) can be scraped.
                from prometheus_client import CONTENT_TYPE_LATEST, generate_latest
                body = generate_latest()
                self.send_response(200)
                self.send_header("Content-Type", CONTENT_TYPE_LATEST)
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            if self.path.split("?")[0] != "/decisions":
                self.send_error(404)
                return
            try:
                with psycopg.connect(dsn, connect_timeout=3) as conn:
                    rows = conn.execute("SELECT id, at, kind, subject, detail FROM ml_decisions "
                                        "ORDER BY at DESC LIMIT 30").fetchall()
                body = json.dumps([{"id": r[0], "at": r[1].isoformat(), "kind": r[2], "subject": r[3],
                                    "detail": r[4]} for r in rows]).encode()
                code = 200
            except Exception as e:  # table not created yet, database restarting, ...
                log.debug("decisions endpoint: %s", e)
                body, code = b"[]", 200
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    server = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    threading.Thread(target=server.serve_forever, daemon=True, name="decisions-http").start()


# --------------------------------------------------------------------------- controller

class Controller:
    def __init__(self):
        self.model = TrustModel()
        self.forecaster = Forecaster(step_seconds=TICK)
        self.history: dict[str, ClientHistory] = {}
        self.trust: dict[str, float] = {}
        self.restricted: set[str] = set()
        self.smoothed: dict[str, float] = {}     # per-client rate, averaged over ~3 ticks
        self.strikes: dict[str, int] = {}        # consecutive ticks a client met the restriction rules
        self.clears: dict[str, int] = {}         # consecutive ticks a restricted client did not
        self.names: dict[str, str] = {}
        self.names_at = 0.0
        self.server_cap: dict[str, float] = {}
        self.last_requests: dict[str, tuple[float, float]] = {}
        self.cap_samples: dict[str, deque] = {}
        self.cap_ready = False
        self.demand_window: deque = deque(maxlen=3)   # 6 s: one-second samples are noisy
        self.risk_ticks = 0
        self.calm_ticks = 0
        self.overload_warned = False
        self.log = DecisionLog(DB_DSN)
        self.announced_ready = False

    def client_name(self, cid: str) -> str:
        if time.time() - self.names_at > 15 or cid not in self.names:
            try:
                self.names = {c["clientId"]: c["name"] for c in call("GET", "/admin/clients")}
                self.names_at = time.time()
            except Exception:
                pass
        return self.names.get(cid, cid)

    def tick(self) -> None:
        tel = call("GET", "/admin/telemetry")
        enabled = bool((tel.get("ml") or {}).get("enabled", True))
        M_ACTIVE.set(1 if enabled else 0)
        route = next((r for r in tel.get("routes", []) if r.get("routeId") == ROUTE), None)
        if route is None or not route.get("admission"):
            return
        adm = route["admission"]
        limit = float(adm.get("limitRps") or 0)

        self.update_trust(adm, limit)
        capacity, standby_cap, standby_in = self.measure_capacity(route)
        self.predict_and_scale(route, capacity, standby_cap, standby_in, enabled)

    # ---- trust ------------------------------------------------------------------------

    def update_trust(self, adm: dict, limit: float) -> None:
        clients = [c for c in adm.get("clients", []) if c.get("clientId")]
        # One-second rates are noisy (Poisson); judge clients on a short moving average.
        rates = {}
        for c in clients:
            raw = max(0.0, float(c.get("offeredRps") or 0))
            prev = self.smoothed.get(c["clientId"])
            rates[c["clientId"]] = self.smoothed[c["clientId"]] = raw if prev is None else 0.5 * prev + 0.5 * raw
        # Peers are clients sending a meaningful amount; a trickle (e.g. retries from a client
        # that has gone quiet) must not drag down what counts as a typical client.
        floor = max(2.0, 0.02 * sum(rates.values()))
        active = {cid: r for cid, r in rates.items() if r >= floor}
        for cid in rates:
            self.history.setdefault(cid, ClientHistory())
        if not active:
            return
        total = sum(active.values())
        peer_median = statistics.median(active.values())
        ids = list(active)
        route_surge = statistics.median(surge(active[c], self.history[c].usual_rate()) for c in ids)
        rows = [features(active[c], self.history[c].usual_rate(), peer_median, total, route_surge) for c in ids]
        abnormal = self.model.abnormality(rows)

        advice, normal_rows = [], []
        trusted_demand = 0.0
        for cid, row, abn in zip(ids, rows, abnormal):
            name = self.client_name(cid)
            rate = active[cid]
            # Only excess is suspicious: a client that grew less than the others, or sends less than
            # a typical client, is unusual but harmless (it looks that way next to a flood).
            if row[0] <= 0 and row[1] <= 0:
                abn = 0.0
            t = update_trust(self.trust.get(cid, 1.0), float(abn) if self.model.ready else 0.0)
            self.trust[cid] = t
            d = decide_trust(t, rate, peer_median, self.history[cid].usual_rate(), limit, len(active))
            # Hysteresis: tighten after 2 consecutive qualifying ticks, restore after 3 clear ones,
            # so a single noisy reading never flips a client's limit.
            self.strikes[cid] = self.strikes.get(cid, 0) + 1 if d.restricted else 0
            self.clears[cid] = self.clears.get(cid, 0) + 1 if not d.restricted else 0
            if cid not in self.restricted and self.strikes[cid] >= 2:
                self.restricted.add(cid)
                self.log.write("LIMIT_TIGHTENED", name,
                               f"trust {t:.2f}: {d.reason}; its share cut to {max(MIN_FACTOR, t):.0%} weight")
            elif cid in self.restricted and self.clears[cid] >= 3:
                self.restricted.discard(cid)
                self.log.write("LIMIT_RESTORED", name, f"trust back to {t:.2f}; normal share again")
            is_restricted = cid in self.restricted
            factor = max(MIN_FACTOR, t) if is_restricted else 1.0
            advice.append({"clientId": cid, "trust": round(t, 4), "factor": round(factor, 4),
                           "reason": d.reason})
            M_TRUST.labels(cid, name).set(t)
            M_ABNORMAL.labels(cid, name).set(float(abn))
            M_RESTRICTED.labels(cid, name).set(1 if is_restricted else 0)
            M_FACTOR.labels(cid, name).set(factor)
            # Learn only from behaviour that is already trusted *and* that the model itself finds
            # ordinary (or everything during warm-up); otherwise a new flooding client, which
            # starts at full trust, would teach the model that flooding is normal.
            established = self.history[cid].ticks > 15
            if t >= 0.8 and not is_restricted and established and (not self.model.ready or abn < 0.05):
                normal_rows.append(row)
            # Only trusted behaviour becomes part of what is "usual" for this client.
            self.history[cid].add(rate, trusted=t >= 0.8 and not is_restricted)
            # Demand from untrusted clients, or from one client suddenly standing out from its
            # peers, beyond a typical client's rate is not planned for, so an attack never makes
            # the planner add servers for the attacker.
            trusted_demand += plannable_demand(rate, t, is_restricted, peer_median)

        if self.model.learn(normal_rows):
            M_FITS.set(self.model.fits)
            if not self.announced_ready:
                self.announced_ready = True
                self.log.write("MODEL_TRAINED", "trust model",
                               f"Isolation Forest trained on {len(self.model.rows)} normal behaviour samples")
        M_READY.set(1 if self.model.ready else 0)
        M_ROWS.set(len(self.model.rows))
        M_DEMAND.labels("total").set(total)
        M_DEMAND.labels("trusted").set(trusted_demand)
        self.trusted_demand = trusted_demand
        try:
            call("PUT", "/admin/ml/trust", {"ttlSeconds": TTL, "trust": advice})
        except Exception as e:
            log.warning("could not send trust scores: %s", e)

    # ---- capacity ---------------------------------------------------------------------

    def measure_capacity(self, route: dict) -> tuple[float, float, bool]:
        """Sum of per-server capacity. Each server's capacity is the number of requests it can
        serve with all of its CPU: requests served / CPU used, both summed over the last 40 s
        (summing first keeps one noisy sample from swinging the estimate)."""
        now = time.time()
        total, standby_cap, standby_in = 0.0, 0.0, False
        ready = True
        for b in route.get("backends", []):
            label, req = b.get("label", "?"), float(b.get("requests") or 0)
            prev = self.last_requests.get(label)
            self.last_requests[label] = (now, req)
            cpu = b.get("cpu")
            if prev and cpu is not None and now > prev[0]:
                rps = (req - prev[1]) / (now - prev[0])
                samples = self.cap_samples.setdefault(label, deque(maxlen=20))
                samples.append((rps, min(1.0, float(cpu))))
                served, used = sum(s[0] for s in samples), sum(s[1] for s in samples)
                if served > 20 and used > 0.2:
                    self.server_cap[label] = served / used
            cap = self.server_cap.get(label)
            if cap is None:
                known = list(self.server_cap.values())
                cap = statistics.median(known) if known else 0.0
            M_SERVER_CAP.labels(label).set(cap)
            is_standby = STANDBY_URL.rstrip("/").endswith(label)
            if is_standby:
                standby_in, standby_cap = True, cap
            if b.get("state") != "EJECTED":
                total += cap
                if len(self.cap_samples.get(label, ())) < 8 and not is_standby:
                    ready = False
        self.cap_ready = ready
        M_CAPACITY.set(total)
        M_PRESCALED.set(1 if standby_in else 0)
        return total, standby_cap, standby_in

    # ---- forecast and pre-scaling -----------------------------------------------------

    def predict_and_scale(self, route: dict, capacity: float, standby_cap: float, standby_in: bool,
                          enabled: bool) -> None:
        self.demand_window.append(getattr(self, "trusted_demand", 0.0))
        demand = sum(self.demand_window) / len(self.demand_window)
        M_DEMAND.labels("trusted_smoothed").set(demand)
        self.forecaster.add(demand)
        path = self.forecaster.forecast()
        steps10 = max(0, int(round(10 / TICK)) - 1)
        M_FORECAST.labels("10s").set(float(path[min(steps10, len(path) - 1)]))
        M_FORECAST.labels("30s").set(float(path[-1]))
        M_MAE.labels("holt").set(self.forecaster.mae("holt"))
        M_MAE.labels("naive").set(self.forecaster.mae("naive"))
        threshold = SCALE_UP_UTIL * capacity
        # No verdict until every server's capacity has been measured for a while.
        eta = self.forecaster.overload_eta(path, threshold, demand) if capacity > 0 and self.cap_ready else -1.0
        M_ETA.set(eta)
        predicted = 0 <= eta <= SCALE_UP_ETA
        M_RISK.set(1 if predicted else 0)
        try:
            call("PUT", "/admin/ml/forecast", {"ttlSeconds": TTL, "forecasts": [{
                "routeId": ROUTE, "currentRps": demand, "predictedRps": float(path[-1]),
                "horizonSeconds": int(len(path) * TICK), "limitRps": capacity, "overloadInSeconds": eta}]})
        except Exception as e:
            log.warning("could not send forecast: %s", e)

        if predicted and not self.overload_warned:
            self.overload_warned = True
            when = "now" if eta == 0 else f"in ~{eta:.0f} s"
            self.log.write("OVERLOAD_PREDICTED", ROUTE,
                           f"demand {demand:.0f} req/s heading to {max(path):.0f}; capacity {capacity:.0f} - overload {when}")
        elif not predicted and self.overload_warned and max(path) < 0.7 * capacity:
            self.overload_warned = False
            self.log.write("OVERLOAD_CLEARED", ROUTE, f"forecast {max(path):.0f} req/s within capacity {capacity:.0f}")

        if not enabled:
            self.risk_ticks = self.calm_ticks = 0
            return
        self.risk_ticks = self.risk_ticks + 1 if predicted else 0
        if not standby_in and self.risk_ticks >= 2:
            if self.add_standby():
                self.log.write("SCALE_UP", "server 4",
                               f"standby server brought online before overload (forecast {max(path):.0f} req/s "
                               f"vs capacity {capacity:.0f})")
            self.risk_ticks = 0
        remaining = capacity - standby_cap
        self.calm_ticks = self.calm_ticks + 1 if standby_in and max(path) < SCALE_DOWN_UTIL * remaining else 0
        if standby_in and self.calm_ticks >= SCALE_DOWN_TICKS:
            if self.remove_standby(route):
                self.log.write("SCALE_DOWN", "server 4",
                               f"demand {demand:.0f} req/s fits the other servers ({remaining:.0f}); standby released")
            self.calm_ticks = 0

    def add_standby(self) -> bool:
        try:
            call("POST", f"/admin/routes/{ROUTE}/backends", {"url": STANDBY_URL, "weight": 1})
            return True
        except Exception as e:
            log.warning("scale up failed: %s", e)
            return False

    def remove_standby(self, route: dict) -> bool:
        for b in route.get("backends", []):
            if STANDBY_URL.rstrip("/").endswith(b.get("label", "#")):
                try:
                    call("DELETE", f"/admin/routes/{ROUTE}/backends/{b['id']}")
                    return True
                except Exception as e:
                    log.warning("scale down failed: %s", e)
        return False


def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    if int(os.environ.get("METRICS_PORT", "9500")) > 0:
        start_http_server(int(os.environ.get("METRICS_PORT", "9500")))
    serve_decisions(DB_DSN, int(os.environ.get("DECISIONS_PORT", os.environ.get("PORT", "9501"))))
    c = Controller()
    log.info("ML service: gateway %s, route %s, standby %s", GATEWAY, ROUTE, STANDBY_URL)
    while True:
        started = time.time()
        try:
            c.tick()
        except urllib.error.URLError as e:
            log.warning("gateway unavailable: %s", e)
        except Exception:
            log.exception("tick failed")
        M_TICK.set(time.time() - started)
        time.sleep(max(0.0, TICK - (time.time() - started)))


if __name__ == "__main__":
    main()
