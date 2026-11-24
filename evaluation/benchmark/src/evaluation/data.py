"""Loads a benchmark written by ``simulator benchmark`` and cuts per-job extracts from it, as core-api would."""

from __future__ import annotations

import csv
import datetime as dt
import gzip
import hashlib
import json
import uuid
from dataclasses import dataclass
from functools import cached_property
from pathlib import Path

import pandas as pd

# docs/analytics.md §5: tune on January-September, test once on October-December.
SPLITS = {
    "dev": (dt.date(2025, 1, 1), dt.date(2025, 9, 30)),
    "test": (dt.date(2025, 10, 1), dt.date(2025, 12, 31)),
}


def split_of(day: dt.date) -> str | None:
    return next((name for name, (lo, hi) in SPLITS.items() if lo <= day <= hi), None)


def years(split: str) -> float:
    lo, hi = SPLITS[split]
    return ((hi - lo).days + 1) / 365


@dataclass
class BuildingData:
    """One building's extract, kept as CSV lines so that job extracts are byte-for-byte what core-api sends."""

    code: str
    header: str
    lines: list[str]
    dates: list[dt.date]
    day_types: dict[dt.date, str]

    @classmethod
    def load(cls, path: Path) -> BuildingData:
        text = gzip.decompress(path.read_bytes()).decode("utf-8").splitlines()
        header, lines = text[0], text[1:]
        dates, day_types = [], {}
        for line in lines:
            fields = line.split(",", 9)
            day = dt.date.fromisoformat(fields[1])
            dates.append(day)
            day_types[day] = fields[8]
        return cls(path.name.removesuffix(".csv.gz"), header, lines, dates, day_types)

    def non_working(self, day: dt.date) -> bool:
        return self.day_types.get(day) == "NON_WORKING"

    def extract(self, first: dt.date, last: dt.date, excluded: set[dt.date]) -> bytes:
        """Rows of first..last, with ``excluded`` days marked as core-api marks anomaly candidates' days."""
        out = [self.header]
        for line, day in zip(self.lines, self.dates, strict=True):
            if first <= day <= last:
                out.append(line[: line.rindex(",")] + ",true" if day in excluded else line)
        return gzip.compress(("\n".join(out) + "\n").encode("utf-8"), compresslevel=1, mtime=0)

    @cached_property
    def frame(self) -> pd.DataFrame:
        from analytics import extract

        data = gzip.compress(("\n".join([self.header, *self.lines]) + "\n").encode("utf-8"), mtime=0)
        frame = extract.read(data)
        frame["complete"] = extract.complete(frame)
        return frame


def manifest(
    code: str, training: tuple[dt.date, dt.date], evaluation: tuple[dt.date, dt.date], data: bytes, parameters: dict
) -> dict:
    rows = gzip.decompress(data).count(b"\n") - 1
    return {
        "schema_version": 1,
        "job_id": str(uuid.uuid4()),
        "kind": "DETECTION",
        "building": {"code": code, "timezone": "Europe/Dublin"},
        "training": {"from": training[0].isoformat(), "to": training[1].isoformat()},
        "evaluation": {"from": evaluation[0].isoformat(), "to": evaluation[1].isoformat()},
        "parameters": parameters,
        "extract": {
            "object_key": f"evaluation/{code}.csv.gz",
            "sha256": hashlib.sha256(data).hexdigest(),
            "rows": rows,
        },
    }


@dataclass
class Benchmark:
    folder: Path
    spec: dict
    truth: pd.DataFrame

    @classmethod
    def load(cls, folder: Path) -> Benchmark:
        spec = json.loads((folder / "spec.json").read_text(encoding="utf-8"))
        with (folder / "truth.csv").open(encoding="utf-8") as f:
            truth = pd.DataFrame(list(csv.DictReader(f)))
        truth["day"] = pd.to_datetime(truth["day"]).dt.date
        for column in ("kwh", "kwh_without_events", "kwh_if_fault_persisted"):
            truth[column] = pd.to_numeric(truth[column], errors="coerce")
        return cls(folder, spec, truth)

    @property
    def codes(self) -> list[str]:
        return [b["code"] for b in self.spec["buildings"]]

    def building(self, code: str) -> BuildingData:
        return BuildingData.load(self.folder / "extracts" / f"{code}.csv.gz")

    def faults(self, code: str | None = None) -> list[dict]:
        return [f for f in self.spec["faults"] if code is None or f["building"] == code]

    def location(self, code: str) -> tuple[float, float]:
        """The building's weather station's latitude and longitude (the challenger's daylight feature)."""
        from simulator.weather import STATION_COORDINATES

        station = next(b["station"] for b in self.spec["buildings"] if b["code"] == code)
        return STATION_COORDINATES[station]

    def planned_days(self, code: str) -> set[dt.date]:
        return {
            dt.date.fromisoformat(p["start"][:10]) for p in self.spec["planned_activities"] if p["building"] == code
        }
