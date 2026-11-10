#!/usr/bin/env python3
"""Pick the Open-Meteo model to pin for daily weather (ADR-0018).

Compares hourly 2 m temperature from Open-Meteo's Historical Forecast API, per candidate model, with
Met Éireann station observations (the authoritative source) for the three demo stations. Standard
library only. Network access required.

    python3 -I evaluation/weather/model_choice.py --start 2026-08-01 --end 2026-10-31 > RESULTS.md

Met Éireann files are 10-60 MB (30 years). Only the tail is fetched with an HTTP Range request, which
is enough for recent months because rows are in ascending date order.
"""

from __future__ import annotations

import argparse
import csv
import datetime as dt
import io
import json
import math
import statistics
import sys
import urllib.parse
import urllib.request

STATIONS = {  # id: (Met Éireann number, latitude, longitude) - from the file headers
    "dublin-airport": (532, 53.428, -6.241),
    "cork-airport": (3904, 51.847, -8.486),
    "athenry": (1875, 53.289, -8.786),
}
MODELS = ["ukmo_seamless", "icon_seamless", "ecmwf_ifs025"]
MET_URL = "https://clidata.met.ie/cli/climate_data/webdata/hly{number}.csv"
OM_URL = "https://historical-forecast-api.open-meteo.com/v1/forecast"
USER_AGENT = "building-energy-ops-evaluation/0.1"


def fetch(url: str, headers: dict[str, str] | None = None) -> bytes:
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT, **(headers or {})})
    with urllib.request.urlopen(request, timeout=60) as response:
        return response.read()


def met_eireann(number: int, start: dt.datetime, end: dt.datetime, tail_bytes: int) -> dict[dt.datetime, float]:
    """Hourly air temperature (UTC) from the tail of a Met Éireann hourly file."""
    text = fetch(MET_URL.format(number=number), {"Range": f"bytes=-{tail_bytes}"}).decode("latin-1")
    lines = text.splitlines()[1:]  # the first line is probably cut in half by the range
    # Column order is fixed per station file; the header is far above the tail, so find 'temp' by
    # position from a full-file header fetched separately.
    header = met_header(number)
    temp_index = header.index("temp")
    result: dict[dt.datetime, float] = {}
    for row in csv.reader(lines):
        if len(row) <= temp_index or not row[temp_index].strip():
            continue
        try:
            when = dt.datetime.strptime(row[0], "%d-%b-%Y %H:%M")
        except ValueError:
            continue
        if start <= when <= end:
            result[when] = float(row[temp_index])
    return result


def met_header(number: int) -> list[str]:
    head = fetch(MET_URL.format(number=number), {"Range": "bytes=0-6000"}).decode("latin-1")
    for line in head.splitlines():
        if line.startswith("date,"):
            return [c.strip() for c in line.split(",")]
    raise ValueError(f"no header row in hly{number}.csv")


def open_meteo(lat: float, lon: float, model: str, start: dt.date, end: dt.date) -> tuple[dict[dt.datetime, float], dict]:
    query = urllib.parse.urlencode({
        "latitude": lat, "longitude": lon, "hourly": "temperature_2m", "timezone": "UTC",
        "start_date": start.isoformat(), "end_date": end.isoformat(), "models": model,
    })
    body = json.loads(fetch(f"{OM_URL}?{query}"))
    hourly = body["hourly"]
    values = {dt.datetime.fromisoformat(t): v for t, v in zip(hourly["time"], hourly["temperature_2m"], strict=True)
              if v is not None}
    meta = {"generationtime_ms": body.get("generationtime_ms"), "elevation": body.get("elevation"),
            "grid_lat": body.get("latitude"), "grid_lon": body.get("longitude")}
    return values, meta


def metrics(observed: dict[dt.datetime, float], modelled: dict[dt.datetime, float]) -> dict[str, float]:
    common = sorted(observed.keys() & modelled.keys())
    errors = [modelled[t] - observed[t] for t in common]
    return {
        "hours": len(common),
        "mae": statistics.fmean(abs(e) for e in errors),
        "bias": statistics.fmean(errors),
        "rmse": math.sqrt(statistics.fmean(e * e for e in errors)),
        "p95_abs": sorted(abs(e) for e in errors)[int(0.95 * (len(errors) - 1))],
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--start", type=dt.date.fromisoformat, required=True)
    parser.add_argument("--end", type=dt.date.fromisoformat, required=True)
    parser.add_argument("--tail-bytes", type=int, default=700_000)
    args = parser.parse_args()
    start_dt = dt.datetime.combine(args.start, dt.time())
    end_dt = dt.datetime.combine(args.end, dt.time(23))

    rows = []
    for station, (number, lat, lon) in STATIONS.items():
        observed = met_eireann(number, start_dt, end_dt, args.tail_bytes)
        expected_hours = int((end_dt - start_dt).total_seconds() // 3600) + 1
        for model in MODELS:
            modelled, meta = open_meteo(lat, lon, model, args.start, args.end)
            m = metrics(observed, modelled)
            rows.append({"station": station, "model": model, "observed_hours": len(observed),
                         "expected_hours": expected_hours, **m, **meta})

    out = io.StringIO()
    print(f"# Open-Meteo model choice: {args.start} to {args.end} (UTC)\n", file=out)
    print(f"Generated {dt.datetime.now(dt.UTC).isoformat(timespec='seconds')} by "
          "`evaluation/weather/model_choice.py`. Error = Open-Meteo − Met Éireann, hourly 2 m temperature.\n", file=out)
    print("| Station | Model | Hours compared | MAE °C | Bias °C | RMSE °C | 95th pct abs °C |", file=out)
    print("|---|---|---:|---:|---:|---:|---:|", file=out)
    for r in rows:
        print(f"| {r['station']} | `{r['model']}` | {r['hours']} | {r['mae']:.2f} | {r['bias']:+.2f} | "
              f"{r['rmse']:.2f} | {r['p95_abs']:.2f} |", file=out)
    print("\n**Mean over the three stations** (each station weighted equally):\n", file=out)
    print("| Model | MAE °C | Bias °C | RMSE °C |", file=out)
    print("|---|---:|---:|---:|", file=out)
    summary = []
    for model in MODELS:
        mine = [r for r in rows if r["model"] == model]
        summary.append((statistics.fmean(r["mae"] for r in mine), model,
                        statistics.fmean(r["bias"] for r in mine), statistics.fmean(r["rmse"] for r in mine)))
    for mae, model, bias, rmse in sorted(summary):
        print(f"| `{model}` | {mae:.2f} | {bias:+.2f} | {rmse:.2f} |", file=out)
    best = min(summary)[1]
    coverage = {r["station"]: f"{r['observed_hours']}/{r['expected_hours']}" for r in rows}
    print(f"\nLowest mean MAE: **`{best}`**. Met Éireann hours available per station: {coverage}.", file=out)
    sys.stdout.write(out.getvalue())
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
