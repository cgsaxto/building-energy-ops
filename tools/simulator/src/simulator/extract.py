"""Turns generated meter files into an analysis extract (contracts/analysis/extract-columns.json).

**Test tooling only.** In the platform, core-api builds extracts from the database and is the only place
day types are computed (ADR-0010). This lets the analytics service be tested against simulator data, whose
faults are known, before and independently of the Java extract (Phase 3b). Both must satisfy the same contract.
"""

from __future__ import annotations

import csv
import datetime as dt
import gzip
import io
import json
from collections import defaultdict
from pathlib import Path

from simulator.calendar import is_working_day
from simulator.model import DUBLIN, Building
from simulator.presets import BUILDINGS
from simulator.weather import Weather

COLUMNS = [
    "hour_start_utc",
    "local_date",
    "local_hour_of_week",
    "kwh",
    "intervals_expected",
    "intervals_present",
    "intervals_estimated",
    "dq_flagged",
    "day_type",
    "occupied",
    "planned_activity",
    "air_temp_c",
    "weather_source",
    "excluded",
]


def _parse_hdf(path: Path) -> list[tuple[dt.datetime, float]]:
    """(start_utc, kWh) of every row whose wall time is unambiguous; ambiguous autumn rows are dropped,
    as the platform rejects them (ADR-0019)."""
    rows = [line.split(",") for line in path.read_text().splitlines()[1:]]
    walls = [r[3] for r in rows]
    out = []
    for r in rows:
        if walls.count(r[3]) > 1:
            continue
        wall = dt.datetime.strptime(r[3], "%d-%m-%Y %H:%M").replace(tzinfo=DUBLIN)
        end = wall.astimezone(dt.UTC)
        out.append((end - dt.timedelta(minutes=30), float(r[1]) * 0.5))
    return out


def build(
    folder: Path,
    building_code: str,
    weather: Weather,
    excluded_days: set[dt.date] = frozenset(),
    drop_planned: bool = False,
) -> list[dict]:
    """Rows for one building over the whole generated period. ``excluded_days`` simulates confirmed anomaly
    periods; ``drop_planned`` simulates a planned activity nobody registered."""
    manifest = json.loads((folder / "manifest.json").read_text())
    labels = json.loads((folder / "labels.json").read_text())
    building: Building = next(b for b in BUILDINGS if b.code == building_code)
    planned = (
        []
        if drop_planned
        else [
            (dt.datetime.fromisoformat(lb["start"]), dt.datetime.fromisoformat(lb["end"]))
            for lb in labels
            if lb["type"] == "planned_activity" and lb["building"] == building_code
        ]
    )

    kwh: dict[dt.datetime, float] = defaultdict(float)
    present: dict[dt.datetime, int] = defaultdict(int)
    for f in manifest["files"]:
        if f["building"] == building_code and f["format"] == "HDF":
            for start, value in _parse_hdf(folder / f["path"]):
                hour = start.replace(minute=0)
                kwh[hour] += value
                present[hour] += 1

    return rows(
        building,
        dt.date.fromisoformat(manifest["first_day"]),
        dt.date.fromisoformat(manifest["last_day"]),
        kwh,
        present,
        weather,
        planned,
        excluded_days=excluded_days,
    )


def rows(
    building: Building,
    first_day: dt.date,
    last_day: dt.date,
    kwh: dict[dt.datetime, float],
    present: dict[dt.datetime, int],
    weather: Weather,
    planned: list[tuple[dt.datetime, dt.datetime]],
    extra_non_working: frozenset[dt.date] = frozenset(),
    excluded_days: set[dt.date] = frozenset(),
) -> list[dict]:
    """Extract rows for every hour of first_day..last_day (local), from hourly kWh and present intervals keyed
    by UTC hour start. ``extra_non_working`` are organisation non-working days, as core-api marks them."""
    first = dt.datetime.combine(first_day, dt.time(), DUBLIN).astimezone(dt.UTC)
    end = dt.datetime.combine(last_day + dt.timedelta(days=1), dt.time(), DUBLIN).astimezone(dt.UTC)
    out = []
    hour = first
    while hour < end:
        local = hour.astimezone(DUBLIN)
        working = is_working_day(local.date(), extra_non_working)
        in_planned = any(s <= hour < e for s, e in planned)
        temp = weather.temperature_or_none(building.station, hour)  # missing -> empty, as the contract allows
        count = present.get(hour, 0)
        out.append(
            {
                "hour_start_utc": hour.isoformat().replace("+00:00", "Z"),
                "local_date": local.date().isoformat(),
                "local_hour_of_week": local.weekday() * 24 + local.hour,
                "kwh": f"{kwh[hour]:.6f}" if count else "",
                "intervals_expected": 2 * len(building.meters),
                "intervals_present": count,
                "intervals_estimated": 0,
                "dq_flagged": "false",
                "day_type": "WORKING" if working else "NON_WORKING",
                "occupied": str((working and building.opens <= local.hour < building.closes) or in_planned).lower(),
                "planned_activity": str(in_planned).lower(),
                "air_temp_c": "" if temp is None else f"{temp:.1f}",
                "weather_source": "" if temp is None else "MET_EIREANN",
                "excluded": str(local.date() in excluded_days or in_planned).lower(),
            }
        )
        hour += dt.timedelta(hours=1)
    return out


def write(rows: list[dict], path: Path) -> bytes:
    """Writes extract.csv.gz deterministically (mtime 0) and returns its bytes."""
    text = io.StringIO()
    writer = csv.DictWriter(text, fieldnames=COLUMNS, lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)
    data = gzip.compress(text.getvalue().encode("utf-8"), mtime=0)
    path.write_bytes(data)
    return data
