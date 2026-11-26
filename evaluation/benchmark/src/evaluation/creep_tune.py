"""Phase 6e-1: ``AFTER_HOURS_BASELOAD_CREEP`` thresholds, chosen on the development split only.

Every combination re-runs detection chronologically with the production weekend-detector settings plus the creep
parameters, through the worker's ``detection.run``. Creep candidates aren't excluded from training, so the weekend
detector's results don't change with them; the run checks that too.

**Selection**, as 6b-2's, except that a case about another fault (lights left on reported again as creep) counts
against the budget like a false one (decided 2026-11-26: a second, wrongly typed case for the same root cause is a
cost to the facility manager): within 0.25 such cases per building-year, highest recall of the benchmark's baseload
creeps; then fewer false cases; then fewer "other" cases (another fault, e.g. lights left on, reported again as
creep); then the larger ``creep_min_rise`` (more margin on unseen weeks); then the fewer ``creep_weeks``.
"""

from __future__ import annotations

import itertools
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

from evaluation import detect, score
from evaluation.data import Benchmark, years

# The first grid (3-6 weeks, rise 0.1-0.3) put its best on its edge, and 48 of its cases were lights left on (one
# step, not a creep): extended, with the optional step condition.
GRID = {"creep_weeks": (6, 8), "creep_min_rise": (0.05, 0.075, 0.1), "creep_max_step_share": (None, 0.5)}
FALSE_CASE_BUDGET = 0.25


def _walk(folder: Path, code: str, parameters: dict) -> list[detect.Alert]:
    bench = Benchmark.load(folder)
    return detect.walk(bench.building(code), parameters).alerts


def select(rows: list[dict]) -> dict | None:
    feasible = [r for r in rows if r["creep"]["budget_cases_per_building_year"] <= FALSE_CASE_BUDGET]
    return min(
        feasible,
        key=lambda r: (
            -(r["creep"]["recall"] or 0),
            r["creep"]["cases"]["false"],
            r["creep"]["cases"]["other"],
            -r["parameters"]["creep_min_rise"],
            r["parameters"]["creep_weeks"],
        ),
        default=None,
    )


def grid(folder: Path, split: str = "dev", workers: int | None = None) -> dict:
    bench = Benchmark.load(folder)
    codes = bench.codes
    combos = [
        dict(zip(GRID, values, strict=True))  # None: the step condition off (detect.walk drops it)
        for values in itertools.product(*GRID.values())
    ]
    rows = []
    with ProcessPoolExecutor(max_workers=workers) as pool:
        for c in combos:
            alerts = [a for found in pool.map(_walk, [folder] * len(codes), codes, [c] * len(codes)) for a in found]
            weekend = score.score(bench, alerts, split)
            creep = score.score_creep(bench, alerts, split)
            creep["budget_cases_per_building_year"] = round(
                (creep["cases"]["false"] + creep["cases"]["other"]) / (len(codes) * years(split)), 3
            )
            rows.append(
                {
                    "parameters": c,
                    "creep": creep,
                    "weekend": {k: weekend[k] for k in ("recall", "cases", "false_alarms")},
                }
            )
    return {"split": split, "budget": FALSE_CASE_BUDGET, "results": rows, "selected": select(rows)}


def markdown(t: dict) -> str:
    lines = [
        f"## AFTER_HOURS_BASELOAD_CREEP on `{t['split']}` ({len(t['results'])} combinations)",
        "",
        "| Weeks | Min rise | Max step | Creeps detected | Recall | Cases: true / other / false | False /b-yr | "
        "Delay median (max) | Weekend recall, false cases |",
        "|---|---|---|---|---|---|---|---|---|",
    ]
    for r in t["results"]:
        p, c, w = r["parameters"], r["creep"], r["weekend"]
        mark = " **✓**" if t["selected"] and r["parameters"] == t["selected"]["parameters"] else ""
        lines.append(
            f"| {p['creep_weeks']}{mark} | {p['creep_min_rise']} | {p.get('creep_max_step_share') or '—'} | "
            f"{c['detected']}/{c['events']} | {c['recall']} | "
            f"{c['cases']['true']} / {c['cases']['other']} / {c['cases']['false']} | "
            f"{c['false_cases_per_building_year']} | {c['delay_days']['median']} ({c['delay_days']['max']}) | "
            f"{w['recall']}, {w['cases']['false']} |"
        )
    return "\n".join(lines) + "\n"
