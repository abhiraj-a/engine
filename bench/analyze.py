"""
Turns raw experiment output (results/raw/...) into the evaluation's tables and figures.

    python bench/analyze.py

Writes results/summary.csv (every metric for every run and window), results/summary.md
(mean +/- standard deviation over repetitions) and results/figures/*.png|pdf.

Request classes:
  ok        - 2xx
  rejected  - answered by the gateway without contacting an upstream: 429 (quota) and
              503 without a backend header (overload shedding or open circuit)
  failed    - everything else: upstream 5xx, gateway 502/504 (upstream error/timeout),
              and requests that got no response before the client timeout
"""
from __future__ import annotations

import json
import math
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402
import numpy as np  # noqa: E402
import pandas as pd  # noqa: E402
from scipy import stats  # noqa: E402

BENCH = Path(__file__).resolve().parent
RAW = BENCH / "results" / "raw"
OUT = BENCH / "results"
FIG = OUT / "figures"

SLO_MS = 500.0

# Categorical slots, assigned once per entity and kept across every figure.
SLOTS = ["#257de0", "#f47230", "#00b894", "#f2a600", "#ee7fac"]
CONFIG_COLOR = {"ADAPTIVE_FAIR": SLOTS[0], "ADAPTIVE": SLOTS[1], "FIXED": SLOTS[2], "OFF": SLOTS[3],
                "QUOTA": SLOTS[4], "PEAK_EWMA": SLOTS[0], "LEAST_CONNECTIONS": SLOTS[1],
                "ROUND_ROBIN": SLOTS[2], "GATEWAY": SLOTS[0], "DIRECT": SLOTS[1]}
CONFIG_ORDER = ["OFF", "FIXED", "QUOTA", "ADAPTIVE", "ADAPTIVE_FAIR",
                "ROUND_ROBIN", "LEAST_CONNECTIONS", "PEAK_EWMA", "DIRECT", "GATEWAY"]
CONFIG_LABEL = {"OFF": "No admission control", "FIXED": "Fixed limit", "QUOTA": "Per-client quota",
                "ADAPTIVE": "Adaptive (FCFS)", "ADAPTIVE_FAIR": "Adaptive + fair (ours)",
                "ROUND_ROBIN": "Round robin", "LEAST_CONNECTIONS": "Least connections",
                "PEAK_EWMA": "P2C peak-EWMA", "DIRECT": "Direct", "GATEWAY": "Through gateway"}
SHORT_LABEL = {"OFF": "No admission|control", "FIXED": "Fixed|limit", "QUOTA": "Per-client|quota",
               "ADAPTIVE": "Adaptive|(FCFS)", "ADAPTIVE_FAIR": "Adaptive + fair|(ours)"}
SHORT_LABEL = {k: v.replace("|", "\n") for k, v in SHORT_LABEL.items()}
TEXT = "#191919"
TEXT_2 = "#666666"
GRID = "#e6e6e6"

# Measured capacity of the shared upstream pool (bench/results/calibration/capacity.json).
CAPACITY = {"capacity_drop": [(0, 50, 415), (50, 90, 168), (90, 130, 415)]}


# --------------------------------------------------------------------------- loading

def load_run(path: Path) -> dict:
    meta = json.loads((path / "meta.json").read_text())
    df = pd.read_csv(path / "requests.csv", comment="#")
    df["t"] = df["t_ms"] / 1000.0
    ok = (df.status >= 200) & (df.status < 300)
    rejected = (df.status == 429) | ((df.status == 503) & (df.forwarded == 0))
    df["cls"] = np.where(ok, "ok", np.where(rejected, "rejected", "failed"))
    tel = []
    tpath = path / "telemetry.jsonl"
    if tpath.exists():
        start = None
        for line in open(path / "requests.csv"):
            if line.startswith("# start_epoch_ms="):
                start = int(line.split("=")[1])
                break
        for line in tpath.read_text().splitlines():
            snap = json.loads(line)
            route = snap["routes"][0] if snap.get("routes") else None
            if route and route.get("admission") and start:
                a = route["admission"]
                tel.append({"t": (snap["timestamp"] - start) / 1000.0, "limit": a["limitRps"],
                            "estimate": a["shadowLimitRps"], "p50": a["p50Millis"],
                            "baseline": a["baselineMillis"], "fairness": a["fairness"], "reason": a["reason"]})
    return {"meta": meta, "df": df, "tel": pd.DataFrame(tel)}


def runs() -> list[dict]:
    out = []
    for meta in sorted(RAW.glob("*/*/rep*/meta.json")):
        run = load_run(meta.parent)
        run["scenario"] = meta.parent.parent.parent.name
        run["config"] = meta.parent.parent.name
        run["rep"] = int(meta.parent.name.removeprefix("rep"))
        out.append(run)
    return out


# --------------------------------------------------------------------------- metrics

def jain(admitted: dict[str, float], demand: dict[str, float], weights: dict[str, float]) -> float:
    """Jain's index of goodput normalised by the weighted max-min share of the total."""
    total = sum(admitted.values())
    if total <= 0:
        return float("nan")
    order = sorted(demand, key=lambda k: demand[k] / weights[k])
    remaining, wsum, ideal = total, sum(weights[k] for k in order), {}
    for k in order:
        share = remaining * weights[k] / wsum
        ideal[k] = min(demand[k], share)
        remaining -= ideal[k]
        wsum -= weights[k]
    x = [admitted.get(k, 0.0) / ideal[k] for k in ideal if ideal[k] > 1e-9]
    return (sum(x) ** 2) / (len(x) * sum(v * v for v in x)) if x else float("nan")


def window_metrics(run: dict, a: float, b: float) -> dict:
    df = run["df"]
    w = df[(df.t >= a) & (df.t < b)]
    dur = b - a
    ok = w[w.cls == "ok"]
    lat = ok.latency_ms.to_numpy()
    m = {
        "offered_rps": len(w) / dur,
        "goodput_rps": len(ok) / dur,
        "slo_goodput_rps": int((lat <= SLO_MS).sum()) / dur,
        "rejected_rps": int((w.cls == "rejected").sum()) / dur,
        "failed_rps": int((w.cls == "failed").sum()) / dur,
        "p50_ms": float(np.percentile(lat, 50)) if len(lat) else float("nan"),
        "p95_ms": float(np.percentile(lat, 95)) if len(lat) else float("nan"),
        "p99_ms": float(np.percentile(lat, 99)) if len(lat) else float("nan"),
    }
    weights = {c["name"]: c.get("weight", 1.0) for c in run["meta"]["clients"]}
    per_offered = w.groupby("client").size() / dur
    per_good = ok.groupby("client").size() / dur
    demand = {k: float(v) for k, v in per_offered.items() if v > 0}
    good = {k: float(per_good.get(k, 0.0)) for k in demand}
    for k in demand:
        m[f"goodput_rps[{k}]"] = good[k]
    if len(demand) > 1:
        m["jain"] = jain(good, demand, {k: weights.get(k, 1.0) for k in demand})
    return m


def recovery_time(run: dict, restore_at: float, horizon: float) -> float:
    """Seconds after restore_at until 3 s of goodput reach 95% of offered load."""
    df = run["df"]
    sec = np.floor(df.t).astype(int)
    offered = df.groupby(sec).size()
    good = df[df.cls == "ok"].groupby(sec[df.cls == "ok"]).size()
    for s in range(int(restore_at), int(horizon) - 3):
        o = sum(offered.get(s + i, 0) for i in range(3))
        g = sum(good.get(s + i, 0) for i in range(3))
        if o > 0 and g >= 0.95 * o:
            return s - restore_at
    return float("nan")


def summarise(all_runs: list[dict]) -> pd.DataFrame:
    rows = []
    for run in all_runs:
        windows = dict(run["meta"]["windows"])
        windows["all"] = (run["meta"]["warmup"], run["meta"]["duration"])
        for name, (a, b) in windows.items():
            row = {"scenario": run["scenario"], "config": run["config"], "rep": run["rep"], "window": name}
            row.update(window_metrics(run, a, b))
            if run["scenario"] == "capacity_drop" and name == "recovery":
                row["recovery_s"] = recovery_time(run, a, b)
            rows.append(row)
    return pd.DataFrame(rows)


def mean_sd(series: pd.Series, digits: int = 1) -> str:
    v = series.dropna()
    if v.empty:
        return "-"
    if len(v) == 1:
        return f"{v.iloc[0]:.{digits}f}"
    return f"{v.mean():.{digits}f} ± {v.std(ddof=1):.{digits}f}"


def ci95(series: pd.Series) -> tuple[float, float]:
    v = series.dropna().to_numpy()
    if len(v) < 2:
        return (float("nan"), float("nan"))
    h = stats.t.ppf(0.975, len(v) - 1) * v.std(ddof=1) / math.sqrt(len(v))
    return (v.mean() - h, v.mean() + h)


def ordered(configs) -> list[str]:
    return sorted(set(configs), key=lambda c: CONFIG_ORDER.index(c) if c in CONFIG_ORDER else 99)


def write_markdown(summary: pd.DataFrame) -> None:
    reps = summary.groupby(["scenario", "config"]).rep.nunique().max()
    lines = ["# Evaluation results", "",
             f"Mean ± standard deviation over {reps} repetition(s). Throughputs in requests/s, "
             f"latencies of successful requests in ms. SLO goodput counts successful responses "
             f"within {SLO_MS:.0f} ms. Generated by `bench/analyze.py`.", ""]
    spec = {
        "capacity_drop": [("fault", ["goodput_rps", "slo_goodput_rps", "failed_rps", "p50_ms", "p99_ms"]),
                          ("recovery", ["goodput_rps", "p99_ms", "recovery_s"]),
                          ("all", ["goodput_rps", "slo_goodput_rps", "failed_rps", "p99_ms"])],
        "noisy_neighbor": [("contention", ["goodput_rps[c1]", "goodput_rps[c2]", "goodput_rps[c3]",
                                           "goodput_rps[noisy]", "goodput_rps", "jain", "p99_ms"])],
        "weighted": [("overload", ["goodput_rps[premium]", "goodput_rps[free]", "goodput_rps", "jain", "p99_ms"])],
        "heterogeneous_backends": [("steady", ["goodput_rps", "failed_rps", "p50_ms", "p95_ms", "p99_ms"])],
        "overhead": [("steady", ["goodput_rps", "p50_ms", "p95_ms", "p99_ms"])],
    }
    titles = {
        "capacity_drop": "Upstream capacity drop (~415 → ~170 → ~415 rps, 300 rps offered)",
        "noisy_neighbor": "Noisy neighbour (3 × 60 rps clients + one 600 rps client, ~415 rps capacity)",
        "weighted": "Weighted shares (premium w=3 and free w=1, each 400 rps, ~415 rps capacity)",
        "heterogeneous_backends": "Load balancing across heterogeneous backends (300 rps)",
        "overhead": "Gateway overhead (300 rps, fast upstream)",
    }
    for scenario, sections in spec.items():
        sub = summary[summary.scenario == scenario]
        if sub.empty:
            continue
        lines += [f"## {titles[scenario]}", ""]
        for window, cols in sections:
            ws = sub[sub.window == window]
            cols = [c for c in cols if c in ws.columns]
            if ws.empty or not cols:
                continue
            lines.append(f"Window: `{window}`")
            lines.append("")
            lines.append("| Configuration | " + " | ".join(cols) + " |")
            lines.append("|---|" + "---:|" * len(cols))
            for cfg in ordered(ws.config):
                c = ws[ws.config == cfg]
                digits = {"jain": 3}
                lines.append(f"| {CONFIG_LABEL.get(cfg, cfg)} | "
                             + " | ".join(mean_sd(c[col], digits.get(col, 1)) for col in cols) + " |")
            lines.append("")
    (OUT / "summary.md").write_text("\n".join(lines), encoding="utf-8")


# --------------------------------------------------------------------------- figures

def style(ax, ylabel: str, xlabel: str | None = None) -> None:
    ax.spines[["top", "right"]].set_visible(False)
    ax.spines[["left", "bottom"]].set_color(GRID)
    ax.tick_params(colors=TEXT_2, labelsize=8)
    ax.grid(axis="y", color=GRID, linewidth=0.8)
    ax.set_axisbelow(True)
    ax.set_ylabel(ylabel, color=TEXT_2, fontsize=9)
    if xlabel:
        ax.set_xlabel(xlabel, color=TEXT_2, fontsize=9)


def save(fig, name: str) -> None:
    FIG.mkdir(parents=True, exist_ok=True)
    fig.savefig(FIG / f"{name}.png", dpi=200, bbox_inches="tight", facecolor="white")
    fig.savefig(FIG / f"{name}.pdf", bbox_inches="tight", facecolor="white")
    plt.close(fig)


def per_second(run: dict, cls: str | None = None, client: str | None = None) -> pd.Series:
    df = run["df"]
    if cls:
        df = df[df.cls == cls]
    if client:
        df = df[df.client == client]
    s = df.groupby(np.floor(df.t).astype(int)).size()
    return s.reindex(range(int(run["meta"]["duration"])), fill_value=0)


def p99_per_second(run: dict) -> pd.Series:
    ok = run["df"][run["df"].cls == "ok"]
    s = ok.groupby(np.floor(ok.t).astype(int)).latency_ms.quantile(0.99)
    return s.reindex(range(int(run["meta"]["duration"])))


def smooth(s: pd.Series, k: int = 3) -> pd.Series:
    return s.rolling(k, center=True, min_periods=1).mean()


def end_label(ax, x, y, text, color) -> None:
    ax.annotate(text, (x, y), xytext=(4, 0), textcoords="offset points", va="center",
                fontsize=7.5, color=TEXT, annotation_clip=False)
    ax.plot([x], [y], "o", ms=4, color=color, mec="white", mew=1.5, zorder=5)


def fig_capacity_drop(all_runs: list[dict]) -> None:
    rs = {r["config"]: r for r in all_runs if r["scenario"] == "capacity_drop" and r["rep"] == 1}
    if not rs:
        return
    fig, axes = plt.subplots(3, 1, figsize=(7.2, 7.4), sharex=True,
                             gridspec_kw={"height_ratios": [1.2, 1, 0.9]})
    dur = int(next(iter(rs.values()))["meta"]["duration"])
    for ax in axes:
        ax.axvspan(50, 90, color="#f4f4f4", zorder=0)
    cap_x, cap_y = [], []
    for a, b, c in CAPACITY["capacity_drop"]:
        cap_x += [a, b]
        cap_y += [c, c]

    ax = axes[0]
    ax.plot(cap_x, cap_y, color=TEXT_2, lw=1, ls=(0, (4, 3)), label="Upstream capacity")
    for cfg in ordered(rs):
        y = smooth(per_second(rs[cfg], "ok"))
        ax.plot(y.index, y.values, color=CONFIG_COLOR[cfg], lw=2, label=CONFIG_LABEL[cfg])
    ax.axhline(300, color=TEXT_2, lw=0.8, label="Offered load (300 req/s)")
    ax.text(70, 435, "capacity fault", ha="center", fontsize=8, color=TEXT_2)
    ax.set_ylim(0, 470)
    style(ax, "Successful req/s")
    handles, labels = ax.get_legend_handles_labels()
    last = len(handles) - 1
    order = [0, last] + list(range(1, last))  # capacity and offered load first, then configurations
    ax.legend([handles[i] for i in order], [labels[i] for i in order], fontsize=7.5, frameon=False,
              ncol=2, loc="lower left", bbox_to_anchor=(0, 1.02))

    ax = axes[1]
    for cfg in ordered(rs):
        y = p99_per_second(rs[cfg])
        ax.plot(y.index, y.values, color=CONFIG_COLOR[cfg], lw=2)
    ax.set_yscale("log")
    ax.axhline(SLO_MS, color=TEXT_2, lw=0.8)
    ax.text(1, SLO_MS * 1.12, f"{SLO_MS:.0f} ms SLO", fontsize=7.5, color=TEXT_2)
    style(ax, "p99 latency (ms)")

    ax = axes[2]
    ax.plot(cap_x, cap_y, color=TEXT_2, lw=1, ls=(0, (4, 3)))
    for cfg in ("ADAPTIVE", "ADAPTIVE_FAIR"):
        if cfg in rs and not rs[cfg]["tel"].empty:
            t = rs[cfg]["tel"]
            ax.step(t.t, t.limit, where="post", color=CONFIG_COLOR[cfg], lw=2)
    ax.set_ylim(0, 620)
    ax.set_xlim(0, dur)
    style(ax, "Admission limit (req/s)", "Time (s)")
    save(fig, "capacity_drop")


def fig_noisy_neighbor(all_runs: list[dict], summary: pd.DataFrame) -> None:
    sub = summary[(summary.scenario == "noisy_neighbor") & (summary.window == "contention")]
    if sub.empty:
        return
    clients = ["c1", "c2", "c3", "noisy"]
    client_color = dict(zip(clients, SLOTS))
    cfgs = ordered(sub.config)
    fig, ax = plt.subplots(figsize=(7.2, 3.2))
    width = 0.18
    for j, cl in enumerate(clients):
        col = f"goodput_rps[{cl}]"
        means = [sub[sub.config == c][col].mean() for c in cfgs]
        sds = [sub[sub.config == c][col].std(ddof=1) if sub[sub.config == c].rep.nunique() > 1 else 0 for c in cfgs]
        x = np.arange(len(cfgs)) + (j - 1.5) * (width + 0.02)
        ax.bar(x, means, width, color=client_color[cl], label=("noisy client" if cl == "noisy" else cl),
               yerr=sds, error_kw={"elinewidth": 0.8, "ecolor": TEXT_2, "capsize": 0})
    ax.axhline(60, color=TEXT_2, lw=0.8, ls=(0, (4, 3)), label="demand of c1–c3")
    for i, c in enumerate(cfgs):
        j = sub[sub.config == c]["jain"].mean()
        ax.text(i, -0.25, f"Jain {j:.2f}", transform=ax.get_xaxis_transform(), ha="center",
                fontsize=7.5, color=TEXT_2)
    ax.set_xticks(range(len(cfgs)), [SHORT_LABEL.get(c, c) for c in cfgs], fontsize=8, color=TEXT)
    style(ax, "Successful req/s")
    ax.legend(fontsize=7.5, frameon=False, ncol=5, loc="lower left", bbox_to_anchor=(0, 1.0))
    save(fig, "noisy_neighbor")

    rs = {r["config"]: r for r in all_runs if r["scenario"] == "noisy_neighbor" and r["rep"] == 1}
    show = [c for c in ("ADAPTIVE", "ADAPTIVE_FAIR") if c in rs]
    if show:
        fig, axes = plt.subplots(1, len(show), figsize=(7.2, 2.8), sharey=True)
        axes = np.atleast_1d(axes)
        for ax, cfg in zip(axes, show):
            ax.axvspan(40, 100, color="#f4f4f4", zorder=0)
            for cl in clients:
                y = smooth(per_second(rs[cfg], "ok", cl), 5)
                ax.plot(y.index, y.values, color=client_color[cl], lw=2,
                        label="noisy client" if cl == "noisy" else cl)
            ax.set_title(CONFIG_LABEL[cfg], fontsize=9, color=TEXT, loc="left", pad=4)
            style(ax, "Successful req/s" if cfg == show[0] else "", "Time (s)")
        axes[0].legend(fontsize=7.5, frameon=False, ncol=4, loc="lower left", bbox_to_anchor=(0, 1.08))
        save(fig, "noisy_neighbor_timeline")


def fig_weighted(summary: pd.DataFrame) -> None:
    sub = summary[(summary.scenario == "weighted") & (summary.window == "overload")]
    if sub.empty:
        return
    cfgs = ordered(sub.config)
    fig, ax = plt.subplots(figsize=(4.6, 3.0))
    width = 0.3
    for j, (cl, color) in enumerate((("premium", SLOTS[0]), ("free", SLOTS[1]))):
        means = [sub[sub.config == c][f"goodput_rps[{cl}]"].mean() for c in cfgs]
        x = np.arange(len(cfgs)) + (j - 0.5) * (width + 0.03)
        bars = ax.bar(x, means, width, color=color, label=f"{cl} (weight {'3' if cl == 'premium' else '1'})")
        for b, v in zip(bars, means):
            ax.text(b.get_x() + b.get_width() / 2, v + 4, f"{v:.0f}", ha="center", fontsize=7.5, color=TEXT)
    ax.set_xticks(range(len(cfgs)), [CONFIG_LABEL[c] for c in cfgs], fontsize=8, color=TEXT)
    style(ax, "Successful req/s")
    ax.legend(fontsize=7.5, frameon=False, loc="lower left", bbox_to_anchor=(0, 1.0), ncol=2)
    save(fig, "weighted")


def fig_latency_cdf(all_runs: list[dict], scenario: str, name: str, title: str) -> None:
    rs = [r for r in all_runs if r["scenario"] == scenario]
    if not rs:
        return
    fig, ax = plt.subplots(figsize=(5.2, 3.0))
    for cfg in ordered(r["config"] for r in rs):
        parts = []
        for r in rs:
            if r["config"] != cfg:
                continue
            a, b = r["meta"]["windows"]["steady"]
            d = r["df"]
            parts.append(d[(d.cls == "ok") & (d.t >= a) & (d.t < b)].latency_ms.to_numpy())
        lat = np.sort(np.concatenate(parts))
        if lat.size == 0:
            continue
        y = np.arange(1, lat.size + 1) / lat.size
        p99 = np.percentile(lat, 99)
        ax.plot(lat, y, color=CONFIG_COLOR[cfg], lw=2, label=f"{CONFIG_LABEL[cfg]}  (p99 {p99:,.0f} ms)")
        ax.plot([p99], [0.99], "o", ms=5, color=CONFIG_COLOR[cfg], mec="white", mew=1.5, zorder=5)
    ax.set_xscale("log")
    ax.set_ylim(0, 1.02)
    style(ax, "Fraction of requests", "Latency (ms, log scale)")
    ax.set_title(title, fontsize=9, color=TEXT, loc="left")
    ax.legend(fontsize=7.5, frameon=False, loc="lower right")
    save(fig, name)


def main() -> None:
    all_runs = runs()
    if not all_runs:
        raise SystemExit(f"no runs under {RAW}")
    summary = summarise(all_runs)
    OUT.mkdir(parents=True, exist_ok=True)
    summary.to_csv(OUT / "summary.csv", index=False)
    write_markdown(summary)
    plt.rcParams.update({"font.family": "DejaVu Sans", "axes.titleweight": "normal"})
    fig_capacity_drop(all_runs)
    fig_noisy_neighbor(all_runs, summary)
    fig_weighted(summary)
    fig_latency_cdf(all_runs, "heterogeneous_backends", "heterogeneous_backends",
                    "Two fast backends and one slow backend, 300 req/s")
    fig_latency_cdf(all_runs, "overhead", "overhead", "Latency with and without the gateway, 300 req/s")
    print((OUT / "summary.md").read_text(encoding="utf-8"))


if __name__ == "__main__":
    main()
