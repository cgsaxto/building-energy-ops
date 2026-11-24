"""The shared feature module (ADR-0012): slots, rolling temperature, daylight."""

import datetime as dt

import numpy as np
import pandas as pd

from analytics import features

DUBLIN = (53.428, -6.241)  # Dublin Airport


def hours(start: str, n: int, temps=None, day_type="WORKING") -> pd.DataFrame:
    t = pd.date_range(start, periods=n, freq="h", tz="UTC")
    local = t.tz_convert("Europe/Dublin")
    return pd.DataFrame(
        {
            "hour_start_utc": t,
            "local_hour_of_week": local.day_of_week * 24 + local.hour,
            "day_type": day_type,
            "occupied": False,
            "planned_activity": False,
            "air_temp_c": temps if temps is not None else np.arange(n, dtype=float),
        }
    )


def test_working_weekday_hours_have_their_own_slot_and_every_non_working_day_is_a_sunday():
    monday = hours("2025-06-02T00:00Z", 24)
    holiday = hours("2025-06-02T00:00Z", 24, day_type="NON_WORKING")  # June bank holiday
    saturday = hours("2025-06-07T00:00Z", 24, day_type="NON_WORKING")
    assert features.slot(monday)[10] == 11  # 11:00 Irish summer time, Monday
    assert (features.slot(holiday) == features.slot(saturday)).all()
    assert features.slot(saturday).min() == features.WEEKDAY_SLOTS


def test_the_rolling_temperature_averages_the_24_hours_up_to_each_hour_skipping_missing_ones():
    temps = np.array([10.0] * 24 + [20.0] * 24)
    temps[30] = np.nan
    rolled = features.rolling_temperature(hours("2025-01-06T00:00Z", 48, temps))
    assert rolled[0] == 10.0 and rolled[23] == 10.0
    assert rolled[47] == 20.0  # hours 24-47, one missing
    assert rolled[35] == (12 * 10 + 11 * 20) / 23  # hours 12-35 without hour 30


def test_daylight_follows_the_sun_in_dublin():
    def lit(when: str) -> bool:
        t = pd.Series([pd.Timestamp(when)])
        return bool(features.solar_elevation(t, *DUBLIN)[0] > 0)

    assert lit("2025-06-21T20:30Z")  # 21:30 Irish summer time: sunset is about 21:57
    assert not lit("2025-06-21T21:30Z")
    assert not lit("2025-12-21T16:30Z")  # sunset about 16:08
    assert lit("2025-12-21T12:00Z")
    assert not lit("2025-12-21T08:00Z")  # sunrise about 08:38


def test_the_table_has_one_row_per_hour_with_every_feature():
    frame = hours("2025-03-03T00:00Z", 48)
    t = features.table(frame, *DUBLIN)
    assert list(t.columns) == ["slot", "occupied", "planned", "air_temp_c", "temp_24h", "daylight"]
    assert len(t) == 48 and t.index.equals(frame.index)
    assert set(t["daylight"]) == {0, 1}
    assert dt.date(2025, 3, 3).weekday() == 0
