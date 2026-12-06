"""
The learning components of Engine's hybrid traffic management.

* TrustModel - Isolation Forest (unsupervised) over three per-client behaviour features. It
  learns what normal client traffic looks like from live telemetry, without labels, and turns
  how abnormal a client looks into a trust score that rises back as behaviour normalises.
* Forecaster - Holt's damped-trend exponential smoothing of a route's demand, predicting the
  next 30 s and when demand will exceed the capacity the gateway has learned. Its accuracy is
  tracked against a naive "no change" forecast.

`decide_trust` combines the model with two explicit rules (the hybrid part): a client's rate
limit is only tightened when the model finds its behaviour abnormal *and* it stands out from
its peers *and* asks for more than an equal share of capacity. The model supplies judgement;
the rules keep its effect bounded and explainable.
"""
from __future__ import annotations

import math
import warnings
from collections import deque
from dataclasses import dataclass

import numpy as np
from sklearn.ensemble import IsolationForest

FEATURES = ("relative_surge", "peer_ratio", "share")


# --------------------------------------------------------------------------- features

class ClientHistory:
    """Demand history of one client (one sample per tick).

    `baseline` holds only samples taken while the client was trusted, so an attacker's flood
    never becomes its "usual" rate; `ticks` counts every sample seen.
    """

    def __init__(self, window: int = 150):
        self.baseline: deque = deque(maxlen=window)     # ~5 minutes at 2 s ticks
        self.ticks = 0

    def add(self, rate: float, trusted: bool) -> None:
        self.ticks += 1
        if trusted:
            self.baseline.append(rate)

    def usual_rate(self) -> float:
        """What this client normally sends (median of its trusted history; 0 if none)."""
        return float(np.median(self.baseline)) if self.baseline else 0.0


def surge(rate: float, usual: float) -> float:
    """log of the client's rate vs. its own usual rate."""
    return math.log((rate + 1.0) / (usual + 1.0))


def features(rate: float, usual: float, peer_median: float, total: float, route_surge: float) -> list[float]:
    """Scale-free description of one client's behaviour in one tick.

    relative_surge  how much more the client grew than the typical client on the route
                    (in a global traffic spike everyone grows, so nobody stands out)
    peer_ratio      log of rate vs. the median client on the same route
    share           fraction of the route's traffic coming from this client
    """
    return [
        surge(rate, usual) - route_surge,
        math.log((rate + 1.0) / (peer_median + 1.0)),
        rate / total if total > 0 else 0.0,
    ]


# --------------------------------------------------------------------------- trust model

class TrustModel:
    """Isolation Forest retrained periodically on recent behaviour judged normal."""

    def __init__(self, max_rows: int = 3000, min_rows: int = 30, refit_every: int = 15, seed: int = 7):
        self.rows: deque = deque(maxlen=max_rows)
        self.min_rows = min_rows
        self.refit_every = refit_every
        self.seed = seed
        self.model: IsolationForest | None = None
        self.threshold = 0.5     # anomaly score above which behaviour counts as unusual
        self.span = 0.1          # score distance from the threshold to "as isolated as it gets"
        self.fits = 0
        self._since_fit = 0

    @property
    def ready(self) -> bool:
        return self.model is not None

    def learn(self, rows: list[list[float]]) -> bool:
        """Adds rows considered normal; refits when due. Returns True when it refitted."""
        self.rows.extend(rows)
        self._since_fit += 1
        if len(self.rows) >= self.min_rows and (self.model is None or self._since_fit >= self.refit_every):
            self.fit()
            return True
        return False

    def fit(self) -> None:
        x = np.asarray(self.rows, dtype=float)
        # A little jitter keeps the forest from treating tiny measurement noise as structure.
        x = x + np.random.default_rng(self.seed + self.fits).normal(0, 0.02, x.shape)
        self.model = IsolationForest(n_estimators=200, max_samples=256, random_state=self.seed).fit(x)
        # Calibrate on the training data itself: 98% of normal behaviour scores below the
        # threshold, so ordinary clients sit at abnormality 0.
        train = -self.model.score_samples(x)
        self.threshold = float(np.quantile(train, 0.98))
        # The forest's score saturates for points far outside the training data; measure that
        # ceiling with a synthetic far-away point so "clearly abnormal" maps to 1.
        far = x.max(axis=0) + 10 * (x.std(axis=0) + 1)
        ceiling = float(-self.model.score_samples(far.reshape(1, -1))[0])
        self.span = max(0.02, ceiling - self.threshold)
        self.fits += 1
        self._since_fit = 0

    def abnormality(self, rows: list[list[float]]) -> np.ndarray:
        """0 (typical) .. 1 (clearly abnormal). Isolation Forest's anomaly score grows as a point
        gets easier to isolate from the normal behaviour it was trained on. Calibrated on each
        training: scores up to the 98th percentile of normal behaviour map to 0, the score of a
        point far outside everything seen maps to 1."""
        if self.model is None or not rows:
            return np.zeros(len(rows))
        s = -self.model.score_samples(np.asarray(rows, dtype=float))
        return np.clip((s - self.threshold) / self.span, 0.0, 1.0)


@dataclass
class TrustDecision:
    trust: float          # smoothed trust 0..1
    restricted: bool      # rate limit tightened
    factor: float         # weight multiplier sent to the gateway
    reason: str


TRUST_LIMIT = 0.5          # below this a client counts as untrusted
PEER_RATIO_MIN = 2.0       # sends at least twice what the typical client sends
FAIR_SHARE_MIN = 1.2       # asks for at least 1.2x an equal share of capacity
MIN_FACTOR = 0.1
TRUST_FALL = 0.5           # trust moves fast down...
TRUST_RISE = 0.08          # ...and recovers slowly


def update_trust(previous: float, abnormality: float) -> float:
    target = 1.0 - abnormality
    rate = TRUST_FALL if target < previous else TRUST_RISE
    return previous + (target - previous) * rate


def decide_trust(trust: float, rate: float, peer_median: float, usual: float, limit: float,
                 n_clients: int) -> TrustDecision:
    equal_share = limit / max(1, n_clients) if limit > 0 else float("inf")
    stands_out = rate >= PEER_RATIO_MIN * max(peer_median, 1.0)
    over_share = rate >= FAIR_SHARE_MIN * equal_share
    restricted = trust < TRUST_LIMIT and stands_out and over_share
    if restricted:
        factor = max(MIN_FACTOR, trust)
        reason = (f"{rate:.0f} req/s = {rate / max(peer_median, 1.0):.1f}x a typical client, "
                  f"{rate / max(usual, 1.0):.1f}x its own usual rate")
    else:
        factor = 1.0
        if trust < TRUST_LIMIT:
            reason = "unusual pattern, but not taking more than its share"
        elif trust < 0.9:
            reason = "recovering"
        else:
            reason = "normal"
    return TrustDecision(trust=float(trust), restricted=restricted, factor=float(factor), reason=reason)


def plannable_demand(rate: float, trust: float, restricted: bool, peer_median: float) -> float:
    """How much of a client's traffic the capacity planner should plan for.

    A trusted client counts in full only while it does not stand out from its peers. A client
    that suddenly sends several times what a typical client sends counts only as a typical
    client, even before its trust has fallen (its first reading after a quiet spell is only
    partly in the moving average, so the model may not be alarmed yet). In a genuine spike
    everyone grows together and nobody stands out, so all of it is planned for.
    """
    stands_out = rate >= PEER_RATIO_MIN * max(peer_median, 1.0)
    if trust >= 0.8 and not restricted and not stands_out:
        return rate
    return min(rate, peer_median)


# --------------------------------------------------------------------------- forecasting

class Forecaster:
    """Holt's damped-trend exponential smoothing of one route's demand."""

    def __init__(self, step_seconds: float = 2.0, window: int = 45, horizon_seconds: int = 30,
                 check_seconds: int = 10):
        self.step = step_seconds
        self.series: deque = deque(maxlen=window)    # ~90 s of history
        self.horizon_steps = max(1, int(round(horizon_seconds / step_seconds)))
        self.check_steps = max(1, int(round(check_seconds / step_seconds)))
        # (due tick, predicted by model, predicted by "no change") for accuracy tracking
        self._pending: deque = deque()
        self._tick = 0
        self.errors = {"holt": deque(maxlen=60), "naive": deque(maxlen=60)}

    def add(self, rate: float) -> None:
        rate = max(0.0, rate)
        self.series.append(rate)
        self._tick += 1
        while self._pending and self._pending[0][0] <= self._tick:
            _, model, naive = self._pending.popleft()
            self.errors["holt"].append(abs(model - rate))
            self.errors["naive"].append(abs(naive - rate))

    def forecast(self) -> np.ndarray:
        """Predicted demand for each future step up to the horizon."""
        y = np.asarray(self.series, dtype=float)
        if len(y) < 8 or np.ptp(y) < 1e-6:
            path = np.full(self.horizon_steps, y[-1] if len(y) else 0.0)
        else:
            from statsmodels.tsa.holtwinters import ExponentialSmoothing
            with warnings.catch_warnings():
                warnings.simplefilter("ignore")
                try:
                    fit = ExponentialSmoothing(y, trend="add", damped_trend=True,
                                               initialization_method="estimated").fit()
                    path = np.asarray(fit.forecast(self.horizon_steps), dtype=float)
                except Exception:   # numerical trouble: fall back to the last value
                    path = np.full(self.horizon_steps, y[-1])
            if not np.all(np.isfinite(path)):
                path = np.full(self.horizon_steps, y[-1])
        # A sudden step makes the trend term overshoot; never predict beyond twice the highest
        # demand seen in the window.
        path = np.clip(path, 0.0, 2.0 * float(y.max()) if len(y) else None)
        if len(y):
            self._pending.append((self._tick + self.check_steps, float(path[self.check_steps - 1]), float(y[-1])))
        return path

    def mae(self, name: str) -> float:
        e = self.errors[name]
        return float(np.mean(e)) if e else float("nan")

    def overload_eta(self, path: np.ndarray, capacity: float, current: float) -> float:
        """Seconds until demand is predicted to exceed capacity; 0 if it already does, -1 if never."""
        if capacity <= 0:
            return -1.0
        if current > capacity:
            return 0.0
        above = np.nonzero(path > capacity)[0]
        return float((above[0] + 1) * self.step) if above.size else -1.0
