"""The baseline features, one place for both models (docs/analytics.md §2, ADR-0012).

Base features, from the extract: the hour-of-week **slot** (Monday-Friday hours of working days 0-119,
every non-working day's hour 120-143, as a Sunday), ``occupied``, ``planned_activity`` and the hourly air
temperature. TOWT encodes them as indicators and piecewise-linear terms (``towt.design``); the LightGBM
challenger (``gbm``) takes them as they are, plus two derived features computed here:

* ``temp_24h``: mean air temperature of the 24 hours up to and including the hour (thermal inertia);
* ``daylight``: the sun above the horizon at the hour's midpoint, from the building's latitude and longitude.

Neither model ever sees lagged consumption: it would carry post-fix behaviour into the counterfactual.
"""

from __future__ import annotations

import numpy as np
import pandas as pd

WEEKDAY_SLOTS = 120
SLOTS = WEEKDAY_SLOTS + 24


def slot(frame: pd.DataFrame) -> np.ndarray:
    how = frame["local_hour_of_week"].to_numpy()
    hour, weekday = how % 24, how // 24
    working = frame["day_type"].eq("WORKING").to_numpy() & (weekday < 5)
    return np.where(working, weekday * 24 + hour, WEEKDAY_SLOTS + hour)


def rolling_temperature(frame: pd.DataFrame, hours: int = 24) -> np.ndarray:
    """Mean of the temperatures in the ``hours`` up to and including each hour; missing hours are skipped. The
    frame is the extract's contiguous hours, so the first hours of an extract average fewer values."""
    times = pd.to_datetime(frame["hour_start_utc"], utc=True)
    series = pd.Series(frame["air_temp_c"].to_numpy(dtype=float), index=times).sort_index()
    rolled = series.rolling(f"{hours}h", min_periods=1).mean()
    return rolled.reindex(times).to_numpy()


def solar_elevation(times_utc: pd.Series, latitude: float, longitude: float) -> np.ndarray:
    """Degrees above the horizon (NOAA's approximation, accurate to a fraction of a degree)."""
    t = pd.to_datetime(times_utc, utc=True)
    day = t.dt.day_of_year.to_numpy()
    hours = (t.dt.hour + t.dt.minute / 60).to_numpy()
    gamma = 2 * np.pi / 365 * (day - 1 + (hours - 12) / 24)
    declination = (
        0.006918
        - 0.399912 * np.cos(gamma)
        + 0.070257 * np.sin(gamma)
        - 0.006758 * np.cos(2 * gamma)
        + 0.000907 * np.sin(2 * gamma)
        - 0.002697 * np.cos(3 * gamma)
        + 0.00148 * np.sin(3 * gamma)
    )
    equation_of_time = 229.18 * (
        0.000075
        + 0.001868 * np.cos(gamma)
        - 0.032077 * np.sin(gamma)
        - 0.014615 * np.cos(2 * gamma)
        - 0.040849 * np.sin(2 * gamma)
    )
    solar_minutes = hours * 60 + equation_of_time + 4 * longitude
    hour_angle = np.radians(solar_minutes / 4 - 180)
    lat = np.radians(latitude)
    cos_zenith = np.sin(lat) * np.sin(declination) + np.cos(lat) * np.cos(declination) * np.cos(hour_angle)
    return 90 - np.degrees(np.arccos(np.clip(cos_zenith, -1, 1)))


def daylight(frame: pd.DataFrame, latitude: float, longitude: float) -> np.ndarray:
    midpoints = pd.to_datetime(frame["hour_start_utc"], utc=True) + pd.Timedelta(minutes=30)
    return solar_elevation(midpoints, latitude, longitude) > 0


def table(frame: pd.DataFrame, latitude: float, longitude: float) -> pd.DataFrame:
    """The challenger's feature table, one row per hour of ``frame`` (same index)."""
    return pd.DataFrame(
        {
            "slot": slot(frame),
            "occupied": frame["occupied"].to_numpy(dtype=bool).astype(int),
            "planned": frame["planned_activity"].to_numpy(dtype=bool).astype(int),
            "air_temp_c": frame["air_temp_c"].to_numpy(dtype=float),
            "temp_24h": rolling_temperature(frame),
            "daylight": daylight(frame, latitude, longitude).astype(int),
        },
        index=frame.index,
    )
