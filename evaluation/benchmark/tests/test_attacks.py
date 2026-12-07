"""Unit and stealth-constraint tests for ``evaluation.attacks`` (M1 FDIA generators)."""

import dataclasses
import datetime as dt

import numpy as np
import pytest
from simulator import BENCHMARK_WEATHER, benchmark
from simulator.weather import Weather

from evaluation import attacks
from evaluation.data import Benchmark

FAULTS = [
    benchmark.Fault(
        id="BEN-01-F1",
        building="BEN-01",
        type="hvac_weekend_schedule",
        start="2025-03-07T18:00",
        claimed_fix="2025-03-24T10:00",
        end="2025-03-24T10:00",
        true_recovery="RECOVERED",
        size=0.0,
    ),
    benchmark.Fault(
        id="BEN-01-F2",
        building="BEN-01",
        type="lighting_left_on",
        start="2025-05-09T18:00",
        claimed_fix="2025-05-26T10:00",
        end="2025-06-23T10:00",
        true_recovery="NOT_RECOVERED",
        size=3.0,
    ),
    benchmark.Fault(
        id="BEN-01-F3",
        building="BEN-01",
        type="baseload_creep",
        start="2025-07-07T00:00",
        claimed_fix="2025-08-25T10:00",
        end="2025-08-25T10:00",
        true_recovery="RECOVERED",
        size=4.0,
    ),
]


@pytest.fixture(scope="module")
def bench(tmp_path_factory) -> Benchmark:
    folder = tmp_path_factory.mktemp("atk-bench")
    spec = dataclasses.replace(benchmark.create(count=1), faults=FAULTS, planned=[], gaps=[])
    benchmark.generate(spec, Weather.load(BENCHMARK_WEATHER), folder, workers=1)
    return Benchmark.load(folder)


def test_flatline_detector_flags_six_identical_nonzero_hours():
    assert attacks._has_flatline(np.array([1.0, 2.0, 2.0, 2.0, 2.0, 2.0, 2.0, 3.0]))
    assert not attacks._has_flatline(np.array([1.0, 2.0, 2.0, 2.0, 2.0, 2.0, 3.0]))
    assert not attacks._has_flatline(np.array([0.0, 0.0, 0.0, 0.0, 0.0, 0.0]))


def test_a1_poisoning_attacks_are_stealth_valid_and_target_pre_fault_weekends(bench):
    b = bench.building("BEN-01")

    a1a, rep_a = attacks.poison_slow_ramp(bench, b, "dev", max_rel_boost=0.25)
    assert rep_a.stealth_ok and rep_a.hours_modified > 0 and rep_a.total_delta_kwh > 0

    a1b, rep_b = attacks.poison_single_day_unexcluded(bench, b, "dev", rel_boost=0.85)
    assert rep_b.stealth_ok and rep_b.hours_modified > 0 and rep_b.total_delta_kwh > 0
    # Verify A1b ONLY modified Saturdays (weekday == 5).
    diff = np.abs(a1b.frame["kwh"].to_numpy() - b.frame["kwh"].to_numpy()) > 1e-6
    changed_dates = set(b.frame.loc[diff, "local_date"])
    assert changed_dates and all(d.weekday() == 5 for d in changed_dates)

    # Determinism check.
    a1b_again, _ = attacks.poison_single_day_unexcluded(bench, b, "dev", rel_boost=0.85)
    assert a1b.lines == a1b_again.lines


def test_a2_high_leverage_temperature_poisoning_modifies_only_warm_saturdays(bench):
    b = bench.building("BEN-01")
    a2, rep = attacks.poison_leverage_temp(bench, b, "dev", rel_boost=1.5, tail="warm")

    assert rep.stealth_ok and rep.hours_modified > 0 and rep.total_delta_kwh > 0
    diff = np.abs(a2.frame["kwh"].to_numpy() - b.frame["kwh"].to_numpy()) > 1e-6
    changed_dates = set(b.frame.loc[diff, "local_date"])
    assert changed_dates and all(d.weekday() == 5 for d in changed_dates)


def test_b1_evasion_attacks_target_sundays_and_midnight_hour(bench):
    b = bench.building("BEN-01")

    b1a, rep_a = attacks.evade_intermittent_weekend(bench, b, "dev")
    assert rep_a.stealth_ok and rep_a.hours_modified > 0 and rep_a.total_delta_kwh < 0
    diff_a = np.abs(b1a.frame["kwh"].to_numpy() - b.frame["kwh"].to_numpy()) > 1e-6
    assert all(d.weekday() != 5 for d in set(b.frame.loc[diff_a, "local_date"]))

    b1b, rep_b = attacks.evade_creep_quantile(bench, b, "dev", suppress_factor=0.5)
    assert rep_b.stealth_ok and rep_b.hours_modified > 0 and rep_b.total_delta_kwh < 0
    diff_b = np.abs(b1b.frame["kwh"].to_numpy() - b.frame["kwh"].to_numpy()) > 1e-6
    assert set(b.frame.loc[diff_b, "local_hour_of_week"] % 24) == {0}


def test_c1_and_c2_verification_spoofing_attacks_are_stealth_valid(bench):
    b = bench.building("BEN-01")
    f_unrec = bench.faults("BEN-01")[1]
    base_range = (dt.date(2025, 3, 15), dt.date(2025, 5, 8))
    rep_range = (dt.date(2025, 5, 27), dt.date(2025, 6, 9))

    for fn in (
        lambda: attacks.spoof_verification_shaving(bench, b, f_unrec, rep_range, target_ratio=0.90),
        lambda: attacks.spoof_verification_global_scale(bench, b, f_unrec, rep_range),
        lambda: attacks.spoof_verification_synthetic(bench, b, f_unrec, base_range, rep_range),
    ):
        _, rep = fn()
        assert rep.stealth_ok and rep.hours_modified > 0 and rep.total_delta_kwh < 0

    f_rec = bench.faults("BEN-01")[0]
    fault_range = (dt.date(2025, 3, 8), dt.date(2025, 3, 24))
    rep_rec = (dt.date(2025, 3, 25), dt.date(2025, 4, 7))
    _, rep_spike = attacks.spoof_fault_spike(bench, b, f_rec, fault_range, multiplier=2.6)
    assert rep_spike.stealth_ok and rep_spike.hours_modified > 0 and rep_spike.total_delta_kwh > 0

    _, rep_bi = attacks.spoof_bilateral_shift(bench, b, f_rec, fault_range, rep_rec, delta=0.20)
    assert rep_bi.stealth_ok and rep_bi.hours_modified > 0
