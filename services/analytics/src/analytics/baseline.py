"""Which baseline a job fits (ADR-0012): TOWT, the production model, or the LightGBM challenger, which is
evaluated on the Phase 6 benchmark and ships only if it passes the ship rule on held-out weeks.

Both get the same rows; the challenger's features (``features.table``) are computed once over the whole
extract, so the 24-hour rolling temperature of a job's first evaluated hour has its history behind it.
"""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass

import pandas as pd

from analytics import robust_towt, towt


@dataclass(frozen=True)
class Baseline:
    name: str  # the result's model type: TOWT or LIGHTGBM
    fit: Callable[[pd.DataFrame], object]
    predict: Callable[[object, pd.DataFrame], pd.DataFrame]


def choose(
    frame: pd.DataFrame,
    kind: str = "TOWT",
    *,
    separate_non_working: bool = True,
    location: tuple[float, float] | None = None,
    robust: bool = False,
    robust_config: robust_towt.Config | None = None,
    gbm_parameters: dict | None = None,
) -> Baseline:
    """``frame``: the whole extract; ``location``: the building's latitude and longitude (daylight).

    ``robust``: fits TOWT via bounded-leverage IRLS (``analytics.robust_towt``) while keeping the schema
    model type ``TOWT``. ``gbm_parameters``: optional overrides passed to ``gbm.fit`` (e.g. Huber loss).
    """
    if kind == "TOWT":
        if robust:
            return Baseline(
                "TOWT",
                lambda training: robust_towt.fit(training, separate_non_working, robust_config),
                robust_towt.predict,
            )
        return Baseline("TOWT", lambda training: towt.fit(training, separate_non_working), towt.predict)
    if kind != "LIGHTGBM":
        raise ValueError(f"unknown baseline {kind}")
    if location is None:
        raise ValueError("the LightGBM baseline needs the building's latitude and longitude")
    from analytics import features, gbm

    table = features.table(frame, *location)
    return Baseline(
        "LIGHTGBM",
        lambda training: gbm.fit(table.loc[training.index], training["kwh"], gbm_parameters),
        lambda model, rows: gbm.predict(model, table.loc[rows.index]),
    )
