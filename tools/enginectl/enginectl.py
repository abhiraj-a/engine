#!/usr/bin/env python3
"""
enginectl - command-line and terminal dashboard for the Engine gateway.

    enginectl top                       live dashboard (Ctrl+C to exit)
    enginectl routes | clients          list
    enginectl route add ID --uri URL --path "/api/**" [--mode ADAPTIVE_FAIR] [--max-rps N] [--lb PEAK_EWMA]
    enginectl route set ID [--mode M] [--max-rps N] [--lb S]
    enginectl route rm ID
    enginectl backend add ROUTE URL [--weight W] | backend rm ROUTE INSTANCE_ID
    enginectl client add NAME [--weight W] [--quota RPS] | client set ID ... | client rotate ID | client rm ID
    enginectl load --key KEY --rps 100 --duration 60 [--path /api/x]
    enginectl sim URL [--workers N] [--service-ms MS] [--error-rate P] [--down true|false]
    enginectl demo setup [--backends URL,URL] [--control URL,URL]   create a demo route and clients
    enginectl demo run                          scripted overload story (watch `top` or the dashboard)
    enginectl demo live                         you control it: flood, break servers, protection on/off

Environment: ENGINE_URL (default http://localhost:8080), ENGINE_ADMIN_KEY.
Requires Python 3.10+ and `rich`.
"""
from __future__ import annotations

import argparse
import http.client
import json
import math
import os
import queue
import random
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

try:
    from rich import box
    from rich.console import Console, Group
    from rich.layout import Layout
    from rich.live import Live
    from rich.panel import Panel
    from rich.table import Table
    from rich.text import Text
except ImportError:  # pragma: no cover
    sys.exit("enginectl needs the 'rich' package: pip install rich")

console = Console()
STATE_FILE = Path.home() / ".enginectl-demo.json"

STATE_STYLE = {"HEALTHY": "green", "DEGRADED": "yellow", "EJECTED": "red",
               "CLOSED": "green", "HALF_OPEN": "yellow", "OPEN": "red"}
REASON_HELP = {
    "WARMUP": "collecting samples", "HOLD": "stable", "SLOW_START": "slow start (x1.5)",
    "RECOVERY": "fast recovery (x1.25)", "PLATEAU": "near last capacity", "INCREASE": "probing for capacity",
    "LATENCY": "queueing detected, cut", "ERRORS": "upstream errors, cut", "FIXED": "fixed limit",
}
SPARK = "▁▂▃▄▅▆▇█"


# ------------------------------------------------------------------------- http

class Api:
    def __init__(self, base: str, key: str | None):
        self.base = base.rstrip("/")
        self.key = key

    def call(self, method: str, path: str, body: dict | None = None):
        data = json.dumps(body).encode() if body is not None else None
        headers = {"Content-Type": "application/json"}
        if self.key:
            headers["X-Admin-Key"] = self.key
        req = urllib.request.Request(self.base + path, data=data, method=method, headers=headers)
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                raw = r.read()
                return json.loads(raw) if raw else None
        except urllib.error.HTTPError as e:
            detail = e.read().decode(errors="replace")
            try:
                detail = json.loads(detail).get("message", detail)
            except ValueError:
                pass
            raise SystemExit(f"{method} {path} failed ({e.code}): {detail}")
        except urllib.error.URLError as e:
            raise SystemExit(f"cannot reach the gateway at {self.base}: {e.reason}")


def api_from(args) -> Api:
    key = args.admin_key or os.environ.get("ENGINE_ADMIN_KEY")
    if not key:
        raise SystemExit("set ENGINE_ADMIN_KEY or pass --admin-key")
    return Api(args.url or os.environ.get("ENGINE_URL", "http://localhost:8080"), key)


# ------------------------------------------------------------------------- formatting

def num(v, default: float = float("nan")) -> float:
    """Telemetry numbers may arrive as null or as the string "NaN"."""
    try:
        return float(v)
    except (TypeError, ValueError):
        return default


def fmt(v, digits=0, unit="") -> str:
    v = num(v)
    if math.isnan(v):
        return "–"
    return f"{v:,.{digits}f}{unit}"


def sparkline(values: list[float], width: int = 40, top: float | None = None) -> str:
    values = values[-width:]
    if not values:
        return ""
    hi = top if top else max(values) or 1.0
    return "".join(SPARK[min(len(SPARK) - 1, max(0, int(v / hi * (len(SPARK) - 1) + 0.5)))] for v in values)


def bar(value: float, total: float, width: int = 18, style: str = "cyan") -> Text:
    frac = 0 if total <= 0 else max(0.0, min(1.0, value / total))
    full = int(frac * width)
    t = Text("█" * full, style=style)
    t.append("░" * (width - full), style="grey35")
    return t


def state_text(state: str) -> Text:
    return Text(state.replace("_", "-").lower(), style=STATE_STYLE.get(state, "white"))


# ------------------------------------------------------------------------- top

_names: dict[str, str] = {}
_names_at = 0.0


def client_names(api: Api) -> dict[str, str]:
    """clientId -> name, refreshed every 10 s."""
    global _names, _names_at
    if time.time() - _names_at > 10:
        _names = {c["clientId"]: c["name"] for c in api.call("GET", "/admin/clients")}
        _names_at = time.time()
    return _names


def render(api: Api, route_filter: str | None) -> Group | Panel:
    snap = api.call("GET", "/admin/telemetry")
    names = client_names(api)
    routes = [r for r in snap["routes"] if not route_filter or r["routeId"] == route_filter]
    header = Text()
    header.append(" ENGINE GATEWAY ", style="bold black on cyan")
    header.append(f"  {api.base}   uptime {snap['uptimeSeconds'] // 60}m{snap['uptimeSeconds'] % 60:02d}s"
                  f"   routes {len(snap['routes'])}   {time.strftime('%H:%M:%S')}", style="grey70")
    if not routes:
        return Group(header, Panel("No routes yet. Try: enginectl demo setup", border_style="grey50"))
    blocks = [header]
    for r in routes:
        detail = api.call("GET", f"/admin/telemetry/{urllib.parse.quote(r['routeId'])}")
        blocks.append(route_panel(detail, names))
    return Group(*blocks)


def route_panel(r: dict, names: dict[str, str] | None = None) -> Panel:
    a = r.get("admission") or {}
    hist = r.get("history") or []
    limit = a.get("limitRps", 0) or 0

    # --- admission summary
    summary = Table.grid(padding=(0, 2))
    summary.add_column(style="grey70", justify="right")
    summary.add_column()
    summary.add_column(style="grey70", justify="right")
    summary.add_column()
    mode = a.get("mode", "–")
    reason = a.get("reason", "")
    summary.add_row("mode", Text(mode, style="bold"), "decision", Text(REASON_HELP.get(reason, reason), style="cyan"))
    summary.add_row("limit", Text(fmt(limit, 0, " req/s"), style="bold cyan"),
                    "estimate", fmt(a.get("shadowLimitRps"), 0, " req/s"))
    summary.add_row("offered", fmt(a.get("offeredRps"), 0, " req/s"), "admitted", fmt(a.get("admittedRps"), 0, " req/s"))
    shed = a.get("shedRps", 0) or 0
    summary.add_row("shed", Text(fmt(shed, 0, " req/s"), style="yellow" if shed > 0 else "green"),
                    "errors", Text(fmt((a.get("errorRate") or 0) * 100, 1, "%"),
                                   style="red" if (a.get("errorRate") or 0) > 0.05 else "green"))
    summary.add_row("p50 / p99", f"{fmt(a.get('p50Millis'))} / {fmt(a.get('p99Millis'))} ms",
                    "baseline", fmt(a.get("baselineMillis"), 0, " ms"))
    g = num(a.get("gradient"), 1.0)
    summary.add_row("gradient", Text(f"{g:.2f}", style="green" if g >= 1 else "yellow"),
                    "fairness", Text(f"{num(a.get('fairness'), 1):.3f}",
                                     style="green" if num(a.get("fairness"), 1) >= 0.95 else "yellow"))
    circuit = r.get("circuit", {})
    summary.add_row("circuit", state_text(circuit.get("state", "CLOSED")),
                    "lb", r.get("lbStrategy", "–"))

    # --- history sparklines (shared scale for limit / admitted / offered)
    top = max([max(num(h["limit"], 0), num(h["offered"], 0), num(h["admitted"], 0)) for h in hist] + [1])
    spark = Table.grid(padding=(0, 1))
    spark.add_column(style="grey70", justify="right")
    spark.add_column()
    spark.add_row("limit", Text(sparkline([num(h["limit"], 0) for h in hist], 48, top), style="cyan"))
    spark.add_row("offered", Text(sparkline([num(h["offered"], 0) for h in hist], 48, top), style="grey62"))
    spark.add_row("admitted", Text(sparkline([num(h["admitted"], 0) for h in hist], 48, top), style="green"))
    p50 = [p if not math.isnan(p) else 0.0 for p in (num(h["p50"]) for h in hist)]
    spark.add_row("p50", Text(sparkline(p50, 48), style="magenta"))
    spark.add_row("", Text(f"last {len(hist)} s, peak {top:,.0f} req/s", style="grey50"))

    # --- clients
    clients = Table(box=box.SIMPLE_HEAD, expand=True, header_style="grey70")
    for col, just in (("client", "left"), ("weight", "right"), ("demand", "right"), ("share", "right"),
                      ("admitted", "right"), ("shed", "right"), ("share of limit", "left")):
        clients.add_column(col, justify=just)
    for c in sorted(a.get("clients", []), key=lambda c: -c["demandRps"])[:12]:
        clients.add_row((names or {}).get(c["clientId"], c["clientId"]), f"{c['weight']:g}", fmt(c["demandRps"]), fmt(c["shareRps"]),
                        fmt(c["admittedRps"]), Text(fmt(c["shedRps"]), style="yellow" if c["shedRps"] > 0.5 else ""),
                        bar(c["shareRps"], limit))

    # --- backends
    backends = Table(box=box.SIMPLE_HEAD, expand=True, header_style="grey70")
    for col, just in (("backend", "left"), ("state", "left"), ("in-flight", "right"), ("latency", "right"),
                      ("requests", "right"), ("failures", "right")):
        backends.add_column(col, justify=just)
    for b in r.get("backends", []):
        backends.add_row(b["label"], state_text(b["state"]), str(b["inflight"]),
                         fmt(b["latencyEwmaMillis"], 0, " ms"), f"{b['requests']:,}", f"{b['failures']:,}")
    if not r.get("backends"):
        backends.add_row(Text("route URI only (no backend pool)", style="grey50"), "", "", "", "", "")

    upper = Table.grid(expand=True)
    upper.add_column(ratio=1)
    upper.add_column(ratio=1)
    upper.add_row(summary, spark)
    return Panel(Group(upper, Text(""), clients, backends),
                 title=f"[bold]{r['routeId']}[/]  [grey50]{r['uri']}[/]", border_style="cyan", title_align="left")


def cmd_top(args) -> None:
    api = api_from(args)
    with Live(render(api, args.route), console=console, screen=True, refresh_per_second=4) as live:
        try:
            while True:
                time.sleep(args.interval)
                live.update(render(api, args.route))
        except KeyboardInterrupt:
            pass


# ------------------------------------------------------------------------- admin commands

def cmd_routes(args) -> None:
    rows = api_from(args).call("GET", "/admin/routes")
    t = Table(box=box.SIMPLE_HEAD, header_style="grey70")
    for c in ("route", "uri", "predicates", "mode", "max rps", "lb", "backends"):
        t.add_column(c)
    for r in rows:
        t.add_row(r["routeId"], r["uri"], ", ".join(map(str, r.get("predicates") or [])),
                  r.get("admissionMode") or "default", fmt(r.get("maxRps")), r.get("lbStrategy") or "",
                  str(len(r.get("backends", []))))
    console.print(t)


def cmd_route(args) -> None:
    api = api_from(args)
    if args.action == "add":
        body = {"routeId": args.id, "uri": args.uri, "predicates": [f"Path={p}" for p in args.path]}
        if args.strip:
            body["filters"] = [f"StripPrefix={args.strip}"]
        for k, v in (("admissionMode", args.mode), ("maxRps", args.max_rps), ("lbStrategy", args.lb)):
            if v is not None:
                body[k] = v
        api.call("POST", "/admin/routes", body)
        console.print(f"[green]route {args.id} created[/]")
    elif args.action == "set":
        body = {k: v for k, v in (("admissionMode", args.mode), ("maxRps", args.max_rps), ("lbStrategy", args.lb))
                if v is not None}
        api.call("PATCH", f"/admin/routes/{args.id}", body)
        console.print(f"[green]route {args.id} updated[/]")
    elif args.action == "rm":
        api.call("DELETE", f"/admin/routes/{args.id}")
        console.print(f"[green]route {args.id} deleted[/]")


def cmd_backend(args) -> None:
    api = api_from(args)
    if args.action == "add":
        b = api.call("POST", f"/admin/routes/{args.route}/backends", {"url": args.target, "weight": args.weight})
        console.print(f"[green]backend {b['id']} added[/]")
    else:
        api.call("DELETE", f"/admin/routes/{args.route}/backends/{args.target}")
        console.print("[green]backend removed[/]")


def cmd_clients(args) -> None:
    rows = api_from(args).call("GET", "/admin/clients")
    t = Table(box=box.SIMPLE_HEAD, header_style="grey70")
    for c in ("client", "name", "weight", "quota rps", "key", "status"):
        t.add_column(c)
    for c in rows:
        t.add_row(c["clientId"], c["name"], f"{c['weight']:g}", fmt(c.get("quotaRps")),
                  (c.get("keyPrefix") or "") + "…", Text("suspended", style="red") if c["suspended"] else Text("active", style="green"))
    console.print(t)


def cmd_client(args) -> None:
    api = api_from(args)
    if args.action == "add":
        body = {"name": args.target, "weight": args.weight}
        if args.quota:
            body["quotaRps"] = args.quota
        c = api.call("POST", "/admin/clients", body)
        console.print(f"[green]client {c['clientId']} created[/]")
        console.print(f"API key (shown once): [bold]{c['apiKey']}[/]")
    elif args.action == "set":
        body = {k: v for k, v in (("weight", args.weight), ("quotaRps", args.quota), ("suspended", args.suspended))
                if v is not None}
        api.call("PATCH", f"/admin/clients/{args.target}", body)
        console.print("[green]client updated[/]")
    elif args.action == "rotate":
        c = api.call("POST", f"/admin/clients/{args.target}/rotate-key")
        console.print(f"new API key (shown once): [bold]{c['apiKey']}[/]")
    elif args.action == "rm":
        api.call("DELETE", f"/admin/clients/{args.target}")
        console.print("[green]client deleted[/]")


# ------------------------------------------------------------------------- traffic

class LoadRunner:
    """Open-loop Poisson traffic from one client over persistent connections."""

    def __init__(self, base: str, key: str, path: str, workers: int = 64):
        self.url = urllib.parse.urlparse(base)
        self.key, self.path = key, path
        self.rate = 0.0
        self.jobs: queue.Queue = queue.Queue()
        self.stop_flag = threading.Event()
        self.counts = {"ok": 0, "shed": 0, "quota": 0, "circuit": 0, "error": 0}
        self.latencies: list[float] = []   # seconds, successful requests since the last take()
        self.scheduled = 0                 # requests that were due to be sent since the last take()
        self.lock = threading.Lock()
        self.threads = [threading.Thread(target=self._worker, daemon=True) for _ in range(workers)]
        for t in self.threads:
            t.start()
        threading.Thread(target=self._scheduler, daemon=True).start()

    def _conn(self):
        cls = http.client.HTTPSConnection if self.url.scheme == "https" else http.client.HTTPConnection
        return cls(self.url.hostname, self.url.port or (443 if self.url.scheme == "https" else 80), timeout=10)

    def _scheduler(self) -> None:
        t = time.monotonic()
        while not self.stop_flag.is_set():
            if self.rate <= 0:
                time.sleep(0.05)
                t = time.monotonic()
                continue
            t += random.expovariate(self.rate)
            delay = t - time.monotonic()
            if delay > 0:
                time.sleep(delay)
            with self.lock:
                self.scheduled += 1
            if self.jobs.qsize() < 5000:
                self.jobs.put(t)   # the time the request was due: latency includes any wait to be sent
            else:
                with self.lock:
                    self.counts["error"] += 1   # could not even be sent: counts as failed

    def _worker(self) -> None:
        conn = self._conn()
        while not self.stop_flag.is_set():
            try:
                due = self.jobs.get(timeout=0.2)
            except queue.Empty:
                continue
            try:
                conn.request("GET", self.path, headers={"X-Api-Key": self.key})
                resp = conn.getresponse()
                body = resp.read()
                if resp.status < 300:
                    kind = "ok"
                elif resp.status == 429:
                    kind = "quota"
                elif resp.status == 503 and b'"error":"overloaded"' in body:
                    kind = "shed"        # turned away on purpose by admission control
                elif resp.status == 503 and b'"error":"circuit_open"' in body:
                    kind = "circuit"     # fast-failed while the upstream is failing
                else:
                    kind = "error"
            except Exception:
                kind = "error"           # includes client timeouts
                conn.close()
                conn = self._conn()
            elapsed = time.monotonic() - due
            with self.lock:
                self.counts[kind] += 1
                if kind == "ok" and len(self.latencies) < 50000:
                    self.latencies.append(elapsed)

    def take(self) -> tuple[dict, list[float], int]:
        """Returns and resets the counts, latencies and number of due requests since the last call."""
        with self.lock:
            counts, lat, due = self.counts, self.latencies, self.scheduled
            self.counts = {k: 0 for k in counts}
            self.latencies = []
            self.scheduled = 0
        return counts, lat, due

    def stop(self) -> None:
        self.stop_flag.set()


def cmd_load(args) -> None:
    base = args.url or os.environ.get("ENGINE_URL", "http://localhost:8080")
    runner = LoadRunner(base, args.key, args.path)
    runner.rate = args.rps
    end = time.time() + args.duration
    try:
        while time.time() < end:
            time.sleep(1)
            with runner.lock:
                c = dict(runner.counts)
                runner.counts = {k: 0 for k in c}
            console.print(f"ok {c['ok']:>5}/s   shed {c['shed']:>5}/s   quota {c['quota']:>4}/s   error {c['error']:>4}/s")
    except KeyboardInterrupt:
        pass
    runner.stop()


def sim_control(url: str, **params) -> dict:
    q = urllib.parse.urlencode({k: v for k, v in params.items() if v is not None})
    with urllib.request.urlopen(f"{url.rstrip('/')}/_control?{q}", timeout=5) as r:
        return json.loads(r.read())


def cmd_sim(args) -> None:
    s = sim_control(args.target, workers=args.workers, serviceMs=args.service_ms, errorRate=args.error_rate,
                    down=args.down)
    console.print(s)


# ------------------------------------------------------------------------- demo

LIVE_HELP = """
  1  normal traffic           (3 clients, ~200 req/s in total)
  2  one client floods        (batch-job sends 600 req/s extra)
  3  servers lose capacity    (each server keeps 5 of 10 workers: half the capacity)
  4  servers back to full
  5  protection OFF           (gateway forwards everything, like a normal proxy)
  6  protection ON            (adaptive limit + fair sharing)
  q  quit (restores everything)
"""


def demo_live(api: Api, state: dict) -> None:
    keys, backends = state["keys"], state["backends"]
    # Enough connections that slow responses never hold traffic back (open loop).
    runners = {n: LoadRunner(api.base, k, "/demo/items", workers=400 if n == "batch-job" else 160)
               for n, k in keys.items()}
    normal = {"web-app": 80, "mobile-app": 60, "partner": 60}
    status = {"traffic": "normal", "servers": "full capacity", "protection": "ON"}

    def set_rates(flood: bool) -> None:
        for n, r in runners.items():
            r.rate = normal.get(n, 0) + (600 if flood and n == "batch-job" else 0)

    def set_mode(mode: str) -> None:
        api.call("PATCH", "/admin/routes/demo", {"admissionMode": mode})

    commands = queue.Queue()

    def reader() -> None:
        while True:
            try:
                commands.put(input().strip().lower())
            except EOFError:
                commands.put("q")
                return

    set_mode("ADAPTIVE_FAIR")
    set_rates(False)
    threading.Thread(target=reader, daemon=True).start()
    console.print(LIVE_HELP)
    console.print("[grey50]Type a number and press Enter. Watch the dashboard or `enginectl top` alongside.[/]\n")
    last = time.time()
    try:
        while True:
            try:
                cmd = commands.get(timeout=0.2)
            except queue.Empty:
                cmd = None
            if cmd == "q":
                break
            if cmd == "1":
                set_rates(False); status["traffic"] = "normal"
            elif cmd == "2":
                set_rates(True); status["traffic"] = "batch-job flooding"
            elif cmd == "3":
                for b in backends:
                    sim_control(b, workers=5)
                status["servers"] = "LOST HALF THEIR CAPACITY"
            elif cmd == "4":
                for b in backends:
                    sim_control(b, workers=10)
                status["servers"] = "full capacity"
            elif cmd == "5":
                set_mode("OFF"); status["protection"] = "OFF"
            elif cmd == "6":
                set_mode("ADAPTIVE_FAIR"); status["protection"] = "ON"
            elif cmd:
                console.print(LIVE_HELP)
            if cmd in {"1", "2", "3", "4", "5", "6"}:
                console.rule(f"[bold]traffic: {status['traffic']}   servers: {status['servers']}   "
                             f"protection: {status['protection']}")
            if time.time() - last >= 2:
                elapsed, last = time.time() - last, time.time()
                total = {"ok": 0, "shed": 0, "quota": 0, "circuit": 0, "error": 0}
                lat: list[float] = []
                per_client = []
                for n, r in runners.items():
                    c, l, due = r.take()
                    for k in total:
                        total[k] += c[k]
                    lat += l
                    if due or c["ok"]:
                        per_client.append(f"{n} {c['ok'] / elapsed:.0f}/{due / elapsed:.0f}")
                lat.sort()
                p50 = lat[len(lat) // 2] * 1000 if lat else float("nan")
                failed = total["error"] + total["circuit"]
                console.print(
                    f"served [green]{total['ok'] / elapsed:4.0f}/s[/]  "
                    f"turned away [yellow]{total['shed'] / elapsed:4.0f}/s[/]  "
                    f"failed/timed out [red]{failed / elapsed:4.0f}/s[/]  "
                    f"wait [cyan]{fmt(p50)} ms[/]   "
                    f"[grey62]got/asked: {'  '.join(per_client)}[/]")
    except KeyboardInterrupt:
        pass
    finally:
        for r in runners.values():
            r.stop()
        for b in backends:
            try:
                sim_control(b, workers=10)
            except Exception:
                pass
        try:
            set_mode("ADAPTIVE_FAIR")
        except SystemExit:
            pass
    console.print("[green]live demo stopped; servers restored and protection back ON[/]")


def cmd_demo(args) -> None:
    api = api_from(args)
    if args.action == "setup":
        backends = args.backends.split(",")
        existing = {r["routeId"] for r in api.call("GET", "/admin/routes")}
        if "demo" in existing:
            api.call("DELETE", "/admin/routes/demo")
        api.call("POST", "/admin/routes", {"routeId": "demo", "uri": backends[0], "predicates": ["Path=/demo/**"],
                                           "admissionMode": "ADAPTIVE_FAIR", "lbStrategy": "PEAK_EWMA"})
        for b in backends:
            api.call("POST", "/admin/routes/demo/backends", {"url": b})
        keys = {}
        for name, weight in (("web-app", 1), ("mobile-app", 1), ("partner", 3), ("batch-job", 1)):
            keys[name] = api.call("POST", "/admin/clients", {"name": name, "weight": weight})["apiKey"]
        control = args.control.split(",") if args.control else backends
        if len(control) != len(backends):
            raise SystemExit("--control needs one URL per backend")
        STATE_FILE.write_text(json.dumps({"url": api.base, "backends": control, "keys": keys}))
        console.print(f"[green]demo route 'demo' with {len(backends)} backend(s) and 4 clients created[/]")
        console.print(f"keys saved to {STATE_FILE}")
        return

    if not STATE_FILE.exists():
        raise SystemExit("run `enginectl demo setup` first")
    state = json.loads(STATE_FILE.read_text())
    if args.action == "live":
        demo_live(api, state)
        return
    keys, backends = state["keys"], state["backends"]
    runners = {n: LoadRunner(api.base, k, "/demo/items") for n, k in keys.items()}

    def phase(title: str, seconds: int, rates: dict, action=None) -> None:
        console.rule(f"[bold cyan]{title}")
        if action:
            action()
        for n, r in runners.items():
            r.rate = rates.get(n, 0)
        for _ in range(seconds):
            time.sleep(1)
            line = "   ".join(f"{n} {sum(r.counts.values())}" for n, r in runners.items())
            for r in runners.values():
                with r.lock:
                    r.counts = {k: 0 for k in r.counts}
            console.print(f"[grey50]{line}[/]")

    base_rates = {"web-app": 80, "mobile-app": 60, "partner": 60}
    try:
        phase("1. Normal traffic: three clients well within capacity", 25, base_rates)
        phase("2. A batch job floods the API at 600 req/s: fair shares protect the others", 40,
              {**base_rates, "batch-job": 600})
        phase("3. Upstream capacity collapses: the limit follows it, latency stays low", 40,
              {**base_rates, "batch-job": 600},
              action=lambda: [sim_control(b, workers=3) for b in backends])
        phase("4. Capacity restored: fast recovery back to full throughput", 30,
              {**base_rates, "batch-job": 600},
              action=lambda: [sim_control(b, workers=10) for b in backends])
        phase("5. Batch job stops", 15, base_rates)
    except KeyboardInterrupt:
        pass
    finally:
        for r in runners.values():
            r.stop()
        for b in backends:
            try:
                sim_control(b, workers=10)
            except Exception:
                pass
    console.print("[green]demo finished[/]")


# ------------------------------------------------------------------------- cli

def main() -> None:
    p = argparse.ArgumentParser(prog="enginectl", description="Engine gateway control and live dashboard")
    p.add_argument("--url", help="gateway URL (default $ENGINE_URL or http://localhost:8080)")
    p.add_argument("--admin-key", help="admin key (default $ENGINE_ADMIN_KEY)")
    sub = p.add_subparsers(dest="cmd", required=True)

    s = sub.add_parser("top", help="live dashboard")
    s.add_argument("--route")
    s.add_argument("--interval", type=float, default=1.0)
    s.set_defaults(fn=cmd_top)

    sub.add_parser("routes", help="list routes").set_defaults(fn=cmd_routes)
    s = sub.add_parser("route", help="add, change or remove a route")
    s.add_argument("action", choices=["add", "set", "rm"])
    s.add_argument("id")
    s.add_argument("--uri")
    s.add_argument("--path", action="append", default=[], help="path pattern, e.g. /api/** (repeatable)")
    s.add_argument("--strip", type=int, help="StripPrefix parts")
    s.add_argument("--mode", choices=["OFF", "FIXED", "ADAPTIVE", "ADAPTIVE_FAIR"])
    s.add_argument("--max-rps", type=float)
    s.add_argument("--lb", choices=["ROUND_ROBIN", "WEIGHTED_ROUND_ROBIN", "LEAST_CONNECTIONS", "RANDOM", "PEAK_EWMA"])
    s.set_defaults(fn=cmd_route)

    s = sub.add_parser("backend", help="add or remove a backend of a route")
    s.add_argument("action", choices=["add", "rm"])
    s.add_argument("route")
    s.add_argument("target", help="backend URL (add) or instance id (rm)")
    s.add_argument("--weight", type=int, default=1)
    s.set_defaults(fn=cmd_backend)

    sub.add_parser("clients", help="list clients").set_defaults(fn=cmd_clients)
    s = sub.add_parser("client", help="add, change, rotate or remove a client")
    s.add_argument("action", choices=["add", "set", "rotate", "rm"])
    s.add_argument("target", help="name (add) or client id")
    s.add_argument("--weight", type=float)
    s.add_argument("--quota", type=float, help="plan quota in req/s (0 removes)")
    s.add_argument("--suspended", type=lambda v: v.lower() == "true")
    s.set_defaults(fn=cmd_client)

    s = sub.add_parser("load", help="generate traffic as one client")
    s.add_argument("--key", required=True)
    s.add_argument("--rps", type=float, default=50)
    s.add_argument("--duration", type=float, default=60)
    s.add_argument("--path", default="/demo/items")
    s.set_defaults(fn=cmd_load)

    s = sub.add_parser("sim", help="change a simulated backend (capacity, latency, errors, outage)")
    s.add_argument("target", help="simulator URL, e.g. http://localhost:19101")
    s.add_argument("--workers", type=int)
    s.add_argument("--service-ms", type=float)
    s.add_argument("--error-rate", type=float)
    s.add_argument("--down", choices=["true", "false"])
    s.set_defaults(fn=cmd_sim)

    s = sub.add_parser("demo", help="demo route setup and scripted overload story")
    s.add_argument("action", choices=["setup", "run", "live"])
    s.add_argument("--backends", default="http://127.0.0.1:19101,http://127.0.0.1:19102",
                   help="backend URLs as the gateway reaches them")
    s.add_argument("--control", help="the same backends as reachable from this machine, if different "
                                     "(e.g. Docker: http://localhost:9101,http://localhost:9102)")
    s.set_defaults(fn=cmd_demo)

    args = p.parse_args()
    args.fn(args)


if __name__ == "__main__":
    main()
