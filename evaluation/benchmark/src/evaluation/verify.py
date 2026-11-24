"""Phase 6c: verification judged against the benchmark's truth (docs/analytics.md §4, §5; ADR-0014).

Verifications are run the way the platform runs them:

* **Only cases:** a fault is verified if detection raised an alert on it before its claimed fix (as walked by
  ``detect.walk`` with the production defaults). The case's first affected day is that alert's first day.
* **Periods** as core-api's ``ReportingPeriods``: baseline the 8 weeks before the first affected day; fault from
  it to the claimed fix; reporting from the day after the fix, 14 days holding at least 4 non-working days.
  ``INSUFFICIENT_DATA`` extends the reporting period by a week, at most twice (``VerificationService``).
* **Extract** as core-api builds it, with every alert raised by then excluded from training.
* **Splits:** a verification belongs to the split of its resolution day, and only if its final reporting period
  ends inside that split, so the development split never reads test weeks.

**Truth.** Recovery: the fault's ``true_recovery`` (what really happened after the claimed fix). Savings: over the
reporting days the verification actually used, kWh had the fault persisted minus kWh metered (``truth.csv``,
whole days).
"""

from __future__ import annotations

import datetime as dt
import gzip
import hashlib
import statistics
import uuid
import zlib
from dataclasses import asdict, dataclass
from pathlib import Path
from zoneinfo import ZoneInfo

from analytics import verification

from evaluation import detect, score
from evaluation.data import SPLITS, Benchmark, BuildingData, split_of

DUBLIN = ZoneInfo("Europe/Dublin")
BASELINE_WEEKS = 8
REPORTING_DAYS = 14
MIN_AFFECTED_DAYS = 4
MAX_REPORTING_DAYS = 60
EXTENSION_DAYS = 7
MAX_EXTENSIONS = 2
PARAMETERS = {  # VerificationProperties
    "min_training_weeks": 4,
    "min_complete_share": 0.9,
    "abs_threshold_kwh": 10.0,
    "recovered_band_share": 0.8,
    "recovered_rel_excess": 0.1,
    "partial_rel_excess": 0.5,
    "min_reporting_days": 4,
    "estimated_min_fault_days": 4,
    "estimated_min_fault_weeks": 2,
    "estimated_max_estimated_share": 0.25,
    "temperature_term_min_fault_days": 8,
    "bootstrap_iterations": 1000,
    "naive_window_days": 14,
    "ci_scale": 2.099,  # 6c-2, fitted by `evaluation calibrate` on the development split
}
OUTCOMES = ("RECOVERED", "PARTIALLY_RECOVERED", "NOT_RECOVERED", "WORSENED", "INSUFFICIENT_DATA")


@dataclass
class Verified:
    fault: str
    building: str
    type: str
    true_recovery: str
    recovery: str
    savings: str
    savings_reason: str | None
    resolved_on: str
    reporting_to: str
    extensions: int
    fault_days_used: int
    weather_adjusted: bool | None
    avoided_kwh: float | None
    ci_low_kwh: float | None
    ci_high_kwh: float | None  # the calibrated interval (ci_scale applied)
    true_avoided_kwh: float | None
    bootstrap_ci_low_kwh: float | None = None  # the raw day-block bootstrap interval
    bootstrap_ci_high_kwh: float | None = None


def reporting_period(b: BuildingData, resolved_on: dt.date) -> tuple[dt.date, dt.date]:
    first = resolved_on + dt.timedelta(days=1)
    last = first + dt.timedelta(days=REPORTING_DAYS - 1)

    def affected(lo: dt.date, hi: dt.date) -> int:
        return sum(b.non_working(lo + dt.timedelta(days=i)) for i in range((hi - lo).days + 1))

    while affected(first, last) < MIN_AFFECTED_DAYS and last < first + dt.timedelta(days=MAX_REPORTING_DAYS - 1):
        last += dt.timedelta(days=1)
    return first, last


def _manifest(
    code: str,
    reference: str,
    baseline,
    first_affected,
    resolved_at: dt.datetime,
    reporting,
    data: bytes,
    seed: int,
    parameters: dict | None = None,
) -> dict:
    return {
        "schema_version": 1,
        "job_id": str(uuid.uuid4()),
        "kind": "VERIFICATION",
        "building": {"code": code, "timezone": "Europe/Dublin"},
        "case": {"reference": reference, "type": "NON_WORKING_DAY_HIGH_USAGE"},
        "training": {"from": baseline[0].isoformat(), "to": baseline[1].isoformat()},
        "fault": {"from": first_affected.isoformat(), "to": resolved_at.astimezone(DUBLIN).date().isoformat()},
        "resolved_at": resolved_at.astimezone(dt.UTC).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "reporting": {"from": reporting[0].isoformat(), "to": reporting[1].isoformat()},
        "parameters": {**PARAMETERS, **(parameters or {}), "seed": seed},
        "extract": {
            "object_key": f"evaluation/{code}-verification.csv.gz",
            "sha256": hashlib.sha256(data).hexdigest(),
            "rows": gzip.decompress(data).count(b"\n") - 1,
        },
    }


def verify_building(
    bench: Benchmark, code: str, separate_non_working: bool, parameters: dict | None = None, model: str = "TOWT"
) -> list[Verified]:
    """``model``: the verification's baseline. Which faults become cases is always decided by the production
    detector, so both baselines verify the same cases."""
    b = bench.building(code)
    alerts = detect.walk(b).alerts  # the production detector decides which faults become cases
    location = bench.location(code)
    events = {e.fault: e for e in score.events(bench) if e.building == code}
    truth = bench.truth[bench.truth["building"] == code].set_index("day")
    out = []
    for n, f in enumerate(bench.faults(code), start=1):
        e = events.get(f["id"])
        if f["type"] not in score.TARGETS or e is None:
            continue
        resolved_at = dt.datetime.fromisoformat(f["claimed_fix"]).replace(tzinfo=DUBLIN)
        resolved_on = resolved_at.date()
        before = [a for a in alerts if a.days() & e.days and a.raised_on <= resolved_on]
        if not before:
            continue  # no case was open: nothing to verify
        first_affected = min(a.first_day for a in before)
        baseline = (first_affected - dt.timedelta(weeks=BASELINE_WEEKS), first_affected - dt.timedelta(days=1))
        reporting = reporting_period(b, resolved_on)
        seed = zlib.crc32(f["id"].encode())
        for extensions in range(MAX_EXTENSIONS + 1):
            requested = reporting[1] + dt.timedelta(days=1)
            excluded = set().union(*(a.days() for a in alerts if a.raised_on <= requested))
            data = b.extract(baseline[0], reporting[1], excluded)
            reference = f"EN-2025-{zlib.crc32(code.encode()) % 9000 + 1000:04d}{n}"
            m = _manifest(code, reference, baseline, first_affected, resolved_at, reporting, data, seed, parameters)
            r = verification.run(
                m, data, "evaluation", separate_non_working=separate_non_working, model=model, location=location
            )
            if r["recovery_outcome"] != "INSUFFICIENT_DATA" or extensions == MAX_EXTENSIONS:
                break
            reporting = (reporting[0], reporting[1] + dt.timedelta(days=EXTENSION_DAYS))
        used = [
            dt.date.fromisoformat(d["date"])
            for d in r["days"]
            if d["period"] == "REPORTING" and d["complete"] and d["actual_kwh"] is not None
        ]
        persisted = [truth.at[d, "kwh_if_fault_persisted"] - truth.at[d, "kwh"] for d in used if d in truth.index]
        true_avoided = (
            float(sum(persisted)) if used and len(persisted) == len(used) and all(x == x for x in persisted) else None
        )  # NaN outside the 35-day counterfactual window
        s = r["savings"]
        out.append(
            Verified(
                fault=f["id"],
                building=code,
                type=f["type"],
                true_recovery=f["true_recovery"],
                recovery=r["recovery_outcome"],
                savings=s["status"],
                savings_reason=s["reason"],
                resolved_on=resolved_on.isoformat(),
                reporting_to=reporting[1].isoformat(),
                extensions=extensions,
                fault_days_used=s["fault_days_used"],
                weather_adjusted=r["reporting"].get("weather_adjusted"),
                avoided_kwh=s["avoided_kwh"],
                ci_low_kwh=s["ci_low_kwh"],
                ci_high_kwh=s["ci_high_kwh"],
                true_avoided_kwh=None if true_avoided is None else round(true_avoided, 3),
                bootstrap_ci_low_kwh=s["bootstrap_ci_low_kwh"],
                bootstrap_ci_high_kwh=s["bootstrap_ci_high_kwh"],
            )
        )
    return out


def _worker(folder: Path, code: str, separate: bool, parameters: dict | None = None, model: str = "TOWT") -> list[dict]:
    return [asdict(v) for v in verify_building(Benchmark.load(folder), code, separate, parameters, model)]


def summarise(rows: list[dict], split: str) -> dict:
    lo, hi = SPLITS[split]
    mine = [r for r in rows if split_of(dt.date.fromisoformat(r["resolved_on"])) == split]
    inside = [r for r in mine if dt.date.fromisoformat(r["reporting_to"]) <= hi]
    confusion = {t: {p: 0 for p in OUTCOMES} for t in OUTCOMES[:4]}
    for r in inside:
        confusion[r["true_recovery"]][r["recovery"]] += 1
    recovered = [r for r in inside if r["true_recovery"] == "RECOVERED"]
    not_recovered = [r for r in inside if r["true_recovery"] != "RECOVERED"]

    def errors(status: str) -> dict:
        group = [
            r
            for r in inside
            if r["savings"] == status
            and r["true_avoided_kwh"]
            and r["true_recovery"] in ("RECOVERED", "PARTIALLY_RECOVERED")
        ]
        rel = [(r["avoided_kwh"] - r["true_avoided_kwh"]) / r["true_avoided_kwh"] for r in group]
        out = {
            "n": len(group),
            "median_abs_error": round(statistics.median(abs(x) for x in rel), 3) if rel else None,
            "p90_abs_error": round(sorted(abs(x) for x in rel)[int(0.9 * (len(rel) - 1))], 3) if rel else None,
            "median_bias": round(statistics.median(rel), 3) if rel else None,
        }
        if status == "ESTIMATED" and group:

            def coverage_and_width(lo: str, hi: str) -> tuple[float, float]:
                inside = [r[lo] <= r["true_avoided_kwh"] <= r[hi] for r in group]
                widths = [(r[hi] - r[lo]) / r["avoided_kwh"] for r in group]
                return round(sum(inside) / len(inside), 3), round(statistics.median(widths), 3)

            out["ci_coverage"], out["ci_median_rel_width"] = coverage_and_width("ci_low_kwh", "ci_high_kwh")
            out["bootstrap_ci_coverage"], out["bootstrap_ci_median_rel_width"] = coverage_and_width(
                "bootstrap_ci_low_kwh", "bootstrap_ci_high_kwh"
            )
        return out

    statuses: dict[str, int] = {}
    for r in inside:
        key = r["savings"] + (f" ({r['savings_reason']})" if r["savings_reason"] else "")
        statuses[key] = statuses.get(key, 0) + 1
    return {
        "split": split,
        "verifications": len(inside),
        "outside_split": len(mine) - len(inside),
        "confusion": confusion,
        "exact": round(sum(r["recovery"] == r["true_recovery"] for r in inside) / len(inside), 3) if inside else None,
        # The decision that matters: a case closed although the fault is still there (partly or wholly).
        "false_verified": sum(r["recovery"] == "RECOVERED" for r in not_recovered),
        "recovered_but_reopened": sum(
            r["recovery"] in ("NOT_RECOVERED", "PARTIALLY_RECOVERED", "WORSENED") for r in recovered
        ),
        "recovered_insufficient": sum(r["recovery"] == "INSUFFICIENT_DATA" for r in recovered),
        "savings_statuses": statuses,
        "savings_claimed_while_fault_persists": sum(
            r["savings"] != "NOT_ESTIMABLE" for r in inside if r["true_recovery"] in ("NOT_RECOVERED", "WORSENED")
        ),
        "estimated": errors("ESTIMATED"),
        "indicative": errors("INDICATIVE"),
    }


def run(
    folder: Path,
    split: str,
    workers: int | None = None,
    parameters: dict | None = None,
    models: dict | None = None,
) -> dict:
    from concurrent.futures import ProcessPoolExecutor

    bench = Benchmark.load(folder)
    codes = bench.codes
    models = models or {"shared": False, "separate_non_working": True}
    out = {"split": split, "parameters": {**PARAMETERS, **(parameters or {})}, "models": {}}
    with ProcessPoolExecutor(max_workers=workers) as pool:
        for name, separate in models.items():
            rows = [
                r
                for found in pool.map(
                    _worker, [folder] * len(codes), codes, [separate] * len(codes), [parameters] * len(codes)
                )
                for r in found
            ]
            out["models"][name] = {"summary": summarise(rows, split), "verifications": rows}
    return out


def markdown(v: dict) -> str:
    lines = [f"## Verification on `{v['split']}`", ""]
    for name, m in v["models"].items():
        s = m["summary"]
        lines += [
            f"### {name}: {s['verifications']} verifications ({s['outside_split']} left out: reporting beyond the "
            "split)",
            "",
            "| True \\ verified | " + " | ".join(OUTCOMES) + " |",
            "|---|" + "---|" * len(OUTCOMES),
        ]
        for t, row in s["confusion"].items():
            lines.append(f"| {t} | " + " | ".join(str(row[p]) for p in OUTCOMES) + " |")
        e, i = s["estimated"], s["indicative"]
        lines += [
            "",
            f"Exact: {s['exact']}; closed although the fault is still there: **{s['false_verified']}**; recovered but "
            f"reopened: {s['recovered_but_reopened']}; recovered but insufficient data: {s['recovered_insufficient']}.",
            "",
            f"Savings statuses: `{s['savings_statuses']}`; savings claimed while the fault persists: "
            f"{s['savings_claimed_while_fault_persists']}.",
            "",
            "| Savings vs truth | n | Median abs error | P90 abs error | Median bias | 90 % CI coverage (width) | "
            "Bootstrap CI coverage (width) |",
            "|---|---|---|---|---|---|---|",
            f"| ESTIMATED | {e['n']} | {e['median_abs_error']} | {e['p90_abs_error']} | {e['median_bias']} | "
            f"{e.get('ci_coverage')} ({e.get('ci_median_rel_width')}) | {e.get('bootstrap_ci_coverage')} "
            f"({e.get('bootstrap_ci_median_rel_width')}) |",
            f"| INDICATIVE | {i['n']} | {i['median_abs_error']} | {i['p90_abs_error']} | {i['median_bias']} | — | — |",
            "",
        ]
    return "\n".join(lines)
