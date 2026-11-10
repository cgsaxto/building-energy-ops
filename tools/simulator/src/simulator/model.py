"""Building electricity model and fault injection (ADR-0015).

Demand of a building for one half-hour, in average kW::

    base · creep  +  plug load (occupied)  +  lighting left on (fault)
                  +  HVAC (fan + heating below the balance point + cooling above it, while HVAC runs)

HVAC runs on working days between ``hvac_on`` and ``hvac_off``, during planned activities, and on
non-working days while an ``hvac_weekend_schedule`` fault is active. Each meter gets a share of the building
demand times (1 + AR(1) noise). All randomness comes from one seeded generator per meter, so runs are
reproducible.
"""

from __future__ import annotations

import datetime as dt
import random
from dataclasses import dataclass, field
from zoneinfo import ZoneInfo

from simulator.calendar import is_working_day
from simulator.weather import Weather

DUBLIN = ZoneInfo("Europe/Dublin")
HALF_HOUR = dt.timedelta(minutes=30)


@dataclass(frozen=True)
class Meter:
    mprn: str
    share: float


@dataclass(frozen=True)
class Building:
    code: str
    station: str
    meters: tuple[Meter, ...]
    base_kw: float
    plug_kw: float
    hvac_fan_kw: float
    heat_kw_per_c: float
    cool_kw_per_c: float = 0.6
    balance_c: float = 15.5
    cooling_c: float = 22.0
    opens: int = 8
    closes: int = 18
    hvac_on: int = 7
    hvac_off: int = 19
    noise_sigma: float = 0.03
    noise_phi: float = 0.7


# --- Faults and events ---------------------------------------------------------------------------------


@dataclass(frozen=True)
class Window:
    """A local (Europe/Dublin) time window; ``end`` None means open-ended."""

    start: dt.datetime
    end: dt.datetime | None

    def contains(self, at_local: dt.datetime) -> bool:
        return self.start <= at_local and (self.end is None or at_local < self.end)


@dataclass(frozen=True)
class HvacWeekendSchedule:
    """The weekday HVAC profile also runs on non-working days (the demo's BMS firmware fault)."""

    building: str
    window: Window
    type: str = "hvac_weekend_schedule"


@dataclass(frozen=True)
class LightingLeftOn:
    building: str
    window: Window
    extra_kw: float
    type: str = "lighting_left_on"


@dataclass(frozen=True)
class BaseloadCreep:
    building: str
    window: Window
    percent_per_week: float
    type: str = "baseload_creep"


@dataclass(frozen=True)
class PlannedActivity:
    """Occupied hours on a day that is otherwise non-working (e.g. Galway's Saturday workshop). Not a fault."""

    building: str
    window: Window
    type: str = "planned_activity"


@dataclass(frozen=True)
class MeterGap:
    """Intervals whose start falls in the window are missing from the delivered file."""

    mprn: str
    window: Window
    type: str = "meter_gap"


@dataclass(frozen=True)
class Flatline:
    mprn: str
    window: Window
    kw: float
    type: str = "flatline"


@dataclass(frozen=True)
class EstimatedThenCorrected:
    """The day is first delivered as an estimate (generic CSV), the actual HDF follows ``delay_days`` later."""

    mprn: str
    day: dt.date
    factor: float = 0.85
    delay_days: int = 3
    type: str = "estimated_then_corrected"


@dataclass
class Scenario:
    name: str
    first_day: dt.date
    last_day: dt.date
    buildings: tuple[Building, ...]
    events: list = field(default_factory=list)
    extra_non_working: frozenset[dt.date] = frozenset()
    seed: int = 20261005

    def building(self, code: str) -> Building:
        return next(b for b in self.buildings if b.code == code)

    def of_type(self, cls):
        return [e for e in self.events if isinstance(e, cls)]


# --- Demand ---------------------------------------------------------------------------------------------


def building_kw(
    b: Building, start_utc: dt.datetime, weather: Weather, scenario: Scenario, with_events: bool = True
) -> float:
    """Average demand of the building over the half-hour starting at ``start_utc``, without noise.
    ``with_events=False`` gives the normal building: no faults and no planned activities."""
    local = start_utc.astimezone(DUBLIN)
    working = is_working_day(local.date(), scenario.extra_non_working)
    hour = local.hour + local.minute / 60
    planned = with_events and any(
        e.building == b.code and e.window.contains(local) for e in scenario.of_type(PlannedActivity)
    )

    occupied = (working and b.opens <= hour < b.closes) or planned
    hvac = (working and b.hvac_on <= hour < b.hvac_off) or planned
    kw = b.base_kw
    if with_events:
        for creep in scenario.of_type(BaseloadCreep):
            if creep.building == b.code and creep.window.contains(local):
                weeks = (local - creep.window.start).total_seconds() / (7 * 86_400)
                kw = b.base_kw * (1 + creep.percent_per_week / 100 * weeks)
        for fault in scenario.of_type(HvacWeekendSchedule):
            if fault.building == b.code and fault.window.contains(local) and not working:
                hvac = hvac or (b.hvac_on <= hour < b.hvac_off)
        for fault in scenario.of_type(LightingLeftOn):
            if fault.building == b.code and fault.window.contains(local) and not occupied:
                kw += fault.extra_kw
    if occupied:
        kw += b.plug_kw
    if hvac:
        t = weather.temperature(b.station, start_utc + dt.timedelta(minutes=15))
        kw += b.hvac_fan_kw + b.heat_kw_per_c * max(0.0, b.balance_c - t) + b.cool_kw_per_c * max(0.0, t - b.cooling_c)
    return kw


def interval_starts(first_day: dt.date, last_day: dt.date):
    """Every half-hour start (UTC) of the local days first_day..last_day, in order."""
    t = dt.datetime.combine(first_day, dt.time(), DUBLIN).astimezone(dt.UTC)
    end = dt.datetime.combine(last_day + dt.timedelta(days=1), dt.time(), DUBLIN).astimezone(dt.UTC)
    while t < end:
        yield t
        t += HALF_HOUR


def meter_series(scenario: Scenario, b: Building, meter: Meter, weather: Weather, with_events: bool = True):
    """(start_utc, kW) for the meter over the whole scenario. Noise is identical with and without events,
    so their difference is exactly the events' effect."""
    rng = random.Random(f"{scenario.seed}:{meter.mprn}")
    eps = 0.0
    out = []
    for start in interval_starts(scenario.first_day, scenario.last_day):
        eps = b.noise_phi * eps + rng.gauss(0.0, b.noise_sigma)
        out.append((start, building_kw(b, start, weather, scenario, with_events) * meter.share * (1 + eps)))
    return out
