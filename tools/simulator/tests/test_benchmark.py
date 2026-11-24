import csv
import datetime as dt
import gzip
import json
from pathlib import Path

import pytest

from simulator import BENCHMARK_WEATHER, benchmark
from simulator.weather import Weather

BUILDINGS = 4


@pytest.fixture(scope="module")
def weather() -> Weather:
    return Weather.load(BENCHMARK_WEATHER)


@pytest.fixture(scope="module")
def generated(tmp_path_factory, weather) -> Path:
    out = tmp_path_factory.mktemp("benchmark")
    benchmark.generate(benchmark.create(count=BUILDINGS), weather, out, workers=2)
    return out


def spec(folder: Path) -> dict:
    return json.loads((folder / "spec.json").read_text())


def truth(folder: Path) -> dict[tuple[str, str], dict]:
    with (folder / "truth.csv").open() as f:
        return {(r["building"], r["day"]): r for r in csv.DictReader(f)}


def extract_rows(folder: Path, code: str) -> list[dict]:
    with gzip.open(folder / "extracts" / f"{code}.csv.gz", "rt") as f:
        return list(csv.DictReader(f))


def test_the_weather_covers_the_whole_benchmark_for_every_station(weather):
    first = dt.datetime.combine(benchmark.FIRST_DAY, dt.time(), dt.UTC)
    for station in benchmark.STATIONS:
        for hours in range(0, 426 * 24, 7):
            weather.temperature(station, first + dt.timedelta(hours=hours))


def test_same_seed_gives_identical_output(tmp_path, weather, generated):
    benchmark.generate(benchmark.create(count=BUILDINGS), weather, tmp_path, workers=2)
    for name in ("spec.json", "truth.csv", "extracts/BEN-01.csv.gz"):
        assert (tmp_path / name).read_bytes() == (generated / name).read_bytes()


def test_faults_of_a_building_never_overlap_and_are_verifiable_within_the_data(generated):
    faults = spec(generated)["faults"]
    assert faults
    for code in {f["building"] for f in faults}:
        mine = [f for f in faults if f["building"] == code]
        for earlier, later in zip(mine, mine[1:], strict=False):
            assert later["start"] > earlier["end"]
    for f in faults:
        assert f["start"] < f["claimed_fix"] <= f["end"]
        fix = dt.date.fromisoformat(f["claimed_fix"][:10])
        assert fix + dt.timedelta(days=21) <= benchmark.LAST_DAY


def test_only_faults_and_planned_activities_change_consumption(generated):
    planned = {(p["building"], p["start"][:10]) for p in spec(generated)["planned_activities"]}
    for key, row in truth(generated).items():
        if not row["fault"] and key not in planned:
            assert row["kwh"] == row["kwh_without_events"], key


def test_a_recovered_fault_is_gone_after_its_fix_but_would_have_gone_on(generated):
    t = truth(generated)
    faults = spec(generated)["faults"]
    hvac = [f for f in faults if f["type"] == "hvac_weekend_schedule" and f["true_recovery"] == "RECOVERED"]
    assert hvac
    for f in hvac:
        day = dt.date.fromisoformat(f["claimed_fix"][:10]) + dt.timedelta(days=1)
        saturday = day + dt.timedelta(days=(5 - day.weekday()) % 7)
        row = t[(f["building"], saturday.isoformat())]
        assert row["fault"] == "" and row["kwh"] == row["kwh_without_events"]
        assert float(row["kwh_if_fault_persisted"]) > 2 * float(row["kwh"])  # the weekday HVAC profile


def test_the_day_of_the_claimed_fix_has_no_counterfactual(generated):
    t = truth(generated)
    for f in spec(generated)["faults"]:
        assert t[(f["building"], f["claimed_fix"][:10])]["kwh_if_fault_persisted"] == ""


def test_outcomes_after_the_fix_match_the_fault_kind(generated):
    for f in spec(generated)["faults"]:
        assert (f["after_fix_kw"] > 0) == (f["true_recovery"] in ("PARTIALLY_RECOVERED", "WORSENED"))
        if f["true_recovery"] == "PARTIALLY_RECOVERED":
            assert f["type"] == "lighting_left_on" and f["after_fix_kw"] < f["size"]
        if f["true_recovery"] in ("RECOVERED", "PARTIALLY_RECOVERED"):
            assert f["end"] == f["claimed_fix"]


def test_the_extract_marks_the_christmas_shutdown_and_meter_gaps(generated):
    rows = extract_rows(generated, "BEN-01")
    by_day = {r["local_date"]: r["day_type"] for r in rows}
    assert by_day["2025-12-29"] == "NON_WORKING"  # a Monday, organisation non-working (BLD-05)
    assert by_day["2025-12-22"] == "WORKING"
    assert len(rows) == 426 * 24
    gaps = [g for g in spec(generated)["meter_gaps"] if g["mprn"].startswith("200001")]
    incomplete = [r for r in rows if r["intervals_present"] != r["intervals_expected"]]
    assert bool(gaps) == bool(incomplete)


def test_the_autumn_clock_change_loses_the_rows_hdf_cant_label_as_the_platform_does(generated):
    # As in core-api's contract sample: 23:00Z, 00:00Z and 01:00Z incomplete, 22 of 25 hours complete (< 90 %).
    rows = [r for r in extract_rows(generated, "BEN-01") if r["local_date"] == "2025-10-26"]
    meters = int(rows[0]["intervals_expected"]) // 2
    present = {r["hour_start_utc"]: int(r["intervals_present"]) for r in rows}  # the day has two 23:00Z hours
    assert len(rows) == 25
    assert sum(int(r["intervals_expected"]) - int(r["intervals_present"]) for r in rows) == 4 * meters
    incomplete = {h for h, n in present.items() if n < 2 * meters}
    assert incomplete == {"2025-10-25T23:00:00Z", "2025-10-26T00:00:00Z", "2025-10-26T01:00:00Z"}
    # Spring forward loses nothing: no wall time repeats.
    spring = [r for r in extract_rows(generated, "BEN-01") if r["local_date"] == "2025-03-30"]
    assert len(spring) == 23 and all(r["intervals_present"] == r["intervals_expected"] for r in spring)


def test_ambiguous_end_matches_the_hdf_parser():
    utc = dt.UTC
    assert not benchmark.ambiguous_end(dt.datetime(2025, 10, 25, 23, 0, tzinfo=utc))  # ends 00:30 IST
    assert benchmark.ambiguous_end(dt.datetime(2025, 10, 25, 23, 30, tzinfo=utc))  # ends 01:00 IST, and again GMT
    assert benchmark.ambiguous_end(dt.datetime(2025, 10, 26, 1, 0, tzinfo=utc))  # ends 01:30 GMT
    assert not benchmark.ambiguous_end(dt.datetime(2025, 10, 26, 1, 30, tzinfo=utc))  # ends 02:00 GMT
