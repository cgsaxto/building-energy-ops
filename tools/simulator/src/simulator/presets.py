"""Named scenarios (ADR-0015). ``brightwater-oct-2026`` is docs/demo-scenario.md.

MPRNs and building codes match core-api's demo seed (db/demo/R__brightwater_demo.sql). Load parameters are
illustrative and calibrated so Cork uses ≈ 60 kWh on a normal weekend day, and the HVAC fault adds ≈ 340 kWh
over the 3-4 Oct weekend (≈ EUR 85 at EUR 0.25/kWh, High severity in docs/demo-scenario.md).
"""

from __future__ import annotations

import datetime as dt
from dataclasses import replace

from simulator.model import (
    DUBLIN,
    BaseloadCreep,
    Building,
    EstimatedThenCorrected,
    HvacWeekendSchedule,
    Meter,
    MeterGap,
    PlannedActivity,
    Scenario,
    Window,
)


def _local(text: str) -> dt.datetime:
    return dt.datetime.fromisoformat(text).replace(tzinfo=DUBLIN)


def _scaled(code: str, station: str, meters: tuple[Meter, ...], area_m2: float) -> Building:
    k = area_m2 / 800  # Cork (800 m²) is the reference
    return Building(
        code=code,
        station=station,
        meters=meters,
        base_kw=2.5 * k,
        plug_kw=8.0 * k,
        hvac_fan_kw=12.5 * k,
        heat_kw_per_c=0.9 * k,
    )


BUILDINGS = (
    _scaled("DUB-01", "dublin-airport", (Meter("10000000101", 0.6), Meter("10000000102", 0.4)), 1200),
    _scaled("CRK-01", "cork-airport", (Meter("10000000201", 1.0),), 800),
    _scaled("GWY-01", "athenry", (Meter("10000000301", 1.0),), 600),
)

FIRST_DAY = dt.date(2026, 7, 1)  # leaves 8+ weeks of normal history before each fault
LAST_DAY = dt.date(2026, 10, 31)  # includes the 25 Oct clock change (50 intervals)


def brightwater_oct_2026() -> Scenario:
    return Scenario(
        name="brightwater-oct-2026",
        first_day=FIRST_DAY,
        last_day=LAST_DAY,
        buildings=BUILDINGS,
        events=[
            # Main timeline: BMS firmware update overwrites the weekend schedule; fixed Thursday afternoon.
            HvacWeekendSchedule("CRK-01", Window(_local("2026-10-02T17:30"), _local("2026-10-08T14:10"))),
            # Secondary 1: Dublin meter 2 misses 10 hours.
            MeterGap("10000000102", Window(_local("2026-10-13T00:00"), _local("2026-10-13T10:00"))),
            # Secondary 2: Galway's Saturday client workshop (registered as a planned activity).
            PlannedActivity("GWY-01", Window(_local("2026-10-17T09:00"), _local("2026-10-17T17:00"))),
            # Secondary 5: an estimate inside Cork's reporting period, corrected three days later.
            EstimatedThenCorrected("10000000201", dt.date(2026, 10, 14)),
        ],
    )


def brightwater_oct_2026_not_fixed() -> Scenario:
    """Secondary 3: the "fix" doesn't work; the fault continues to the end of the data."""
    s = brightwater_oct_2026()
    s.name = "brightwater-oct-2026-not-fixed"
    s.events = [
        replace(e, window=Window(e.window.start, None)) if isinstance(e, HvacWeekendSchedule) else e for e in s.events
    ]
    return s


def gwy_sep_2026() -> Scenario:
    """Secondary 4: Galway weekend fault over three weekends (Niamh on leave), enough for ESTIMATED savings."""
    return Scenario(
        name="gwy-sep-2026",
        first_day=FIRST_DAY,
        last_day=dt.date(2026, 10, 15),
        buildings=BUILDINGS,
        events=[HvacWeekendSchedule("GWY-01", Window(_local("2026-09-04T18:00"), _local("2026-09-22T11:00")))],
    )


def crk_creep_2026() -> Scenario:
    """Phase 6e: Cork's night-time base load creeps up 5 % a week from Monday 3 August (a BMS night setback lost
    bit by bit after a controls change), until fixed on Thursday 3 September."""
    return Scenario(
        name="crk-creep-2026",
        first_day=FIRST_DAY,
        last_day=LAST_DAY,
        buildings=BUILDINGS,
        events=[BaseloadCreep("CRK-01", Window(_local("2026-08-03T00:00"), _local("2026-09-03T14:00")), 5.0)],
    )


PRESETS = {
    "brightwater-oct-2026": brightwater_oct_2026,
    "brightwater-oct-2026-not-fixed": brightwater_oct_2026_not_fixed,
    "gwy-sep-2026": gwy_sep_2026,
    "crk-creep-2026": crk_creep_2026,
}
