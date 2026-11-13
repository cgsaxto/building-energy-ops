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
    training = hours(8, lambda i: -2.0 + 30.0 * (np.sin(i / 53.0) + 1.0) / 2.0)  # every segment reached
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
