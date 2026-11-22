"""Out-of-sample baseline error (docs/analytics.md §5: CV(RMSE), NMBE per building on held-out weeks).

Each week (Monday to Sunday) is predicted by a model trained on the 8 weeks before it, as production trains.
This measures the model, not the detector, so both training and scoring use only days without any injected
event: on fault days the "right" prediction is the normal building, which the data can't show. Scored on
complete hours. Per building, over the split's weeks: CV(RMSE) = RMSE / mean actual, NMBE = Σ(actual -
predicted) / (n · mean actual), the ASHRAE Guideline 14 definitions without the in-sample degrees of freedom.
"""

from __future__ import annotations

import datetime as dt

import numpy as np
from analytics import towt

from evaluation.data import SPLITS, Benchmark, BuildingData
from evaluation.detect import TRAINING_WEEKS


def event_days(bench: Benchmark, code: str) -> set[dt.date]:
    t = bench.truth
    mine = t[t["building"] == code]
    return set(mine.loc[mine["kwh"] != mine["kwh_without_events"], "day"]) | bench.planned_days(code)


def weeks(split: str) -> list[dt.date]:
    lo, hi = SPLITS[split]
    monday = lo + dt.timedelta(days=(7 - lo.weekday()) % 7)
    out = []
    while monday + dt.timedelta(days=6) <= hi:
        out.append(monday)
        monday += dt.timedelta(weeks=1)
    return out


def building_error(bench: Benchmark, b: BuildingData, split: str, fit=towt.fit, predict=towt.predict) -> dict:
    """``fit``/``predict`` default to TOWT; the challenger plugs in here (ADR-0012: same data, same rules)."""
    frame = b.frame
    clean = ~frame["local_date"].isin(event_days(bench, b.code)) & frame["complete"] & ~frame["excluded"]
    actual, predicted = [], []
    for monday in weeks(split):
        start = monday - dt.timedelta(weeks=TRAINING_WEEKS)
        training = frame[clean & frame["local_date"].between(start, monday - dt.timedelta(days=1))]
        week = frame[clean & frame["local_date"].between(monday, monday + dt.timedelta(days=6))]
        if len(training) < 4 * 168 * 0.8 or week.empty:  # min_training_weeks, as detection requires
            continue
        model = fit(training)
        actual.append(week["kwh"].to_numpy(dtype=float))
        predicted.append(predict(model, week)["expected"].to_numpy(dtype=float))
    y, p = np.concatenate(actual), np.concatenate(predicted)
    mean = float(y.mean())
    cv = float(np.sqrt(np.mean((y - p) ** 2)) / mean)
    nmbe = float((y - p).sum() / (len(y) * mean))
    return {
        "building": b.code,
        "hours": len(y),
        "cv_rmse": round(cv, 4),
        "nmbe": round(nmbe, 4),
        "passes_ashrae_g14": cv <= towt.MAX_CV_RMSE and abs(nmbe) <= towt.MAX_ABS_NMBE,
    }


def summary(per_building: list[dict]) -> dict:
    cv = np.array([r["cv_rmse"] for r in per_building])
    nmbe = np.array([r["nmbe"] for r in per_building])
    return {
        "buildings": len(per_building),
        "cv_rmse": {"median": round(float(np.median(cv)), 4), "p90": round(float(np.percentile(cv, 90)), 4)},
        "abs_nmbe": {
            "median": round(float(np.median(abs(nmbe))), 4),
            "p90": round(float(np.percentile(abs(nmbe), 90)), 4),
        },
        "share_passing_ashrae": round(float(np.mean([r["passes_ashrae_g14"] for r in per_building])), 3),
    }
