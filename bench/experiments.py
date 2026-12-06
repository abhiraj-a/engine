"""
Runs the evaluation scenarios end to end on one machine.

For every (scenario, configuration, repetition) it starts fresh backend simulators and a
fresh gateway (embedded database), configures the route and clients through the admin
API, drives open-loop load with LoadGen, samples /admin/telemetry once per second, and
stores everything under results/raw/<scenario>/<config>/rep<k>/.

    python bench/experiments.py                       # all scenarios, 1 repetition
    python bench/experiments.py --reps 3 --only capacity_drop noisy_neighbor

Requires: the gateway jar (./mvnw package -DskipTests) and Java 21+.
"""
from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
BENCH = ROOT / "bench"
BUILD = BENCH / "build"
BUILT_JAR = ROOT / "target" / "engine-gateway.jar"
JAR = BUILD / "engine-gateway.jar"   # snapshot taken at the start of a campaign
RESULTS = BENCH / "results"

GATEWAY_PORT = 18080
MGMT_PORT = 18081
SIM_BASE_PORT = 19101
ADMIN_KEY = "bench-admin-key-0123456789"
GATEWAY = f"http://127.0.0.1:{GATEWAY_PORT}"


# --------------------------------------------------------------------------- scenarios

@dataclass
class Sim:
    workers: int
    service_ms: float


@dataclass
class ClientSpec:
    name: str
    segments: list[tuple[float, float, float]]   # (from_s, to_s, rps)
    weight: float = 1.0
    quota_rps: float | None = None


@dataclass
class Config:
    label: str
    admission_mode: str = "ADAPTIVE_FAIR"
    max_rps: float | None = None
    lb_strategy: str = "ROUND_ROBIN"
    quota_rps: float | None = None   # applied to every client when set


@dataclass
class Scenario:
    name: str
    title: str
    duration: float
    sims: list[Sim]
    clients: list[ClientSpec]
    configs: list[Config]
    actions: list[tuple[float, str]] = field(default_factory=list)  # (t, "sim:<i>?query")
    warmup: float = 20.0
    windows: dict[str, tuple[float, float]] = field(default_factory=dict)
    direct: bool = False     # also measure without the gateway (overhead scenario)


def scenarios() -> dict[str, Scenario]:
    s: dict[str, Scenario] = {}

    # Measured capacities on the reference machine (bench/calibrate.py):
    #   10 workers x 40 ms ~ 208 rps, 4 x 40 ms ~ 84 rps, 8 x 30 ms ~ 215 rps, 8 x 120 ms ~ 63 rps.
    two_backends = [Sim(10, 40), Sim(10, 40)]                     # ~415 rps

    s["capacity_drop"] = Scenario(
        name="capacity_drop",
        title="Upstream capacity drops from ~415 to ~170 rps for 40 s at 300 rps offered load",
        duration=130,
        sims=two_backends,
        clients=[ClientSpec(f"c{i}", [(0, 130, 100)]) for i in (1, 2, 3)],
        configs=[Config("OFF", "OFF"), Config("FIXED", "FIXED", max_rps=400),
                 Config("ADAPTIVE", "ADAPTIVE"), Config("ADAPTIVE_FAIR", "ADAPTIVE_FAIR")],
        actions=[(50, "sim:0?workers=4"), (50, "sim:1?workers=4"),
                 (90, "sim:0?workers=10"), (90, "sim:1?workers=10")],
        warmup=20,
        windows={"steady": (20, 50), "fault": (50, 90), "recovery": (90, 130)},
    )

    s["noisy_neighbor"] = Scenario(
        name="noisy_neighbor",
        title="Three 60 rps clients share ~415 rps with a 600 rps client (t=40..100 s)",
        duration=120,
        sims=two_backends,
        clients=[ClientSpec(f"c{i}", [(0, 120, 60)]) for i in (1, 2, 3)]
        + [ClientSpec("noisy", [(40, 100, 600)])],
        configs=[Config("OFF", "OFF"), Config("FIXED", "FIXED", max_rps=400),
                 Config("QUOTA", "OFF", quota_rps=100),
                 Config("ADAPTIVE", "ADAPTIVE"), Config("ADAPTIVE_FAIR", "ADAPTIVE_FAIR")],
        warmup=20,
        windows={"before": (20, 40), "contention": (45, 100), "after": (100, 120)},
    )

    s["weighted"] = Scenario(
        name="weighted",
        title="Premium (weight 3) and free (weight 1) clients each offer 400 rps to ~415 rps capacity",
        duration=80,
        sims=two_backends,
        clients=[ClientSpec("premium", [(0, 80, 400)], weight=3.0),
                 ClientSpec("free", [(0, 80, 400)], weight=1.0)],
        configs=[Config("ADAPTIVE", "ADAPTIVE"), Config("ADAPTIVE_FAIR", "ADAPTIVE_FAIR")],
        warmup=20,
        windows={"overload": (20, 80)},
    )

    s["heterogeneous_backends"] = Scenario(
        name="heterogeneous_backends",
        title="Two fast backends (~215 rps) and one slow backend (~63 rps) at 300 rps",
        duration=70,
        sims=[Sim(8, 30), Sim(8, 30), Sim(8, 120)],                # ~215 + ~215 + ~63 rps
        clients=[ClientSpec("c1", [(0, 70, 300)])],
        configs=[Config(st, "OFF", lb_strategy=st)
                 for st in ("ROUND_ROBIN", "LEAST_CONNECTIONS", "PEAK_EWMA")],
        warmup=10,
        windows={"steady": (10, 70)},
    )

    s["overhead"] = Scenario(
        name="overhead",
        title="Gateway overhead at 300 rps against a fast upstream",
        duration=40,
        sims=[Sim(64, 5)],
        clients=[ClientSpec("c1", [(0, 40, 300)])],
        configs=[Config("GATEWAY", "OFF")],
        warmup=10,
        windows={"steady": (10, 40)},
        direct=True,
    )
    return s


# --------------------------------------------------------------------------- processes

def compile_bench() -> None:
    BUILD.mkdir(exist_ok=True)
    sources = [str(p) for p in (BENCH / "src").glob("*.java")]
    subprocess.run(["javac", "-d", str(BUILD), *sources], check=True)


def start(cmd: list[str], log: Path) -> subprocess.Popen:
    flags = subprocess.CREATE_NEW_PROCESS_GROUP if os.name == "nt" else 0
    return subprocess.Popen(cmd, stdout=open(log, "w"), stderr=subprocess.STDOUT, creationflags=flags)


def stop(proc: subprocess.Popen) -> None:
    if proc.poll() is not None:
        return
    if os.name == "nt":
        # `java` may be a launcher stub whose child is the real JVM: kill the whole tree.
        subprocess.run(["taskkill", "/PID", str(proc.pid), "/T", "/F"],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    else:
        proc.terminate()
    try:
        proc.wait(10)
    except subprocess.TimeoutExpired:
        proc.kill()


def wait_http(url: str, timeout: float = 60) -> None:
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            with urllib.request.urlopen(url, timeout=2) as r:
                if r.status < 500:
                    return
        except Exception:
            time.sleep(0.3)
    raise RuntimeError(f"{url} did not come up")


def admin(method: str, path: str, body: dict | None = None) -> dict | list | None:
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(GATEWAY + path, data=data, method=method,
                                 headers={"X-Admin-Key": ADMIN_KEY, "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=10) as r:
            raw = r.read()
            return json.loads(raw) if raw else None
    except urllib.error.HTTPError as e:
        raise RuntimeError(f"{method} {path} -> {e.code}: {e.read().decode()}") from e


class TelemetryRecorder(threading.Thread):
    def __init__(self, out: Path):
        super().__init__(daemon=True)
        self.out = open(out, "w")
        self.running = True

    def run(self) -> None:
        while self.running:
            t0 = time.time()
            try:
                snap = admin("GET", "/admin/telemetry")
                self.out.write(json.dumps(snap) + "\n")
                self.out.flush()
            except Exception:
                pass
            time.sleep(max(0.0, 1.0 - (time.time() - t0)))

    def stop(self) -> None:
        self.running = False
        self.join(3)
        self.out.close()


# --------------------------------------------------------------------------- one run

def run_once(sc: Scenario, cfg: Config, rep: int, out: Path, direct: bool = False) -> None:
    out.mkdir(parents=True, exist_ok=True)
    procs: list[subprocess.Popen] = []
    try:
        for i, sim in enumerate(sc.sims):
            port = SIM_BASE_PORT + i
            procs.append(start(["java", "-Xmx512m", "-cp", str(BUILD), "BackendSim", "--port", str(port),
                                "--workers", str(sim.workers), "--service-ms", str(sim.service_ms),
                                "--name", f"sim{i}"], out / f"sim{i}.log"))
        for i in range(len(sc.sims)):
            wait_http(f"http://127.0.0.1:{SIM_BASE_PORT + i}/_stats")

        keys: dict[str, str] = {c.name: "none" for c in sc.clients}
        recorder = None
        if direct:
            target = f"http://127.0.0.1:{SIM_BASE_PORT}/api/work"
        else:
            gw = start(["java", "-Xms512m", "-Xmx1g", "-jar", str(JAR),
                        "--spring.profiles.active=local",
                        f"--server.port={GATEWAY_PORT}", f"--management.server.port={MGMT_PORT}",
                        f"--engine.security.admin-key={ADMIN_KEY}",
                        "--engine.health.probe-interval-millis=2000"], out / "gateway.log")
            procs.append(gw)
            wait_http(f"http://127.0.0.1:{MGMT_PORT}/actuator/health", timeout=90)

            route = {"routeId": "work", "uri": f"http://127.0.0.1:{SIM_BASE_PORT}",
                     "predicates": ["Path=/api/**"], "admissionMode": cfg.admission_mode,
                     "lbStrategy": cfg.lb_strategy}
            if cfg.max_rps:
                route["maxRps"] = cfg.max_rps
            admin("POST", "/admin/routes", route)
            for i in range(len(sc.sims)):
                admin("POST", "/admin/routes/work/backends", {"url": f"http://127.0.0.1:{SIM_BASE_PORT + i}"})
            for c in sc.clients:
                body = {"name": c.name, "weight": c.weight}
                quota = c.quota_rps or cfg.quota_rps
                if quota:
                    body["quotaRps"] = quota
                    body["quotaBurst"] = quota
                keys[c.name] = admin("POST", "/admin/clients", body)["apiKey"]
            time.sleep(1.5)   # route refresh is asynchronous
            target = f"{GATEWAY}/api/work"
            recorder = TelemetryRecorder(out / "telemetry.jsonl")
            recorder.start()

        plan = [f"target {target}", f"duration {sc.duration}", "timeout 6000"]
        for c in sc.clients:
            segs = " ".join(f"{a:g}-{b:g}@{r:g}" for a, b, r in c.segments)
            plan.append(f"client {c.name} {keys[c.name]} {segs}")
        for t, action in sc.actions:
            idx, query = action.removeprefix("sim:").split("?", 1)
            plan.append(f"action {t:g} http://127.0.0.1:{SIM_BASE_PORT + int(idx)}/_control?{query}")
        (out / "plan.txt").write_text("\n".join(plan) + "\n")

        print(f"  load {sc.duration:.0f}s ...", flush=True)
        subprocess.run(["java", "-Xmx2g", "-cp", str(BUILD), "LoadGen", str(out / "plan.txt"),
                        str(out / "requests.csv")], check=True, stdout=open(out / "loadgen.log", "w"),
                       stderr=subprocess.STDOUT)
        if recorder:
            recorder.stop()
        for i in range(len(sc.sims)):
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{SIM_BASE_PORT + i}/_stats", timeout=3) as r:
                    (out / f"sim{i}_stats.json").write_bytes(r.read())
            except Exception:
                pass
        meta = {"scenario": sc.name, "config": cfg.__dict__, "rep": rep, "direct": direct,
                "duration": sc.duration, "warmup": sc.warmup, "windows": sc.windows,
                "clients": [c.__dict__ for c in sc.clients], "sims": [s.__dict__ for s in sc.sims],
                "actions": sc.actions}
        (out / "meta.json").write_text(json.dumps(meta, indent=2))
    finally:
        for p in reversed(procs):
            stop(p)
        time.sleep(1.0)


def main() -> None:
    all_scenarios = scenarios()
    ap = argparse.ArgumentParser()
    ap.add_argument("--reps", type=int, default=1)
    ap.add_argument("--only", nargs="*", choices=list(all_scenarios), default=None)
    ap.add_argument("--configs", nargs="*", default=None, help="limit to these config labels")
    ap.add_argument("--clean", action="store_true", help="delete previous raw results first")
    args = ap.parse_args()

    if not BUILT_JAR.exists():
        sys.exit("Build the gateway first: ./mvnw package -DskipTests")
    compile_bench()
    shutil.copy2(BUILT_JAR, JAR)
    raw = RESULTS / "raw"
    if args.clean and raw.exists():
        shutil.rmtree(raw)

    chosen = [all_scenarios[n] for n in (args.only or all_scenarios)]
    for rep in range(1, args.reps + 1):
        for sc in chosen:
            configs = [c for c in sc.configs if not args.configs or c.label in args.configs]
            for cfg in configs:
                print(f"[rep {rep}] {sc.name} / {cfg.label}", flush=True)
                run_once(sc, cfg, rep, raw / sc.name / cfg.label / f"rep{rep}")
            if sc.direct:
                print(f"[rep {rep}] {sc.name} / DIRECT", flush=True)
                run_once(sc, Config("DIRECT", "OFF"), rep, raw / sc.name / "DIRECT" / f"rep{rep}", direct=True)
    print("done; analyse with: python bench/analyze.py")


if __name__ == "__main__":
    main()
