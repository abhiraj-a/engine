"""
Demo traffic for Engine: real HTTP clients sending requests through the gateway, controlled
from the Load test page. Nothing is sent until someone asks for it.

Clients (each with its own API key):
    web-app, mobile-app, partner-api   normal users
    scraper-bot                        the client used to simulate an attack

Each client sends at the rate set for it, evenly spaced. Every response is classified from the
user's point of view and exported on :9600/metrics:
    ok        2xx
    limited   429 / 503 from the gateway (rate limited or shed - fast, with Retry-After)
    failed    other errors (5xx from a server, 502/504 from the gateway)
    timeout   no answer within the client timeout

The last requests (time, client, status, the server that answered, response time) are kept
for the Requests page.

Control API (:8095):
    GET /state                         current rates, scenario flags, protection, events
    GET /set?client=web-app&rps=5      set one client's rate (0 stops it)
    GET /send?client=web-app&n=1       send n requests now and return what happened
    GET /recent?after=<id>             requests since <id>
    GET /act/<action>                  normal | spike | attack | calm | stop | degrade | recover |
                                       protection-on | protection-off | reset
"""
from __future__ import annotations

import asyncio
import json
import logging
import os
import random
import time
from collections import deque

import aiohttp
from aiohttp import web
from prometheus_client import CONTENT_TYPE_LATEST, Counter, Gauge, Histogram, generate_latest, start_http_server

log = logging.getLogger("traffic")

GATEWAY = os.environ.get("GATEWAY_URL", "http://gateway:8080").rstrip("/")
ADMIN_KEY = os.environ.get("ENGINE_ADMIN_KEY", "change-me-local-admin-key")
ROUTE = os.environ.get("ROUTE", "shop")
SERVERS = [s for s in os.environ.get("SERVERS", "http://backend-1:9000,http://backend-2:9000,"
                                     "http://backend-3:9000").split(",") if s]
STANDBY = os.environ.get("STANDBY_URL", "http://backend-4:9000")
DEGRADE_SERVER = os.environ.get("DEGRADE_SERVER", "http://backend-2:9000")
CONTROL_TOKEN = os.environ.get("CONTROL_TOKEN", "")   # sent to the servers' /control when set
TIMEOUT = float(os.environ.get("CLIENT_TIMEOUT_SECONDS", "8"))

USERS = ("web-app", "mobile-app", "partner-api")
BOT = "scraper-bot"
CLIENTS = USERS + (BOT,)
# "Normal users" preset, req/s. The servers handle about 55 req/s together (server 4 adds ~22).
# NORMAL_SCALE shrinks the presets for small hosted machines (Render's free plan has 0.1 CPU each).
NORMAL_SCALE = float(os.environ.get("NORMAL_SCALE", "1"))
NORMAL = {c: round(r * NORMAL_SCALE, 1) for c, r in {"web-app": 8.0, "mobile-app": 6.0, "partner-api": 4.0}.items()}
ATTACK_RPS = float(os.environ.get("ATTACK_RPS", "60"))
SPIKE_FACTOR = float(os.environ.get("SPIKE_FACTOR", "3.5"))
SPIKE_RAMP_SECONDS = float(os.environ.get("SPIKE_RAMP_SECONDS", "40"))
MAX_RPS = float(os.environ.get("MAX_RPS", "150"))
# Routes to public APIs, so anyone with a client key can send a real request through the gateway
# from another machine (the same routes as the first version of the project).
PUBLIC_ROUTES = [
    ("posts", "/posts/**", "https://jsonplaceholder.typicode.com", []),
    ("quotes", "/quotes/**", "https://dummyjson.com", []),
    ("dogs", "/api/breeds/**", "https://dog.ceo", []),
    ("httpbin", "/test/**", "https://httpbin.org", ["StripPrefix=1"]),
]
MAX_SEND = 50

M_REQ = Counter("traffic_requests", "Requests sent, by what the user got", ["client", "result"])
M_LAT = Histogram("traffic_response_seconds", "Response time seen by the user (successful requests)",
                  ["client"], buckets=(0.025, 0.05, 0.1, 0.2, 0.35, 0.5, 1, 2, 4, 8))
M_TARGET = Gauge("traffic_target_rps", "Rate the client is trying to send", ["client"])
M_INFLIGHT = Gauge("traffic_inflight", "Requests waiting for an answer", ["client"])
M_SCENE = Gauge("traffic_scenario", "Active scenario flags", ["flag"])
M_PROTECT = Gauge("traffic_protection", "1 = Engine protection on, 0 = traditional gateway (round robin + circuit breaker)")


class Demo:
    def __init__(self):
        self.keys: dict[str, str] = {}
        self.base: dict[str, float] = {c: 0.0 for c in CLIENTS}     # set on the Load test page
        self.rates: dict[str, float] = dict(self.base)               # what is sent right now
        self.spike_started: float | None = None
        self.degraded = False
        self.protection = True
        self.events: deque = deque(maxlen=30)
        self.inflight = {c: 0 for c in CLIENTS}
        self.recent: deque = deque(maxlen=3000)
        self.next_id = 1
        self.session: aiohttp.ClientSession | None = None

    # ------------------------------------------------------------------ admin API

    async def admin(self, method: str, path: str, body=None, ok=(200, 201, 204)):
        async with self.session.request(method, GATEWAY + path, json=body,
                                        headers={"X-Admin-Key": ADMIN_KEY},
                                        timeout=aiohttp.ClientTimeout(total=5)) as r:
            text = await r.text()
            if r.status not in ok:
                raise RuntimeError(f"{method} {path} -> {r.status} {text[:200]}")
            return json.loads(text) if text else None

    async def setup(self) -> None:
        """Creates (or adopts) the demo route and clients; issues fresh API keys."""
        while True:
            try:
                await self.admin("GET", "/admin/routes")
                break
            except Exception as e:
                log.info("waiting for gateway: %s", e)
                await asyncio.sleep(2)
        routes = {r["routeId"]: r for r in await self.admin("GET", "/admin/routes")}
        if ROUTE not in routes:
            await self.admin("POST", "/admin/routes", {
                "routeId": ROUTE, "uri": SERVERS[0], "predicates": [f"Path=/{ROUTE}/**"],
                "admissionMode": "ADAPTIVE_FAIR", "lbStrategy": "HEALTH_SCORE"})
        await self.set_servers(SERVERS)
        await self.set_protection(True)
        for route_id, path, url, filters in PUBLIC_ROUTES:
            if route_id not in routes:
                await self.admin("POST", "/admin/routes", {
                    "routeId": route_id, "uri": url, "predicates": [f"Path={path}"], "filters": filters,
                    "admissionMode": "ADAPTIVE_FAIR", "lbStrategy": "HEALTH_SCORE"})
                await self.admin("POST", f"/admin/routes/{route_id}/backends", {"url": url, "weight": 1})
        existing = {c["name"]: c for c in await self.admin("GET", "/admin/clients")}
        for name in CLIENTS:
            if name in existing:
                c = await self.admin("POST", f"/admin/clients/{existing[name]['clientId']}/rotate-key")
            else:
                c = await self.admin("POST", "/admin/clients", {"name": name, "weight": 1})
            self.keys[name] = c["apiKey"]
        log.info("demo route '%s' ready with clients %s", ROUTE, ", ".join(self.keys))

    async def set_servers(self, urls: list[str]) -> None:
        """Makes the route's backend list exactly `urls`."""
        current = await self.admin("GET", f"/admin/routes/{ROUTE}/backends")
        have = {b["url"].rstrip("/"): b for b in current}
        for url in urls:
            if url.rstrip("/") not in have:
                await self.admin("POST", f"/admin/routes/{ROUTE}/backends", {"url": url, "weight": 1})
        for url, b in have.items():
            if url not in [u.rstrip("/") for u in urls]:
                await self.admin("DELETE", f"/admin/routes/{ROUTE}/backends/{b['id']}")

    async def set_protection(self, on: bool) -> None:
        await self.admin("PATCH", f"/admin/routes/{ROUTE}", {
            "admissionMode": "ADAPTIVE_FAIR" if on else "OFF",
            "lbStrategy": "HEALTH_SCORE" if on else "ROUND_ROBIN"})
        await self.admin("PUT", f"/admin/ml/enabled?value={'true' if on else 'false'}")
        if not on:
            await self.set_servers(SERVERS)   # the baseline has no pre-scaling
        self.protection = on
        M_PROTECT.set(1 if on else 0)

    async def server_control(self, url: str, query: str) -> None:
        # A fresh connection and a fresh DNS lookup: after a container restart a pooled
        # connection could reach whichever container now owns the old address.
        async with aiohttp.ClientSession(connector=aiohttp.TCPConnector(force_close=True, use_dns_cache=False)) as s:
            headers = {"X-Control-Token": CONTROL_TOKEN} if CONTROL_TOKEN else {}
            async with s.get(f"{url}/control?{query}", headers=headers,
                             timeout=aiohttp.ClientTimeout(total=5)) as r:
                await r.read()

    # ------------------------------------------------------------------ actions

    def note(self, msg: str) -> str:
        self.events.append(time.strftime("%H:%M:%S ") + msg)
        log.info(msg)
        return msg

    def set_rate(self, client: str, rps: float) -> str:
        if client not in self.base:
            raise web.HTTPBadRequest(text=f"unknown client {client}")
        self.base[client] = max(0.0, min(MAX_RPS, rps))
        return self.note(f"{client} set to {self.base[client]:g} req/s")

    async def act(self, action: str) -> str:
        if action == "normal":
            self.base.update(NORMAL)
            msg = "Normal users started: " + ", ".join(f"{c} {r:g}" for c, r in NORMAL.items()) + " req/s"
        elif action == "spike":
            if not any(self.base[c] for c in USERS):
                self.base.update(NORMAL)
            self.spike_started = time.time()
            msg = f"Traffic spike: normal users ramp up {SPIKE_FACTOR:g}x over {SPIKE_RAMP_SECONDS:.0f} s"
        elif action == "attack":
            self.base[BOT] = ATTACK_RPS
            msg = f"Attack: {BOT} sends {ATTACK_RPS:g} req/s"
        elif action == "calm":
            self.spike_started = None
            self.base[BOT] = 0.0
            msg = "Spike and attack stopped"
        elif action == "stop":
            self.spike_started = None
            for c in CLIENTS:
                self.base[c] = 0.0
            msg = "All traffic stopped"
        elif action == "degrade":
            await self.server_control(DEGRADE_SERVER, "stress=2&slow=400")
            self.degraded = True
            msg = "Server 2 degraded: CPU-hogging threads + slow disk (400 ms per request)"
        elif action == "recover":
            for s in SERVERS + [STANDBY]:
                await self.server_control(s, "reset")
            self.degraded = False
            msg = "All servers healthy again"
        elif action == "protection-off":
            await self.set_protection(False)
            msg = "Protection OFF: traditional gateway (round robin + circuit breaker)"
        elif action == "protection-on":
            await self.set_protection(True)
            msg = "Protection ON: adaptive limits, trust scores, health routing, prediction"
        elif action == "reset":
            self.spike_started = None
            for c in CLIENTS:
                self.base[c] = 0.0
            for s in SERVERS + [STANDBY]:
                try:
                    await self.server_control(s, "reset")
                except Exception:
                    pass
            self.degraded = False
            await self.set_protection(True)
            msg = "Reset: no traffic, healthy servers, protection ON"
        else:
            raise web.HTTPNotFound(text=f"unknown action {action}")
        return self.note(msg)

    def spike_factor(self) -> float:
        if self.spike_started is None:
            return 1.0
        progress = min(1.0, (time.time() - self.spike_started) / SPIKE_RAMP_SECONDS)
        return 1.0 + (SPIKE_FACTOR - 1.0) * progress

    def update_rates(self) -> None:
        f = self.spike_factor()
        for c in CLIENTS:
            self.rates[c] = self.base[c] * (f if c in USERS else 1.0)
            M_TARGET.labels(c).set(self.rates[c])
        M_SCENE.labels("spike").set(1 if self.spike_started else 0)
        M_SCENE.labels("attack").set(1 if self.base[BOT] > 0 else 0)
        M_SCENE.labels("degraded").set(1 if self.degraded else 0)

    # ------------------------------------------------------------------ load

    async def one_request(self, name: str) -> dict:
        self.inflight[name] += 1
        path = f"/{ROUTE}/items/{random.randint(1, 10000)}"
        start = time.monotonic()
        entry = {"id": 0, "t": int(time.time() * 1000), "client": name, "path": path,
                 "status": 0, "result": "", "ms": 0, "server": ""}
        try:
            async with self.session.get(GATEWAY + path, headers={"X-Api-Key": self.keys[name]},
                                        timeout=aiohttp.ClientTimeout(total=TIMEOUT)) as r:
                body = await r.read()
                entry["status"] = r.status
                if 200 <= r.status < 300:
                    entry["result"] = "ok"
                    M_LAT.labels(name).observe(time.monotonic() - start)
                    try:
                        entry["server"] = json.loads(body).get("server", "")
                    except ValueError:
                        pass
                elif r.status in (429, 503) and r.headers.get("Retry-After"):
                    entry["result"] = "limited"
                else:
                    entry["result"] = "failed"
        except asyncio.TimeoutError:
            entry["result"] = "timeout"
        except Exception:
            entry["result"] = "failed"
        finally:
            self.inflight[name] -= 1
        entry["ms"] = round((time.monotonic() - start) * 1000)
        M_REQ.labels(name, entry["result"]).inc()
        # Numbered when it finishes, so the Requests page (which asks for ids it has not seen)
        # never misses a slow request that finished after faster, later ones.
        entry["id"] = self.next_id
        self.next_id += 1
        self.recent.append(entry)
        return entry

    async def client_loop(self, name: str) -> None:
        """Sends at the client's current rate, evenly spaced."""
        next_at = time.monotonic()
        while True:
            rate = self.rates.get(name, 0.0)
            if rate <= 0:
                await asyncio.sleep(0.2)
                next_at = time.monotonic()
                continue
            next_at += 1.0 / rate
            delay = next_at - time.monotonic()
            if delay > 0:
                await asyncio.sleep(delay)
            elif delay < -1:          # fell behind by more than a second: drop the backlog
                next_at = time.monotonic()
            asyncio.create_task(self.one_request(name))

    async def housekeeping(self) -> None:
        while True:
            self.update_rates()
            for name, n in self.inflight.items():
                M_INFLIGHT.labels(name).set(n)
            await asyncio.sleep(0.5)


# ---------------------------------------------------------------------- control API

def make_app(demo: Demo) -> web.Application:
    def ok(data, status=200):
        return web.json_response(data, status=status, headers={"Cache-Control": "no-store"})

    async def act(request: web.Request) -> web.Response:
        try:
            return ok({"ok": True, "message": await demo.act(request.match_info["action"])})
        except web.HTTPException:
            raise
        except Exception as e:
            log.exception("action failed")
            return ok({"ok": False, "message": str(e)}, 500)

    async def set_rate(request: web.Request) -> web.Response:
        try:
            rps = float(request.query.get("rps", "0"))
        except ValueError:
            raise web.HTTPBadRequest(text="rps must be a number")
        return ok({"ok": True, "message": demo.set_rate(request.query.get("client", ""), rps)})

    async def send(request: web.Request) -> web.Response:
        client = request.query.get("client", "")
        if client not in demo.keys:
            raise web.HTTPBadRequest(text=f"unknown client {client}")
        try:
            n = max(1, min(MAX_SEND, int(request.query.get("n", "1"))))
        except ValueError:
            raise web.HTTPBadRequest(text="n must be a whole number")
        results = await asyncio.gather(*(demo.one_request(client) for _ in range(n)))
        demo.note(f"{client}: sent {n} request{'s' if n > 1 else ''} by hand")
        return ok({"ok": True, "results": results})

    async def recent(request: web.Request) -> web.Response:
        try:
            after = int(request.query.get("after", "0"))
        except ValueError:
            after = 0
        return ok([e for e in list(demo.recent) if e["id"] > after][-1000:])

    async def state(_: web.Request) -> web.Response:
        return ok({"base": demo.base, "rates": demo.rates, "protection": demo.protection,
                   "spike": demo.spike_started is not None, "spikeFactor": round(demo.spike_factor(), 2),
                   "attack": demo.base[BOT] > 0, "degraded": demo.degraded,
                   "inflight": demo.inflight, "events": list(demo.events)[::-1],
                   "presets": {"normal": NORMAL, "attackRps": ATTACK_RPS, "spikeFactor": SPIKE_FACTOR,
                               "maxRps": MAX_RPS, "maxSend": MAX_SEND}})

    async def metrics(_: web.Request) -> web.Response:
        # Also served here so a host that exposes a single port (Render) can be scraped.
        return web.Response(body=generate_latest(), headers={"Content-Type": CONTENT_TYPE_LATEST})

    app = web.Application()
    app.router.add_get("/metrics", metrics)
    app.router.add_get("/state", state)
    app.router.add_get("/set", set_rate)
    app.router.add_get("/send", send)
    app.router.add_get("/recent", recent)
    app.router.add_get("/act/{action}", act)
    return app


async def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    if int(os.environ.get("METRICS_PORT", "9600")) > 0:
        start_http_server(int(os.environ.get("METRICS_PORT", "9600")))
    demo = Demo()
    connector = aiohttp.TCPConnector(limit=2000, ttl_dns_cache=5)
    async with aiohttp.ClientSession(connector=connector) as session:
        demo.session = session
        await demo.setup()
        runner = web.AppRunner(make_app(demo))
        await runner.setup()
        await web.TCPSite(runner, "0.0.0.0", int(os.environ.get("CONTROL_PORT", os.environ.get("PORT", "8095")))).start()
        tasks = [asyncio.create_task(demo.client_loop(n)) for n in CLIENTS]
        tasks.append(asyncio.create_task(demo.housekeeping()))
        await asyncio.gather(*tasks)


if __name__ == "__main__":
    asyncio.run(main())
