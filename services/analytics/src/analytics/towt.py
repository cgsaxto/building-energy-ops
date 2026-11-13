"""Time-of-week-and-temperature baseline (docs/analytics.md §2, ADR-0012).

Design matrix, one row per building-hour:

* 120 indicators: Monday-Friday x 24 hours, used on working days;
* 24 indicators: one profile for every non-working day (weekends and holidays look like Sundays);
* planned-activity hours on a non-working day use the Monday-Friday mean for that hour (0.2 on each of the
  five weekday indicators);
* 6 + 6 piecewise-linear temperature terms (knots 5/10/15/20/25 °C), separately for occupied and unoccupied
  hours.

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

# ASHRAE Guideline 14, hourly calibration criteria.
MAX_CV_RMSE = 0.30
MAX_ABS_NMBE = 0.10


def temperature_basis(t: np.ndarray) -> np.ndarray:
    t = np.asarray(t, dtype=float)
    columns = [np.minimum(t, KNOTS[0])]
    for low, high in zip(KNOTS[:-1], KNOTS[1:], strict=True):
        columns.append(np.clip(t - low, 0.0, high - low))
    columns.append(np.maximum(t - KNOTS[-1], 0.0))
    return np.column_stack(columns)


def design(frame: pd.DataFrame) -> np.ndarray:
    n = len(frame)
    x = np.zeros((n, COLUMNS))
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
    occupied = frame["occupied"].to_numpy(dtype=bool)
    basis = temperature_basis(frame["air_temp_c"].to_numpy())
    start = WEEKDAY_BINS + NON_WORKING_BINS
    x[:, start : start + TEMP_TERMS] = basis * occupied[:, None]
    x[:, start + TEMP_TERMS :] = basis * (~occupied)[:, None]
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

    @property
    def passes_ashrae_g14(self) -> bool:
        return bool(self.cv_rmse <= MAX_CV_RMSE and abs(self.nmbe) <= MAX_ABS_NMBE)  # plain bool for JSON


def fit(training: pd.DataFrame) -> Model:
    x = design(training)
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
    )


def predict(model: Model, frame: pd.DataFrame) -> pd.DataFrame:
    x = design(frame)
    expected = x @ model.beta
    leverage = np.square(x @ model.leverage_basis).sum(axis=1)
    half_width = Z_95 * model.sigma * np.sqrt(1.0 + leverage)
    return pd.DataFrame(
        {"expected": expected, "lower": expected - half_width, "upper": expected + half_width},
        index=frame.index,
    )
