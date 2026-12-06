"""Behaviour of the trust model, the hybrid rules and the forecaster.

    python -m pytest ml/tests
"""
import math
import random

import numpy as np
import pytest

from engine_ml.models import (Forecaster, TrustModel, TRUST_LIMIT, decide_trust, features, plannable_demand, surge,
                              update_trust)

USUAL = {"web": 35.0, "mobile": 25.0, "partner": 20.0}


def snapshot(rates: dict, usual: dict) -> dict:
    """Feature rows for one tick, the way the service builds them."""
    med = float(np.median(list(rates.values())))
    total = sum(rates.values())
    rs = float(np.median([surge(r, usual.get(c, 0.0)) for c, r in rates.items()]))
    return {c: features(r, usual.get(c, 0.0), med, total, rs) for c, r in rates.items()}


@pytest.fixture(scope="module")
def model() -> TrustModel:
    rng = random.Random(3)
    m = TrustModel()
    for _ in range(150):
        g = rng.uniform(0.9, 1.1)
        rates = {c: u * g * rng.uniform(0.8, 1.2) for c, u in USUAL.items()}
        m.rows.extend(snapshot(rates, USUAL).values())
    m.fit()
    return m


def abnormality(model, rates, usual=USUAL):
    rows = snapshot(rates, usual)
    return dict(zip(rows, model.abnormality(list(rows.values()))))


def test_normal_traffic_is_not_abnormal(model):
    assert max(abnormality(model, {"web": 36, "mobile": 24, "partner": 21}).values()) == 0


def test_global_spike_is_not_blamed_on_anyone(model):
    # Everyone grows 2.4x together: a load problem, not a misbehaving client.
    assert max(abnormality(model, {"web": 84, "mobile": 60, "partner": 48}).values()) < 0.2


def test_new_flooding_client_is_clearly_abnormal(model):
    a = abnormality(model, {"web": 36, "mobile": 24, "partner": 21, "bot": 400})
    assert a["bot"] > 0.9
    assert max(a[c] for c in USUAL) < 0.2


def test_attacker_keeps_standing_out_when_its_flood_is_not_learned(model):
    # The bot's baseline holds only trusted samples, so its usual rate stays near zero.
    a = abnormality(model, {"web": 36, "mobile": 24, "partner": 21, "bot": 400}, {**USUAL, "bot": 2.0})
    assert a["bot"] > 0.9


def test_trust_falls_fast_and_recovers_slowly():
    t = 1.0
    for _ in range(3):
        t = update_trust(t, 1.0)
    assert t < 0.2
    ticks = 0
    while t < 0.9:
        t = update_trust(t, 0.0)
        ticks += 1
    assert ticks > 15


def test_rules_only_restrict_clients_that_take_more_than_their_share():
    # Untrusted and flooding: restricted, factor equals trust.
    d = decide_trust(0.2, rate=400, peer_median=25, usual=0, limit=180, n_clients=4)
    assert d.restricted and d.factor == pytest.approx(0.2)
    # Untrusted but small: unusual, not restricted.
    d = decide_trust(0.2, rate=30, peer_median=25, usual=10, limit=180, n_clients=4)
    assert not d.restricted and d.factor == 1.0
    # Trusted heavy user: never restricted by the ML path (fair sharing still applies).
    d = decide_trust(0.95, rate=400, peer_median=25, usual=400, limit=180, n_clients=4)
    assert not d.restricted
    assert TRUST_LIMIT == 0.5


def test_forecaster_sees_a_ramp_coming():
    f = Forecaster(step_seconds=2, horizon_seconds=30)
    for i in range(30):
        f.add(80 + (3 * (i - 15) if i >= 15 else 0))   # flat, then +1.5 req/s every second
    assert f.series[-1] == 122
    path = f.forecast()
    assert path[-1] > f.series[-1] + 20                # keeps rising
    eta = f.overload_eta(path, capacity=150, current=f.series[-1])
    assert 0 < eta <= 30
    assert f.overload_eta(np.full(15, 100.0), capacity=180, current=100) == -1
    assert f.overload_eta(path, capacity=100, current=150) == 0


def test_forecaster_beats_no_change_guess_on_trends():
    f = Forecaster(step_seconds=2, horizon_seconds=30)
    rng = random.Random(5)
    for i in range(120):
        level = 80 + 60 * math.sin(i / 15)
        f.add(level + rng.gauss(0, 3))
        f.forecast()
    assert f.mae("holt") < f.mae("naive")


def test_forecast_never_runs_away_after_a_step():
    f = Forecaster()
    for i in range(20):
        f.add(80 if i < 18 else 480)
    assert f.forecast().max() <= 2 * 480


def test_planner_ignores_a_client_that_suddenly_stands_out():
    # A quiet client starts flooding: its first readings may still look trusted, but it already
    # sends several times what a typical client sends, so only a typical client's rate counts.
    assert plannable_demand(30.0, 0.9, False, peer_median=7.0) == 7.0
    assert plannable_demand(60.0, 0.3, True, peer_median=7.0) == 7.0
    # In a genuine spike everyone grows together: nobody stands out and all of it is planned for.
    peers = [28.0, 21.0, 14.0]
    median = sorted(peers)[1]
    assert sum(plannable_demand(r, 1.0, False, median) for r in peers) == sum(peers)
