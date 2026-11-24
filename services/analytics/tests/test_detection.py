"""Detection judged against the simulator's ground truth (ADR-0012, ADR-0015).

The simulator generates three offices for Jul-Oct 2026 with known faults; its test-only ``extract`` module
turns them into contract-conformant extracts. Every assertion below is about what the platform should find
in data whose truth is known.
"""

import datetime as dt
import gzip
import json
import uuid
from functools import cache
from pathlib import Path

import pytest
from simulator import DEFAULT_WEATHER, output, presets
from simulator import extract as sim_extract
from simulator.weather import Weather

from analytics import contracts, detection, extract, worker

PARAMETERS = {
    "rel_threshold": 0.1,
    "abs_threshold_kwh": 15.0,
    "min_hours_above": 0,
    "min_consecutive_days": 2,
    "min_complete_share": 0.9,
    "min_training_weeks": 4,
}


@cache
def _weather() -> Weather:
    return Weather.load(DEFAULT_WEATHER)


@cache
def _generated(preset: str) -> Path:
    import tempfile

    folder = Path(tempfile.mkdtemp(prefix=f"sim-{preset}-"))
    output.generate(presets.PRESETS[preset](), _weather(), folder)
    return folder


@cache
def _extract(preset: str, building: str, excluded: tuple[str, ...] = (), drop_planned: bool = False) -> bytes:
    rows = sim_extract.build(
        _generated(preset),
        building,
        _weather(),
        excluded_days={dt.date.fromisoformat(d) for d in excluded},
        drop_planned=drop_planned,
    )
    target = Path(_generated(preset)) / f"{building}-{len(excluded)}-{drop_planned}.csv.gz"
    return sim_extract.write(rows, target)


def run(
    preset: str,
    building: str,
    first: str,
    last: str,
    excluded: tuple[str, ...] = (),
    drop_planned: bool = False,
) -> dict:
    data = _extract(preset, building, excluded, drop_planned)
    evaluation_from = dt.date.fromisoformat(first)
    manifest = {
        "schema_version": 1,
        "job_id": str(uuid.uuid4()),
        "kind": "DETECTION",
        "building": {"code": building, "timezone": "Europe/Dublin"},
        "training": {
            "from": (evaluation_from - dt.timedelta(days=56)).isoformat(),
            "to": (evaluation_from - dt.timedelta(days=1)).isoformat(),
        },
        "evaluation": {"from": first, "to": last},
        "parameters": PARAMETERS,
        "extract": {
            "object_key": "jobs/test/extract.csv.gz",
            "sha256": extract.sha256(data),
            "rows": _rows(data),
        },
    }
    return detection.run(manifest, data, model_version="test")


def _rows(data: bytes) -> int:
    return len(gzip.decompress(data).splitlines()) - 1  # minus the header


def labels(preset: str) -> list[dict]:
    return json.loads((_generated(preset) / "labels.json").read_text())


# --- The demo: Cork's weekend HVAC fault ------------------------------------------------------------------


def test_cork_baseline_passes_ashrae_guideline_14():
    model = run("brightwater-oct-2026", "CRK-01", "2026-10-03", "2026-10-04")["model"]
    assert model["status"] == "FITTED"
    assert model["passes_ashrae_g14"], model
    assert model["cv_rmse"] < 0.30


def test_cork_fault_weekend_is_detected_with_the_true_excess():
    result = run("brightwater-oct-2026", "CRK-01", "2026-10-03", "2026-10-04")
    truth = next(lb for lb in labels("brightwater-oct-2026") if lb["type"] == "hvac_weekend_schedule")

    assert len(result["candidates"]) == 1
    candidate = result["candidates"][0]
    assert (candidate["first_day"], candidate["last_day"]) == ("2026-10-03", "2026-10-04")
    assert candidate["excess_kwh"] == pytest.approx(truth["effect_kwh"], rel=0.15)
    assert all(day["hours_above_upper"] >= 4 for day in candidate["days"])
    assert candidate["score"] > 1.5  # "more than 150 % above expected" (demo scenario)


@pytest.mark.parametrize("building", ["DUB-01", "CRK-01", "GWY-01"])
def test_no_false_alarms_on_any_other_weekend(building):
    alarms = []
    saturday = dt.date(2026, 8, 29)
    while saturday <= dt.date(2026, 10, 31):
        last = min(
            saturday + dt.timedelta(days=2 if saturday == dt.date(2026, 10, 24) else 1), dt.date(2026, 10, 31)
        )
        if not (building == "CRK-01" and saturday == dt.date(2026, 10, 3)):
            result = run(
                "brightwater-oct-2026",
                building,
                saturday.isoformat(),
                last.isoformat(),
                excluded=("2026-10-03", "2026-10-04") if building == "CRK-01" else (),
            )
            alarms += [(c["first_day"], c["last_day"]) for c in result["candidates"]]
            # Strict JSON, as core-api parses it; bands bracket the expectation (no NaN from the model).
            worker.encode(result)
            assert all(h["lower_kwh"] <= h["expected_kwh"] <= h["upper_kwh"] for h in result["expected"])
        saturday += dt.timedelta(days=7)
    assert alarms == []


def test_registered_planned_activity_isnt_flagged_but_an_unregistered_one_would_be():
    registered = run("brightwater-oct-2026", "GWY-01", "2026-10-17", "2026-10-18")
    unregistered = run("brightwater-oct-2026", "GWY-01", "2026-10-17", "2026-10-18", drop_planned=True)

    def saturday(result):
        return next(d for d in result["evaluated_days"] if d["date"] == "2026-10-17")

    assert (
        registered["candidates"] == [] and unregistered["candidates"] == []
    )  # one day is below min_consecutive
    assert not saturday(registered)["flagged"]
    assert saturday(unregistered)["flagged"]


def test_fault_that_wasnt_fixed_is_found_again_the_next_weekend():
    result = run(
        "brightwater-oct-2026-not-fixed",
        "CRK-01",
        "2026-10-10",
        "2026-10-11",
        excluded=("2026-10-03", "2026-10-04"),
    )
    assert [(c["first_day"], c["last_day"]) for c in result["candidates"]] == [("2026-10-10", "2026-10-11")]


def test_galway_september_fault_is_detected_on_its_first_weekend():
    result = run("gwy-sep-2026", "GWY-01", "2026-09-05", "2026-09-06")
    assert [(c["first_day"], c["last_day"]) for c in result["candidates"]] == [("2026-09-05", "2026-09-06")]


# --- Contract and edge cases -------------------------------------------------------------------------------


def test_result_matches_the_contract_and_reports_hourly_expectations():
    result = run("brightwater-oct-2026", "CRK-01", "2026-10-03", "2026-10-04")
    contracts.validate(result, "result.schema.json")
    assert len(result["expected"]) == 48
    assert all(h["lower_kwh"] <= h["expected_kwh"] <= h["upper_kwh"] for h in result["expected"])


def test_too_little_training_data_gives_no_model_and_no_candidates():
    result = run("brightwater-oct-2026", "CRK-01", "2026-07-11", "2026-07-12")  # data starts 1 July
    assert result["model"]["status"] == "INSUFFICIENT_TRAINING_DATA"
    assert result["low_confidence"] and result["candidates"] == []
    assert {d["reason"] for d in result["skipped_days"]} == {"NO_MODEL"}


def _weekend_days(first: str, last: str) -> list[str]:
    start, end = dt.date.fromisoformat(first), dt.date.fromisoformat(last)
    days = (start + dt.timedelta(days=i) for i in range((end - start).days + 1))
    return [d.isoformat() for d in days if d.weekday() >= 5]


def test_without_two_complete_non_working_training_days_the_days_are_skipped_not_guessed():
    # Found on the Phase 6 benchmark: after a fault over many weekends, every non-working day of the 8-week
    # window was an earlier candidate's, the model predicted below zero, and each weekend was a false alarm.
    weekends = _weekend_days("2026-08-08", "2026-10-02")  # Cork's training window for 3-4 October
    one_left = run("brightwater-oct-2026", "CRK-01", "2026-10-03", "2026-10-04", excluded=tuple(weekends[1:]))

    assert one_left["candidates"] == [] and one_left["evaluated_days"] == []
    assert {d["reason"] for d in one_left["skipped_days"]} == {"NO_NON_WORKING_TRAINING_DAYS"}
    assert one_left["expected"] == []  # no basis for non-working hours: none are published

    two_left = run("brightwater-oct-2026", "CRK-01", "2026-10-03", "2026-10-04", excluded=tuple(weekends[2:]))
    assert [(c["first_day"], c["last_day"]) for c in two_left["candidates"]] == [("2026-10-03", "2026-10-04")]


# --- Runs across days that couldn't be judged (6b-3) -----------------------------------------------------


def _day(date: str, flagged: bool = True) -> dict:
    return {"date": dt.date.fromisoformat(date), "flagged": flagged}


def _runs(days: list[dict], incomplete: tuple[str, ...] = ()) -> list[tuple[list[str], list[str]]]:
    found = detection._flagged_runs(days, {dt.date.fromisoformat(d) for d in incomplete})
    return [([d["date"].isoformat() for d in e], [u.isoformat() for u in un]) for e, un in found]


def test_an_incomplete_day_between_two_flagged_days_bridges_the_run_but_isnt_evidence():
    days = [_day("2026-10-24"), _day("2026-10-26")]
    assert _runs(days, ("2026-10-25",)) == [(["2026-10-24", "2026-10-26"], ["2026-10-25"])]


def test_only_flagged_days_start_or_end_a_run_and_an_unflagged_day_still_breaks_it():
    # Incomplete at either end: outside the span.
    assert _runs([_day("2026-10-25"), _day("2026-10-26")], ("2026-10-24", "2026-10-27")) == [
        (["2026-10-25", "2026-10-26"], [])
    ]
    # Flagged, incomplete, not flagged: the run is the Saturday alone.
    days = [_day("2026-10-24"), _day("2026-10-26", flagged=False)]
    assert _runs(days, ("2026-10-25",)) == [(["2026-10-24"], [])]
    # Two incomplete days in a row still bridge inside one run of non-working dates.
    days = [_day("2026-12-24"), _day("2026-12-27")]
    assert _runs(days, ("2026-12-25", "2026-12-26")) == [
        (["2026-12-24", "2026-12-27"], ["2026-12-25", "2026-12-26"])
    ]


def test_a_gap_in_the_dates_is_a_new_run_even_with_an_incomplete_day_in_it():
    # Saturday, then the next Saturday: the working week between them isn't part of any run.
    days = [_day("2026-10-24"), _day("2026-10-31")]
    assert _runs(days, ("2026-10-25",)) == [(["2026-10-24"], []), (["2026-10-31"], [])]


def test_one_flagged_day_and_an_incomplete_one_arent_two_days_of_evidence():
    result = run(
        "brightwater-oct-2026-not-fixed", "CRK-01", "2026-10-24", "2026-10-25", excluded=_cork_fault_days()
    )
    assert {d["date"]: d["reason"] for d in result["skipped_days"]} == {"2026-10-25": "INCOMPLETE_DATA"}
    assert [d["date"] for d in result["evaluated_days"] if d["flagged"]] == ["2026-10-24"]
    assert result["candidates"] == []  # min_consecutive_days counts evidence only


def _cork_fault_days() -> tuple[str, ...]:
    return ("2026-10-03", "2026-10-04", "2026-10-10", "2026-10-11", "2026-10-17", "2026-10-18")


def test_the_clock_change_weekend_of_a_fault_still_found_is_one_candidate_with_its_span_and_evidence():
    # Found on the live not-fixed story: 24 and 26 Oct (bank holiday) were flagged, 25 Oct skipped for the
    # clock change's rejected HDF rows, and the skipped day broke the run: the fault went unreported.
    result = run(
        "brightwater-oct-2026-not-fixed", "CRK-01", "2026-10-24", "2026-10-26", excluded=_cork_fault_days()
    )

    (candidate,) = result["candidates"]
    assert (candidate["first_day"], candidate["last_day"]) == ("2026-10-24", "2026-10-26")
    assert candidate["unassessed_days"] == ["2026-10-25"]
    assert [d["date"] for d in candidate["days"]] == ["2026-10-24", "2026-10-26"]
    assert candidate["excess_kwh"] == pytest.approx(sum(d["excess_kwh"] for d in candidate["days"]), abs=0.01)


def test_extract_hash_must_match_the_manifest():
    data = _extract("brightwater-oct-2026", "CRK-01")
    manifest = {
        "schema_version": 1,
        "job_id": str(uuid.uuid4()),
        "kind": "DETECTION",
        "building": {"code": "CRK-01", "timezone": "Europe/Dublin"},
        "training": {"from": "2026-08-01", "to": "2026-09-30"},
        "evaluation": {"from": "2026-10-03", "to": "2026-10-04"},
        "parameters": PARAMETERS,
        "extract": {"object_key": "x", "sha256": "0" * 64, "rows": 0},
    }
    with pytest.raises(extract.ContractViolationError):
        detection.run(manifest, data, "test")
