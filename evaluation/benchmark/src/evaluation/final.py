"""Phase 6f: the test split (October-December 2025), scored once with everything frozen (docs/analytics.md §5).

Nothing is chosen here. Every model, threshold and scale was fixed on the development split:

* production TOWT (separate non-working temperature terms) with the detection defaults (6b-2, 6e) and the
  verification defaults (6c), including ``ci_scale`` 2.099;
* the LightGBM challenger with its development settings: 5 leaves, 150 trees (``analytics.gbm.PARAMETERS``), the
  thresholds its own grid chose (0.1 / 15 kWh / 0 hours) and its own ``ci_scale`` 1.676 (6d).

ADR-0012's ship rule is decided here, on held-out weeks. The command refuses to run twice into the same folder:
results that are looked at and then re-run with changes are no longer a test.
"""

from __future__ import annotations

import datetime as dt
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

from analytics import gbm

from evaluation import baseline, calibrate, challenger, detect, score, verify
from evaluation.data import SPLITS, Benchmark, split_of

SPLIT = "test"
LIGHTGBM_THRESHOLDS = {"rel_threshold": 0.1, "abs_threshold_kwh": 15.0, "min_hours_above": 0}  # 6d, development
LIGHTGBM_CI_SCALE = 1.676  # 6d: LightGBM's own split-conformal scale on the development split
LEVEL = calibrate.LEVEL


class AlreadyScoredError(RuntimeError):
    """The test split has been scored into this folder already."""


def _walk(folder: Path, code: str, model: str, parameters: dict) -> list[detect.Alert]:
    bench = Benchmark.load(folder)
    return detect.walk(bench.building(code), parameters, model=model, location=bench.location(code)).alerts


def _coverage(rows: list[dict], low: str, high: str) -> dict:
    """Coverage and median relative width of an interval over the test split's eligible ESTIMATED cases."""
    in_split = [r for r in rows if split_of(dt.date.fromisoformat(r["resolved_on"])) == SPLIT]
    cases = calibrate.eligible(in_split, str(SPLITS[SPLIT][1]))
    if not cases:
        return {"n": 0, "coverage": None, "median_rel_width": None}
    inside = [r[low] <= r["true_avoided_kwh"] <= r[high] for r in cases]
    widths = sorted((r[high] - r[low]) / r["avoided_kwh"] for r in cases)
    return {
        "n": len(cases),
        "coverage": round(sum(inside) / len(cases), 3),
        "median_rel_width": round(widths[len(widths) // 2], 3),
    }


def run(folder: Path, out: Path, workers: int | None = None) -> dict:
    if (out / "test.json").exists():
        raise AlreadyScoredError(f"{out / 'test.json'} exists: the test split is scored once")
    bench = Benchmark.load(folder)
    codes = bench.codes
    result: dict = {
        "split": SPLIT,
        "frozen": {
            "towt_detection": detect.DEFAULTS,
            "verification": verify.PARAMETERS,
            "gbm": gbm.PARAMETERS,
            "gbm_thresholds": LIGHTGBM_THRESHOLDS,
            "gbm_ci_scale": LIGHTGBM_CI_SCALE,
        },
    }
    with ProcessPoolExecutor(max_workers=workers) as pool:
        n = len(codes)
        towt_errors = list(pool.map(challenger._error, [folder] * n, codes, [SPLIT] * n, [None] * n))
        gbm_errors = list(pool.map(challenger._error, [folder] * n, codes, [SPLIT] * n, [gbm.PARAMETERS] * n))
        result["baseline"] = {"TOWT": baseline.summary(towt_errors), "LIGHTGBM": baseline.summary(gbm_errors)}
        result["baseline_per_building"] = {"TOWT": towt_errors, "LIGHTGBM": gbm_errors}
        alerts = {
            "TOWT": [a for f in pool.map(_walk, [folder] * n, codes, ["TOWT"] * n, [{}] * n) for a in f],
            "LIGHTGBM": [
                a for f in pool.map(_walk, [folder] * n, codes, ["LIGHTGBM"] * n, [LIGHTGBM_THRESHOLDS] * n) for a in f
            ],
        }
    result["detection"] = {m: score.score(bench, a, SPLIT) for m, a in alerts.items()}
    result["creep"] = score.score_creep(bench, alerts["TOWT"], SPLIT)
    result["alerts"] = {m: [a.as_dict() for a in a_list] for m, a_list in alerts.items()}
    rows = {
        "TOWT": verify.run(folder, SPLIT, workers, models={"separate_non_working": True})["models"][
            "separate_non_working"
        ]["verifications"],
        "LIGHTGBM": challenger._verifications(folder, SPLIT, "LIGHTGBM", workers),
    }
    # LightGBM ran with production's ci_scale; apply its own development scale to its raw interval.
    for r in rows["LIGHTGBM"]:
        if r["bootstrap_ci_low_kwh"] is not None:
            r["ci_low_kwh"], r["ci_high_kwh"] = calibrate.interval(r, LIGHTGBM_CI_SCALE)
    result["verification"] = {
        m: {
            "summary": verify.summarise(r, SPLIT),
            "calibrated": _coverage(r, "ci_low_kwh", "ci_high_kwh"),
            "bootstrap": _coverage(r, "bootstrap_ci_low_kwh", "bootstrap_ci_high_kwh"),
            "verifications": r,
        }
        for m, r in rows.items()
    }
    result["ship_rule"] = challenger.ship_rule(
        {
            "baseline": result["baseline"],
            "detection_selected": {
                m: {
                    "misses_per_building_year": d["misses_per_building_year"],
                    "false_cases_per_building_year": round(d["cases"]["false"] / d["building_years"], 3),
                }
                for m, d in result["detection"].items()
            },
            "verification": {
                m: {
                    "summary": v["summary"],
                    "calibration": {
                        "held_out_by_group": {"all": {"calibrated": {"coverage": v["calibrated"]["coverage"]}}}
                    },
                }
                for m, v in result["verification"].items()
            },
        }
    )
    return result


def markdown(r: dict) -> str:
    b, d, v, c, s = r["baseline"], r["detection"], r["verification"], r["creep"], r["ship_rule"]
    models = ("TOWT", "LIGHTGBM")

    def pct(x) -> str:
        return "—" if x is None else f"{x:.1%}"

    def row(label: str, value) -> str:
        return f"| {label} | " + " | ".join(str(value(m)) for m in models) + " |"

    def interval(m: str, kind: str) -> str:
        i = v[m][kind]
        return f"{i['n']} cases, {i['coverage']} ({pct(i['median_rel_width'])} wide)"

    def false_cases(m: str) -> str:
        n = d[m]["cases"]["false"]
        return f"{n} ({round(n / d[m]['building_years'], 3)})"

    lines = [
        f"## Test split, scored once ({d['TOWT']['building_years']} building-years)",
        "",
        "| | TOWT (production) | LightGBM (challenger) |",
        "|---|---|---|",
        row(
            "Baseline CV(RMSE) median / P90",
            lambda m: f"{pct(b[m]['cv_rmse']['median'])} / {pct(b[m]['cv_rmse']['p90'])}",
        ),
        row("Buildings passing ASHRAE out of sample", lambda m: f"{b[m]['share_passing_ashrae']:.0%}"),
        row("Weekend events: detected / missed", lambda m: f"{d[m]['detected']} / {d[m]['misses']}"),
        row(
            "Recall (HVAC / lighting)",
            lambda m: (
                f"{d[m]['recall']} ({d[m]['recall_by_type']['hvac_weekend_schedule']['recall']}"
                f" / {d[m]['recall_by_type']['lighting_left_on']['recall']})"
            ),
        ),
        row("Misses per building-year", lambda m: d[m]["misses_per_building_year"]),
        row("False cases (per building-year)", false_cases),
        row("Case precision", lambda m: d[m]["case_precision"]),
        row("Delay, median / P90 (days)", lambda m: f"{d[m]['delay_days']['median']} / {d[m]['delay_days']['p90']}"),
        row("Alerts bridging a day that couldn't be judged", lambda m: d[m]["alerts_bridging_unjudged_days"]),
        row("Verifications", lambda m: v[m]["summary"]["verifications"]),
        row("Recovery exactly right", lambda m: v[m]["summary"]["exact"]),
        row("Closed although the fault is still there", lambda m: v[m]["summary"]["false_verified"]),
        row("Recovered but reopened", lambda m: v[m]["summary"]["recovered_but_reopened"]),
        row("ESTIMATED median abs error", lambda m: pct(v[m]["summary"]["estimated"]["median_abs_error"])),
        row(f"Calibrated {LEVEL:.0%} interval: coverage (width)", lambda m: interval(m, "calibrated")),
        row("Raw bootstrap interval: coverage (width)", lambda m: interval(m, "bootstrap")),
        "",
        f"Creep (production): {c['detected']}/{c['events']} detected; cases true / other / false "
        f"{c['cases']['true']} / {c['cases']['other']} / {c['cases']['false']}; median delay "
        f"{c['delay_days']['median']} days.",
        "",
        f"**Ship rule (ADR-0012), held-out weeks:** CV(RMSE) {s['cv_rmse_improvement']:+.1%} (needs ≥ +10 %); "
        f"detection switches to LightGBM: **{s['detection_would_switch']}**; "
        f"verification: **{s['verification_would_switch']}**.",
        "",
    ]
    return "\n".join(lines)
