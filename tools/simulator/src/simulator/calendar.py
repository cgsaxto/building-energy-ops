"""Irish working-day calendar for the simulator's occupancy model.

This mirrors core-api's ``IrishPublicHolidays`` (ADR-0010). It exists only so the simulator can decide when
offices are occupied; analytics never uses it (day types always come from core-api). ``tests/test_calendar``
checks it against the same table as the Java tests, so the two can't drift silently.
"""

from __future__ import annotations

import datetime as dt
from functools import cache


def easter_sunday(year: int) -> dt.date:
    """Anonymous Gregorian algorithm (Meeus/Jones/Butcher)."""
    a, b, c = year % 19, year // 100, year % 100
    d, e = b // 4, b % 4
    f = (b + 8) // 25
    g = (b - f + 1) // 3
    h = (19 * a + b - d - g + 15) % 30
    i, k = c // 4, c % 4
    lr = (32 + 2 * e + 2 * i - h - k) % 7
    m = (a + 11 * h + 22 * lr) // 451
    month = (h + lr - 7 * m + 114) // 31
    day = (h + lr - 7 * m + 114) % 31 + 1
    return dt.date(year, month, day)


def _first_monday(year: int, month: int) -> dt.date:
    first = dt.date(year, month, 1)
    return first + dt.timedelta(days=(0 - first.weekday()) % 7)


def _last_monday(year: int, month: int) -> dt.date:
    next_month = dt.date(year + (month == 12), month % 12 + 1, 1)
    last = next_month - dt.timedelta(days=1)
    return last - dt.timedelta(days=last.weekday())


@cache
def public_holidays(year: int) -> frozenset[dt.date]:
    days = {
        dt.date(year, 1, 1),
        dt.date(year, 3, 17),
        easter_sunday(year) + dt.timedelta(days=1),
        _first_monday(year, 5),
        _first_monday(year, 6),
        _first_monday(year, 8),
        _last_monday(year, 10),
        dt.date(year, 12, 25),
        dt.date(year, 12, 26),
    }
    if year >= 2023:  # St Brigid's Day: first Monday in February, or 1 February if that is a Friday
        feb1 = dt.date(year, 2, 1)
        days.add(feb1 if feb1.weekday() == 4 else _first_monday(year, 2))
    return frozenset(days)


def is_working_day(day: dt.date, extra_non_working: frozenset[dt.date] = frozenset()) -> bool:
    return day.weekday() < 5 and day not in public_holidays(day.year) and day not in extra_non_working
