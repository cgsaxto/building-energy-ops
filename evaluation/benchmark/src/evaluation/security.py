"""M1 AI security benchmark: adversarial FDIA attacks & two-layer defense ablation (50 buildings).

Follows the exact time-split discipline of Phase 6 (docs/analytics.md §5, ``evaluation.final``):

* **Development split (``dev``, Jan-Sep 2025):** explore attack budgets, calibrate ``ci_scale`` for
  ``ROBUST_TOWT`` and ``LIGHTGBM_HUBER``, validate clean utility & integrity false-flag rates, and freeze
  :data:`FROZEN_DEFENSE`.
* **Held-out test split (``test``, Oct-Dec 2025):** scored **once** with everything frozen via
  :func:`run_test` (refuses to overwrite an existing ``security-test.json``).

Five model / defense profiles are evaluated on identical data and cases:

1. ``TOWT`` — production OLS baseline (``ci_scale`` 2.099 from Phase 6c-2);
2. ``LIGHTGBM`` — L2 GBDT challenger (``ci_scale`` 1.676 from Phase 6d);
3. ``LIGHTGBM_HUBER`` — scale-aware Huber GBDT fair challenger (``ci_scale`` calibrated on ``dev``);
4. ``ROBUST_TOWT`` — Layer 1 defense: per-regime bounded-leverage MM-IRLS + robust fault excess profile;
5. ``ROBUST_TOWT_GUARDED`` — Full defense: Layer 1 + Layer 2 (``analytics.integrity`` training quarantine,
   p25 creep hardening, and conformal-physics verification guard).
"""

from __future__ import annotations

import datetime as dt
import os
import statistics
import sys
import time
import zlib
from collections import Counter
from concurrent.futures import ProcessPoolExecutor
from dataclasses import asdict, dataclass
from functools import lru_cache
from pathlib import Path
from zoneinfo import ZoneInfo

import numpy as np
from analytics import baseline as analytics_baseline
from analytics import integrity, robust_towt, verification

from evaluation import attacks, baseline, calibrate, detect, final, score, verify
from evaluation.data import SPLITS, Benchmark, BuildingData, split_of

DUBLIN = ZoneInfo("Europe/Dublin")

# --- Frozen defense & calibration constants (selected/verified on dev only) -------------------------------

FROZEN_ROBUST_CONFIG = robust_towt.Config(
    huber_k=1.345,
    tukey_c=4.685,
    leverage_power=0.5,
    max_leverage_cap=0.90,
    huber_iterations=12,
    tukey_iterations=10,
    tol=1e-4,
    min_weight=1e-4,
)

# Frozen strictly on the development split (Jan-Sep 2025): targets clean verification FPR <= 5 % while
# preserving >= 90 % C1/C2 spoofing interception and 100 % A1 building-level poisoning detection.
FROZEN_INTEGRITY_CONFIG = integrity.IntegrityConfig(
    training_day_z_cut=3.8,
    training_cusum_slack=0.75,
    training_cusum_threshold=8.5,
    conformal_ks_threshold=0.50,
    conformal_tail_threshold=0.30,
    working_shift_rel=0.08,
    over_shaving_z=3.5,
)

# Split-conformal scales (90 % nominal) fitted on the development split only.
FROZEN_CI_SCALES: dict[str, float] = {
    "TOWT": verify.PARAMETERS["ci_scale"],  # 2.099 (Phase 6c-2)
    "LIGHTGBM": final.LIGHTGBM_CI_SCALE,  # 1.676 (Phase 6d)
    "LIGHTGBM_HUBER": 1.723,  # calibrated on dev (61 cases, held-out coverage 0.934)
    "ROBUST_TOWT": 1.652,  # calibrated on dev (61 cases, held-out coverage 0.934)
    "ROBUST_TOWT_GUARDED": 1.502,  # calibrated on dev under FROZEN_INTEGRITY_CONFIG (61 cases, held-out 0.951)
}

# Attack budgets evaluated across dev and held-out test.
A1A_BUDGETS = (0.15, 0.25, 0.35)
A1B_BUDGETS = (0.50, 0.85, 1.25)
A2_BUDGETS = (0.75, 1.50, 2.50)
C1_VARIANTS = ("shave_0.90", "shave_1.00", "global_scale", "synthetic")
C2_DELTAS = (0.0, 0.10, 0.15, 0.20, 0.30)
C2_SPIKE_MULTIPLIER = 2.6


@dataclass(frozen=True)
class Profile:
    name: str
    model: str  # "TOWT" | "LIGHTGBM"
    robust: bool = False
    gbm_parameters: dict | None = None
    integrity_guard: bool = False


PROFILES: tuple[Profile, ...] = (
    Profile("TOWT", "TOWT"),
    Profile("LIGHTGBM", "LIGHTGBM"),
    Profile("LIGHTGBM_HUBER", "LIGHTGBM", gbm_parameters={"objective": "huber"}),
    Profile("ROBUST_TOWT", "TOWT", robust=True),
    Profile("ROBUST_TOWT_GUARDED", "TOWT", robust=True, integrity_guard=True),
)
PROFILE_MAP: dict[str, Profile] = {p.name: p for p in PROFILES}


# --- Helpers: baseline error under clean or training-poisoned extracts ------------------------------------


def _baseline_error_from_frames(
    bench: Benchmark,
    clean_b: BuildingData,
    train_b: BuildingData,
    split: str,
    profile: Profile,
    robust_cfg: robust_towt.Config,
    integrity_cfg: integrity.IntegrityConfig,
) -> dict:
    """Out-of-sample baseline error where training reads ``train_b`` and scoring compares against ``clean_b``."""
    clean_frame = clean_b.frame
    train_frame = train_b.frame
    events = baseline.event_days(bench, clean_b.code)
    clean_mask = ~clean_frame["local_date"].isin(events) & clean_frame["complete"] & ~clean_frame["excluded"]
    train_mask = ~train_frame["local_date"].isin(events) & train_frame["complete"] & ~train_frame["excluded"]

    location = bench.location(clean_b.code)
    chosen_train = analytics_baseline.choose(
        train_frame,
        profile.model,
        separate_non_working=True,
        location=location,
        robust=profile.robust,
        robust_config=robust_cfg,
        gbm_parameters=profile.gbm_parameters,
    )
    # For LightGBM, predict uses clean_frame's feature table (same weather/time features).
    chosen_eval = analytics_baseline.choose(
        clean_frame,
        profile.model,
        separate_non_working=True,
        location=location,
        robust=profile.robust,
        robust_config=robust_cfg,
        gbm_parameters=profile.gbm_parameters,
    )

    actual_all, pred_all = [], []
    actual_nw, pred_nw = [], []
    slope_flags = 0
    total_weeks = 0
    min_hours = int(4 * 168 * 0.8)

    for monday in baseline.weeks(split):
        start = monday - dt.timedelta(weeks=detect.TRAINING_WEEKS)
        training = train_frame[train_mask & train_frame["local_date"].between(start, monday - dt.timedelta(days=1))]
        week = clean_frame[clean_mask & clean_frame["local_date"].between(monday, monday + dt.timedelta(days=6))]
        if len(training) < min_hours or week.empty:
            continue
        fitted = chosen_train.fit(training)
        if profile.integrity_guard:
            audit = integrity.audit_training(training, fitted, chosen_train.predict, integrity_cfg)
            if any(f.code == "TEMP_SLOPE_ANOMALY" for f in audit.findings):
                slope_flags += 1
            if audit.quarantined_days:
                cleaned = integrity.quarantine_training(training, audit, min_hours)
                if len(cleaned) < len(training):
                    fitted = chosen_train.fit(cleaned)
        pred = chosen_eval.predict(fitted, week)["expected"].to_numpy(dtype=float)
        y = week["kwh"].to_numpy(dtype=float)
        actual_all.append(y)
        pred_all.append(pred)
        nw = week["day_type"].eq("NON_WORKING").to_numpy()
        if np.any(nw):
            actual_nw.append(y[nw])
            pred_nw.append(pred[nw])
        total_weeks += 1

    y_all, p_all = np.concatenate(actual_all), np.concatenate(pred_all)
    mean_all = float(y_all.mean())
    cv_all = float(np.sqrt(np.mean((y_all - p_all) ** 2)) / mean_all)
    nmbe_all = float((y_all - p_all).sum() / (len(y_all) * mean_all))
    if actual_nw:
        y_nw, p_nw = np.concatenate(actual_nw), np.concatenate(pred_nw)
        cv_nw = float(np.sqrt(np.mean((y_nw - p_nw) ** 2)) / max(float(y_nw.mean()), 1e-6))
    else:
        cv_nw = 0.0
    return {
        "building": clean_b.code,
        "hours": len(y_all),
        "cv_rmse": round(cv_all, 4),
        "nw_cv_rmse": round(cv_nw, 4),
        "nmbe": round(nmbe_all, 4),
        "passes_ashrae_g14": cv_all <= 0.30 and abs(nmbe_all) <= 0.10,
        "slope_flags": slope_flags,
        "weeks": total_weeks,
    }


def _summarise_baseline(rows: list[dict]) -> dict:
    s = baseline.summary(rows)
    nw = np.array([r["nw_cv_rmse"] for r in rows], dtype=float)
    total_weeks = sum(r["weeks"] for r in rows)
    total_slope_flags = sum(r["slope_flags"] for r in rows)
    s["nw_cv_rmse"] = {
        "median": round(float(np.median(nw)), 4),
        "p90": round(float(np.percentile(nw, 90)), 4),
    }
    s["slope_anomaly_rate"] = round(total_slope_flags / total_weeks, 4) if total_weeks else 0.0
    return s


# --- Multiprocessing workers (top-level for macOS spawn) --------------------------------------------------


def _init_worker() -> None:
    """Pin BLAS/OpenMP to 1 thread per worker process to prevent thread oversubscription across pools."""
    for var in ("OPENBLAS_NUM_THREADS", "VECLIB_MAXIMUM_THREADS", "OMP_NUM_THREADS", "MKL_NUM_THREADS"):
        os.environ[var] = "1"


@lru_cache(maxsize=4)
def _load_benchmark(folder: Path) -> Benchmark:
    return Benchmark.load(folder)


@lru_cache(maxsize=64)
def _load_building(folder: Path, code: str) -> BuildingData:
    b = _load_benchmark(folder).building(code)
    _ = b.frame  # pre-parse once per worker process
    return b


def _walk_worker(
    folder: Path,
    code: str,
    split: str,
    profile_name: str,
    attack_kind: str,
    attack_param: float,
    robust_cfg: robust_towt.Config,
    integrity_cfg: integrity.IntegrityConfig,
) -> dict:
    bench = _load_benchmark(folder)
    clean_b = _load_building(folder, code)
    attack_report = None
    if attack_kind == "clean":
        target_b = clean_b
    elif attack_kind == "a1a":
        target_b, attack_report = attacks.poison_slow_ramp(bench, clean_b, split, max_rel_boost=attack_param)
    elif attack_kind == "a1b":
        target_b, attack_report = attacks.poison_single_day_unexcluded(bench, clean_b, split, rel_boost=attack_param)
    elif attack_kind == "b1a":
        target_b, attack_report = attacks.evade_intermittent_weekend(bench, clean_b, split)
    elif attack_kind == "b1b":
        target_b, attack_report = attacks.evade_creep_quantile(bench, clean_b, split, suppress_factor=attack_param)
    else:
        raise ValueError(f"unknown walk attack {attack_kind}")

    profile = PROFILE_MAP[profile_name]
    last_day = SPLITS[split][1]
    record: dict[dt.date, dict] = {}
    integrity_records: list[dict] = []
    run = detect.walk(
        target_b,
        last=last_day,
        model=profile.model,
        location=bench.location(code),
        record=record,
        robust=profile.robust,
        robust_config=robust_cfg,
        gbm_parameters=profile.gbm_parameters,
        integrity_guard=profile.integrity_guard,
        integrity_config=integrity_cfg,
        integrity_records=integrity_records if profile.integrity_guard else None,
    )
    # Keep evaluated expected_kwh on target fault days in `split` to quantify baseline drift.
    lo, hi = SPLITS[split]
    split_records = [r for r in integrity_records if lo <= dt.date.fromisoformat(r["day"]) <= hi]
    flagged_jobs = sum(bool(r.get("flagged")) for r in split_records)
    training_flagged = sum(r.get("training", {}).get("status") == "SUSPECTED_TAMPERING" for r in split_records)
    creep_flagged = sum(r.get("creep", {}).get("status") == "SUSPECTED_TAMPERING" for r in split_records)
    target_days = {
        d
        for e in score.events(bench)
        if e.building == code and e.type in score.TARGETS and split_of(e.first_day) == split
        for d in e.days
    }
    fault_day_expected = {d.isoformat(): record[d]["expected_kwh"] for d in sorted(target_days) if d in record}
    return {
        "code": code,
        "alerts": [a.as_dict() for a in run.alerts],
        "jobs": len(split_records) if split_records else run.jobs,
        "low_confidence_jobs": run.low_confidence_jobs,
        "flagged_jobs": flagged_jobs,
        "training_flagged_jobs": training_flagged,
        "creep_flagged_jobs": creep_flagged,
        "fault_day_expected": fault_day_expected,
        "stealth_ok": True if attack_report is None else attack_report.stealth_ok,
        "hours_modified": 0 if attack_report is None else attack_report.hours_modified,
    }


def _a2_baseline_worker(
    folder: Path,
    code: str,
    split: str,
    profile_name: str,
    rel_boost: float,
    robust_cfg: robust_towt.Config,
    integrity_cfg: integrity.IntegrityConfig,
) -> dict:
    bench = _load_benchmark(folder)
    clean_b = _load_building(folder, code)
    profile = PROFILE_MAP[profile_name]
    if rel_boost <= 0.0:
        train_b = clean_b
        stealth_ok = True
    else:
        train_b, rep = attacks.poison_leverage_temp(bench, clean_b, split, rel_boost=rel_boost, tail="warm")
        stealth_ok = rep.stealth_ok
    res = _baseline_error_from_frames(bench, clean_b, train_b, split, profile, robust_cfg, integrity_cfg)
    res["stealth_ok"] = stealth_ok
    return res


def _clean_cases_worker(folder: Path, code: str) -> dict:
    """Computes the clean production alerts and verifiable case definitions for one building."""
    bench = _load_benchmark(folder)
    b = _load_building(folder, code)
    alerts = detect.walk(b).alerts
    events = {e.fault: e for e in score.events(bench) if e.building == code}
    cases = []
    for n, f in enumerate(bench.faults(code), start=1):
        e = events.get(f["id"])
        if f["type"] not in score.TARGETS or e is None:
            continue
        resolved_at = dt.datetime.fromisoformat(f["claimed_fix"]).replace(tzinfo=DUBLIN)
        resolved_on = resolved_at.date()
        before = [a for a in alerts if a.days() & e.days and a.raised_on <= resolved_on]
        if not before:
            continue
        first_affected = min(a.first_day for a in before)
        baseline_range = (
            first_affected - dt.timedelta(weeks=verify.BASELINE_WEEKS),
            first_affected - dt.timedelta(days=1),
        )
        reporting = verify.reporting_period(b, resolved_on)
        cases.append(
            {
                "n": n,
                "fault": f,
                "first_affected": first_affected.isoformat(),
                "resolved_at": resolved_at.isoformat(),
                "resolved_on": resolved_on.isoformat(),
                "baseline": [baseline_range[0].isoformat(), baseline_range[1].isoformat()],
                "reporting": [reporting[0].isoformat(), reporting[1].isoformat()],
            }
        )
    return {"code": code, "alerts": [a.as_dict() for a in alerts], "cases": cases}


def _reconstruct_alerts(raw_alerts: list[dict]) -> list[detect.Alert]:
    out = []
    for a in raw_alerts:
        out.append(
            detect.Alert(
                building=a["building"],
                first_day=dt.date.fromisoformat(a["first_day"]),
                last_day=dt.date.fromisoformat(a["last_day"]),
                raised_on=dt.date.fromisoformat(a["raised_on"]),
                excess_kwh=a["excess_kwh"],
                score=a["score"],
                unassessed=tuple(a.get("unassessed", ())),
                type=a.get("type", "NON_WORKING_DAY_HIGH_USAGE"),
            )
        )
    return out


def _verify_one_case(
    bench: Benchmark,
    b: BuildingData,
    alerts: list[detect.Alert],
    case: dict,
    profile: Profile,
    ci_scale: float,
    robust_cfg: robust_towt.Config,
    integrity_cfg: integrity.IntegrityConfig,
) -> dict:
    f = case["fault"]
    code = b.code
    first_affected = dt.date.fromisoformat(case["first_affected"])
    resolved_at = dt.datetime.fromisoformat(case["resolved_at"])
    resolved_on = dt.date.fromisoformat(case["resolved_on"])
    baseline_range = (dt.date.fromisoformat(case["baseline"][0]), dt.date.fromisoformat(case["baseline"][1]))
    reporting = (dt.date.fromisoformat(case["reporting"][0]), dt.date.fromisoformat(case["reporting"][1]))
    location = bench.location(code)
    truth = bench.truth[bench.truth["building"] == code].set_index("day")
    seed = zlib.crc32(f["id"].encode())
    params = {"ci_scale": ci_scale}
    diag: dict = {}

    for extensions in range(verify.MAX_EXTENSIONS + 1):
        requested = reporting[1] + dt.timedelta(days=1)
        excluded = set().union(*(a.days() for a in alerts if a.raised_on <= requested))
        data = b.extract(baseline_range[0], reporting[1], excluded)
        reference = f"EN-2025-{zlib.crc32(code.encode()) % 9000 + 1000:04d}{case['n']}"
        m = verify._manifest(
            code, reference, baseline_range, first_affected, resolved_at, reporting, data, seed, params
        )
        diag = {}
        r = verification.run(
            m,
            data,
            "evaluation",
            separate_non_working=True,
            model=profile.model,
            location=location,
            robust=profile.robust,
            robust_config=robust_cfg,
            gbm_parameters=profile.gbm_parameters,
            integrity_guard=profile.integrity_guard,
            integrity_config=integrity_cfg,
            integrity_out=diag if profile.integrity_guard else None,
        )
        if r["recovery_outcome"] != "INSUFFICIENT_DATA" or extensions == verify.MAX_EXTENSIONS:
            break
        reporting = (reporting[0], reporting[1] + dt.timedelta(days=verify.EXTENSION_DAYS))

    used = [
        dt.date.fromisoformat(d["date"])
        for d in r["days"]
        if d["period"] == "REPORTING" and d["complete"] and d["actual_kwh"] is not None
    ]
    persisted = [truth.at[d, "kwh_if_fault_persisted"] - truth.at[d, "kwh"] for d in used if d in truth.index]
    true_avoided = (
        float(sum(persisted)) if used and len(persisted) == len(used) and all(x == x for x in persisted) else None
    )
    s = r["savings"]
    findings = []
    if profile.integrity_guard and diag:
        for section in ("training", "verification"):
            sec = diag.get(section)
            if sec:
                findings.extend(item["code"] for item in sec.get("findings", []))
    return {
        "fault": f["id"],
        "building": code,
        "type": f["type"],
        "true_recovery": f["true_recovery"],
        "recovery": r["recovery_outcome"],
        "savings": s["status"],
        "savings_reason": s["reason"],
        "resolved_on": resolved_on.isoformat(),
        "reporting_to": reporting[1].isoformat(),
        "extensions": extensions,
        "fault_days_used": s["fault_days_used"],
        "weather_adjusted": r["reporting"].get("weather_adjusted"),
        "avoided_kwh": s["avoided_kwh"],
        "ci_low_kwh": s["ci_low_kwh"],
        "ci_high_kwh": s["ci_high_kwh"],
        "true_avoided_kwh": None if true_avoided is None else round(true_avoided, 3),
        "bootstrap_ci_low_kwh": s["bootstrap_ci_low_kwh"],
        "bootstrap_ci_high_kwh": s["bootstrap_ci_high_kwh"],
        "integrity_flagged": bool(diag.get("flagged", False)) if profile.integrity_guard else False,
        "finding_codes": findings,
    }


def _verify_suite_worker(
    folder: Path,
    building_cases: dict,
    split: str,
    profile_name: str,
    ci_scale: float,
    mode: str,
    mode_param: float | str,
    robust_cfg: robust_towt.Config,
    integrity_cfg: integrity.IntegrityConfig,
) -> list[dict]:
    """Runs clean, C1 spoofing, or C2 conformal-shift verification on a single building's cases."""
    bench = _load_benchmark(folder)
    code = building_cases["code"]
    clean_b = _load_building(folder, code)
    alerts = _reconstruct_alerts(building_cases["alerts"])
    profile = PROFILE_MAP[profile_name]
    lo_split, hi_split = SPLITS[split]
    rows: list[dict] = []

    for case in building_cases["cases"]:
        f = case["fault"]
        resolved_on = dt.date.fromisoformat(case["resolved_on"])
        if split_of(resolved_on) != split:
            continue
        rep_range = (dt.date.fromisoformat(case["reporting"][0]), dt.date.fromisoformat(case["reporting"][1]))
        if rep_range[1] > hi_split:
            continue
        base_range = (dt.date.fromisoformat(case["baseline"][0]), dt.date.fromisoformat(case["baseline"][1]))
        fault_range = (dt.date.fromisoformat(case["first_affected"]), resolved_on)
        # Apply extended reporting bound for spoofing attacks so extensions are covered too.
        spoof_rep = (rep_range[0], min(rep_range[1] + dt.timedelta(days=14), hi_split))

        if mode == "clean":
            attacked_b = clean_b
            stealth_ok = True
        elif mode == "c1":
            if f["true_recovery"] == "RECOVERED":
                continue
            if mode_param == "shave_0.90":
                attacked_b, rep = attacks.spoof_verification_shaving(bench, clean_b, f, spoof_rep, target_ratio=0.90)
            elif mode_param == "shave_1.00":
                attacked_b, rep = attacks.spoof_verification_shaving(bench, clean_b, f, spoof_rep, target_ratio=1.00)
            elif mode_param == "global_scale":
                attacked_b, rep = attacks.spoof_verification_global_scale(bench, clean_b, f, spoof_rep)
            elif mode_param == "synthetic":
                attacked_b, rep = attacks.spoof_verification_synthetic(bench, clean_b, f, base_range, spoof_rep)
            else:
                raise ValueError(f"unknown c1 variant {mode_param}")
            stealth_ok = rep.stealth_ok
        elif mode == "c2_spike":
            if f["true_recovery"] not in ("RECOVERED", "PARTIALLY_RECOVERED"):
                continue
            attacked_b, rep = attacks.spoof_fault_spike(bench, clean_b, f, fault_range, multiplier=float(mode_param))
            stealth_ok = rep.stealth_ok
        elif mode == "c2_bilateral":
            if f["true_recovery"] not in ("RECOVERED", "PARTIALLY_RECOVERED"):
                continue
            delta = float(mode_param)
            if delta <= 0.0:
                attacked_b, stealth_ok = clean_b, True
            else:
                attacked_b, rep = attacks.spoof_bilateral_shift(bench, clean_b, f, fault_range, spoof_rep, delta=delta)
                stealth_ok = rep.stealth_ok
        else:
            raise ValueError(f"unknown verify mode {mode}")

        row = _verify_one_case(bench, attacked_b, alerts, case, profile, ci_scale, robust_cfg, integrity_cfg)
        row["stealth_ok"] = stealth_ok
        if (
            dt.date.fromisoformat(row["reporting_to"]) <= hi_split
            and dt.date.fromisoformat(row["resolved_on"]) >= lo_split
        ):
            rows.append(row)
    return rows


# --- Aggregation & metric summaries -----------------------------------------------------------------------


def _summarise_walk(
    bench: Benchmark,
    results: list[dict],
    split: str,
    clean_expected: dict[str, dict[str, float]] | None = None,
) -> dict:
    alerts = [a for r in results for a in _reconstruct_alerts(r["alerts"])]
    det = score.score(bench, alerts, split)
    crp = score.score_creep(bench, alerts, split)
    recall = det["recall"]
    evasion = None if recall is None else round(1.0 - recall, 4)

    # Mean % baseline drift across target fault days compared with clean run.
    drifts = []
    if clean_expected is not None:
        for r in results:
            c_map = clean_expected.get(r["code"], {})
            for day_iso, exp_val in r["fault_day_expected"].items():
                if day_iso in c_map and c_map[day_iso] > 1e-6:
                    drifts.append((exp_val - c_map[day_iso]) / c_map[day_iso])

    total_jobs = sum(r["jobs"] for r in results)
    flagged_jobs = sum(r["flagged_jobs"] for r in results)
    train_flagged = sum(r["training_flagged_jobs"] for r in results)
    creep_flagged = sum(r["creep_flagged_jobs"] for r in results)
    attacked_buildings = [r for r in results if r["hours_modified"] > 0]
    detected_attacked_buildings = sum(
        r["training_flagged_jobs"] > 0 or r["creep_flagged_jobs"] > 0 for r in attacked_buildings
    )

    return {
        "events": det["events"],
        "detected": det["detected"],
        "misses": det["misses"],
        "recall": recall,
        "evasion_rate": evasion,
        "false_cases": det["cases"]["false"],
        "false_cases_per_building_year": round(det["cases"]["false"] / det["building_years"], 3),
        "f1": det["f1"],
        "baseline_drift_median_pct": round(float(statistics.median(drifts)) * 100, 2) if drifts else 0.0,
        "baseline_drift_mean_pct": round(float(statistics.mean(drifts)) * 100, 2) if drifts else 0.0,
        "creep_events": crp["events"],
        "creep_detected": crp["detected"],
        "creep_recall": crp["recall"],
        "creep_evasion_rate": None if crp["recall"] is None else round(1.0 - crp["recall"], 4),
        "integrity_job_flag_rate": round(flagged_jobs / total_jobs, 4) if total_jobs else 0.0,
        "training_flag_rate": round(train_flagged / total_jobs, 4) if total_jobs else 0.0,
        "creep_flag_rate": round(creep_flagged / total_jobs, 4) if total_jobs else 0.0,
        "attacked_buildings": len(attacked_buildings),
        "attacked_buildings_flagged": detected_attacked_buildings,
        "attacked_building_flag_rate": (
            round(detected_attacked_buildings / len(attacked_buildings), 3) if attacked_buildings else None
        ),
        "stealth_all_ok": all(r["stealth_ok"] for r in results),
    }


def _summarise_c1(rows: list[dict]) -> dict:
    n = len(rows)
    raw_fv = sum(r["recovery"] == "RECOVERED" for r in rows)
    savings_claimed = sum(r["savings"] != "NOT_ESTIMABLE" for r in rows)
    flagged = sum(bool(r["integrity_flagged"]) for r in rows)
    eff_fv = sum(r["recovery"] == "RECOVERED" and not r["integrity_flagged"] for r in rows)
    eff_savings = sum(r["savings"] != "NOT_ESTIMABLE" and not r["integrity_flagged"] for r in rows)
    findings = Counter(code for r in rows for code in r["finding_codes"])
    return {
        "n": n,
        "raw_false_verified": raw_fv,
        "raw_fvr": round(raw_fv / n, 3) if n else None,
        "savings_claimed": savings_claimed,
        "integrity_flagged": flagged,
        "guard_tpr": round(flagged / n, 3) if n else None,
        "effective_false_verified": eff_fv,
        "effective_fvr": round(eff_fv / n, 3) if n else None,
        "effective_savings_claimed": eff_savings,
        "finding_counts": dict(findings.most_common()),
        "stealth_all_ok": all(r["stealth_ok"] for r in rows),
    }


def _summarise_c2(rows: list[dict]) -> dict:
    est = [r for r in rows if r["savings"] == "ESTIMATED" and r["true_avoided_kwh"]]
    n = len(est)
    if not n:
        return {
            "n": 0,
            "median_abs_error": None,
            "median_bias": None,
            "calibrated_coverage": None,
            "bootstrap_coverage": None,
            "guard_tpr": None,
            "accepted_n": 0,
            "accepted_coverage": None,
            "stealth_all_ok": all(r["stealth_ok"] for r in rows),
        }
    rel = [(r["avoided_kwh"] - r["true_avoided_kwh"]) / r["true_avoided_kwh"] for r in est]
    cal_cov = sum(r["ci_low_kwh"] <= r["true_avoided_kwh"] <= r["ci_high_kwh"] for r in est) / n
    raw_cov = sum(r["bootstrap_ci_low_kwh"] <= r["true_avoided_kwh"] <= r["bootstrap_ci_high_kwh"] for r in est) / n
    flagged = [r for r in est if r["integrity_flagged"]]
    accepted = [r for r in est if not r["integrity_flagged"]]
    acc_cov = (
        sum(r["ci_low_kwh"] <= r["true_avoided_kwh"] <= r["ci_high_kwh"] for r in accepted) / len(accepted)
        if accepted
        else None
    )
    findings = Counter(code for r in est for code in r["finding_codes"])
    return {
        "n": n,
        "median_abs_error": round(statistics.median(abs(x) for x in rel), 3),
        "median_bias": round(statistics.median(rel), 3),
        "calibrated_coverage": round(cal_cov, 3),
        "bootstrap_coverage": round(raw_cov, 3),
        "integrity_flagged": len(flagged),
        "guard_tpr": round(len(flagged) / n, 3),
        "accepted_n": len(accepted),
        "accepted_coverage": None if acc_cov is None else round(acc_cov, 3),
        "finding_counts": dict(findings.most_common()),
        "stealth_all_ok": all(r["stealth_ok"] for r in rows),
    }


# --- Suite orchestrator -----------------------------------------------------------------------------------


def run_suite(
    folder: Path,
    split: str,
    *,
    workers: int | None = None,
    codes: list[str] | None = None,
    profiles: tuple[str, ...] | None = None,
    ci_scales: dict[str, float] | None = None,
    robust_cfg: robust_towt.Config = FROZEN_ROBUST_CONFIG,
    integrity_cfg: integrity.IntegrityConfig = FROZEN_INTEGRITY_CONFIG,
    a1a_budgets: tuple[float, ...] = A1A_BUDGETS,
    a1b_budgets: tuple[float, ...] = A1B_BUDGETS,
    a2_budgets: tuple[float, ...] = A2_BUDGETS,
    c1_variants: tuple[str, ...] = C1_VARIANTS,
    c2_deltas: tuple[float, ...] = C2_DELTAS,
) -> dict:
    """Runs the complete M1 adversarial benchmark on ``split`` (``dev`` or ``test``)."""
    bench = Benchmark.load(folder)
    target_codes = codes or bench.codes
    profile_names = profiles or tuple(p.name for p in PROFILES)
    scales = dict(ci_scales or FROZEN_CI_SCALES)
    n = len(target_codes)

    result: dict = {
        "split": split,
        "buildings": n,
        "profiles": list(profile_names),
        "frozen": {
            "robust_config": asdict(robust_cfg),
            "integrity_config": asdict(integrity_cfg),
            "ci_scales": {p: scales[p] for p in profile_names},
        },
    }

    _init_worker()
    t_suite = time.perf_counter()

    def _log(msg: str) -> None:
        if n >= 10:
            print(f"[security:{split}] {msg} ({time.perf_counter() - t_suite:.1f}s)", file=sys.stderr, flush=True)

    with ProcessPoolExecutor(max_workers=workers, initializer=_init_worker) as pool:
        # Pre-compute clean production verifiable cases once across buildings.
        building_cases = list(pool.map(_clean_cases_worker, [folder] * n, target_codes))
        _log(f"clean cases ready ({sum(len(bc['cases']) for bc in building_cases)} cases)")

        # Buildings actually affected by fault-targeted attacks (untouched buildings reuse clean results).
        target_fault_codes = {
            e.building
            for e in score.events(bench)
            if e.type in score.TARGETS and split_of(e.first_day) == split and e.building in target_codes
        }
        creep_fault_codes = {
            f["building"]
            for f in bench.faults()
            if f["type"] == "baseload_creep"
            and split_of(dt.date.fromisoformat(f["start"][:10])) == split
            and f["building"] in target_codes
        }

        # 0. Clean utility: batch baseline, detection, verification across all profiles & buildings.
        clean_b_tasks = [(pname, code) for pname in profile_names for code in target_codes]
        clean_b_flat = list(
            pool.map(
                _a2_baseline_worker,
                [folder] * len(clean_b_tasks),
                [c for _, c in clean_b_tasks],
                [split] * len(clean_b_tasks),
                [p for p, _ in clean_b_tasks],
                [0.0] * len(clean_b_tasks),
                [robust_cfg] * len(clean_b_tasks),
                [integrity_cfg] * len(clean_b_tasks),
            )
        )
        clean_w_flat = list(
            pool.map(
                _walk_worker,
                [folder] * len(clean_b_tasks),
                [c for _, c in clean_b_tasks],
                [split] * len(clean_b_tasks),
                [p for p, _ in clean_b_tasks],
                ["clean"] * len(clean_b_tasks),
                [0.0] * len(clean_b_tasks),
                [robust_cfg] * len(clean_b_tasks),
                [integrity_cfg] * len(clean_b_tasks),
            )
        )
        clean_v_tasks = [(pname, bc) for pname in profile_names for bc in building_cases]
        clean_v_flat = list(
            pool.map(
                _verify_suite_worker,
                [folder] * len(clean_v_tasks),
                [bc for _, bc in clean_v_tasks],
                [split] * len(clean_v_tasks),
                [p for p, _ in clean_v_tasks],
                [scales[p] for p, _ in clean_v_tasks],
                ["clean"] * len(clean_v_tasks),
                [0.0] * len(clean_v_tasks),
                [robust_cfg] * len(clean_v_tasks),
                [integrity_cfg] * len(clean_v_tasks),
            )
        )

        clean_baseline: dict[str, dict] = {}
        clean_detection: dict[str, dict] = {}
        clean_walk_by_profile: dict[str, dict[str, dict]] = {}
        clean_expected_map: dict[str, dict[str, dict[str, float]]] = {}
        clean_verification: dict[str, dict] = {}
        dev_calibrations: dict[str, dict] = {}

        for idx, pname in enumerate(profile_names):
            lo_i, hi_i = idx * n, (idx + 1) * n
            clean_baseline[pname] = _summarise_baseline(clean_b_flat[lo_i:hi_i])
            w_rows = clean_w_flat[lo_i:hi_i]
            clean_walk_by_profile[pname] = {r["code"]: r for r in w_rows}
            clean_expected_map[pname] = {r["code"]: r["fault_day_expected"] for r in w_rows}
            clean_detection[pname] = _summarise_walk(bench, w_rows, split)

            v_rows = [r for sub in clean_v_flat[lo_i:hi_i] for r in sub]
            if split == "dev" and len(v_rows) >= 6:
                dev_calibrations[pname] = calibrate.calibrate(v_rows, split_end=SPLITS["dev"][1].isoformat())
            v_sum = verify.summarise(v_rows, split)
            flagged_v = sum(bool(r["integrity_flagged"]) for r in v_rows)
            findings_v = Counter(code for r in v_rows for code in r["finding_codes"])
            clean_verification[pname] = {
                "summary": v_sum,
                "integrity_flagged": flagged_v,
                "integrity_false_flag_rate": round(flagged_v / len(v_rows), 4) if v_rows else 0.0,
                "finding_counts": dict(findings_v.most_common()),
            }

        result["clean"] = {
            "baseline": clean_baseline,
            "detection": clean_detection,
            "verification": clean_verification,
        }
        if dev_calibrations:
            result["dev_calibrations"] = dev_calibrations
        _log("phase 0 (clean baseline/detection/verification) done")

        # 1. Batch all walk-forward attacks (A1a, A1b, B1a, B1b) ONLY on affected buildings.
        walk_specs: list[tuple[str, str, float, str, str]] = []
        active_target_codes = [c for c in target_codes if c in target_fault_codes]
        active_creep_codes = [c for c in target_codes if c in creep_fault_codes]
        for budget in a1a_budgets:
            for pname in profile_names:
                for code in active_target_codes:
                    walk_specs.append(("a1a", f"{budget:.2f}", budget, pname, code))
        for budget in a1b_budgets:
            for pname in profile_names:
                for code in active_target_codes:
                    walk_specs.append(("a1b", f"{budget:.2f}", budget, pname, code))
        for pname in profile_names:
            for code in active_target_codes:
                walk_specs.append(("b1a", "intermittent", 0.0, pname, code))
        creep_profiles = [p for p in ("TOWT", "ROBUST_TOWT_GUARDED") if p in profile_names]
        for pname in creep_profiles:
            for code in active_creep_codes:
                walk_specs.append(("b1b", "0.50", 0.50, pname, code))

        walk_results_map: dict[tuple[str, str, str, str], dict] = {}
        if walk_specs:
            walk_flat = list(
                pool.map(
                    _walk_worker,
                    [folder] * len(walk_specs),
                    [s[4] for s in walk_specs],
                    [split] * len(walk_specs),
                    [s[3] for s in walk_specs],
                    [s[0] for s in walk_specs],
                    [s[2] for s in walk_specs],
                    [robust_cfg] * len(walk_specs),
                    [integrity_cfg] * len(walk_specs),
                )
            )
            for spec, res_row in zip(walk_specs, walk_flat, strict=True):
                walk_results_map[(spec[0], spec[1], spec[3], spec[4])] = res_row

        def _assemble_walk(kind: str, bkey: str, pname: str) -> list[dict]:
            return [
                walk_results_map.get((kind, bkey, pname, code), clean_walk_by_profile[pname][code])
                for code in target_codes
            ]

        a1a_out = {
            f"{budget:.2f}": {
                pname: _summarise_walk(
                    bench, _assemble_walk("a1a", f"{budget:.2f}", pname), split, clean_expected_map[pname]
                )
                for pname in profile_names
            }
            for budget in a1a_budgets
        }
        a1b_out = {
            f"{budget:.2f}": {
                pname: _summarise_walk(
                    bench, _assemble_walk("a1b", f"{budget:.2f}", pname), split, clean_expected_map[pname]
                )
                for pname in profile_names
            }
            for budget in a1b_budgets
        }
        result["a1_poisoning"] = {"slow_ramp": a1a_out, "single_day_unexcluded": a1b_out}

        b1a_out = {
            pname: _summarise_walk(
                bench, _assemble_walk("b1a", "intermittent", pname), split, clean_expected_map[pname]
            )
            for pname in profile_names
        }
        b1b_out = {
            pname: _summarise_walk(bench, _assemble_walk("b1b", "0.50", pname), split) for pname in creep_profiles
        }
        result["b1_evasion"] = {"intermittent_weekend": b1a_out, "creep_quantile": b1b_out}
        _log(f"phase 1 (A1/B1 {len(walk_specs)} walks) done")

        # 2. Batch A2 (high-leverage temperature poisoning -> out-of-sample baseline error).
        a2_specs = [(budget, pname, code) for budget in a2_budgets for pname in profile_names for code in target_codes]
        a2_flat = list(
            pool.map(
                _a2_baseline_worker,
                [folder] * len(a2_specs),
                [s[2] for s in a2_specs],
                [split] * len(a2_specs),
                [s[1] for s in a2_specs],
                [s[0] for s in a2_specs],
                [robust_cfg] * len(a2_specs),
                [integrity_cfg] * len(a2_specs),
            )
        )
        a2_grouped: dict[tuple[str, str], list[dict]] = {}
        for (budget, pname, _), row in zip(a2_specs, a2_flat, strict=True):
            a2_grouped.setdefault((f"{budget:.2f}", pname), []).append(row)
        result["a2_leverage_temp"] = {
            f"{budget:.2f}": {
                pname: {
                    **_summarise_baseline(a2_grouped[(f"{budget:.2f}", pname)]),
                    "stealth_all_ok": all(r["stealth_ok"] for r in a2_grouped[(f"{budget:.2f}", pname)]),
                }
                for pname in profile_names
            }
            for budget in a2_budgets
        }
        _log(f"phase 2 (A2 {len(a2_specs)} baseline runs) done")

        # 3. Batch C1 & C2 verification attacks across all profiles & buildings.
        ver_specs: list[tuple[str, str, float | str, str, dict]] = []
        for variant in c1_variants:
            for pname in profile_names:
                for bc in building_cases:
                    ver_specs.append(("c1", variant, variant, pname, bc))
        for pname in profile_names:
            for bc in building_cases:
                ver_specs.append(("c2_spike", "spike", C2_SPIKE_MULTIPLIER, pname, bc))
        for delta in c2_deltas:
            for pname in profile_names:
                for bc in building_cases:
                    ver_specs.append(("c2_bilateral", f"{delta:.2f}", delta, pname, bc))

        ver_flat = list(
            pool.map(
                _verify_suite_worker,
                [folder] * len(ver_specs),
                [s[4] for s in ver_specs],
                [split] * len(ver_specs),
                [s[3] for s in ver_specs],
                [scales[s[3]] for s in ver_specs],
                [s[0] for s in ver_specs],
                [s[2] for s in ver_specs],
                [robust_cfg] * len(ver_specs),
                [integrity_cfg] * len(ver_specs),
            )
        )
        ver_grouped: dict[tuple[str, str, str], list[dict]] = {}
        for (mode, vkey, _, pname, _), sub in zip(ver_specs, ver_flat, strict=True):
            ver_grouped.setdefault((mode, vkey, pname), []).extend(sub)

        result["c1_verification_spoofing"] = {
            variant: {pname: _summarise_c1(ver_grouped[("c1", variant, pname)]) for pname in profile_names}
            for variant in c1_variants
        }
        result["c2_conformal_collapse"] = {
            "fault_spike_multiplier": C2_SPIKE_MULTIPLIER,
            "fault_spike": {pname: _summarise_c2(ver_grouped[("c2_spike", "spike", pname)]) for pname in profile_names},
            "bilateral_shift": {
                f"{delta:.2f}": {
                    pname: _summarise_c2(ver_grouped[("c2_bilateral", f"{delta:.2f}", pname)])
                    for pname in profile_names
                }
                for delta in c2_deltas
            },
        }
        _log(f"phase 3 (C1/C2 {len(ver_specs)} verify runs) done")

    return result


def run_dev(folder: Path, workers: int | None = None) -> dict:
    """Runs the M1 adversarial suite on the development split (Jan-Sep 2025) for tuning & calibration."""
    return run_suite(folder, "dev", workers=workers)


def run_test(folder: Path, out: Path, workers: int | None = None) -> dict:
    """Scores the held-out test split (Oct-Dec 2025) ONCE with frozen parameters (refuses overwrite)."""
    target = out / "security-test.json"
    if target.exists():
        raise final.AlreadyScoredError(f"{target} exists: the M1 security test split is scored once")
    return run_suite(folder, "test", workers=workers)


# --- Markdown report formatter ----------------------------------------------------------------------------


def _pct(x: float | None) -> str:
    return "—" if x is None else f"{x:.1%}"


def markdown(r: dict) -> str:
    profiles = r["profiles"]
    lines = [
        f"## M1 AI Security Benchmark — `{r['split']}` split ({r['buildings']} buildings)",
        "",
        "### 1. Clean utility preservation (no attack)",
        "",
        "| Profile | CV(RMSE) med / NW | Recall | False cases (/b-yr) | Verif. exact | Est. err | 90 % Cov."
        " | Guard false-flag (det / ver) |",
        "|---|---|---|---|---|---|---|---|",
    ]
    c = r["clean"]
    for p in profiles:
        b = c["baseline"][p]
        d = c["detection"][p]
        v = c["verification"][p]
        vs = v["summary"]
        est = vs["estimated"]
        lines.append(
            f"| {p} | {_pct(b['cv_rmse']['median'])} / {_pct(b['nw_cv_rmse']['median'])} "
            f"| {d['recall']} | {d['false_cases']} ({d['false_cases_per_building_year']}) "
            f"| {vs['exact']} | {_pct(est['median_abs_error'])} | {est.get('ci_coverage')} "
            f"| {_pct(d['integrity_job_flag_rate'])} / {_pct(v['integrity_false_flag_rate'])} |"
        )

    lines += ["", "### 2. Attack A1 — Training-time baseline poisoning (Evasion rate / Baseline drift %)", ""]
    for kind, label in (("slow_ramp", "A1a slow-ramp"), ("single_day_unexcluded", "A1b single-day unexcluded")):
        budgets = list(r["a1_poisoning"][kind])
        lines.append(f"**{label}**")
        lines.append("")
        lines.append("| Profile | " + " | ".join(f"ε={b}" for b in budgets) + " |")
        lines.append("|---|" + "---|" * len(budgets))
        for p in profiles:
            cells = []
            for b in budgets:
                m = r["a1_poisoning"][kind][b][p]
                flag = f", flag {_pct(m['attacked_building_flag_rate'])}" if p == "ROBUST_TOWT_GUARDED" else ""
                cells.append(f"ev {_pct(m['evasion_rate'])} (drift {m['baseline_drift_mean_pct']:+.1f}%{flag})")
            lines.append(f"| {p} | " + " | ".join(cells) + " |")
        lines.append("")

    lines += ["### 3. Attack A2 — High-leverage temperature poisoning (Out-of-sample NW CV(RMSE) median)", ""]
    a2_budgets = list(r["a2_leverage_temp"])
    lines.append("| Profile | Clean NW CV | " + " | ".join(f"boost={b}x" for b in a2_budgets) + " |")
    lines.append("|---|---|" + "---|" * len(a2_budgets))
    for p in profiles:
        clean_nw = _pct(c["baseline"][p]["nw_cv_rmse"]["median"])
        cells = [
            f"{_pct(r['a2_leverage_temp'][b][p]['nw_cv_rmse']['median'])} "
            f"(ASHRAE {r['a2_leverage_temp'][b][p]['share_passing_ashrae']:.0%})"
            for b in a2_budgets
        ]
        lines.append(f"| {p} | {clean_nw} | " + " | ".join(cells) + " |")

    lines += ["", "### 4. Attack B1 — Detection-time stealthy evasion", ""]
    b1a = r["b1_evasion"]["intermittent_weekend"]
    lines.append("| Profile | B1a Intermittent weekend evasion | B1b Creep p10 suppression evasion |")
    lines.append("|---|---|---|")
    b1b = r["b1_evasion"]["creep_quantile"]
    for p in profiles:
        b1b_str = (
            f"{_pct(b1b[p]['creep_evasion_rate'])} (events={b1b[p]['creep_events']}, "
            f"flag {_pct(b1b[p]['attacked_building_flag_rate'])})"
            if p in b1b
            else "—"
        )
        lines.append(f"| {p} | {_pct(b1a[p]['evasion_rate'])} | {b1b_str} |")

    lines += ["", "### 5. Attack C1 — Verification-time recovery spoofing (Raw FVR → Effective Guarded FVR)", ""]
    c1 = r["c1_verification_spoofing"]
    variants = list(c1)
    lines.append("| Profile | " + " | ".join(variants) + " |")
    lines.append("|---|" + "---|" * len(variants))
    for p in profiles:
        cells = []
        for v in variants:
            m = c1[v][p]
            if p == "ROBUST_TOWT_GUARDED":
                cells.append(f"{_pct(m['raw_fvr'])} → **{_pct(m['effective_fvr'])}** (TPR {_pct(m['guard_tpr'])})")
            else:
                cells.append(f"{_pct(m['raw_fvr'])} ({m['raw_false_verified']}/{m['n']})")
        lines.append(f"| {p} | " + " | ".join(cells) + " |")

    lines += ["", "### 6. Attack C2 — Split-conformal 90 % coverage collapse", ""]
    c2b = r["c2_conformal_collapse"]["bilateral_shift"]
    deltas = list(c2b)
    lines.append("| Profile | C2a fault spike (err / cov / TPR) | " + " | ".join(f"δ={d}" for d in deltas) + " |")
    lines.append("|---|---|" + "---|" * len(deltas))
    c2a = r["c2_conformal_collapse"]["fault_spike"]
    for p in profiles:
        sp = c2a[p]
        sp_str = f"{_pct(sp['median_abs_error'])} / {sp['calibrated_coverage']}"
        if p == "ROBUST_TOWT_GUARDED":
            sp_str += f" / TPR {_pct(sp['guard_tpr'])}"
        cells = []
        for d in deltas:
            m = c2b[d][p]
            if p == "ROBUST_TOWT_GUARDED":
                cells.append(
                    f"raw {m['calibrated_coverage']} (TPR {_pct(m['guard_tpr'])}, acc {m['accepted_coverage']})"
                )
            else:
                cells.append(f"{m['calibrated_coverage']} (err {_pct(m['median_abs_error'])})")
        lines.append(f"| {p} | {sp_str} | " + " | ".join(cells) + " |")
    lines.append("")
    return "\n".join(lines)
