"""Phase 6d: the LightGBM challenger against the production TOWT, on the development split (ADR-0012).

Two stages, both on the development split only:

1. ``hyperparameters``: LightGBM's settings, chosen by out-of-sample baseline error (each week predicted by a model
   trained on the 8 weeks before it, event-free days only, as ``baseline.building_error``): lowest median CV(RMSE)
   across buildings; ties to the smaller model. The winner is written into ``analytics.gbm.PARAMETERS``.
2. ``compare``: the challenger, with those settings, against the production TOWT (separate non-working terms):
   * baseline error, the ship rule's first test;
   * detection, with the challenger's own thresholds tuned by the 6b-2 rule (``tune.select``) on a smaller grid,
     so it isn't judged at thresholds tuned for TOWT;
   * verification of the same cases, with the challenger's own split-conformal scale (``calibrate``).

ADR-0012's ship rule is decided on held-out weeks: the test split, once, in 6f. Here it is only checked
provisionally, to see whether the challenger is worth carrying into 6f.
"""

from __future__ import annotations

import itertools
import statistics
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

import numpy as np
from analytics import features, gbm

from evaluation import baseline, calibrate, detect, score, tune, verify
from evaluation.data import Benchmark

# The first grid (7-31 leaves, 150-600 trees) put its best on its smallest corner: extended downwards.
HYPERPARAMETERS = {
    "num_leaves": (3, 5, 7, 15, 31),
    "n_estimators": (50, 100, 150, 300, 600),
}
THRESHOLDS = {
    "rel_threshold": (0.1, 0.15, 0.2, 0.3),
    "abs_threshold_kwh": (15.0,),
    "min_hours_above": (0, 1),
}


def _error(folder: Path, code: str, split: str, parameters: dict | None) -> dict:
    """Out-of-sample baseline error of one building: TOWT (production) if ``parameters`` is None, else LightGBM."""
    from analytics import towt

    bench = Benchmark.load(folder)
    b = bench.building(code)
    if parameters is None:
        return baseline.building_error(bench, b, split, fit=lambda t: towt.fit(t, separate_non_working=True))
    table = features.table(b.frame, *bench.location(code))
    return baseline.building_error(
        bench,
        b,
        split,
        fit=lambda t: gbm.fit(table.loc[t.index], t["kwh"], parameters),
        predict=lambda m, rows: gbm.predict(m, table.loc[rows.index]),
    )


def hyperparameters(folder: Path, split: str = "dev", workers: int | None = None) -> dict:
    bench = Benchmark.load(folder)
    codes = bench.codes
    candidates = [dict(zip(HYPERPARAMETERS, v, strict=True)) for v in itertools.product(*HYPERPARAMETERS.values())]
    rows = []
    with ProcessPoolExecutor(max_workers=workers) as pool:
        towt_errors = list(pool.map(_error, [folder] * len(codes), codes, [split] * len(codes), [None] * len(codes)))
        for c in candidates:
            p = {**gbm.PARAMETERS, **c}
            errors = list(pool.map(_error, [folder] * len(codes), codes, [split] * len(codes), [p] * len(codes)))
            rows.append({"parameters": p, **baseline.summary(errors)})
    best = min(
        rows, key=lambda r: (r["cv_rmse"]["median"], r["parameters"]["num_leaves"] * r["parameters"]["n_estimators"])
    )
    return {"split": split, "towt": baseline.summary(towt_errors), "candidates": rows, "selected": best["parameters"]}


def _walk(folder: Path, code: str, parameters: dict, model: str) -> list[detect.Alert]:
    bench = Benchmark.load(folder)
    return detect.walk(bench.building(code), parameters, model=model, location=bench.location(code)).alerts


def compare(folder: Path, split: str = "dev", workers: int | None = None) -> dict:
    bench = Benchmark.load(folder)
    codes = bench.codes
    combos = [dict(zip(THRESHOLDS, v, strict=True)) for v in itertools.product(*THRESHOLDS.values())]
    out: dict = {"split": split, "gbm_parameters": gbm.PARAMETERS}
    with ProcessPoolExecutor(max_workers=workers) as pool:
        # 1. Baseline error.
        errors = {
            "TOWT": list(pool.map(_error, [folder] * len(codes), codes, [split] * len(codes), [None] * len(codes))),
            "LIGHTGBM": list(
                pool.map(_error, [folder] * len(codes), codes, [split] * len(codes), [gbm.PARAMETERS] * len(codes))
            ),
        }
        out["baseline"] = {m: baseline.summary(e) for m, e in errors.items()}
        out["baseline_per_building"] = {m: {e["building"]: e["cv_rmse"] for e in rows} for m, rows in errors.items()}
        # 2. Detection: TOWT at its production thresholds, LightGBM over its own grid.
        detection_rows = []
        for model, grid in (("TOWT", [{}]), ("LIGHTGBM", combos)):
            for c in grid:
                found = pool.map(_walk, [folder] * len(codes), codes, [c] * len(codes), [model] * len(codes))
                d = score.score(bench, [a for alerts in found for a in alerts], split)
                detection_rows.append(
                    {
                        "model": model,
                        "parameters": {**detect.DEFAULTS, **c},
                        "recall": d["recall"],
                        "recall_lighting": d["recall_by_type"]["lighting_left_on"]["recall"],
                        "false_cases": d["cases"]["false"],
                        "false_cases_per_building_year": round(d["cases"]["false"] / d["building_years"], 3),
                        "misses_per_building_year": d["misses_per_building_year"],
                        "false_alarms_per_building_year": d["false_alarms_per_building_year"],
                        "f1": d["f1"],
                    }
                )
        out["detection"] = detection_rows
        gbm_rows = [r for r in detection_rows if r["model"] == "LIGHTGBM"]
        out["detection_selected"] = {
            "TOWT": next(r for r in detection_rows if r["model"] == "TOWT"),
            "LIGHTGBM": tune.select([{**r, "model": "shared"} for r in gbm_rows]),  # the rule, without the model tie
        }
        if out["detection_selected"]["LIGHTGBM"]:
            out["detection_selected"]["LIGHTGBM"]["model"] = "LIGHTGBM"
    # 3. Verification of the same cases, each baseline with its own calibration.
    out["verification"] = {}
    for model in ("TOWT", "LIGHTGBM"):
        rows = _verifications(folder, split, model, workers)
        out["verification"][model] = {
            "summary": verify.summarise(rows, split),
            "calibration": calibrate.calibrate(rows),
        }
    out["ship_rule_on_dev"] = ship_rule(out)
    return out


def _verifications(folder: Path, split: str, model: str, workers: int | None) -> list[dict]:
    bench = Benchmark.load(folder)
    codes = bench.codes
    with ProcessPoolExecutor(max_workers=workers) as pool:
        found = pool.map(
            verify._worker, [folder] * len(codes), codes, [True] * len(codes), [None] * len(codes), [model] * len(codes)
        )
        return [r for building in found for r in building]


def ship_rule(out: dict) -> dict:
    """ADR-0012, provisionally on the development split: detection switches only with CV(RMSE) ≥ 10 % better
    (relative) and no more misses or false alarms per building-year; verification also needs a smaller savings
    error with coverage near 90 %."""
    towt_cv = out["baseline"]["TOWT"]["cv_rmse"]["median"]
    gbm_cv = out["baseline"]["LIGHTGBM"]["cv_rmse"]["median"]
    improvement = (towt_cv - gbm_cv) / towt_cv
    t, g = out["detection_selected"]["TOWT"], out["detection_selected"]["LIGHTGBM"]
    detection_ok = bool(
        g
        and improvement >= 0.10
        and g["misses_per_building_year"] <= t["misses_per_building_year"]
        and g["false_cases_per_building_year"] <= t["false_cases_per_building_year"]
    )
    tv, gv = (out["verification"][m] for m in ("TOWT", "LIGHTGBM"))
    t_err, g_err = tv["summary"]["estimated"]["median_abs_error"], gv["summary"]["estimated"]["median_abs_error"]
    g_cov = gv["calibration"]["held_out_by_group"]["all"]["calibrated"]["coverage"]
    verification_ok = bool(
        detection_ok
        and g_err is not None
        and t_err is not None
        and g_err < t_err
        and g_cov is not None
        and abs(g_cov - 0.9) <= 0.05
    )
    return {
        "cv_rmse_improvement": round(improvement, 3),
        "detection_would_switch": detection_ok,
        "verification_would_switch": verification_ok,
    }


def per_building_wins(out: dict) -> dict:
    t, g = out["baseline_per_building"]["TOWT"], out["baseline_per_building"]["LIGHTGBM"]
    diffs = [t[b] - g[b] for b in t]
    return {
        "gbm_better": sum(d > 0 for d in diffs),
        "towt_better": sum(d < 0 for d in diffs),
        "median_difference": round(float(statistics.median(diffs)), 4),
        "max_gbm_worse": round(float(-min(diffs)), 4),
        "buildings": len(diffs),
        "mean_towt": round(float(np.mean(list(t.values()))), 4),
    }


def markdown_hyperparameters(h: dict) -> str:
    lines = [
        f"## LightGBM hyperparameters on `{h['split']}` (out-of-sample baseline error)",
        "",
        f"TOWT (production): CV(RMSE) median {h['towt']['cv_rmse']['median']:.1%}, "
        f"P90 {h['towt']['cv_rmse']['p90']:.1%}.",
        "",
        "| num_leaves | n_estimators | CV(RMSE) median | P90 | abs(NMBE) median | Passing ASHRAE |",
        "|---|---|---|---|---|---|",
    ]
    for r in h["candidates"]:
        p = r["parameters"]
        mark = " **✓**" if p == h["selected"] else ""
        lines.append(
            f"| {p['num_leaves']}{mark} | {p['n_estimators']} | {r['cv_rmse']['median']:.1%} | "
            f"{r['cv_rmse']['p90']:.1%} "
            f"| {r['abs_nmbe']['median']:.1%} | {r['share_passing_ashrae']:.0%} |"
        )
    return "\n".join(lines) + "\n"


def markdown(c: dict) -> str:
    b, w = c["baseline"], per_building_wins(c)
    t, g = c["detection_selected"]["TOWT"], c["detection_selected"]["LIGHTGBM"]
    lines = [
        f"## LightGBM challenger vs TOWT on `{c['split']}` (provisional: the ship rule is decided on test, 6f)",
        "",
        f"LightGBM settings: `{c['gbm_parameters']}`.",
        "",
        "| Baseline, out of sample | TOWT | LightGBM |",
        "|---|---|---|",
        f"| CV(RMSE) median / P90 | {b['TOWT']['cv_rmse']['median']:.1%} / {b['TOWT']['cv_rmse']['p90']:.1%} | "
        f"{b['LIGHTGBM']['cv_rmse']['median']:.1%} / {b['LIGHTGBM']['cv_rmse']['p90']:.1%} |",
        f"| abs(NMBE) median | {b['TOWT']['abs_nmbe']['median']:.1%} | {b['LIGHTGBM']['abs_nmbe']['median']:.1%} |",
        f"| Buildings where it is better | {w['towt_better']} | {w['gbm_better']} |",
        "",
        "| Detection (each with its own thresholds) | TOWT | LightGBM |",
        "|---|---|---|",
    ]
    if g:
        gp = g["parameters"]
        lines += [
            f"| Thresholds (rel / abs / min hours) | 0.1 / 15 / 0 | {gp['rel_threshold']} / "
            f"{gp['abs_threshold_kwh']:g} / "
            f"{gp['min_hours_above']} |",
            f"| Event recall (lighting) | {t['recall']} ({t['recall_lighting']}) | {g['recall']} "
            f"({g['recall_lighting']}) |",
            f"| Misses per building-year | {t['misses_per_building_year']} | {g['misses_per_building_year']} |",
            f"| False cases (per building-year) | {t['false_cases']} ({t['false_cases_per_building_year']}) | "
            f"{g['false_cases']} ({g['false_cases_per_building_year']}) |",
        ]
    else:
        lines.append("| LightGBM: no threshold combination within the false-alarm budget | | |")
    lines += [
        "",
        "LightGBM detection grid:",
        "",
        "| rel | min h | Recall | Lighting | False cases (/b-yr) | F1 |",
        "|---|---|---|---|---|---|",
    ]
    for r in c["detection"]:
        if r["model"] == "LIGHTGBM":
            p = r["parameters"]
            lines.append(
                f"| {p['rel_threshold']} | {p['min_hours_above']} | {r['recall']} | {r['recall_lighting']} | "
                f"{r['false_cases']} ({r['false_cases_per_building_year']}) | {r['f1']} |"
            )
    lines += ["", "| Verification (same cases) | TOWT | LightGBM |", "|---|---|---|"]
    tv, gv = c["verification"]["TOWT"], c["verification"]["LIGHTGBM"]
    for label, key in (
        ("Recovery exactly right", "exact"),
        ("Closed although the fault is still there", "false_verified"),
        ("Recovered but reopened", "recovered_but_reopened"),
    ):
        lines.append(f"| {label} | {tv['summary'][key]} | {gv['summary'][key]} |")
    te, ge = tv["summary"]["estimated"], gv["summary"]["estimated"]
    lines.append(
        f"| ESTIMATED: n, median abs error | {te['n']}, {te['median_abs_error']} | {ge['n']}, "
        f"{ge['median_abs_error']} |"
    )
    tc, gc = (v["calibration"]["held_out_by_group"]["all"] for v in (tv, gv))
    lines.append(
        f"| ESTIMATED: raw coverage (width) | {tc['raw']['coverage']} ({tc['raw']['median_rel_width']}) | "
        f"{gc['raw']['coverage']} ({gc['raw']['median_rel_width']}) |"
    )
    lines.append(
        f"| ESTIMATED: own calibration, held out (width) | {tc['calibrated']['coverage']} "
        f"({tc['calibrated']['median_rel_width']}) | {gc['calibrated']['coverage']} "
        f"({gc['calibrated']['median_rel_width']}) |"
    )
    lines.append(f"| ESTIMATED: own `ci_scale` | {tv['calibration']['ci_scale']} | {gv['calibration']['ci_scale']} |")
    s = c["ship_rule_on_dev"]
    lines += [
        "",
        f"Ship rule on the development split (provisional): CV(RMSE) {s['cv_rmse_improvement']:+.1%} "
        f"(needs ≥ +10 %); detection would switch: **{s['detection_would_switch']}**; verification would switch: "
        f"**{s['verification_would_switch']}**.",
        "",
    ]
    return "\n".join(lines)
