import dataclasses
import datetime as dt

import pytest
from simulator import BENCHMARK_WEATHER, benchmark
from simulator.weather import Weather

from evaluation import detect, score
from evaluation.data import Benchmark

# Base load rising 5 % a week from Monday 3 March, fixed after ten weeks.
CREEP = benchmark.Fault(
    id="BEN-01-F1",
    building="BEN-01",
    type="baseload_creep",
    start="2025-03-03T00:00",
    claimed_fix="2025-05-12T10:00",
    end="2025-05-12T10:00",
    true_recovery="RECOVERED",
    size=5.0,
)
PARAMETERS = {"creep_weeks": 4, "creep_min_rise": 0.15}


@pytest.fixture(scope="module")
def bench(tmp_path_factory) -> Benchmark:
    folder = tmp_path_factory.mktemp("bench")
    b = dataclasses.replace(benchmark.create(count=1), faults=[CREEP], planned=[], gaps=[])
    benchmark.generate(b, Weather.load(BENCHMARK_WEATHER), folder, workers=1)
    return Benchmark.load(folder)


@pytest.fixture(scope="module")
def walked(bench) -> detect.BuildingRun:
    return detect.walk(bench.building("BEN-01"), PARAMETERS, first=dt.date(2025, 2, 1), last=dt.date(2025, 6, 30))


def test_a_creep_is_found_on_a_sunday_during_the_creep(walked):
    creeps = [a for a in walked.alerts if a.type == score.CREEP]
    assert creeps
    assert all(a.last_day.weekday() == 6 for a in creeps)
    assert dt.date(2025, 3, 30) <= creeps[0].last_day <= dt.date(2025, 5, 11)


def test_the_weekend_detector_sees_the_higher_base_load_on_weekends_too(bench, walked):
    # At rel_threshold 0.1, a base load 10 % higher already flags weekends: one root cause, two case types.
    weekend = [a for a in walked.alerts if a.type == "NON_WORKING_DAY_HIGH_USAGE"]
    assert weekend and min(a.first_day for a in weekend) < min(
        a.first_day for a in walked.alerts if a.type == score.CREEP
    ) + dt.timedelta(days=28)
    assert score.score(bench, walked.alerts, "dev")["other_anomaly_alerts"] == len(weekend)


def test_creep_scoring_counts_the_event_and_one_case(bench, walked):
    s = score.score_creep(bench, walked.alerts, "dev")
    assert s["events"] == 1 and s["detected"] == 1
    assert s["cases"]["true"] >= 1 and s["cases"]["false"] == 0
    assert 0 < s["delay_days"]["median"] <= 70


def test_without_creep_parameters_there_are_no_creep_alerts(bench):
    run = detect.walk(bench.building("BEN-01"), first=dt.date(2025, 3, 1), last=dt.date(2025, 5, 31))
    assert not [a for a in run.alerts if a.type == score.CREEP]
