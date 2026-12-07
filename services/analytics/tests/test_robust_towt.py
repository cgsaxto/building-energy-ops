"""Unit and adversarial resistance tests for ``analytics.robust_towt`` (bounded-leverage IRLS)."""

import numpy as np
import pandas as pd
import pytest

from analytics import baseline, robust_towt, towt


def heteroscedastic_hours(weeks: int, seed: int = 1) -> pd.DataFrame:
    """Synthetic building with realistic heteroscedasticity: occupied hours ~25 kWh (~4 % noise),
    unoccupied/non-working hours ~3 kWh (~4 % noise), plus occupied heating sensitivity."""
    n = weeks * 168
    t = pd.date_range("2025-01-06T00:00Z", periods=n, freq="h")
    local = t.tz_convert("Europe/Dublin")
    how = (local.day_of_week * 24 + local.hour).to_numpy()
    weekday, hour = how // 24, how % 24
    working = weekday < 5
    occupied = working & (hour >= 8) & (hour < 18)
    temp = 9.0 + 7.0 * np.sin(np.arange(n) / 113.0) + 2.5 * np.sin(np.arange(n) / 24.0 * 2 * np.pi)
    rng = np.random.default_rng(seed)
    base = 3.0 + 22.0 * occupied + 0.6 * np.maximum(15.0 - temp, 0.0) * occupied
    kwh = base * (1.0 + rng.normal(0.0, 0.04, n))
    return pd.DataFrame(
        {
            "hour_start_utc": t.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "local_date": local.date,
            "local_hour_of_week": how,
            "day_type": np.where(working, "WORKING", "NON_WORKING"),
            "planned_activity": False,
            "occupied": occupied,
            "air_temp_c": temp,
            "kwh": kwh,
        }
    )


def test_clean_heteroscedastic_fit_matches_ols_and_preserves_ashrae_gate():
    frame = heteroscedastic_hours(9, seed=7)
    train, test = frame.iloc[: 8 * 168], frame.iloc[8 * 168 :]

    ols = towt.fit(train, separate_non_working=True)
    rob = robust_towt.fit(train, separate_non_working=True)

    p_ols = towt.predict(ols, test)["expected"]
    p_rob = robust_towt.predict(rob, test)["expected"]
    y = test["kwh"].to_numpy()

    cv_ols = float(np.sqrt(np.mean((y - p_ols) ** 2)) / y.mean())
    cv_rob = float(np.sqrt(np.mean((y - p_rob) ** 2)) / y.mean())
    assert rob.passes_ashrae_g14
    assert rob.converged
    assert rob.downweighted_share < 0.15
    assert abs(cv_rob - cv_ols) < 0.01
    assert len(rob.group_scales) == 3
    # Non-working hourly noise floor should be much smaller than occupied hourly noise floor.
    assert rob.group_scales[2] < 0.3 * rob.group_scales[0]


def test_rank_deficient_design_gives_finite_bands_and_non_negative_leverage():
    frame = heteroscedastic_hours(8, seed=3)
    frame["air_temp_c"] = 5.0 + 8.0 * (np.sin(np.arange(len(frame)) / 37.0) + 1.0) / 2.0

    model = robust_towt.fit(frame, separate_non_working=True)
    eval_frame = heteroscedastic_hours(1, seed=4)
    eval_frame["air_temp_c"] = np.where(np.arange(len(eval_frame)) % 2 == 0, 1.0, 23.0)

    x = towt.design(eval_frame, model.knots)
    leverage = np.square(x @ model.leverage_basis).sum(axis=1)
    bands = robust_towt.predict(model, eval_frame)

    assert (leverage >= 0).all()
    assert np.isfinite(bands.to_numpy()).all()
    assert (bands["lower"] < bands["expected"]).all() and (bands["expected"] < bands["upper"]).all()


def test_resists_weekend_training_poisoning_and_keeps_band_scale_bounded():
    frame = heteroscedastic_hours(9, seed=11)
    train = frame.iloc[: 8 * 168].copy()
    test_nw = frame.iloc[8 * 168 :]
    test_nw = test_nw[test_nw["day_type"].eq("NON_WORKING")]

    # Poison 25 % of training weekends (4 of 16 non-working days across the window) with +8 kWh/h.
    nw_dates = sorted(train.loc[train["day_type"].eq("NON_WORKING"), "local_date"].unique())
    poisoned_days = {nw_dates[i] for i in (1, 5, 9, 13)}
    poisoned_mask = train["local_date"].isin(poisoned_days).to_numpy()
    train.loc[poisoned_mask, "kwh"] += 8.0

    ols = towt.fit(train, separate_non_working=True)
    rob = robust_towt.fit(train, separate_non_working=True)

    ols_pred = towt.predict(ols, test_nw)["expected"].mean()
    rob_pred = robust_towt.predict(rob, test_nw)["expected"].mean()
    truth_mean = float(test_nw["kwh"].mean())

    # OLS drifts > +1 kWh/h (+33 % baseload); RobustTOWT stays near 3 kWh/h and crushes poisoned weights.
    assert abs(ols_pred - truth_mean) > 1.0
    assert abs(rob_pred - truth_mean) < 0.25
    assert abs(rob_pred - truth_mean) < 0.2 * abs(ols_pred - truth_mean)
    assert float(rob.weights[poisoned_mask].mean()) < 0.05
    assert float(rob.weights[~poisoned_mask].mean()) > 0.85
    assert rob.sigma < 0.6 * ols.sigma


def test_resists_high_leverage_temperature_segment_poisoning():
    frame = heteroscedastic_hours(9, seed=21)
    train = frame.iloc[: 8 * 168].copy()
    test_nw = frame.iloc[8 * 168 :].copy()
    test_nw = test_nw[test_nw["day_type"].eq("NON_WORKING")]
    test_nw["air_temp_c"] = 18.0  # evaluate on warm weekend temperatures

    # Poison warmest non-working training hours (> 14 °C) with elevated temperature leverage.
    nw_idx = train.index[train["day_type"].eq("NON_WORKING")]
    warmest = train.loc[nw_idx].nlargest(32, "air_temp_c").index
    poison_idx = warmest[:12]  # poison part of the warm tail
    train.loc[poison_idx, "kwh"] += 6.0

    ols = towt.fit(train, separate_non_working=True)
    rob = robust_towt.fit(train, separate_non_working=True)

    ols_err = abs(float(towt.predict(ols, test_nw)["expected"].mean()) - 3.0)
    rob_err = abs(float(robust_towt.predict(rob, test_nw)["expected"].mean()) - 3.0)
    assert rob_err < 0.3 * ols_err


def test_fit_is_deterministic_and_baseline_choose_keeps_towt_contract_name():
    frame = heteroscedastic_hours(8, seed=5)
    chosen = baseline.choose(frame, "TOWT", separate_non_working=True, robust=True)
    assert chosen.name == "TOWT"
    m1, m2 = chosen.fit(frame), chosen.fit(frame)
    np.testing.assert_array_equal(m1.beta, m2.beta)
    np.testing.assert_array_equal(m1.weights, m2.weights)


def test_baseline_choose_supports_lightgbm_huber_parameters():
    pytest.importorskip("lightgbm")
    frame = heteroscedastic_hours(9, seed=9)
    train, test = frame.iloc[: 8 * 168], frame.iloc[8 * 168 :]
    chosen = baseline.choose(
        frame,
        "LIGHTGBM",
        location=(53.428, -6.241),
        gbm_parameters={"objective": "huber"},
    )
    assert chosen.name == "LIGHTGBM"
    model = chosen.fit(train)
    pred = chosen.predict(model, test)
    assert model.passes_ashrae_g14
    assert np.isfinite(pred.to_numpy()).all()


def test_svd_nonconvergence_falls_back_cleanly_to_eigh(monkeypatch):
    frame = heteroscedastic_hours(9, seed=13)
    train, test = frame.iloc[: 8 * 168], frame.iloc[8 * 168 :]
    reference = robust_towt.fit(train, separate_non_working=True)

    def broken_svd(*args, **kwargs):
        raise np.linalg.LinAlgError("SVD did not converge")

    monkeypatch.setattr(np.linalg, "svd", broken_svd)
    fallback = robust_towt.fit(train, separate_non_working=True)
    bands = robust_towt.predict(fallback, test)

    assert np.isfinite(bands.to_numpy()).all()
    assert (bands["lower"] < bands["expected"]).all() and (bands["expected"] < bands["upper"]).all()
    np.testing.assert_allclose(
        robust_towt.predict(fallback, test)["expected"],
        robust_towt.predict(reference, test)["expected"],
        rtol=1e-4,
        atol=1e-3,
    )
