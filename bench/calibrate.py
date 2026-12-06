"""
Measures the saturation throughput of BackendSim configurations on this machine, so
experiments can state real capacities rather than nominal ones (timer granularity and
scheduling add to the configured service time).

    python bench/calibrate.py 8:40 3:40 8:30 8:120
"""
import json
import subprocess
import sys
import time
import urllib.request
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from experiments import BUILD, compile_bench, start, stop, wait_http  # noqa: E402

PORT = 19190


def stats() -> dict:
    with urllib.request.urlopen(f"http://127.0.0.1:{PORT}/_stats", timeout=5) as r:
        return json.loads(r.read())


def measure(workers: int, service_ms: float, scratch: Path) -> float:
    sim = start(["java", "-cp", str(BUILD), "BackendSim", "--port", str(PORT), "--workers", str(workers),
                 "--service-ms", str(service_ms), "--max-queue", "1000000"], scratch / "cal-sim.log")
    load = None
    try:
        wait_http(f"http://127.0.0.1:{PORT}/_stats")
        offered = 3 * workers * 1000 / service_ms
        (scratch / "cal-plan.txt").write_text(
            f"target http://127.0.0.1:{PORT}/x\nduration 20\ntimeout 60000\nclient a none 0-20@{offered:g}\n")
        load = start(["java", "-cp", str(BUILD), "LoadGen", str(scratch / "cal-plan.txt"),
                      str(scratch / "cal.csv")], scratch / "cal-load.log")
        time.sleep(6)
        a, ta = stats()["served"], time.time()
        time.sleep(10)
        b, tb = stats()["served"], time.time()
        return (b - a) / (tb - ta)
    finally:
        if load:
            stop(load)
        stop(sim)


def main() -> None:
    compile_bench()
    scratch = Path(__file__).resolve().parent / "results" / "calibration"
    scratch.mkdir(parents=True, exist_ok=True)
    out = {}
    for spec in sys.argv[1:] or ["8:40", "3:40", "8:30", "8:120"]:
        workers, service = spec.split(":")
        rate = measure(int(workers), float(service), scratch)
        nominal = int(workers) * 1000 / float(service)
        out[spec] = {"workers": int(workers), "serviceMs": float(service), "nominalRps": nominal,
                     "measuredRps": round(rate, 1)}
        print(f"workers={workers:>3} service={service:>5}ms  nominal {nominal:7.1f} rps  measured {rate:7.1f} rps",
              flush=True)
    (scratch / "capacity.json").write_text(json.dumps(out, indent=2))


if __name__ == "__main__":
    main()
