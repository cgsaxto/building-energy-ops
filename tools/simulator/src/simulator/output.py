"""Writes a scenario as delivered meter files plus ground truth (ADR-0015).

Output folder::

    files/HDF_kW_<MPRN>_<YYYYMMDD>.csv   one per meter and local day, shaped like real ESB HDF exports
    files/EST_<MPRN>_<YYYYMMDD>.csv      generic-CSV estimates (estimated_then_corrected)
    manifest.json                        every file with its delivery time, in delivery order
    labels.json                          ground truth per event: type, window, kWh effect
    daily_totals.csv                     kWh per building and day, as delivered and without injected events

Everything is deterministic for a given scenario and seed: no generation timestamps are written.
"""

from __future__ import annotations

import csv
import datetime as dt
import hashlib
import json
from collections import defaultdict
from pathlib import Path

from simulator.model import (
    DUBLIN,
    HALF_HOUR,
    BaseloadCreep,
    EstimatedThenCorrected,
    Flatline,
    HvacWeekendSchedule,
    LightingLeftOn,
    MeterGap,
    PlannedActivity,
    Scenario,
    meter_series,
)
from simulator.weather import Weather

HDF_HEADER = "MPRN,Read Value,Read Type,Read Date and End Time"
DELIVERY_HOUR = 5  # files for day D arrive at 05:00 Europe/Dublin on D+1, before the 06:00 scan
BUILDING_EVENTS = (HvacWeekendSchedule, LightingLeftOn, BaseloadCreep, PlannedActivity)


def _iso(t: dt.datetime) -> str:
    return t.astimezone(dt.UTC).isoformat().replace("+00:00", "Z")


def _delivery(day: dt.date, delay_days: int = 1) -> dt.datetime:
    return dt.datetime.combine(day + dt.timedelta(days=delay_days), dt.time(DELIVERY_HOUR), DUBLIN)


def hdf_lines(mprn: str, readings: list[tuple[dt.datetime, float]]) -> list[str]:
    """HDF data rows, newest first, each labelled with its interval END as Irish wall time (no offset).
    During the autumn clock change the same wall time appears twice, as in real exports."""
    rows = []
    for start, kw in sorted(readings, key=lambda r: r[0], reverse=True):
        end_wall = (start + HALF_HOUR).astimezone(DUBLIN)
        rows.append(f"{mprn},{kw:.3f},Active Import Interval (kW),{end_wall:%d-%m-%Y %H:%M}")
    return rows


def generate(scenario: Scenario, weather: Weather, out: Path) -> dict:
    files_dir = out / "files"
    files_dir.mkdir(parents=True, exist_ok=True)
    manifest_files = []
    labels = []
    totals = defaultdict(lambda: [0.0, 0.0])  # (building, day) -> [with, without] kWh
    building_effect = defaultdict(float)  # id(event) -> kWh
    building_effect_days = defaultdict(set)

    gaps = scenario.of_type(MeterGap)
    flats = scenario.of_type(Flatline)
    estimates = {(e.mprn, e.day): e for e in scenario.of_type(EstimatedThenCorrected)}

    for b in scenario.buildings:
        for meter in b.meters:
            with_faults = meter_series(scenario, b, meter, weather, with_events=True)
            without = meter_series(scenario, b, meter, weather, with_events=False)
            by_day = defaultdict(list)
            for (start, kw), (_, kw0) in zip(with_faults, without, strict=True):
                local = start.astimezone(DUBLIN)
                day = local.date()
                totals[(b.code, day)][0] += kw * 0.5
                totals[(b.code, day)][1] += kw0 * 0.5
                for e in scenario.events:
                    if (
                        isinstance(e, BUILDING_EVENTS)
                        and e.building == b.code
                        and e.window.contains(local)
                        and abs(kw - kw0) > 1e-12
                    ):
                        building_effect[id(e)] += (kw - kw0) * 0.5
                        building_effect_days[id(e)].add(day)
                if isinstance(
                    e := next((g for g in gaps if g.mprn == meter.mprn and g.window.contains(local)), None), MeterGap
                ):
                    continue  # not delivered
                flat = next((f for f in flats if f.mprn == meter.mprn and f.window.contains(local)), None)
                by_day[day].append((start, flat.kw if flat else kw))

            for day, readings in sorted(by_day.items()):
                estimate = estimates.get((meter.mprn, day))
                actual_delay = estimate.delay_days + 1 if estimate else 1
                name = f"HDF_kW_{meter.mprn}_{day:%Y%m%d}.csv"
                (files_dir / name).write_text(
                    HDF_HEADER + "\n" + "\n".join(hdf_lines(meter.mprn, readings)) + "\n", encoding="utf-8"
                )
                manifest_files.append(
                    {
                        "path": f"files/{name}",
                        "mprn": meter.mprn,
                        "building": b.code,
                        "day": day.isoformat(),
                        "format": "HDF",
                        "deliver_at": _iso(_delivery(day, actual_delay)),
                    }
                )
                if estimate:
                    est_name = f"EST_{meter.mprn}_{day:%Y%m%d}.csv"
                    lines = ["mprn,interval_start,kwh,quality"] + [
                        f"{meter.mprn},{_iso(start)},{kw * 0.5 * estimate.factor:.3f},ESTIMATED"
                        for start, kw in sorted(readings)
                    ]
                    (files_dir / est_name).write_text("\n".join(lines) + "\n", encoding="utf-8")
                    manifest_files.append(
                        {
                            "path": f"files/{est_name}",
                            "mprn": meter.mprn,
                            "building": b.code,
                            "day": day.isoformat(),
                            "format": "GENERIC",
                            "deliver_at": _iso(_delivery(day, 1)),
                        }
                    )

    for e in scenario.events:
        label = {"type": e.type}
        if isinstance(e, BUILDING_EVENTS):
            days = sorted(building_effect_days[id(e)])
            label |= {
                "building": e.building,
                "start": _iso(e.window.start),
                "end": _iso(e.window.end) if e.window.end else None,
                "effect_kwh": round(building_effect[id(e)], 3),
                "affected_days": [d.isoformat() for d in days],
            }
        elif isinstance(e, MeterGap | Flatline):
            label |= {"mprn": e.mprn, "start": _iso(e.window.start), "end": _iso(e.window.end)}
        elif isinstance(e, EstimatedThenCorrected):
            label |= {
                "mprn": e.mprn,
                "day": e.day.isoformat(),
                "estimate_factor": e.factor,
                "estimate_delivered_at": _iso(_delivery(e.day, 1)),
                "actual_delivered_at": _iso(_delivery(e.day, e.delay_days + 1)),
            }
        labels.append(label)

    manifest_files.sort(key=lambda f: (f["deliver_at"], f["path"]))
    for f in manifest_files:
        f["sha256"] = hashlib.sha256((out / f["path"]).read_bytes()).hexdigest()
    manifest = {
        "scenario": scenario.name,
        "seed": scenario.seed,
        "first_day": scenario.first_day.isoformat(),
        "last_day": scenario.last_day.isoformat(),
        "files": manifest_files,
    }
    (out / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    (out / "labels.json").write_text(json.dumps(labels, indent=2) + "\n", encoding="utf-8")
    with (out / "daily_totals.csv").open("w", newline="", encoding="utf-8") as f:
        writer = csv.writer(f, lineterminator="\n")
        writer.writerow(["building", "day", "kwh", "kwh_without_events"])
        for (code, day), (kwh, kwh0) in sorted(totals.items()):
            writer.writerow([code, day.isoformat(), f"{kwh:.3f}", f"{kwh0:.3f}"])
    return manifest
