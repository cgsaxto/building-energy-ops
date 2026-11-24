"""Phase 6c-2: split-conformal calibration of the ESTIMATED savings interval (docs/analytics.md §4.3).

The day-block bootstrap interval stays the raw interval. Its half-widths are scaled by one factor ``ci_scale``,
chosen so that 90 % of a calibration set's true savings fall inside:

* **score** of a case: how many raw half-widths its error is, on the side the truth lies:
  ``(y - ŷ) / (hi - ŷ)`` if the truth y is above the estimate ŷ, else ``(ŷ - y) / (ŷ - lo)``;
* **scale**: the ⌈0.9 (n + 1)⌉-th smallest score of n calibration cases (split conformal); above n, infinite;
* **calibrated interval**: ``[ŷ - s (ŷ - lo), ŷ + s (hi - ŷ)]``.

The guarantee is marginal: over cases exchangeable with the calibration set, at least 90 % are covered. It says
nothing about one case, or about a subgroup the calibration set holds few of.

**Independent data.** Coverage is never reported on the cases a scale was fitted on: the development split's
buildings are split into two folds (odd and even numbers), each fold's scale is checked on the other fold, and each
case's held-out interval uses the other fold's scale. The production scale is fitted on all development cases and
checked once, on the test split, in 6f.
"""

from __future__ import annotations

import math
import statistics

LEVEL = 0.9


def eligible(rows: list[dict], split_end: str) -> list[dict]:
    """ESTIMATED savings of faults that really were (at least partly) fixed, with a truth to compare."""
    return [
        r
        for r in rows
        if r["savings"] == "ESTIMATED"
        and r["true_avoided_kwh"]
        and r["true_recovery"] in ("RECOVERED", "PARTIALLY_RECOVERED")
        and r["reporting_to"] <= split_end
    ]


def score(r: dict) -> float:
    y, est, lo, hi = r["true_avoided_kwh"], r["avoided_kwh"], r["bootstrap_ci_low_kwh"], r["bootstrap_ci_high_kwh"]
    side = (hi - est) if y >= est else (est - lo)
    gap = abs(y - est)
    return gap / side if side > 0 else (0.0 if gap == 0 else math.inf)


def scale(cases: list[dict], level: float = LEVEL) -> float:
    scores = sorted(score(r) for r in cases)
    k = math.ceil(level * (len(scores) + 1))
    return scores[k - 1] if k <= len(scores) else math.inf


def interval(r: dict, s: float) -> tuple[float, float]:
    est = r["avoided_kwh"]  # always from the raw bootstrap interval, whatever ci_scale the run used
    return est - s * (est - r["bootstrap_ci_low_kwh"]), est + s * (r["bootstrap_ci_high_kwh"] - est)


def describe(cases: list[dict], s: float) -> dict:
    """Coverage and relative width (width / estimate) of the intervals scaled by ``s`` (1 = raw)."""
    if not cases:
        return {"n": 0, "coverage": None, "median_rel_width": None}
    covered, widths = 0, []
    for r in cases:
        lo, hi = interval(r, s)
        covered += lo <= r["true_avoided_kwh"] <= hi
        widths.append((hi - lo) / r["avoided_kwh"])
    return {
        "n": len(cases),
        "coverage": round(covered / len(cases), 3),
        "median_rel_width": round(statistics.median(widths), 3),
    }


def fold(r: dict) -> int:
    return int(r["building"].split("-")[1]) % 2


def calibrate(rows: list[dict], split_end: str = "2025-09-30") -> dict:
    cases = eligible(rows, split_end)
    folds = {k: [r for r in cases if fold(r) == k] for k in (0, 1)}
    scales = {k: scale(folds[1 - k]) for k in (0, 1)}  # each fold judged with the other fold's scale
    checks = [
        {
            "calibrated_on": f"fold {1 - k} ({len(folds[1 - k])} cases)",
            "checked_on": f"fold {k}",
            "ci_scale": round(scales[k], 3),
            "raw": describe(folds[k], 1.0),
            "calibrated": describe(folds[k], scales[k]),
        }
        for k in (0, 1)
    ]

    def held_out(group: list[dict]) -> dict:
        """Each case with the scale fitted on the other fold: independent of the case itself."""
        if not group:
            return {"n": 0, "coverage": None, "median_rel_width": None}
        parts = [describe([r], scales[fold(r)]) for r in group]
        return {
            "n": len(group),
            "coverage": round(sum(p["coverage"] for p in parts) / len(parts), 3),
            "median_rel_width": round(statistics.median(p["median_rel_width"] for p in parts), 3),
        }

    groups = {
        "all": cases,
        "temperature term (>= 8 fault days)": [r for r in cases if r["fault_days_used"] >= 8],
        "no temperature term (4-7 fault days)": [r for r in cases if r["fault_days_used"] < 8],
        "hvac_weekend_schedule": [r for r in cases if r["type"] == "hvac_weekend_schedule"],
        "lighting_left_on": [r for r in cases if r["type"] == "lighting_left_on"],
    }
    final = scale(cases)
    return {
        "level": LEVEL,
        "cases": len(cases),
        "folds": checks,
        "held_out_by_group": {name: {"raw": describe(g, 1.0), "calibrated": held_out(g)} for name, g in groups.items()},
        "ci_scale": round(final, 3),
        "ci_scale_cases": len(cases),
        "ci_scale_in_sample": describe(cases, final),  # not independent: shown for the width only
    }


def markdown(c: dict) -> str:
    lines = [
        f"## Split-conformal calibration of the ESTIMATED interval ({c['cases']} development cases, level "
        f"{c['level']:.0%})",
        "",
        "| Calibrated on | Checked on | `ci_scale` | n | Raw coverage | Raw width | Calibrated coverage | "
        "Calibrated width |",
        "|---|---|---|---|---|---|---|---|",
    ]
    for f in c["folds"]:
        lines.append(
            f"| {f['calibrated_on']} | {f['checked_on']} | {f['ci_scale']} | {f['raw']['n']} | "
            f"{f['raw']['coverage']} | {f['raw']['median_rel_width']} | {f['calibrated']['coverage']} | "
            f"{f['calibrated']['median_rel_width']} |"
        )
    lines += [
        "",
        "Held out (each case with the other fold's scale); widths are median (high - low) / estimate:",
        "",
        "| Group | n | Raw coverage | Raw width | Calibrated coverage | Calibrated width |",
        "|---|---|---|---|---|---|",
    ]
    for name, g in c["held_out_by_group"].items():
        lines.append(
            f"| {name} | {g['raw']['n']} | {g['raw']['coverage']} | {g['raw']['median_rel_width']} | "
            f"{g['calibrated']['coverage']} | {g['calibrated']['median_rel_width']} |"
        )
    s = c["ci_scale_in_sample"]
    lines += [
        "",
        f"Production `ci_scale` = **{c['ci_scale']}**, fitted on all {c['ci_scale_cases']} development cases "
        f"(median width {s['median_rel_width']}); its coverage is checked once, on the test split, in 6f.",
        "",
    ]
    return "\n".join(lines)
