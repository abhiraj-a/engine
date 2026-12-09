"""Sends many requests per second through the gateway, from any computer (standard library only).

    python flood.py --url https://<public-link>/shop/item --key eng_... --rps 60 --seconds 60

Prints, once per second, how the gateway answered: OK, asked to retry (429/503), or failed.
Point it at the demo servers (/shop/...), never at the public API routes.
"""
import argparse
import threading
import time
import urllib.error
import urllib.request
from collections import Counter
from concurrent.futures import ThreadPoolExecutor

counts = Counter()
lock = threading.Lock()


def send(url: str, key: str, timeout: float) -> None:
    req = urllib.request.Request(url, headers={"X-Client-Id": key, "User-Agent": "engine-flood"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            r.read()
            result = "ok"
    except urllib.error.HTTPError as e:
        result = "asked to retry" if e.code in (429, 503) else f"error {e.code}"
    except Exception:
        result = "timed out / failed"
    with lock:
        counts[result] += 1


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--url", required=True, help="e.g. https://<public-link>/shop/item")
    p.add_argument("--key", required=True, help="your client API key")
    p.add_argument("--rps", type=float, default=60, help="requests per second (default 60, max 200)")
    p.add_argument("--seconds", type=float, default=60, help="how long to send (default 60)")
    p.add_argument("--timeout", type=float, default=8)
    a = p.parse_args()
    rps = max(1.0, min(a.rps, 200.0))
    interval = 1.0 / rps
    print(f"Sending {rps:.0f} requests/s to {a.url} for {a.seconds:.0f} s. Ctrl+C to stop.")
    with ThreadPoolExecutor(max_workers=int(rps * a.timeout) + 10) as pool:
        start = next_at = time.monotonic()
        last_report = start
        try:
            while time.monotonic() - start < a.seconds:
                pool.submit(send, a.url, a.key, a.timeout)
                next_at += interval
                delay = next_at - time.monotonic()
                if delay > 0:
                    time.sleep(delay)
                if time.monotonic() - last_report >= 1:
                    last_report = time.monotonic()
                    with lock:
                        snapshot = dict(counts)
                        counts.clear()
                    print(f"{time.monotonic() - start:5.0f} s  " + "  ".join(f"{k}: {v}" for k, v in sorted(snapshot.items())))
        except KeyboardInterrupt:
            print("stopped")
            pool.shutdown(wait=False, cancel_futures=True)


if __name__ == "__main__":
    main()
