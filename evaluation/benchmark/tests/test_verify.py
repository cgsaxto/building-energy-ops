import dataclasses
import datetime as dt

import pytest
from simulator import BENCHMARK_WEATHER, benchmark
from simulator.weather import Weather

from evaluation import verify
from evaluation.data import Benchmark


@pytest.fixture(scope="module")
def bench(tmp_path_factory) -> Benchmark:
    folder = tmp_path_factory.mktemp("bench")
    benchmark.generate(
        dataclasses.replace(benchmark.create(count=1), gaps=[]), Weather.load(BENCHMARK_WEATHER), folder, workers=1
    )
    return Benchmark.load(folder)


def test_the_reporting_period_is_core_apis(bench):
    b = bench.building("BEN-01")
    # Fixed on Thursday 8 May 2025: 14 days from Friday hold two weekends, 4 non-working days.
    assert verify.reporting_period(b, dt.date(2025, 5, 8)) == (dt.date(2025, 5, 9), dt.date(2025, 5, 22))


def row(true: str, found: str, resolved="2025-05-08", reporting_to="2025-05-22", **savings) -> dict:
    base = {
        "true_recovery": true,
        "recovery": found,
        "resolved_on": resolved,
        "reporting_to": reporting_to,
        "savings": "NOT_ESTIMABLE",
        "savings_reason": "FAULT_NOT_RECOVERED",
        "avoided_kwh": None,
        "ci_low_kwh": None,
        "ci_high_kwh": None,
        "true_avoided_kwh": None,
        "bootstrap_ci_low_kwh": None,
        "bootstrap_ci_high_kwh": None,
    }
    return {**base, **savings}


def test_a_case_closed_while_the_fault_is_still_there_is_counted_and_reporting_beyond_the_split_left_out():
    rows = [
        row(
            "RECOVERED",
            "RECOVERED",
            savings="ESTIMATED",
            savings_reason=None,
            avoided_kwh=100.0,
            ci_low_kwh=90.0,
            ci_high_kwh=110.0,
            true_avoided_kwh=105.0,
            bootstrap_ci_low_kwh=97.0,
            bootstrap_ci_high_kwh=103.0,
        ),
        row("PARTIALLY_RECOVERED", "RECOVERED"),
        row("RECOVERED", "PARTIALLY_RECOVERED"),
        row("RECOVERED", "RECOVERED", resolved="2025-09-25", reporting_to="2025-10-08"),  # reads test weeks
    ]

    s = verify.summarise(rows, "dev")

    assert s["verifications"] == 3 and s["outside_split"] == 1
    assert s["false_verified"] == 1 and s["recovered_but_reopened"] == 1
    assert s["estimated"]["n"] == 1 and s["estimated"]["ci_coverage"] == 1.0
    assert s["estimated"]["bootstrap_ci_coverage"] == 0.0  # 105 is outside the raw 97-103
    assert s["estimated"]["ci_median_rel_width"] == 0.2
    assert s["estimated"]["median_bias"] == pytest.approx(-0.048, abs=1e-3)
