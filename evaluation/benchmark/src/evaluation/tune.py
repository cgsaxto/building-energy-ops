"""Phase 6b-2: detector thresholds and the TOWT variant, chosen on the development split only.

Both models (shared unoccupied temperature terms, and separate ones for non-working days) run the whole threshold
grid. Every combination re-runs detection chronologically from scratch, because which days are excluded from
later training depends on what the thresholds flagged earlier.

**Selection** among the combinations within the false-alarm budget (false cases per building-year): highest event
recall; then fewer false cases; then the simpler model (shared terms). A tie beyond that keeps the more
conservative thresholds (higher ``rel_threshold``, then ``abs_threshold_kwh``, then ``min_hours_above``), which
leave the most margin on unseen weeks.
"""

from __future__ import annotations

import itertools
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

from analytics import towt

from evaluation import baseline, detect, score
from evaluation.data import Benchmark

MODELS = {"shared": False, "separate_non_working": True}
# The first grid (rel 0.2-0.5, min hours 2-6) had its best combination on its lower edge in both: extended so the
# optimum lies inside it, or the edge is shown to be where recall stops improving.
GRID = {
    "rel_threshold": (0.1, 0.15, 0.2, 0.3, 0.4, 0.5),
    "abs_threshold_kwh": (5.0, 15.0, 30.0),
    "min_hours_above": (0, 1, 2, 4, 6),
}
FALSE_CASE_BUDGET = 0.25  # per building-year: about one false case per building every four years


def combinations() -> list[dict]:
    return [dict(zip(GRID, values, strict=True)) for values in itertools.product(*GRID.values())]


def _walk(folder: Path, code: str, parameters: dict, separate: bool) -> list[detect.Alert]:
    b = Benchmark.load(folder).building(code)
    return detect.walk(b, parameters, separate_non_working=separate).alerts


def _baseline(folder: Path, code: str, split: str, separate: bool) -> dict:
    bench = Benchmark.load(folder)

    def fit(training):
        return towt.fit(training, separate_non_working=separate)

    return baseline.building_error(bench, bench.building(code), split, fit=fit)


def _key(model: str, parameters: dict) -> tuple:
    return model, tuple(sorted(parameters.items()))


def grid(folder: Path, split: str = "dev", workers: int | None = None, reuse: dict | None = None) -> dict:
    """``reuse``: an earlier result on the same benchmark and code; its combinations aren't run again."""
    bench = Benchmark.load(folder)
    codes = bench.codes
    done = {_key(r["model"], r["parameters"]): r for r in (reuse or {}).get("results", [])}
    todo = [(m, c) for m in MODELS for c in combinations() if _key(m, c) not in done]
    tasks = [(m, c, code) for m, c in todo for code in codes]
    with ProcessPoolExecutor(max_workers=workers) as pool:
        walks = pool.map(
            _walk,
            [folder] * len(tasks),
            [code for _, _, code in tasks],
            [c for _, c, _ in tasks],
            [MODELS[m] for m, _, _ in tasks],
            chunksize=4,
        )
        alerts: dict[tuple, list] = {(m, tuple(c.items())): [] for m, c in todo}
        for (m, c, _), found in zip(tasks, walks, strict=True):
            alerts[(m, tuple(c.items()))].extend(found)
        baselines = {
            m: baseline.summary(
                list(pool.map(_baseline, [folder] * len(codes), codes, [split] * len(codes), [MODELS[m]] * len(codes)))
            )
            for m in MODELS
        }
    wanted = {_key(m, c) for m in MODELS for c in combinations()}
    rows = [r for k, r in done.items() if k in wanted]
    for (m, items), found in alerts.items():
        d = score.score(bench, found, split)
        rows.append(
            {
                "model": m,
                "parameters": dict(items),
                "recall": d["recall"],
                "recall_lighting": d["recall_by_type"]["lighting_left_on"]["recall"],
                "recall_hvac": d["recall_by_type"]["hvac_weekend_schedule"]["recall"],
                "detected": d["detected"],
                "events": d["events"],
                "false_cases": d["cases"]["false"],
                "false_cases_per_building_year": round(d["cases"]["false"] / d["building_years"], 3),
                "false_alerts": d["false_alarms"],
                "case_precision": d["case_precision"],
                "f1": d["f1"],
                "delay_median": d["delay_days"]["median"],
            }
        )
    return {
        "split": split,
        "budget": FALSE_CASE_BUDGET,
        "baselines": baselines,
        "results": rows,
        "selected": select(rows),
    }


def select(rows: list[dict]) -> dict | None:
    feasible = [r for r in rows if r["false_cases_per_building_year"] <= FALSE_CASE_BUDGET]

    def key(r: dict) -> tuple:
        p = r["parameters"]
        return (
            -r["recall"],
            r["false_cases"],
            r["model"] != "shared",
            -p["rel_threshold"],
            -p["abs_threshold_kwh"],
            -p["min_hours_above"],
        )

    return min(feasible, key=key) if feasible else None


def markdown(t: dict) -> str:
    lines = [
        f"## Tuning on `{t['split']}`: {len(t['results'])} combinations, budget {t['budget']} false cases per "
        "building-year",
        "",
        "| Model | CV(RMSE) median / P90 | Buildings passing ASHRAE |",
        "|---|---|---|",
    ]
    for m, b in t["baselines"].items():
        lines.append(
            f"| {m} | {b['cv_rmse']['median']:.1%} / {b['cv_rmse']['p90']:.1%} | {b['share_passing_ashrae']:.0%} |"
        )
    lines += [
        "",
        "| Model | rel | abs kWh | min h | Recall | Lighting | HVAC | False cases (/b-yr) | False alerts | F1 |",
        "|---|---|---|---|---|---|---|---|---|---|",
    ]
    ordered = sorted(t["results"], key=lambda r: (r["model"], -r["recall"], r["false_cases"]))
    for r in ordered:
        p = r["parameters"]
        mark = " **✓**" if r == t["selected"] else ""
        within = "" if r["false_cases_per_building_year"] <= t["budget"] else " ✗"
        lines.append(
            f"| {r['model']}{mark} | {p['rel_threshold']} | {p['abs_threshold_kwh']:g} | {p['min_hours_above']} | "
            f"{r['recall']} | {r['recall_lighting']} | {r['recall_hvac']} | "
            f"{r['false_cases']} ({r['false_cases_per_building_year']}){within} | {r['false_alerts']} | {r['f1']} |"
        )
    return "\n".join(lines) + "\n"
