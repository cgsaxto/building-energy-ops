"""Hourly air temperature for the simulator (ADR-0015).

The simulator reads a small committed extract of Met Éireann station data so that runs are offline and
byte-for-byte reproducible. ``fetch`` re-creates that extract from the public hourly files.
Data: Met Éireann, CC BY 4.0.
"""

from __future__ import annotations

import csv
import datetime as dt
import time
import urllib.request
from pathlib import Path

STATION_NUMBERS = {"dublin-airport": 532, "cork-airport": 3904, "athenry": 1875}
# Latitude and longitude from the Met Éireann file headers (evaluation/weather/model_choice.py).
STATION_COORDINATES = {
    "dublin-airport": (53.428, -6.241),
    "cork-airport": (51.847, -8.486),
    "athenry": (53.289, -8.786),
}
MET_URL = "https://clidata.met.ie/cli/climate_data/webdata/hly{number}.csv"
USER_AGENT = "building-energy-ops-simulator/0.1"

UTC = dt.UTC


class Weather:
    """Hourly temperature per station; any instant is answered with the value of its hour."""

    def __init__(self, values: dict[tuple[str, dt.datetime], float]):
        self._values = values

    @classmethod
    def load(cls, path: Path) -> Weather:
        values: dict[tuple[str, dt.datetime], float] = {}
        with path.open(newline="", encoding="utf-8") as f:
            for row in csv.DictReader(f):
                when = dt.datetime.fromisoformat(row["observed_at"]).astimezone(UTC)
                values[(row["station"], when)] = float(row["air_temp_c"])
        return cls(values)

    def temperature(self, station: str, at: dt.datetime) -> float:
        hour = at.astimezone(UTC).replace(minute=0, second=0, microsecond=0)
        for back in range(0, 7):  # tolerate a few missing station hours
            value = self._values.get((station, hour - dt.timedelta(hours=back)))
            if value is not None:
                return value
        raise KeyError(f"no temperature for {station} near {hour.isoformat()}")

    def temperature_or_none(self, station: str, at: dt.datetime) -> float | None:
        try:
            return self.temperature(station, at)
        except KeyError:
            return None


def fetch(start: dt.date, end: dt.date, out: Path, tail_bytes: int = 900_000) -> int:
    """Writes station temperatures for start..end (UTC, inclusive) to ``out``; returns rows written."""
    rows = []
    for station, number in STATION_NUMBERS.items():
        header = _met(number, "bytes=0-6000").splitlines()
        columns = next(line for line in header if line.startswith("date,")).split(",")
        temp = columns.index("temp")
        for line in _met(number, f"bytes=-{tail_bytes}").splitlines()[1:]:
            fields = line.split(",")
            if len(fields) <= temp or not fields[temp].strip():
                continue
            try:
                when = dt.datetime.strptime(fields[0], "%d-%b-%Y %H:%M").replace(tzinfo=UTC)
            except ValueError:
                continue
            if start <= when.date() <= end:
                rows.append((station, when.isoformat().replace("+00:00", "Z"), fields[temp].strip()))
    rows.sort()
    with out.open("w", newline="", encoding="utf-8") as f:
        writer = csv.writer(f, lineterminator="\n")
        writer.writerow(["station", "observed_at", "air_temp_c"])
        writer.writerows(rows)
    return len(rows)


def _met(number: int, byte_range: str, attempts: int = 3) -> str:
    request = urllib.request.Request(
        MET_URL.format(number=number), headers={"User-Agent": USER_AGENT, "Range": byte_range}
    )
    for attempt in range(1, attempts + 1):
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                return response.read().decode("latin-1")
        except OSError:  # URLError, SSL EOF, timeouts: retry with backoff
            if attempt == attempts:
                raise
            time.sleep(2 * attempt)
    raise AssertionError("unreachable")
