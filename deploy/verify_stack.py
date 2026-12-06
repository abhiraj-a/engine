"""
End-to-end check of the Docker Compose stack: gateway, PostgreSQL, Prometheus, the React
dashboard, Alertmanager, the ML service and the application servers. Prints PASS / FAIL per check and exits non-zero on failure.

    docker compose up -d --build
    python deploy/verify_stack.py

Takes about four minutes. It creates a route "verify" and clients named "verify-*",
injects faults into the simulated backends and restores them afterwards.
"""
from __future__ import annotations

import json
import os
import re
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools" / "enginectl"))
from enginectl import LoadRunner  # noqa: E402

GATEWAY = os.environ.get("ENGINE_URL", "http://localhost:8080")
ADMIN_KEY = os.environ.get("ENGINE_ADMIN_KEY", "change-me-local-admin-key")
PROMETHEUS = "http://localhost:9090"
UI = "http://localhost:3000"
ALERTMANAGER = "http://localhost:9093"
BACKENDS = ["http://backend-1:9000", "http://backend-2:9000", "http://backend-3:9000"]   # as the gateway sees them
CONTROL = ["http://localhost:9101", "http://localhost:9102", "http://localhost:9103"]    # as this machine sees them

results: list[tuple[str, bool, str]] = []


def check(name: str, ok: bool, detail: str = "") -> bool:
    results.append((name, ok, detail))
    print(f"  {'PASS' if ok else 'FAIL'}  {name}" + (f"  ({detail})" if detail else ""), flush=True)
    return ok


def section(title: str) -> None:
    print(f"\n== {title}", flush=True)


def http(method: str, url: str, body=None, headers=None, timeout=10):
    """Returns (status, headers, parsed-or-raw body); never raises for HTTP errors."""
    data = json.dumps(body).encode() if body is not None else None
    h = {"Content-Type": "application/json", **(headers or {})}
    req = urllib.request.Request(url, data=data, method=method, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw, status, hdrs = r.read(), r.status, r.headers
    except urllib.error.HTTPError as e:
        raw, status, hdrs = e.read(), e.code, e.headers
    except (urllib.error.URLError, OSError) as e:
        return 0, {}, str(e)
    try:
        return status, hdrs, json.loads(raw) if raw else None
    except ValueError:
        return status, hdrs, raw.decode(errors="replace")


def admin(method: str, path: str, body=None):
    return http(method, GATEWAY + path, body, {"X-Admin-Key": ADMIN_KEY})


def sim(i: int, **params) -> None:
    http("GET", f"{CONTROL[i]}/_control?" + urllib.parse.urlencode(params))


def restore_sims() -> None:
    for i in range(len(CONTROL)):
        sim(i, reset="1")


def prom(query: str) -> list:
    status, _, body = http("GET", f"{PROMETHEUS}/api/v1/query?" + urllib.parse.urlencode({"query": query}))
    if status != 200 or not isinstance(body, dict):
        return []
    return body["data"]["result"]


def wait_for(predicate, timeout: float, interval: float = 1.0) -> bool:
    end = time.time() + timeout
    while time.time() < end:
        if predicate():
            return True
        time.sleep(interval)
    return False


def route_telemetry() -> dict:
    _, _, body = admin("GET", "/admin/telemetry/verify")
    return body if isinstance(body, dict) else {}


def backend_states() -> dict[str, str]:
    return {b["label"]: b["state"] for b in route_telemetry().get("backends", [])}


# --------------------------------------------------------------------------- checks

def stack_is_up() -> None:
    section("Stack")
    check("gateway answers on :8080", wait_for(lambda: http("GET", GATEWAY + "/admin/routes")[0] == 401, 120, 2))
    up = wait_for(lambda: any(t["health"] == "up" for t in
                              (http("GET", PROMETHEUS + "/api/v1/targets")[2] or {}).get("data", {})
                              .get("activeTargets", [])), 60, 2)
    check("Prometheus scrapes the gateway (target up)", up)
    status, _, _ = http("GET", UI + "/")
    check("live dashboard (React) is served on :3000", status == 200)
    status, _, body = http("GET", UI + "/api/prom/query?query=up")
    check("dashboard reaches Prometheus through its proxy",
          status == 200 and isinstance(body, dict) and body.get("status") == "success")
    _, _, body = http("GET", PROMETHEUS + "/api/v1/rules")
    rules = [r["name"] for g in (body or {}).get("data", {}).get("groups", []) for r in g["rules"]]
    check("Prometheus loaded the alert rules", len(rules) == 10, ", ".join(rules))


def admin_api_security() -> None:
    section("Admin API security")
    check("no admin key -> 401", http("GET", GATEWAY + "/admin/routes")[0] == 401)
    check("wrong admin key -> 401", http("GET", GATEWAY + "/admin/routes", headers={"X-Admin-Key": "nope"})[0] == 401)
    check("Bearer admin key -> 200",
          http("GET", GATEWAY + "/admin/routes", headers={"Authorization": f"Bearer {ADMIN_KEY}"})[0] == 200)
    s, _, _ = admin("POST", "/admin/routes", {"routeId": "bad", "uri": "file:///etc/passwd", "predicates": ["Path=/x/**"]})
    check("non-HTTP upstream URI rejected -> 400", s == 400, f"got {s}")
    s, _, _ = admin("POST", "/admin/routes", {"routeId": "bad", "uri": "http://user:pw@backend-1:9000",
                                               "predicates": ["Path=/x/**"]})
    check("URI with embedded credentials rejected -> 400", s == 400, f"got {s}")


def setup_route_and_clients() -> dict:
    section("Routes, backends and clients")
    admin("DELETE", "/admin/routes/verify")
    for c in admin("GET", "/admin/clients")[2] or []:
        if c["name"].startswith("verify-"):
            admin("DELETE", f"/admin/clients/{c['clientId']}")
    s, _, _ = admin("POST", "/admin/routes", {"routeId": "verify", "uri": BACKENDS[0],
                                               "predicates": ["Path=/verify/**"], "lbStrategy": "PEAK_EWMA",
                                               "admissionMode": "ADAPTIVE_FAIR"})
    check("create route 'verify'", s in (200, 201), f"got {s}")
    s, _, _ = admin("POST", "/admin/routes", {"routeId": "verify", "uri": BACKENDS[0], "predicates": ["Path=/verify/**"]})
    check("duplicate route id -> 409", s == 409, f"got {s}")
    added = sum(admin("POST", "/admin/routes/verify/backends", {"url": b})[0] in (200, 201) for b in BACKENDS)
    check("add 3 backend instances", added == 3)

    clients = {}
    for name, weight in (("verify-a", 1), ("verify-b", 3)):
        s, _, body = admin("POST", "/admin/clients", {"name": name, "weight": weight})
        clients[name] = body
    a = clients["verify-a"]
    check("create client returns an API key once", isinstance(a, dict) and str(a.get("apiKey", "")).startswith("eng_"))
    listing = json.dumps(admin("GET", "/admin/clients")[2])
    check("API keys never appear in client listings", a["apiKey"] not in listing and '"apiKey": "eng_' not in listing)
    wait_for(lambda: http("GET", GATEWAY + "/verify/x", headers={"X-Api-Key": a["apiKey"]})[0] == 200, 40)
    return clients


def proxying(clients: dict) -> None:
    section("Proxying and client authentication")
    a = clients["verify-a"]
    key = {"X-Api-Key": a["apiKey"]}
    check("no API key -> 401", http("GET", GATEWAY + "/verify/x")[0] == 401)
    check("unknown API key -> 401", http("GET", GATEWAY + "/verify/x", headers={"X-Api-Key": "eng_" + "x" * 40})[0] == 401)
    s, h, body = http("GET", GATEWAY + "/verify/orders/7", headers=key)
    check("valid key -> 200 from a backend", s == 200 and isinstance(body, dict) and "server" in body, str(body)[:80])
    check("response carries X-Correlation-Id", bool(h.get("X-Correlation-Id")))
    check("backend received the verified client id", isinstance(body, dict) and body.get("client") == a["clientId"])
    check("API key is stripped before forwarding", isinstance(body, dict) and body.get("sawApiKey") is False)
    s, _, body = http("GET", GATEWAY + "/verify/x", headers={**key, "X-Engine-Client": "cl_admin"})
    check("spoofed X-Engine-Client is overwritten", isinstance(body, dict) and body.get("client") == a["clientId"])
    servers = set()
    for _ in range(60):
        _, _, body = http("GET", GATEWAY + "/verify/x", headers=key)
        if isinstance(body, dict):
            servers.add(body.get("server"))
    check("load is spread across backends", len(servers) >= 2, ", ".join(sorted(map(str, servers))))


def client_controls(clients: dict) -> dict:
    section("Quotas, suspension, key rotation")
    a = clients["verify-a"]
    key = {"X-Api-Key": a["apiKey"]}
    admin("PATCH", f"/admin/clients/{a['clientId']}", {"quotaRps": 2})
    codes, retry = [], None
    for _ in range(25):
        s, h, _ = http("GET", GATEWAY + "/verify/x", headers=key)
        codes.append(s)
        retry = retry or (h.get("Retry-After") if s == 429 else None)
    check("plan quota enforced -> 429", 429 in codes, f"{codes.count(429)} of 25 limited")
    check("429 carries Retry-After", retry is not None)
    admin("PATCH", f"/admin/clients/{a['clientId']}", {"quotaRps": 0})
    check("removing the quota restores service", http("GET", GATEWAY + "/verify/x", headers=key)[0] == 200)

    admin("PATCH", f"/admin/clients/{a['clientId']}", {"suspended": True})
    check("suspended client -> 403", http("GET", GATEWAY + "/verify/x", headers=key)[0] == 403)
    admin("PATCH", f"/admin/clients/{a['clientId']}", {"suspended": False})
    check("unsuspended client -> 200", http("GET", GATEWAY + "/verify/x", headers=key)[0] == 200)

    _, _, body = admin("POST", f"/admin/clients/{a['clientId']}/rotate-key")
    new_key = body["apiKey"]
    check("old key rejected after rotation", http("GET", GATEWAY + "/verify/x", headers=key)[0] == 401)
    check("new key accepted after rotation", http("GET", GATEWAY + "/verify/x", headers={"X-Api-Key": new_key})[0] == 200)
    clients["verify-a"]["apiKey"] = new_key
    return clients


def persistence(clients: dict) -> None:
    section("Persistence across a gateway restart (PostgreSQL)")
    subprocess.run(["docker", "compose", "restart", "gateway"], cwd=ROOT, capture_output=True, check=False)
    key = {"X-Api-Key": clients["verify-a"]["apiKey"]}
    back = wait_for(lambda: http("GET", GATEWAY + "/verify/x", headers=key)[0] == 200, 120, 2)
    check("gateway restarted and serves again with the same key", back)
    _, _, routes = admin("GET", "/admin/routes")
    route = next((r for r in routes or [] if r["routeId"] == "verify"), None)
    check("route and its backends survived the restart",
          route is not None and len(route.get("backends", [])) == 3)


def backend_ejection(clients: dict) -> None:
    section("Backend failure: ejection and re-admission")
    runner = LoadRunner(GATEWAY, clients["verify-a"]["apiKey"], "/verify/x", workers=32)
    runner.rate = 60
    time.sleep(3)
    sim(2, down="true")
    ejected = wait_for(lambda: backend_states().get("backend-3:9000") in ("EJECTED", "DEGRADED"), 30)
    check("dead backend-3 is ejected", ejected, str(backend_states()))
    with runner.lock:
        runner.counts = {k: 0 for k in runner.counts}
    time.sleep(8)
    with runner.lock:
        c = dict(runner.counts)
    check("traffic keeps flowing on the remaining backends", c["ok"] > 0 and c["error"] <= 0.02 * max(1, sum(c.values())),
          f"ok {c['ok']}, errors {c['error']}")
    sim(2, down="false")
    back = wait_for(lambda: backend_states().get("backend-3:9000") == "HEALTHY", 45)
    check("backend-3 re-admitted after recovery", back, str(backend_states()))
    runner.stop()


def overload(clients: dict) -> None:
    section("Overload: adaptive admission and fair sharing")
    heavy = LoadRunner(GATEWAY, clients["verify-b"]["apiKey"], "/verify/x", workers=96)
    light = LoadRunner(GATEWAY, clients["verify-a"]["apiKey"], "/verify/x", workers=32)
    heavy.rate, light.rate = 150, 5
    time.sleep(10)
    for i in range(3):
        sim(i, workers=1)     # one worker slot per server: real queueing, capacity drops to ~50 req/s
    time.sleep(15)
    for r in (heavy, light):
        with r.lock:
            r.counts = {k: 0 for k in r.counts}
    time.sleep(20)     # ~100 light-client requests: enough to judge its share at this small scale
    a = route_telemetry().get("admission", {})
    with heavy.lock, light.lock:
        h, l = dict(heavy.counts), dict(light.counts)
    check("limit drops to the reduced capacity", 0 < float(a.get("limitRps", 0)) < 250, f"limit {a.get('limitRps', 0):.0f} req/s")
    check("excess traffic is shed (503) instead of queued", h["shed"] > 0, f"heavy: ok {h['ok']}, shed {h['shed']}")
    check("upstream errors stay low under overload", h["error"] + l["error"] <= 0.02 * max(1, sum(h.values()) + sum(l.values())),
          f"errors {h['error'] + l['error']}")
    light_ok = l["ok"] / max(1, sum(l.values()))
    check("light client keeps (almost) all of its traffic", light_ok >= 0.9, f"{light_ok:.0%} of its requests served")
    p50 = float(a.get("p50Millis") or 0)
    check("median latency stays low while overloaded", 0 < p50 < 500, f"p50 {p50:.0f} ms")
    restore_sims()
    heavy.stop()
    light.stop()


def circuit_breaker(clients: dict) -> None:
    section("Circuit breaker")
    key = {"X-Api-Key": clients["verify-a"]["apiKey"]}
    # Start from a route that is serving normally again after the overload test.
    wait_for(lambda: http("GET", GATEWAY + "/verify/x", headers=key)[0] == 200, 60)
    for i in range(3):
        sim(i, errorRate=1)
    # After the overload test the route's limit may be low, so most requests are turned away by
    # the limiter; keep sending (for up to 30 s) until enough failures reach the circuit breaker.
    saw_open = False
    deadline = time.time() + 30
    while time.time() < deadline:
        s, _, body = http("GET", GATEWAY + "/verify/x", headers=key)
        if s == 503 and isinstance(body, dict) and "circuit" in json.dumps(body):
            saw_open = True
            break
        time.sleep(0.05)
    check("circuit opens when every backend fails", saw_open)
    restore_sims()
    closed = wait_for(lambda: http("GET", GATEWAY + "/verify/x", headers=key)[0] == 200
                      and route_telemetry().get("circuit", {}).get("state") == "CLOSED", 60)
    check("circuit closes again after the backends recover", closed)


def dashboard_queries() -> None:
    section("Every dashboard query returns data from Prometheus")
    board = json.loads((ROOT / "ui/src/dashboard.json").read_text(encoding="utf-8"))

    def exprs(node):
        if isinstance(node, dict):
            for k, v in node.items():
                if k == "expr":
                    yield v
                else:
                    yield from exprs(v)
        elif isinstance(node, list):
            for v in node:
                yield from exprs(v)

    panels = [p for page in board["pages"].values() for p in page["panels"]] + board["liveStats"]
    empty, total = [], 0
    for p in panels:
        for expr in exprs(p):
            total += 1
            if not prom(expr):
                empty.append(p.get("title", "?"))
    # Panels about rare events legitimately stay empty in a healthy run.
    check(f"{total - len(empty)} of {total} queries return series", len(empty) <= 3,
          "empty: " + ", ".join(empty) if empty else "")
    for name in ("engine_admission_limit_rps", "engine_client_share_rps", "engine_circuit_opened",
                 "engine_backend_state", "engine_requests_total"):
        check(f"metric {name} present", bool(prom(name)))
    opened = prom('max(engine_circuit_opened{route="verify"})')
    check("Prometheus recorded the circuit opening", bool(opened) and float(opened[0]["value"][1]) >= 1)
    shed = prom('max_over_time(engine_admission_shed_rps{route="verify"}[10m])')
    check("Prometheus recorded the load shedding", bool(shed) and float(shed[0]["value"][1]) > 0)


def ml_and_demo() -> None:
    section("ML service, server reports and live demo traffic")
    ready = prom("ml_model_ready")
    check("trust model (Isolation Forest) is trained", bool(ready) and float(ready[0]["value"][1]) == 1)
    cap = prom("ml_capacity_rps")
    check("capacity measured from the servers' CPU cost", bool(cap) and float(cap[0]["value"][1]) > 20,
          f"{float(cap[0]['value'][1]):.0f} req/s" if cap else "")
    check("demand forecast published", bool(prom('ml_forecast_rps{horizon="30s"}')))
    trust = prom('ml_client_trust{name=~"web-app|mobile-app|partner-api"}')
    check("normal demo clients are trusted", len(trust) == 3 and min(float(t["value"][1]) for t in trust) > 0.5,
          ", ".join(f"{t['metric']['name']} {float(t['value'][1]):.2f}" for t in trust))
    cpu = prom("app_cpu_utilisation")
    check("all four servers report their own CPU", len(cpu) == 4)
    score = prom('engine_backend_health_score{route="shop"}')
    check("gateway computes a health score per server", len(score) >= 3 and all(0 <= float(x["value"][1]) <= 100
                                                                                for x in score))
    _, _, body = http("GET", GATEWAY + "/admin/telemetry", headers={"X-Admin-Key": ADMIN_KEY})
    shop = next((r for r in (body or {}).get("routes", []) if r["routeId"] == "shop"), {})
    reported = {b["label"]: b.get("cpu") for b in shop.get("backends", [])}
    own = {x["metric"]["server"].replace("server-", "backend-") + ":9000": float(x["value"][1]) for x in cpu}
    check("gateway's view of each server matches the server's own report",
          reported and all(k in own and abs(v - own[k]) < 0.35 for k, v in reported.items() if v is not None),
          str({k: (round(v, 2) if v is not None else None, round(own.get(k, -1), 2)) for k, v in reported.items()}))
    status, _, state = http("GET", UI + "/api/ctl/state")
    check("load test page reaches the traffic service", status == 200 and isinstance(state, dict))
    results = []
    for _ in range(3):
        status, _, sent = http("GET", UI + "/api/ctl/send?client=web-app&n=1")
        results += (sent or {}).get("results", []) if status == 200 else []
    check("requests sent by hand are answered, each by a named server",
          len(results) == 3 and all(r["result"] == "ok" and r["server"].startswith("server-") for r in results),
          ", ".join(f"{r['status']} {r['server']} {r['ms']} ms" for r in results))
    status, _, feed = http("GET", UI + "/api/ctl/recent?after=0")
    ids = {r["id"] for r in feed} if status == 200 and isinstance(feed, list) else set()
    check("they appear on the Requests page feed", all(r["id"] in ids for r in results))
    # The tests above disturb the same servers (restart, failures, overload); give the demo route
    # up to a minute to settle back before judging it.
    def served() -> float:
        r = prom('sum(rate(traffic_requests_total{client!="scraper-bot", result="ok"}[20s]))')
        return float(r[0]["value"][1]) if r else 0.0
    wait_for(lambda: served() > 15, 60, 3)
    check("demo users are being served through the gateway", served() > 15, f"{served():.1f} of 18 req/s served")
    status, _, rows = http("GET", UI + "/api/decisions")
    check("AI decisions are logged in PostgreSQL and shown on the dashboard",
          status == 200 and isinstance(rows, list) and len(rows) >= 1, f"{len(rows or [])} rows")


def alerting() -> None:
    section("Email alerts")
    _, _, body = http("GET", PROMETHEUS + "/api/v1/rules")
    demo = [r for g in (body or {}).get("data", {}).get("groups", []) if g["name"] == "engine-demo" for r in g["rules"]]
    check("five email alert rules loaded and evaluating", len(demo) == 5 and all(r.get("health") == "ok" for r in demo),
          ", ".join(r["name"] for r in demo))
    _, _, body = http("GET", PROMETHEUS + "/api/v1/alertmanagers")
    active = (body or {}).get("data", {}).get("activeAlertmanagers", [])
    check("Prometheus sends alerts to Alertmanager", len(active) == 1)
    status, _, body = http("GET", ALERTMANAGER + "/api/v2/status")
    config = (body or {}).get("config", {}).get("original", "") if status == 200 else ""
    check("Alertmanager emails the team", "engine-team" in config and "__" not in config)
    status, _, _ = http("GET", "http://localhost:8025/api/v1/messages")
    check("alert inbox (Mailpit) reachable", status == 200)


def start_demo_traffic() -> bool:
    """The demo starts with no traffic; the ML checks need some. Returns True if it was started here."""
    _, _, state = http("GET", UI + "/api/ctl/state")
    if isinstance(state, dict) and sum(state.get("base", {}).values()) > 0:
        return False
    http("GET", UI + "/api/ctl/act/normal")
    return True


def main() -> None:
    started = False
    try:
        stack_is_up()
        started = start_demo_traffic()
        admin_api_security()
        clients = setup_route_and_clients()
        proxying(clients)
        clients = client_controls(clients)
        persistence(clients)
        backend_ejection(clients)
        overload(clients)
        circuit_breaker(clients)
        time.sleep(5)
        dashboard_queries()
        ml_and_demo()
        alerting()
    finally:
        restore_sims()
        if started:
            http("GET", UI + "/api/ctl/act/stop")
    failed = [r for r in results if not r[1]]
    print(f"\n{len(results) - len(failed)} passed, {len(failed)} failed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
