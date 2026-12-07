"""End-to-end and discipline tests for ``evaluation.security`` and ``evaluation.security_report``."""

import dataclasses
import json

import pytest
from analytics import robust_towt
from simulator import BENCHMARK_WEATHER, benchmark
from simulator.weather import Weather

from evaluation import final, security, security_report
from evaluation.data import Benchmark

FAST_ROBUST = robust_towt.Config(huber_iterations=6, tukey_iterations=4, tol=1e-3)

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
]


@pytest.fixture(scope="module")
def bench_dir(tmp_path_factory):
    folder = tmp_path_factory.mktemp("sec-bench")
    spec = dataclasses.replace(benchmark.create(count=1), faults=FAULTS, planned=[], gaps=[])
    benchmark.generate(spec, Weather.load(BENCHMARK_WEATHER), folder, workers=1)
    Benchmark.load(folder)
    return folder


def test_security_suite_runs_end_to_end_and_renders_markdown_and_figures(bench_dir, tmp_path):
    res = security.run_suite(
        bench_dir,
        "dev",
        workers=2,
        codes=["BEN-01"],
        profiles=("TOWT", "ROBUST_TOWT_GUARDED"),
        robust_cfg=FAST_ROBUST,
        a1a_budgets=(0.25,),
        a1b_budgets=(0.85,),
        a2_budgets=(1.50,),
        c1_variants=("shave_0.90", "global_scale"),
        c2_deltas=(0.0, 0.20),
    )

    assert res["split"] == "dev" and res["buildings"] == 1
    assert set(res["clean"]) == {"baseline", "detection", "verification"}
    assert res["c1_verification_spoofing"]["global_scale"]["ROBUST_TOWT_GUARDED"]["guard_tpr"] == 1.0
    assert res["c1_verification_spoofing"]["global_scale"]["ROBUST_TOWT_GUARDED"]["effective_fvr"] == 0.0

    md = security.markdown(res)
    assert "M1 AI Security Benchmark" in md and "ROBUST_TOWT_GUARDED" in md

    artifacts = tmp_path / "artifacts"
    artifacts.mkdir()
    (artifacts / "security-dev.json").write_text(json.dumps(res), encoding="utf-8")
    figs = tmp_path / "figs"
    built = security_report.build(artifacts, figs, split="dev")
    assert len(built) == 4
    assert all((figs / name).exists() and (figs / name).stat().st_size > 1000 for name in built)


def test_security_test_refuses_to_overwrite_an_already_scored_test_split(bench_dir, tmp_path):
    (tmp_path / "security-test.json").write_text("{}\n", encoding="utf-8")
    with pytest.raises(final.AlreadyScoredError):
        security.run_test(bench_dir, tmp_path, workers=1)
