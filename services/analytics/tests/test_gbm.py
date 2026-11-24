"""The LightGBM challenger (ADR-0012): same interface as TOWT, deterministic, no lagged consumption."""

import numpy as np
import pandas as pd
import pytest

from analytics import baseline, gbm

pytest.importorskip("lightgbm")

DUBLIN = (53.428, -6.241)


def hours(weeks: int, seed: int = 1) -> pd.DataFrame:
    n = weeks * 168
    t = pd.date_range("2025-01-06T00:00Z", periods=n, freq="h")
    local = t.tz_convert("Europe/Dublin")
    how = local.day_of_week * 24 + local.hour
    working = (how // 24) < 5
    occupied = working & (local.hour >= 8) & (local.hour < 18)
    temp = 8 + 5 * np.sin(np.arange(n) / 24 * 2 * np.pi)
    kwh = (
        2
        + 6 * occupied
        + 0.3 * np.maximum(15 - temp, 0) * occupied
        + np.random.default_rng(seed).normal(0, 0.2, n)
    )
    return pd.DataFrame(
        {
            "hour_start_utc": t.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "local_hour_of_week": how,
            "day_type": np.where(working, "WORKING", "NON_WORKING"),
            "occupied": occupied,
            "planned_activity": False,
            "air_temp_c": temp,
            "kwh": kwh,
        }
    )


def test_the_challenger_learns_the_profile_and_reports_like_towt():
    frame = hours(9)
    training, week = frame.iloc[: 8 * 168], frame.iloc[8 * 168 :]
    chosen = baseline.choose(frame, "LIGHTGBM", location=DUBLIN)

    model = chosen.fit(training)
    expected = chosen.predict(model, week)

    assert chosen.name == "LIGHTGBM"
    assert model.passes_ashrae_g14 and model.hours == 8 * 168 and model.parameters > 0
    error = week["kwh"] - expected["expected"]
    assert float(np.sqrt(np.mean(error**2))) / float(week["kwh"].mean()) < 0.1
    assert (expected["lower"] < expected["expected"]).all() and (
        expected["expected"] < expected["upper"]
    ).all()


def test_the_same_data_gives_the_same_model():
    frame = hours(8)
    a = baseline.choose(frame, "LIGHTGBM", location=DUBLIN)
    first, second = a.predict(a.fit(frame), frame), a.predict(a.fit(frame), frame)
    pd.testing.assert_frame_equal(first, second)


def test_the_challenger_needs_the_buildings_location():
    with pytest.raises(ValueError, match="latitude"):
        baseline.choose(hours(1), "LIGHTGBM")


def test_lagged_consumption_is_never_a_feature():
    assert not any("kwh" in f for f in gbm.FEATURES)


def test_the_hour_of_week_slot_is_learnt_with_few_rows_per_slot():
    # Two weeks: two rows per slot. LightGBM's default 100 rows per category group would ignore the slot.
    frame = hours(3)
    chosen = baseline.choose(frame, "LIGHTGBM", location=DUBLIN)
    model = chosen.fit(frame.iloc[: 2 * 168])
    week = frame.iloc[2 * 168 :]
    error = week["kwh"] - chosen.predict(model, week)["expected"]
    assert float(np.sqrt(np.mean(error**2))) / float(week["kwh"].mean()) < 0.15
