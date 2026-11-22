import dataclasses
import datetime as dt
from pathlib import Path

import pytest
from analytics import extract
from simulator import BENCHMARK_WEATHER, benchmark
from simulator.weather import Weather

from evaluation import detect, score
from evaluation.data import Benchmark, split_of

# One building, one HVAC weekend fault over two weekends (8-9 March, and 15-17 March with St Patrick's Day),
# fixed Tuesday 18 March.
FAULT = benchmark.Fault(
    id="BEN-01-F1",
    building="BEN-01",
    type="hvac_weekend_schedule",
    start="2025-03-07T18:00",
    claimed_fix="2025-03-18T10:00",
    end="2025-03-18T10:00",
    true_recovery="RECOVERED",
    size=0.0,
)


@pytest.fixture(scope="module")
def bench(tmp_path_factory) -> Benchmark:
    folder = tmp_path_factory.mktemp("bench")
    b = dataclasses.replace(benchmark.create(count=1), faults=[FAULT], planned=[], gaps=[])
    benchmark.generate(b, Weather.load(BENCHMARK_WEATHER), folder, workers=1)
    return Benchmark.load(folder)


@pytest.fixture(scope="module")
def walked(bench) -> detect.BuildingRun:
    return detect.walk(bench.building("BEN-01"), first=dt.date(2025, 2, 1), last=dt.date(2025, 4, 30))


def test_a_job_extract_satisfies_the_contract_and_marks_excluded_days(bench):
    b = bench.building("BEN-01")
    data = b.extract(dt.date(2025, 1, 6), dt.date(2025, 3, 9), {dt.date(2025, 3, 8)})

    frame = extract.read(data)

    assert frame["local_date"].min() == dt.date(2025, 1, 6) and frame["local_date"].max() == dt.date(2025, 3, 9)
    assert set(frame.loc[frame["excluded"], "local_date"]) == {dt.date(2025, 3, 8)}


def test_a_run_of_non_working_days_extends_back_over_the_bank_holiday_weekend(bench):
    b = bench.building("BEN-01")
    assert detect.run_start(b, dt.date(2025, 5, 5)) == dt.date(2025, 5, 3)  # May bank holiday Monday
    assert detect.run_start(b, dt.date(2025, 5, 10)) == dt.date(2025, 5, 10)
    assert detect.run_start(b, dt.date(2025, 12, 31)) == dt.date(2025, 12, 25)  # Christmas and the shutdown


def test_the_fault_is_one_alert_per_weekend_raised_the_morning_after_sunday(walked):
    found = [(a.first_day, a.last_day, a.raised_on) for a in walked.alerts]

    assert (dt.date(2025, 3, 8), dt.date(2025, 3, 9), dt.date(2025, 3, 10)) in found
    # Monday is a bank holiday: Sunday's job raises the alert on Monday morning, Monday's extends it.
    assert (dt.date(2025, 3, 15), dt.date(2025, 3, 17), dt.date(2025, 3, 17)) in found


def test_scoring_one_detected_fault_two_days_after_it_started(bench, walked):
    result = score.score(bench, walked.alerts, "dev")

    assert result["events"] == 1 and result["detected"] == 1 and result["misses"] == 0
    assert result["delay_days"]["median"] == 2  # first affected Saturday to Monday morning
    assert result["cases"]["true"] == 1  # two faulty weekends, one case


def test_consecutive_false_alarms_are_one_false_case_and_a_fault_without_alert_is_a_miss(bench):
    def alert(first: str, last: str) -> detect.Alert:
        day = dt.date.fromisoformat(last)
        return detect.Alert("BEN-01", dt.date.fromisoformat(first), day, day + dt.timedelta(days=1), 100.0, 1.0)

    alerts = [alert("2025-06-07", "2025-06-08"), alert("2025-06-14", "2025-06-15"), alert("2025-08-02", "2025-08-04")]

    result = score.score(bench, alerts, "dev")

    assert result["misses"] == 1 and result["missed"][0]["fault"] == "BEN-01-F1"
    assert result["false_alarms"] == 3
    assert result["cases"]["false"] == 2  # June's two weekends are one case; August's bank holiday weekend another
    assert result["precision"] == 0.0


def test_events_are_the_non_working_days_the_fault_changed(bench):
    (event,) = score.events(bench)

    assert event.days == {dt.date(2025, 3, d) for d in (8, 9, 15, 16, 17)}
    assert event.rel_size > 1  # the weekday HVAC profile more than doubles a weekend day
    assert split_of(event.first_day) == "dev"


def test_test_split_is_october_to_december():
    assert split_of(dt.date(2025, 9, 30)) == "dev"
    assert split_of(dt.date(2025, 10, 1)) == "test"
    assert split_of(dt.date(2024, 12, 31)) is None


def test_the_benchmark_folder_has_one_extract_per_building(bench):
    assert [p.name for p in sorted(Path(bench.folder, "extracts").iterdir())] == ["BEN-01.csv.gz"]


def test_the_training_window_reaches_back_past_excluded_weekends_like_core_api(bench):
    b = bench.building("BEN-01")
    start = dt.date(2025, 6, 7)
    assert detect.training_window(b, start, set()) == (dt.date(2025, 4, 12), dt.date(2025, 6, 6))
    every_weekend = {d for d in b.dates if dt.date(2025, 4, 12) <= d < start and b.non_working(d)}
    assert detect.training_window(b, start, every_weekend) == (dt.date(2025, 3, 29), dt.date(2025, 6, 6))
