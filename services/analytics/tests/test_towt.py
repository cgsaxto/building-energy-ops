"""The TOWT model's numerics, on synthetic hours (detection on realistic data: test_detection.py)."""

import numpy as np
import pandas as pd

from analytics import towt


def hours(weeks: int, temperature, seed: int = 1) -> pd.DataFrame:
    """Hourly frame with the columns towt.design reads; Mon-Fri 08-18 occupied working days."""
    n = weeks * 168
    how = np.arange(n) % 168
    weekday, hour = how // 24, how % 24
    working = weekday < 5
    occupied = working & (hour >= 8) & (hour < 18)
    temp = temperature(np.arange(n))
    rng = np.random.default_rng(seed)
    kwh = 2.0 + 6.0 * occupied + 0.3 * np.maximum(15.0 - temp, 0.0) + rng.normal(0.0, 0.4, n)
    return pd.DataFrame(
        {
            "local_hour_of_week": how,
            "day_type": np.where(working, "WORKING", "NON_WORKING"),
            "planned_activity": False,
            "occupied": occupied,
            "air_temp_c": temp,
            "kwh": kwh,
        }
    )


def test_rank_deficient_design_gives_non_negative_leverage_and_finite_bands():
    # Found end to end on DUB-01: the training minimum was exactly 5.0 °C, so the "below 5 °C" term is a
    # constant column (a combination of the hour indicators) and the segments above 15 °C are all zero.
    # Inverting XᵀX gave leverage of -3.7e7 on Linux OpenBLAS, hence NaN bands.
    training = hours(8, lambda i: 5.0 + 10.0 * (np.sin(i / 37.0) + 1.0) / 2.0)
    model = towt.fit(training)
    assert model.parameters < towt.COLUMNS

    # Evaluation outside the training temperatures too (2 °C and 22 °C).
    evaluation = hours(1, lambda i: np.where(i % 2 == 0, 2.0, 22.0))
    x = towt.design(evaluation)
    leverage = np.square(x @ model.leverage_basis).sum(axis=1)
    bands = towt.predict(model, evaluation)

    assert (leverage >= 0).all()
    assert np.isfinite(bands.to_numpy()).all()
    assert (bands["lower"] < bands["expected"]).all() and (bands["expected"] < bands["upper"]).all()


def test_full_rank_design_matches_the_textbook_formulas():
    # Every segment gets 20+ hours in both occupancy groups, so none is merged.
    training = hours(8, lambda i: -4.0 + 34.0 * (np.sin(i / 7.3) + 1.0) / 2.0)
    x = towt.design(training)
    y = training["kwh"].to_numpy()
    assert np.linalg.matrix_rank(x) == towt.COLUMNS

    model = towt.fit(training)
    inverse = np.linalg.inv(x.T @ x)

    np.testing.assert_allclose(model.beta, inverse @ x.T @ y, rtol=1e-8, atol=1e-8)
    expected_leverage = np.einsum("ij,jk,ik->i", x, inverse, x)
    leverage = np.square(x @ model.leverage_basis).sum(axis=1)
    np.testing.assert_allclose(leverage, expected_leverage, rtol=1e-8, atol=1e-12)
    assert model.parameters == towt.COLUMNS


def test_a_segment_with_too_few_hours_is_merged_into_its_sparser_neighbour():
    t = np.concatenate([np.full(30, 3.0), np.full(40, 8.0), np.full(25, 12.0), np.full(2, 15.2)])

    # 15-20 °C has 2 hours: merged downwards (20-25 and >25 have none, so they go too).
    assert towt.supported_knots(t) == (5.0, 10.0)
    assert towt.supported_knots(np.full(10, 8.0)) == ()  # too few hours anywhere: one linear term
    assert towt.supported_knots(np.linspace(-10, 35, 2000)) == towt.KNOTS


def test_two_warm_hours_dont_get_a_slope_of_their_own():
    # Found on the Phase 6 benchmark (BEN-46): two unoccupied training hours just above 15 °C gave that
    # segment a slope of -24.8 kWh/°C, and a 17.6 °C Saturday afternoon a prediction of -60 kWh.
    training = hours(8, lambda i: 0.5 + 14.0 * (np.sin(i / 7.3) + 1.0) / 2.0)
    warm = training.index[~training["occupied"]][:2]
    training.loc[warm, "air_temp_c"] = 15.2
    training.loc[warm, "kwh"] -= 4.0  # noise on two hours, nothing to learn from
    evaluation = hours(1, lambda i: np.full(len(i), 17.6))
    evaluation = evaluation[~evaluation["occupied"]]

    model = towt.fit(training)
    expected = towt.predict(model, evaluation)["expected"]

    assert model.knots[1] == (5.0, 10.0)
    assert (expected > 0).all()
    assert (abs(expected - 2.0) < 1.5).all()  # the true unoccupied load above 15 °C is 2 kWh


def test_the_variant_gives_non_working_days_their_own_temperature_terms():
    # Working days' unoccupied hours (HVAC shoulder hours) follow the temperature; non-working days' don't.
    training = hours(8, lambda i: 0.5 + 20.0 * (np.sin(i / 7.3) + 1.0) / 2.0)
    shoulder = training["day_type"].eq("WORKING") & ~training["occupied"]
    training.loc[shoulder, "kwh"] += 0.5 * np.maximum(training.loc[shoulder, "air_temp_c"] - 10.0, 0.0)
    weekend = hours(1, lambda i: np.full(len(i), 20.0))
    weekend = weekend[weekend["day_type"].eq("NON_WORKING")]

    shared = towt.predict(towt.fit(training), weekend)["expected"]
    separate_model = towt.fit(training, separate_non_working=True)
    separate = towt.predict(separate_model, weekend)["expected"]

    assert len(separate_model.knots) == 3
    assert abs(separate.mean() - 2.0) < abs(shared.mean() - 2.0)  # the true weekend load is 2 kWh
    assert abs(separate.mean() - 2.0) < 0.3
