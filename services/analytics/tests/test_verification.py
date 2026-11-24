"""Verification judged against the simulator's ground truth (docs/analytics.md §4, ADR-0014).

Truth comes from the simulator's daily totals with and without its events: on a fault day, the difference is
the fault's real effect. Under the persistence assumption the true saving over the reporting period is the
mean fault-day effect times the reporting period's affected days.
"""

import csv
import dataclasses
import datetime as dt
import json
import tempfile
import uuid
from functools import cache
from pathlib import Path

import pytest
from simulator import extract as sim_extract
from simulator import model, output, presets
from test_detection import _generated, _rows, _weather

from analytics import extract, towt, verification, worker
from analytics.worker import Message, Outcome

CORK = ("brightwater-oct-2026", "CRK-01", "2026-10-03", "2026-10-08T13:10:00Z", "2026-10-09", "2026-10-22")
GALWAY = ("gwy-sep-2026", "GWY-01", "2026-09-05", "2026-09-22T10:00:00Z", "2026-09-23", "2026-10-06")

PARAMETERS = {
    "min_training_weeks": 4,
    "min_complete_share": 0.9,
    "abs_threshold_kwh": 15.0,
    "recovered_band_share": 0.8,
    "recovered_rel_excess": 0.1,
    "partial_rel_excess": 0.5,
    "min_reporting_days": 4,
    "estimated_min_fault_days": 4,
    "estimated_min_fault_weeks": 2,
    "estimated_max_estimated_share": 0.25,
    "temperature_term_min_fault_days": 8,
    "bootstrap_iterations": 1000,
    "seed": 42,
    "naive_window_days": 14,
    "ci_scale": 2.099,
}


def extract_bytes(preset: str, building: str, shutdown: tuple[str, ...] = ()) -> bytes:
    """The simulator's extract; ``shutdown`` days become organisation non-working days, as core-api would mark
    them (BLD-05): NON_WORKING and unoccupied."""
    rows = sim_extract.build(_generated(preset), building, _weather())
    for row in rows:
        if row["local_date"] in shutdown:
            row["day_type"], row["occupied"] = "NON_WORKING", "false"
    folder = Path(_generated(preset))
    return sim_extract.write(rows, folder / f"{building}-verification-{len(shutdown)}.csv.gz")


def manifest(preset, building, fault_from, resolved_at, reporting_from, reporting_to, data=None, **overrides):
    data = data if data is not None else extract_bytes(preset, building)
    start = dt.date.fromisoformat(fault_from)
    return {
        "schema_version": 1,
        "job_id": str(uuid.uuid4()),
        "kind": "VERIFICATION",
        "building": {"code": building, "timezone": "Europe/Dublin"},
        "case": {"reference": "EN-2026-0001", "type": "NON_WORKING_DAY_HIGH_USAGE"},
        "training": {
            "from": (start - dt.timedelta(weeks=8)).isoformat(),
            "to": (start - dt.timedelta(days=1)).isoformat(),
        },
        "fault": {"from": fault_from, "to": resolved_at[:10]},
        "resolved_at": resolved_at,
        "reporting": {"from": reporting_from, "to": reporting_to},
        "parameters": {**PARAMETERS, **overrides},
        "extract": {"object_key": "x", "sha256": extract.sha256(data), "rows": _rows(data)},
    }, data


def run(*scenario, **overrides) -> dict:
    m, data = manifest(*scenario, **overrides)
    return verification.run(m, data, "test")


def true_effect(preset: str, building: str) -> dict[str, float]:
    with (_generated(preset) / "daily_totals.csv").open() as f:
        return {
            r["day"]: float(r["kwh"]) - float(r["kwh_without_events"])
            for r in csv.DictReader(f)
            if r["building"] == building
        }


def days(result: dict, period: str) -> list[dict]:
    return [d for d in result["days"] if d["period"] == period]


# --- Recovery and savings against the truth --------------------------------------------------------------


def test_cork_recovers_with_an_indicative_saving_close_to_the_truth():
    result = run(*CORK)

    assert result["recovery_outcome"] == "RECOVERED"
    assert result["fault"]["complete_days"] == 2
    effect = true_effect("brightwater-oct-2026", "CRK-01")
    true_fault_excess = (effect["2026-10-03"] + effect["2026-10-04"]) / 2
    assert result["fault"]["mean_excess_kwh"] == pytest.approx(true_fault_excess, rel=0.1)

    savings = result["savings"]
    assert savings["status"] == "INDICATIVE"  # one faulty weekend: no CI is claimed
    assert savings["reason"] is None
    assert savings["fault_days_used"] == 2 and savings["fault_weeks"] == 1
    assert savings["ci_low_kwh"] is None and savings["ci_high_kwh"] is None
    reporting_days = [d["date"] for d in days(result, "REPORTING")]
    assert reporting_days == ["2026-10-10", "2026-10-11", "2026-10-17", "2026-10-18"]
    assert savings["avoided_kwh"] == pytest.approx(true_fault_excess * 4, rel=0.1)  # docs: "≈ 680 kWh"
    assert result["naive"]["before_mean_kwh"] > 3 * result["naive"]["after_mean_kwh"]


def test_galway_three_faulty_weekends_give_an_estimate_whose_ci_contains_the_truth():
    result = run(*GALWAY)

    assert result["recovery_outcome"] == "RECOVERED"
    savings = result["savings"]
    assert savings["status"] == "ESTIMATED"
    assert savings["fault_days_used"] == 6 and savings["fault_weeks"] == 3
    effect = true_effect("gwy-sep-2026", "GWY-01")
    fault_dates = [d["date"] for d in days(result, "FAULT")]
    truth = sum(effect[d] for d in fault_dates) / len(fault_dates) * len(days(result, "REPORTING"))
    assert savings["ci_low_kwh"] <= truth <= savings["ci_high_kwh"]
    assert savings["ci_low_kwh"] <= savings["avoided_kwh"] <= savings["ci_high_kwh"]
    assert result["reporting"]["band_share"] >= 0.8


# --- Not recovered vs worsened (§4.2): weather must not pass for a worse fault ----------------------------


def test_cork_fix_that_didnt_work_is_not_recovered_even_though_colder_weather_raised_the_excess():
    # Same fault, never fixed. Mid-October is colder, so it really adds more per day than on 3-4 Oct, but two
    # fault days allow no temperature term: the excess can't tell a worse fault from colder weather.
    effect = true_effect("brightwater-oct-2026-not-fixed", "CRK-01")
    reporting_days = ["2026-10-10", "2026-10-11", "2026-10-17", "2026-10-18"]
    assert sum(effect[d] for d in reporting_days) / 4 > (effect["2026-10-03"] + effect["2026-10-04"]) / 2

    result = run("brightwater-oct-2026-not-fixed", *CORK[1:])

    assert result["reporting"]["weather_adjusted"] is False
    assert result["reporting"]["mean_excess_kwh"] > result["fault"]["mean_excess_kwh"]
    assert result["recovery_outcome"] == "NOT_RECOVERED"  # docs/demo-scenario.md, secondary scenario 3
    assert_no_saving_while_the_fault_persists(result)


LONG_FAULT = ("GWY-01", "2026-08-29", "2026-09-22T10:00:00Z", "2026-09-23", "2026-10-06")


def test_with_enough_fault_days_the_same_fault_in_colder_weather_is_still_not_recovered():
    # Four faulty weekends (8 days) before a "fix" that didn't work: the profile gets a temperature term.
    result = run_custom("long-fault-continues", worse_after_fix_kw=0.0)

    assert result["fault"]["complete_days"] == 8
    assert result["reporting"]["weather_adjusted"] is True
    # The reporting excess matches what the same fault adds in that weather: not worse.
    assert result["reporting"]["ci_low_kwh"] <= result["reporting"]["fault_reference_kwh"]
    assert result["recovery_outcome"] == "NOT_RECOVERED"
    assert_no_saving_while_the_fault_persists(result)


def test_with_enough_fault_days_a_clearly_larger_adjusted_excess_is_worsened():
    # As above, and from the "fix" on, lights are also left on whenever the office is unoccupied (+3 kW).
    result = run_custom("long-fault-worsens", worse_after_fix_kw=3.0)

    assert result["reporting"]["weather_adjusted"] is True
    assert result["reporting"]["ci_low_kwh"] > result["reporting"]["fault_reference_kwh"]
    assert result["recovery_outcome"] == "WORSENED"
    assert_no_saving_while_the_fault_persists(result)


def assert_no_saving_while_the_fault_persists(result: dict) -> None:
    # §4.3: the difference from "fault persisted" only measures how the fault changed; it isn't a saving.
    savings = result["savings"]
    assert savings["status"] == "NOT_ESTIMABLE"
    assert savings["reason"] == "FAULT_NOT_RECOVERED"
    assert savings["avoided_kwh"] is None and savings["avoided_kwh_per_affected_day"] is None
    assert all(d["avoided_kwh"] is None for d in result["days"])


def run_custom(name: str, worse_after_fix_kw: float) -> dict:
    data = _custom_extract(name, worse_after_fix_kw)
    m, data = manifest("custom", *LONG_FAULT, data=data)
    return verification.run(m, data, "test")


@cache
def _custom_extract(name: str, worse_after_fix_kw: float) -> bytes:
    """Galway's HVAC weekend fault from Fri 28 Aug, never fixed; optionally lights left on from the "fix"."""

    def local(text):
        return dt.datetime.fromisoformat(text).replace(tzinfo=model.DUBLIN)

    events = [model.HvacWeekendSchedule("GWY-01", model.Window(local("2026-08-28T18:00"), None))]
    if worse_after_fix_kw:
        events.append(
            model.LightingLeftOn("GWY-01", model.Window(local("2026-09-22T11:00"), None), worse_after_fix_kw)
        )
    scenario = model.Scenario(
        name=name,
        first_day=presets.FIRST_DAY,
        last_day=dt.date(2026, 10, 15),
        buildings=presets.BUILDINGS,
        events=events,
    )
    folder = Path(tempfile.mkdtemp(prefix=f"sim-{name}-"))
    output.generate(scenario, _weather(), folder)
    return sim_extract.write(sim_extract.build(folder, "GWY-01", _weather()), folder / "GWY-01.csv.gz")


# --- Data sufficiency ------------------------------------------------------------------------------------


def test_four_fault_days_in_one_week_are_not_enough_for_an_estimate():
    # Monday to Thursday of one week are an organisation shutdown: 4 complete fault days, but 1 distinct week.
    shutdown = ("2026-09-14", "2026-09-15", "2026-09-16", "2026-09-17")
    data = extract_bytes("gwy-sep-2026", "GWY-01", shutdown=shutdown)
    fault_and_reporting = ("2026-09-14", "2026-09-18T10:00:00Z", "2026-09-19", "2026-10-02")
    m, data = manifest(*GALWAY[:2], *fault_and_reporting, data=data)

    savings = verification.run(m, data, "test")["savings"]

    assert savings["fault_days_used"] == 4 and savings["fault_weeks"] == 1
    assert savings["status"] == "INDICATIVE"


def test_too_few_reporting_days_is_insufficient_and_savings_not_estimable():
    result = run(*CORK[:4], "2026-10-09", "2026-10-11")  # one weekend: 2 affected days < 4

    assert result["recovery_outcome"] == "INSUFFICIENT_DATA"
    assert result["reporting"]["affected_days"] == 2
    assert result["savings"]["status"] == "NOT_ESTIMABLE"
    assert result["savings"]["reason"] == "INSUFFICIENT_DATA"
    assert result["savings"]["avoided_kwh"] is None


def test_a_fault_period_without_affected_days_gives_no_savings():
    # Reported Monday, fixed Wednesday: the fault period holds no non-working day to learn the excess from.
    weekdays = ("2026-10-05", "2026-10-07T10:00:00Z", "2026-10-08", "2026-10-25")
    result = run("brightwater-oct-2026", "CRK-01", *weekdays)

    assert result["fault"]["complete_days"] == 0
    assert result["savings"]["status"] == "NOT_ESTIMABLE"
    assert result["savings"]["reason"] == "NO_FAULT_DAYS"


def test_without_enough_normal_history_nothing_is_claimed():
    result = run(*CORK, min_training_weeks=20)  # 8 weeks extracted

    assert result["model"]["status"] == "INSUFFICIENT_TRAINING_DATA"
    assert result["low_confidence"] is True
    assert result["recovery_outcome"] == "INSUFFICIENT_DATA"
    assert result["savings"]["status"] == "NOT_ESTIMABLE"
    assert result["savings"]["reason"] == "NO_VALID_BASELINE"


def test_a_baseline_failing_ashrae_still_answers_recovery_but_not_savings(monkeypatch):
    original = towt.fit

    def failing(training, *args):
        return dataclasses.replace(original(training, *args), cv_rmse=0.5)

    monkeypatch.setattr(verification.towt, "fit", failing)

    result = run(*CORK)

    assert result["low_confidence"] is True
    assert result["recovery_outcome"] == "RECOVERED"
    assert result["savings"]["status"] == "NOT_ESTIMABLE"
    assert result["savings"]["reason"] == "NO_VALID_BASELINE"


# --- Which days count --------------------------------------------------------------------------------------


def test_an_organisation_shutdown_weekday_counts_as_an_affected_day():
    data = extract_bytes("brightwater-oct-2026", "CRK-01", shutdown=("2026-10-12",))
    m, data = manifest(*CORK, data=data)

    result = verification.run(m, data, "test")

    assert [d["date"] for d in days(result, "REPORTING")] == [
        "2026-10-10",
        "2026-10-11",
        "2026-10-12",
        "2026-10-17",
        "2026-10-18",
    ]
    assert result["reporting"]["affected_days"] == 5


def test_the_day_of_resolution_belongs_to_neither_period():
    # Resolved on Sunday morning: that Sunday is half faulty, half fixed.
    result = run(*CORK[:3], "2026-10-04T11:00:00Z", "2026-10-05", "2026-10-25")

    assert [d["date"] for d in days(result, "FAULT")] == ["2026-10-03"]
    assert "2026-10-04" not in [d["date"] for d in result["days"]]
    assert days(result, "REPORTING")[0]["date"] == "2026-10-10"


# --- Reproducibility and the contract ---------------------------------------------------------------------


def test_results_are_reproducible_from_the_seed():
    m, data = manifest(*GALWAY)
    first = verification.run(m, data, "test")
    again = verification.run(m, data, "test")
    other = verification.run({**m, "parameters": {**m["parameters"], "seed": 7}}, data, "test")

    assert worker.encode(first) == worker.encode(again)
    assert first["seed"] == 42
    assert (other["savings"]["ci_low_kwh"], other["savings"]["ci_high_kwh"]) != (
        first["savings"]["ci_low_kwh"],
        first["savings"]["ci_high_kwh"],
    )


def test_the_worker_runs_verification_requests():
    m, data = manifest(*CORK)
    job = m["job_id"]
    store = _Store({f"jobs/{job}/manifest.json": json.dumps(m).encode(), "x": data})
    requests, results = _Queue(), _Queue()
    request = {"job_id": job, "kind": "VERIFICATION", "manifest_key": f"jobs/{job}/manifest.json"}
    message = Message(json.dumps(request), "r-1")

    assert worker.handle(message, store, requests, results, "test") is Outcome.COMPUTED
    stored = json.loads(store.objects[f"jobs/{job}/results.json"])
    assert stored["kind"] == "VERIFICATION" and stored["recovery_outcome"] == "RECOVERED"
    assert worker.handle(message, store, requests, results, "test") is Outcome.REUSED  # redelivery
    assert len(results.sent) == 2 and requests.deleted == ["r-1", "r-1"]


class _Store:
    def __init__(self, objects):
        self.objects = dict(objects)

    def get(self, key):
        return self.objects.get(key)

    def put(self, key, data, content_type):
        self.objects[key] = data


class _Queue:
    def __init__(self):
        self.sent, self.deleted = [], []

    def send(self, body):
        self.sent.append(body)

    def delete(self, receipt):
        self.deleted.append(receipt)

    def extend_visibility(self, receipt, seconds):
        pass


def test_the_interval_is_the_bootstrap_one_scaled_by_ci_scale_and_the_raw_one_is_kept():
    calibrated = run(*GALWAY)["savings"]
    raw = run(*GALWAY, ci_scale=1.0)["savings"]

    est = calibrated["avoided_kwh"]
    assert (
        raw["ci_low_kwh"] == raw["bootstrap_ci_low_kwh"]
        and raw["ci_high_kwh"] == raw["bootstrap_ci_high_kwh"]
    )
    assert calibrated["bootstrap_ci_low_kwh"] == raw["bootstrap_ci_low_kwh"]  # same seed, same bootstrap
    assert calibrated["ci_scale"] == 2.099
    assert calibrated["ci_low_kwh"] == pytest.approx(
        est - 2.099 * (est - calibrated["bootstrap_ci_low_kwh"]), abs=0.01
    )
    assert calibrated["ci_high_kwh"] == pytest.approx(
        est + 2.099 * (calibrated["bootstrap_ci_high_kwh"] - est), abs=0.01
    )


def test_only_estimated_savings_have_an_interval():
    savings = run(*CORK)["savings"]  # INDICATIVE
    assert savings["status"] == "INDICATIVE"
    assert savings["ci_low_kwh"] is savings["bootstrap_ci_low_kwh"] is savings["ci_scale"] is None
