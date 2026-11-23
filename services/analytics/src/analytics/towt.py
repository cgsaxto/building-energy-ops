"""Time-of-week-and-temperature baseline (docs/analytics.md §2, ADR-0012).

Design matrix, one row per building-hour:

* 120 indicators: Monday-Friday x 24 hours, used on working days;
* 24 indicators: one profile for every non-working day (weekends and holidays look like Sundays);
* planned-activity hours on a non-working day use the Monday-Friday mean for that hour (0.2 on each of the
  five weekday indicators);
* 6 + 6 piecewise-linear temperature terms (knots 5/10/15/20/25 °C), separately for occupied and unoccupied
  hours. A segment with fewer than 20 training hours of its group is merged into its neighbour (CalTRACK's
  hourly rule), so no slope is fitted to a handful of hours and then multiplied by a temperature outside them;
  beyond the outermost supported knot, the outer segment's slope continues. Merged segments' columns stay in
  the design as zeros, so the column layout doesn't change.
* With ``separate_non_working``, the unoccupied hours of non-working days get 6 terms of their own:
  "unoccupied" otherwise mixes working days' HVAC shoulder hours, whose load follows the temperature, with
  non-working days, whose load hardly does. Detection uses it (chosen in Phase 6b-2); verification still uses
  the shared terms until Phase 6c evaluates it there.

Fitted by ordinary least squares; prediction intervals use the usual OLS formula, with 1.96 standing in
for the t quantile (training sets have hundreds of degrees of freedom).

The design is often rank-deficient: a temperature segment no training hour reaches is an all-zero column,
and one every hour reaches (e.g. never below 5 °C) is constant, a combination of the hour indicators. Both the
fit and the leverage therefore come from one SVD of the design with numpy's ``lstsq`` cutoff, giving the
minimum-norm solution. Leverage is a sum of squares in the kept directions, so it is never negative. Inverting
``XᵀX`` instead squares the condition number, and on some BLAS builds gave negative leverage, so NaN bands.
"""

from __future__ import annotations

from dataclasses import dataclass

import numpy as np
import pandas as pd

KNOTS = (5.0, 10.0, 15.0, 20.0, 25.0)
WEEKDAY_BINS = 120
NON_WORKING_BINS = 24
TEMP_TERMS = len(KNOTS) + 1
COLUMNS = WEEKDAY_BINS + NON_WORKING_BINS + 2 * TEMP_TERMS
Z_95 = 1.96
MIN_SEGMENT_HOURS = 20

# ASHRAE Guideline 14, hourly calibration criteria.
MAX_CV_RMSE = 0.30
MAX_ABS_NMBE = 0.10


def temperature_basis(t: np.ndarray, knots: tuple[float, ...] = KNOTS) -> np.ndarray:
    """Piecewise-linear terms with the given knots, padded with zero columns to ``TEMP_TERMS``."""
    t = np.asarray(t, dtype=float)
    if not knots:
        columns = [t]
    else:
        columns = [np.minimum(t, knots[0])]
        for low, high in zip(knots[:-1], knots[1:], strict=True):
            columns.append(np.clip(t - low, 0.0, high - low))
        columns.append(np.maximum(t - knots[-1], 0.0))
    columns += [np.zeros_like(t)] * (TEMP_TERMS - len(columns))
    return np.column_stack(columns)


def supported_knots(t: np.ndarray, knots: tuple = KNOTS, min_hours: int = MIN_SEGMENT_HOURS) -> tuple:
    """Removes knots until every segment holds at least ``min_hours`` of the temperatures ``t``: the sparsest
    segment is merged into whichever neighbour has fewer hours (the lower one on a tie)."""
    t = np.asarray(t, dtype=float)
    kept = list(knots)
    while kept:
        edges = [-np.inf, *kept, np.inf]
        counts = [int(((t > lo) & (t <= hi)).sum()) for lo, hi in zip(edges[:-1], edges[1:], strict=True)]
        i = int(np.argmin(counts))
        if counts[i] >= min_hours:
            break
        if i == 0:
            del kept[0]
        elif i == len(counts) - 1 or counts[i - 1] <= counts[i + 1]:
            del kept[i - 1]
        else:
            del kept[i]
    return tuple(kept)


def temperature_groups(frame: pd.DataFrame, separate_non_working: bool) -> list[np.ndarray]:
    """Row masks, one per set of temperature terms: occupied and unoccupied hours, or occupied, unoccupied on
    working days and unoccupied on non-working days."""
    occupied = frame["occupied"].to_numpy(dtype=bool)
    if not separate_non_working:
        return [occupied, ~occupied]
    non_working = ~frame["day_type"].eq("WORKING").to_numpy()
    return [occupied, ~occupied & ~non_working, ~occupied & non_working]


def design(frame: pd.DataFrame, knots: tuple = (KNOTS, KNOTS)) -> np.ndarray:
    """``knots``: one tuple per temperature group; three groups mean ``separate_non_working``."""
    n = len(frame)
    x = np.zeros((n, WEEKDAY_BINS + NON_WORKING_BINS + len(knots) * TEMP_TERMS))
    how = frame["local_hour_of_week"].to_numpy()
    hour, weekday = how % 24, how // 24
    working = frame["day_type"].eq("WORKING").to_numpy() & (weekday < 5)
    planned = frame["planned_activity"].to_numpy(dtype=bool) & ~working
    other = ~working & ~planned
    rows = np.arange(n)
    x[rows[working], (weekday * 24 + hour)[working]] = 1.0
    for day in range(5):
        x[rows[planned], day * 24 + hour[planned]] = 0.2
    x[rows[other], WEEKDAY_BINS + hour[other]] = 1.0
    temperature = frame["air_temp_c"].to_numpy()
    groups = temperature_groups(frame, separate_non_working=len(knots) == 3)
    for g, (mask, group_knots) in enumerate(zip(groups, knots, strict=True)):
        start = WEEKDAY_BINS + NON_WORKING_BINS + g * TEMP_TERMS
        x[:, start : start + TEMP_TERMS] = temperature_basis(temperature, group_knots) * mask[:, None]
    return x


@dataclass(frozen=True)
class Model:
    beta: np.ndarray
    leverage_basis: np.ndarray  # V_r / s_r: leverage(x) = |x @ leverage_basis|^2
    sigma: float
    hours: int
    parameters: int
    cv_rmse: float
    nmbe: float
    knots: tuple = (KNOTS, KNOTS)  # supported knots per temperature group (temperature_groups)

    @property
    def passes_ashrae_g14(self) -> bool:
        return bool(self.cv_rmse <= MAX_CV_RMSE and abs(self.nmbe) <= MAX_ABS_NMBE)  # plain bool for JSON


def fit(training: pd.DataFrame, separate_non_working: bool = False) -> Model:
    temperature = training["air_temp_c"].to_numpy(dtype=float)
    knots = tuple(supported_knots(temperature[m]) for m in temperature_groups(training, separate_non_working))
    x = design(training, knots)
    y = training["kwh"].to_numpy(dtype=float)
    u, s, vt = np.linalg.svd(x, full_matrices=False)
    keep = s > s[0] * max(x.shape) * np.finfo(float).eps  # the cutoff lstsq(rcond=None) uses
    rank = int(keep.sum())
    beta = vt[keep].T @ ((u[:, keep].T @ y) / s[keep])
    residuals = y - x @ beta
    dof = max(len(y) - rank, 1)
    sse = float(residuals @ residuals)
    sigma = (sse / dof) ** 0.5
    mean = float(y.mean())
    return Model(
        beta=beta,
        leverage_basis=vt[keep].T / s[keep],
        sigma=sigma,
        hours=len(y),
        parameters=rank,
        cv_rmse=sigma / mean,
        nmbe=float(residuals.sum()) / (dof * mean),
        knots=knots,
    )


def predict(model: Model, frame: pd.DataFrame) -> pd.DataFrame:
    x = design(frame, model.knots)
    expected = x @ model.beta
    leverage = np.square(x @ model.leverage_basis).sum(axis=1)
    half_width = Z_95 * model.sigma * np.sqrt(1.0 + leverage)
    return pd.DataFrame(
        {"expected": expected, "lower": expected - half_width, "upper": expected + half_width},
        index=frame.index,
    )
