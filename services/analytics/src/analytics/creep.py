"""``AFTER_HOURS_BASELOAD_CREEP`` (docs/analytics.md §3, ANA-04): the night-time base load rising week
after week.

For each of the last ``creep_weeks`` weeks up to the job's last evaluated day: the 10th percentile of the
night-time (00:00-05:00 local) hourly kWh, i.e. average kW, on complete hours outside planned activities. A
week needs 80 % of its night hours. Through those weekly levels, a Theil-Sen line (median of pairwise slopes,
robust to a single odd week). A candidate when the slope is positive and the line's rise from the first week
to the last is more than ``creep_min_rise`` of its first-week level.

**Impact is one week's**: ``excess_kwh`` is the rise in kW times 168 hours, the energy the higher base load
adds in a week at its current level; core-api prices it for severity like a weekend's excess.

Runs once a week, on the job whose evaluation ends on a Sunday, and only when the manifest carries the creep
parameters. It needs no baseline model: the night-time level is measured, not predicted. Candidates' days are
not excluded from training: a gradual base-load shift spans weeks, and excluding it would empty the training
window of the non-working-day detector, which this detector doesn't replace.
"""

from __future__ import annotations

import datetime as dt

import numpy as np
import pandas as pd

CANDIDATE_TYPE = "AFTER_HOURS_BASELOAD_CREEP"
NIGHT_HOURS = (0, 1, 2, 3, 4)
MIN_NIGHT_SHARE = 0.8
MIN_WEEKS = 3
HOURS_PER_WEEK = 168


def enabled(p: dict) -> bool:
    return "creep_weeks" in p and "creep_min_rise" in p


def weekly_levels(
    frame: pd.DataFrame, last_day: dt.date, weeks: int, *, quantile: float = 10.0
) -> list[dict]:
    """Oldest first: each week's last day and its night-time quantile kW (None: too few hours)."""
    hour = frame["local_hour_of_week"].to_numpy() % 24
    night = frame[
        np.isin(hour, NIGHT_HOURS) & frame["complete"].to_numpy() & ~frame["planned_activity"].to_numpy()
    ]
    out = []
    for i in range(weeks - 1, -1, -1):
        end = last_day - dt.timedelta(weeks=i)
        start = end - dt.timedelta(days=6)
        kwh = night.loc[night["local_date"].between(start, end), "kwh"].to_numpy(dtype=float)
        enough = len(kwh) >= MIN_NIGHT_SHARE * 7 * len(NIGHT_HOURS)
        out.append({"week_ending": end, "level_kw": float(np.percentile(kwh, quantile)) if enough else None})
    return out


def theil_sen(x: np.ndarray, y: np.ndarray) -> tuple[float, float]:
    """Slope and intercept: median of pairwise slopes, median of the residual intercepts."""
    i, j = np.triu_indices(len(x), k=1)
    slope = float(np.median((y[j] - y[i]) / (x[j] - x[i])))
    return slope, float(np.median(y - slope * x))


def largest_step_share(levels: np.ndarray, rise_kw: float) -> float:
    """The largest rise between consecutive known weeks, as a share of the line's whole rise: about
    1 / (weeks - 1) for a steady creep, close to 1 for a single step."""
    jumps = np.diff(levels)
    return float(max(jumps.max(), 0.0) / rise_kw) if len(jumps) and rise_kw > 0 else 0.0


def detect(frame: pd.DataFrame, last_day: dt.date, p: dict, *, quantile: float = 10.0) -> dict | None:
    if not enabled(p) or last_day.weekday() != 6:  # once a week: the job ending on a Sunday
        return None
    weeks = int(p["creep_weeks"])
    levels = weekly_levels(frame, last_day, weeks, quantile=quantile)
    known = [(n, w["level_kw"]) for n, w in enumerate(levels) if w["level_kw"] is not None]
    if len(known) < MIN_WEEKS or levels[-1]["level_kw"] is None:
        return None
    x, y = np.array([k[0] for k in known], dtype=float), np.array([k[1] for k in known])
    slope, intercept = theil_sen(x, y)
    start_kw, end_kw = intercept, intercept + slope * (weeks - 1)
    if slope <= 0 or start_kw <= 0:
        return None
    rise = (end_kw - start_kw) / start_kw
    if rise <= p["creep_min_rise"]:
        return None
    step = largest_step_share(y, end_kw - start_kw)
    if "creep_max_step_share" in p and step > p["creep_max_step_share"]:
        return None  # one jump, not a creep: e.g. lights left on, which the weekend detector reports
    first_day = levels[0]["week_ending"] - dt.timedelta(days=6)
    return {
        "type": CANDIDATE_TYPE,
        "first_day": first_day.isoformat(),
        "last_day": last_day.isoformat(),
        "actual_kwh": round(end_kw * HOURS_PER_WEEK, 3),
        "expected_kwh": round(start_kw * HOURS_PER_WEEK, 3),
        "excess_kwh": round((end_kw - start_kw) * HOURS_PER_WEEK, 3),
        "score": round(rise, 4),
        "days": [],
        "unassessed_days": [],
        "creep": {
            "weeks": weeks,
            "slope_kw_per_week": round(slope, 4),
            "start_kw": round(start_kw, 4),
            "end_kw": round(end_kw, 4),
            "largest_step_share": round(step, 4),
            "levels": [
                {
                    "week_ending": w["week_ending"].isoformat(),
                    "level_kw": None if w["level_kw"] is None else round(w["level_kw"], 4),
                }
                for w in levels
            ],
        },
    }
