"""The LightGBM challenger baseline (docs/analytics.md §2, ADR-0012). Evaluated, not shipped: TOWT stays the
baseline unless the challenger passes ADR-0012's ship rule on held-out weeks.

Same inputs as TOWT, from ``features.table``, plus the 24-hour rolling temperature and the daylight flag;
never lagged consumption. Same interface as ``towt``: ``fit`` gives a model with ``cv_rmse``, ``nmbe``,
``passes_ashrae_g14``, ``hours`` and ``parameters``; ``predict`` gives expected kWh with a band. The band is
expected ± 1.96 σ of the training residuals: boosted trees fit their training data closely, so it is narrower
than it should be. Detection doesn't use it (``min_hours_above`` 0); verification judges recovery on daily
excess.

LightGBM is imported here only, so the worker image doesn't need it unless the challenger ships.
"""

from __future__ import annotations

from dataclasses import dataclass

import numpy as np
import pandas as pd

from analytics import towt

FEATURES = ["slot", "occupied", "planned", "air_temp_c", "temp_24h", "daylight"]
CATEGORICAL = ["slot"]
Z_95 = 1.96
# Chosen on the Phase 6 benchmark's development split only (evaluation/benchmark, 6d).
PARAMETERS = {
    "n_estimators": 150,
    "learning_rate": 0.05,
    "num_leaves": 5,
    "min_child_samples": 20,
}


@dataclass(frozen=True)
class Model:
    booster: object
    sigma: float
    hours: int
    parameters: int
    cv_rmse: float
    nmbe: float

    @property
    def passes_ashrae_g14(self) -> bool:
        return bool(self.cv_rmse <= towt.MAX_CV_RMSE and abs(self.nmbe) <= towt.MAX_ABS_NMBE)


def _x(table: pd.DataFrame) -> pd.DataFrame:
    x = table[FEATURES].copy()
    x["slot"] = pd.Categorical(x["slot"], categories=range(144))
    return x


def fit(table: pd.DataFrame, kwh: pd.Series, parameters: dict | None = None) -> Model:
    """``table``: features.table rows of the training hours; ``kwh``: their consumption, same index."""
    import lightgbm

    p = {**PARAMETERS, **(parameters or {})}
    rounds = p.pop("n_estimators")
    params = {
        "objective": "regression",
        "seed": 42,
        "deterministic": True,
        "force_row_wise": True,
        "num_threads": 1,  # jobs run one per process; the evaluation runs buildings in parallel
        "verbosity": -1,
        "min_data_in_leaf": p.pop("min_child_samples"),
        # 8 training weeks give each hour-of-week slot about 8 rows. LightGBM's defaults (100 rows per
        # category group) then can't split on the slot at all: out-of-sample CV(RMSE) 36 %, not 8 %.
        "min_data_per_group": 5,
        "cat_smooth": 1.0,
        "max_cat_threshold": 64,
        **p,
    }
    x, y = _x(table), kwh.to_numpy(dtype=float)
    if params.get("objective") == "huber" and "alpha" not in params:
        # LightGBM's default Huber alpha=1.0 clips gradients too tightly on commercial-building kWh scales,
        # preventing trees from reaching occupied peak loads within 150 rounds; scale alpha with std(y).
        params["alpha"] = max(1.0, 0.5 * float(np.std(y)))
    booster = lightgbm.train(
        params, lightgbm.Dataset(x, y, categorical_feature=CATEGORICAL), num_boost_round=rounds
    )
    residuals = y - booster.predict(x)
    mean = float(y.mean())
    leaves = int(sum(t["num_leaves"] for t in booster.dump_model()["tree_info"]))
    sigma = float(np.sqrt(np.mean(residuals**2)))
    return Model(
        booster=booster,
        sigma=sigma,
        hours=len(y),
        parameters=leaves,
        cv_rmse=sigma / mean,
        nmbe=float(residuals.sum()) / (len(y) * mean),
    )


def predict(model: Model, table: pd.DataFrame) -> pd.DataFrame:
    expected = model.booster.predict(_x(table)) if len(table) else np.array([])
    half_width = Z_95 * model.sigma
    return pd.DataFrame(
        {"expected": expected, "lower": expected - half_width, "upper": expected + half_width},
        index=table.index,
    )
