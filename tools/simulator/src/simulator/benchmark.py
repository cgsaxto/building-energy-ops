"""The Phase 6 benchmark: many buildings over 2025 with random, labelled faults (docs/analytics.md §5, ADR-0015).

Unlike the demo presets, which are delivered as meter files to the running platform, the benchmark is written
straight as one analysis extract per building (contracts/analysis/extract-columns.json): the evaluation measures
the analytics, not ingestion. Everything follows from one seed.

Each building gets up to four non-overlapping faults, each with a claimed fix and what really happened then:

* ``hvac_weekend_schedule``: the weekday HVAC profile also runs on non-working days, for 1-5 weekends;
* ``lighting_left_on``: a constant load whenever the building is unoccupied, sized from barely visible to
  more than the building's normal night-time demand;
* ``baseload_creep``: the base load rises a few percent a week until fixed.

After the claimed fix the fault is ``RECOVERED`` (it ends), ``NOT_RECOVERED`` (it goes on), ``WORSENED`` (it goes
on and lights are now also left on) or, for lighting, ``PARTIALLY_RECOVERED`` (some lights stay on). Planned
activities (registered, so not faults), meter gaps, the clock change's rejected HDF rows (ADR-0019) and a
Christmas shutdown of organisation non-working days make it harder.

Output folder::

    spec.json                      buildings, faults (with their true recovery) and events; enough to rebuild
    extracts/<CODE>.csv.gz         the extract for the whole period, ``excluded`` all false
    truth.csv                      per building and day: kWh as metered, without events, and, for the 35 days
                                   after a claimed fix's day, if the fault had persisted; the fault active that day
"""

from __future__ import annotations

import csv
import datetime as dt
import json
import random
from concurrent.futures import ProcessPoolExecutor
from dataclasses import asdict, dataclass, replace
from pathlib import Path

from simulator import extract
from simulator.model import (
    DUBLIN,
    BaseloadCreep,
    Building,
    HvacWeekendSchedule,
    LightingLeftOn,
    Meter,
    MeterGap,
    PlannedActivity,
    Scenario,
    Window,
    building_kw,
    interval_starts,
)
from simulator.weather import Weather

FIRST_DAY = dt.date(2024, 11, 1)  # 8+ weeks of history before the first fault
LAST_DAY = dt.date(2025, 12, 31)
FAULTS_FROM = dt.date(2025, 1, 3)
FAULTS_UNTIL = dt.date(2025, 12, 5)  # leaves each fault's reporting period inside the data
# Organisation non-working days (BLD-05): the days between Christmas and New Year.
SHUTDOWN = frozenset(
    dt.date.fromisoformat(d)
    for d in ("2024-12-27", "2024-12-30", "2024-12-31", "2025-12-29", "2025-12-30", "2025-12-31")
)
STATIONS = ("dublin-airport", "cork-airport", "athenry")
PERSISTED_DAYS = 35  # 14-day reporting period, extended at most twice by a week, and margin
SEED = 2025


@dataclass(frozen=True)
class Fault:
    """A labelled fault. ``start``/``claimed_fix``/``end`` are local ISO times; ``end`` None means open-ended."""

    id: str
    building: str
    type: str
    start: str
    claimed_fix: str
    end: str | None
    true_recovery: str
    size: float  # extra kW (lighting), percent per week (creep), 0 (HVAC: the building's own profile)
    after_fix_kw: float = 0.0  # lighting still on after the fix (partial) or newly left on (worsened)

    def events(self) -> list:
        """The model events producing this fault, as it really happened."""
        start, fix = _at(self.start), _at(self.claimed_fix)
        end = _at(self.end) if self.end else None
        main = _event(self.type, self.building, Window(start, end), self.size)
        if self.after_fix_kw:
            after_end = end if self.true_recovery == "WORSENED" else fix + dt.timedelta(weeks=3)
            return [main, LightingLeftOn(self.building, Window(fix, after_end), self.after_fix_kw)]
        return [main]

    def persisted(self) -> list:
        """The counterfactual for savings: the fault as it was before the claimed fix, never fixed."""
        return [_event(self.type, self.building, Window(_at(self.start), None), self.size)]


def _event(kind: str, building: str, window: Window, size: float):
    if kind == "hvac_weekend_schedule":
        return HvacWeekendSchedule(building, window)
    if kind == "lighting_left_on":
        return LightingLeftOn(building, window, size)
    return BaseloadCreep(building, window, size)


def _at(text: str) -> dt.datetime:
    return dt.datetime.fromisoformat(text).replace(tzinfo=DUBLIN)


def _iso(t: dt.datetime) -> str:
    return t.replace(tzinfo=None).isoformat(timespec="minutes")


# --- Random buildings and faults -------------------------------------------------------------------------------


def buildings(rng: random.Random, count: int) -> list[Building]:
    if not 1 <= count <= 99:
        raise ValueError("building codes are BEN-01..BEN-99, as the manifest contract allows")
    out = []
    for i in range(1, count + 1):
        k = rng.uniform(300, 3000) / 800  # floor area relative to Cork's 800 m²
        opens = rng.choice((7, 8, 8, 9))
        closes = rng.choice((17, 18, 18, 19))
        meters = (Meter(f"2{i:05d}01001", 1.0),)
        if k > 1.5:  # larger buildings have two meters
            split = rng.uniform(0.4, 0.7)
            meters = (Meter(f"2{i:05d}01001", split), Meter(f"2{i:05d}02001", 1 - split))
        out.append(
            Building(
                code=f"BEN-{i:02d}",
                station=rng.choice(STATIONS),
                meters=meters,
                base_kw=2.5 * k * rng.uniform(0.7, 1.4),
                plug_kw=8.0 * k * rng.uniform(0.7, 1.3),
                hvac_fan_kw=12.5 * k * rng.uniform(0.7, 1.3),
                heat_kw_per_c=0.9 * k * rng.uniform(0.5, 1.5),
                balance_c=rng.uniform(14.0, 17.0),
                opens=opens,
                closes=closes,
                hvac_on=opens - 1,
                hvac_off=closes + 1,
                noise_sigma=rng.uniform(0.02, 0.06),
            )
        )
    return out


def _weekday_at(rng: random.Random, day: dt.date) -> dt.datetime:
    """A working-hours time on ``day`` or the next weekday."""
    while day.weekday() >= 5:
        day += dt.timedelta(days=1)
    return dt.datetime.combine(day, dt.time(rng.randint(9, 15), rng.choice((0, 30))))


def faults(rng: random.Random, b: Building) -> list[Fault]:
    out: list[Fault] = []
    day = FAULTS_FROM + dt.timedelta(days=rng.randint(0, 120))
    while len(out) < 4 and day < FAULTS_UNTIL:
        kind = rng.choices(("hvac_weekend_schedule", "lighting_left_on", "baseload_creep"), (0.45, 0.4, 0.15))[0]
        if kind == "hvac_weekend_schedule":
            friday = day + dt.timedelta(days=(4 - day.weekday()) % 7)
            start = dt.datetime.combine(friday, dt.time(rng.randint(17, 20)))
            weekends = rng.choices((1, 2, 3, 4, 5), (0.35, 0.3, 0.15, 0.1, 0.1))[0]
            fix = _weekday_at(rng, friday + dt.timedelta(days=7 * (weekends - 1) + 3 + rng.randint(0, 2)))
            size = 0.0
        elif kind == "lighting_left_on":
            start = dt.datetime.combine(day, dt.time(rng.randint(18, 20)))
            fix = _weekday_at(rng, day + dt.timedelta(days=rng.randint(7, 42)))
            size = round(b.base_kw * rng.uniform(0.1, 1.5), 3)  # from barely visible to more than the base load
        else:
            start = dt.datetime.combine(day, dt.time(rng.randint(0, 23)))
            fix = _weekday_at(rng, day + dt.timedelta(weeks=rng.randint(4, 10)))
            size = round(rng.uniform(1.5, 5.0), 2)
        if fix.date() + dt.timedelta(days=21) > LAST_DAY:
            break  # its reporting period wouldn't be in the data
        outcomes = {
            "hvac_weekend_schedule": (("RECOVERED", 0.75), ("NOT_RECOVERED", 0.15), ("WORSENED", 0.1)),
            "lighting_left_on": (("RECOVERED", 0.7), ("PARTIALLY_RECOVERED", 0.15), ("NOT_RECOVERED", 0.15)),
            "baseload_creep": (("RECOVERED", 0.8), ("NOT_RECOVERED", 0.2)),
        }[kind]
        recovery = rng.choices([o for o, _ in outcomes], [w for _, w in outcomes])[0]
        end = fix if recovery in ("RECOVERED", "PARTIALLY_RECOVERED") else fix + dt.timedelta(weeks=rng.randint(4, 6))
        after = 0.0
        if recovery == "PARTIALLY_RECOVERED":
            after = round(size * rng.uniform(0.3, 0.6), 3)
        elif recovery == "WORSENED":
            after = round(b.base_kw * rng.uniform(0.8, 1.5), 3)
        out.append(
            Fault(
                id=f"{b.code}-F{len(out) + 1}",
                building=b.code,
                type=kind,
                start=_iso(start),
                claimed_fix=_iso(fix),
                end=_iso(end),
                true_recovery=recovery,
                size=size,
                after_fix_kw=after,
            )
        )
        # The next fault starts after this one and its reporting period, so each verification is about one fault.
        day = (end + dt.timedelta(days=PERSISTED_DAYS + rng.randint(0, 60))).date()
    return out


def planned_activities(rng: random.Random, b: Building, taken: list[Fault]) -> list[PlannedActivity]:
    out = []
    for _ in range(rng.randint(0, 2)):
        day = FAULTS_FROM + dt.timedelta(days=rng.randint(0, 330))
        saturday = day + dt.timedelta(days=(5 - day.weekday()) % 7)
        start = dt.datetime.combine(saturday, dt.time(9), DUBLIN)
        margin = dt.timedelta(days=PERSISTED_DAYS)
        near_fault = any(
            _at(f.start) - dt.timedelta(days=7) <= start <= _at(f.end or f.claimed_fix) + margin for f in taken
        )
        if not near_fault:
            out.append(PlannedActivity(b.code, Window(start, start + dt.timedelta(hours=rng.randint(4, 8)))))
    return out


def meter_gaps(rng: random.Random, b: Building) -> list[MeterGap]:
    out = []
    for meter in b.meters:
        for _ in range(rng.randint(0, 2)):
            start = dt.datetime.combine(FIRST_DAY + dt.timedelta(days=rng.randint(0, 420)), dt.time(rng.randint(0, 23)))
            start = start.replace(tzinfo=DUBLIN)
            out.append(MeterGap(meter.mprn, Window(start, start + dt.timedelta(hours=rng.randint(2, 20)))))
    return out


@dataclass(frozen=True)
class Benchmark:
    buildings: list[Building]
    faults: list[Fault]
    planned: list[PlannedActivity]
    gaps: list[MeterGap]
    seed: int

    def scenario(self, code: str, persisted: Fault | None = None) -> Scenario:
        """One building's scenario; with ``persisted``, that fault is never fixed and nothing follows it."""
        events: list = [p for p in self.planned if p.building == code]
        for f in self.faults:
            if f.building == code:
                events += f.persisted() if f is persisted else ([] if persisted else f.events())
        return Scenario(
            name=f"benchmark-{code}",
            first_day=FIRST_DAY,
            last_day=LAST_DAY,
            buildings=tuple(b for b in self.buildings if b.code == code),
            events=events,
            extra_non_working=SHUTDOWN,
            seed=self.seed,
        )


def create(seed: int = SEED, count: int = 50) -> Benchmark:
    rng = random.Random(seed)
    bs = buildings(rng, count)
    fs, ps, gs = [], [], []
    for b in bs:
        mine = faults(rng, b)
        fs += mine
        ps += planned_activities(rng, b, mine)
        gs += meter_gaps(rng, b)
    return Benchmark(bs, fs, ps, gs, seed)


# --- Writing -------------------------------------------------------------------------------------------------


def generate(benchmark: Benchmark, weather: Weather, out: Path, workers: int | None = None) -> None:
    (out / "extracts").mkdir(parents=True, exist_ok=True)
    codes = [b.code for b in benchmark.buildings]
    with ProcessPoolExecutor(max_workers=workers) as pool:
        truths = list(pool.map(_building, [benchmark] * len(codes), codes, [weather] * len(codes), [out] * len(codes)))
    with (out / "truth.csv").open("w", newline="", encoding="utf-8") as f:
        writer = csv.writer(f, lineterminator="\n")
        writer.writerow(["building", "day", "kwh", "kwh_without_events", "kwh_if_fault_persisted", "fault"])
        for rows in truths:
            writer.writerows(rows)
    (out / "spec.json").write_text(json.dumps(_spec(benchmark), indent=2) + "\n", encoding="utf-8")


def _building(benchmark: Benchmark, code: str, weather: Weather, out: Path) -> list[list]:
    scenario = benchmark.scenario(code)
    b = scenario.buildings[0]
    persisted = {f.id: benchmark.scenario(code, persisted=f) for f in benchmark.faults if f.building == code}
    windows = {f.id: _after_fix(f) for f in benchmark.faults if f.building == code}
    spans = {f.id: _span(f) for f in benchmark.faults if f.building == code}
    gaps = [g for g in benchmark.gaps if any(g.mprn == m.mprn for m in b.meters)]
    normal = replace(scenario, events=[])

    hourly_kwh: dict[dt.datetime, float] = {}
    hourly_present: dict[dt.datetime, int] = {}
    daily: dict[dt.date, list] = {}  # day -> [kwh, without, persisted or None, fault]
    starts = list(interval_starts(scenario.first_day, scenario.last_day))
    for meter in b.meters:
        rng = random.Random(f"{scenario.seed}:{meter.mprn}")
        eps = 0.0
        for start in starts:
            eps = b.noise_phi * eps + rng.gauss(0.0, b.noise_sigma)
            noise = meter.share * (1 + eps)
            local = start.astimezone(DUBLIN)
            kw = building_kw(b, start, weather, scenario) * noise
            kw0 = building_kw(b, start, weather, normal, with_events=False) * noise
            row = daily.setdefault(local.date(), [0.0, 0.0, None, ""])
            row[0] += kw * 0.5
            row[1] += kw0 * 0.5
            for fid, (lo, hi) in spans.items():
                if lo <= local and (hi is None or local < hi) and abs(kw - kw0) > 1e-12:
                    row[3] = fid
            for fid, (lo, hi) in windows.items():
                if lo <= local < hi:
                    kwp = building_kw(b, start, weather, persisted[fid]) * noise
                    row[2] = (row[2] or 0.0) + kwp * 0.5
            if any(g.window.contains(local) for g in gaps if g.mprn == meter.mprn) or ambiguous_end(start):
                continue
            hour = start.replace(minute=0)
            hourly_kwh[hour] = hourly_kwh.get(hour, 0.0) + kw * 0.5
            hourly_present[hour] = hourly_present.get(hour, 0) + 1

    planned = [(p.window.start, p.window.end) for p in scenario.of_type(PlannedActivity)]
    rows = extract.rows(b, FIRST_DAY, LAST_DAY, hourly_kwh, hourly_present, weather, planned, SHUTDOWN)
    extract.write(rows, out / "extracts" / f"{code}.csv.gz")
    return [
        [code, day.isoformat(), f"{v[0]:.3f}", f"{v[1]:.3f}", "" if v[2] is None else f"{v[2]:.3f}", v[3]]
        for day, v in sorted(daily.items())
    ]


def ambiguous_end(start_utc: dt.datetime) -> bool:
    """True if the interval's end, as Irish wall time (how HDF labels it), occurs twice: the autumn clock change.
    The platform rejects those rows rather than guess which is which (ADR-0019), so the benchmark drops them too:
    4 half-hour intervals per meter on the last Sunday of October."""
    wall = (start_utc + dt.timedelta(minutes=30)).astimezone(DUBLIN).replace(tzinfo=None)
    return wall.replace(tzinfo=DUBLIN, fold=0).utcoffset() != wall.replace(tzinfo=DUBLIN, fold=1).utcoffset()


def _after_fix(fault: Fault) -> tuple[dt.datetime, dt.datetime]:
    """Whole local days after the claimed fix's day, which belongs to neither verification period."""
    day = _at(fault.claimed_fix).date() + dt.timedelta(days=1)
    start = dt.datetime.combine(day, dt.time(), DUBLIN)
    return start, dt.datetime.combine(day + dt.timedelta(days=PERSISTED_DAYS), dt.time(), DUBLIN)


def _span(fault: Fault) -> tuple[dt.datetime, dt.datetime | None]:
    """From the fault's start to the end of its last event, lights left on after the fix included."""
    windows = [e.window for e in fault.events()]
    ends = [w.end for w in windows]
    return min(w.start for w in windows), None if None in ends else max(ends)


def _spec(benchmark: Benchmark) -> dict:
    def window(w: Window) -> dict:
        return {"start": _iso(w.start), "end": _iso(w.end) if w.end else None}

    return {
        "seed": benchmark.seed,
        "first_day": FIRST_DAY.isoformat(),
        "last_day": LAST_DAY.isoformat(),
        "shutdown": sorted(d.isoformat() for d in SHUTDOWN),
        "buildings": [asdict(b) for b in benchmark.buildings],
        "faults": [asdict(f) for f in benchmark.faults],
        "planned_activities": [{"building": p.building, **window(p.window)} for p in benchmark.planned],
        "meter_gaps": [{"mprn": g.mprn, **window(g.window)} for g in benchmark.gaps],
    }
