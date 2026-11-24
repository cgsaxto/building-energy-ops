"""AFTER_HOURS_BASELOAD_CREEP (docs/analytics.md §3): weekly night-time levels and a Theil-Sen line."""

import datetime as dt

import numpy as np
import pandas as pd
import pytest

from analytics import creep

SUNDAY = dt.date(2025, 3, 30)
P = {"creep_weeks": 4, "creep_min_rise": 0.2}


def nights(base_kw, last_day=SUNDAY, weeks=4, complete=True, seed=1) -> pd.DataFrame:
    """Hourly rows for ``weeks`` weeks up to ``last_day``; ``base_kw(week)``: week n's night load."""
    rng = np.random.default_rng(seed)
    first = last_day - dt.timedelta(days=7 * weeks - 1)
    rows = []
    for d in range(7 * weeks):
        day = first + dt.timedelta(days=d)
        for hour in range(24):
            load = base_kw(d // 7) * (1 + rng.normal(0, 0.02)) + (5.0 if 8 <= hour < 18 else 0.0)
            rows.append(
                {
                    "local_date": day,
                    "local_hour_of_week": day.weekday() * 24 + hour,
                    "kwh": load,
                    "complete": complete,
                    "planned_activity": False,
                }
            )
    return pd.DataFrame(rows)


def test_a_steady_rise_of_the_night_load_is_a_candidate_with_one_weeks_impact():
    c = creep.detect(nights(lambda w: 2.0 * (1 + 0.1 * w)), SUNDAY, P)  # +10 % a week, 30 % over 4 weeks

    assert c["type"] == "AFTER_HOURS_BASELOAD_CREEP"
    assert (c["first_day"], c["last_day"]) == ("2025-03-03", "2025-03-30")
    assert c["score"] == pytest.approx(0.3, abs=0.05)
    rise_kw = c["creep"]["end_kw"] - c["creep"]["start_kw"]
    assert c["excess_kwh"] == pytest.approx(rise_kw * 168, abs=0.01)  # one week at the higher level
    assert c["days"] == [] and len(c["creep"]["levels"]) == 4


def test_a_flat_or_falling_night_load_or_a_rise_under_the_threshold_isnt():
    assert creep.detect(nights(lambda w: 2.0), SUNDAY, P) is None
    assert creep.detect(nights(lambda w: 2.0 * (1 - 0.05 * w)), SUNDAY, P) is None
    assert creep.detect(nights(lambda w: 2.0 * (1 + 0.05 * w)), SUNDAY, P) is None  # 15 % < 20 %


def test_it_runs_once_a_week_and_only_when_the_manifest_asks_for_it():
    rising = nights(lambda w: 2.0 * (1 + 0.1 * w))
    assert creep.detect(rising, SUNDAY - dt.timedelta(days=1), P) is None  # Saturday's job
    assert creep.detect(rising, SUNDAY, {"rel_threshold": 0.1}) is None  # no creep parameters: off


def test_theil_sen_ignores_one_odd_week():
    x = np.arange(5, dtype=float)
    y = np.array([2.0, 2.0, 9.0, 2.0, 2.0])  # one week with a meter spike
    slope, intercept = creep.theil_sen(x, y)
    assert slope == 0.0 and intercept == 2.0


def test_weeks_without_enough_night_hours_dont_count_and_the_last_week_must_be_known():
    frame = nights(lambda w: 2.0 * (1 + 0.1 * w))
    frame.loc[frame["local_date"] > SUNDAY - dt.timedelta(days=4), "complete"] = False
    assert creep.detect(frame, SUNDAY, P) is None  # this week has only 3 of 7 nights


def test_with_the_step_condition_one_jump_isnt_a_creep_but_a_steady_rise_is():
    p = {"creep_weeks": 6, "creep_min_rise": 0.1, "creep_max_step_share": 0.5}
    step = nights(lambda w: 2.0 if w < 3 else 2.6, weeks=6)  # lights left on from week 3: +30 % at once
    steady = nights(lambda w: 2.0 * (1 + 0.06 * w), weeks=6)  # +6 % a week

    assert creep.detect(step, SUNDAY, {k: v for k, v in p.items() if k != "creep_max_step_share"}) is not None
    assert creep.detect(step, SUNDAY, p) is None
    found = creep.detect(steady, SUNDAY, p)
    assert found is not None and found["creep"]["largest_step_share"] < 0.5


def test_the_largest_step_share():
    assert creep.largest_step_share(np.array([2.0, 2.0, 2.6, 2.6]), 0.6) == pytest.approx(1.0)
    assert creep.largest_step_share(np.array([2.0, 2.2, 2.4, 2.6]), 0.6) == pytest.approx(1 / 3)
