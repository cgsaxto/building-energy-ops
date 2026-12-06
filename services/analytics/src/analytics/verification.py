"""Verification after a fix (docs/analytics.md §4, ADR-0014): recovery and savings, reported separately.

One model only, the normal-operation baseline (TOWT on weeks before the anomaly started). Both questions are
answered as excess over it:

* **recovery**: is the reporting period's excess back near zero, compared with the fault's excess?
* **savings**: what the fault's excess profile, had it persisted, would have added over the reporting period.

Affected days are the non-working days of the extract's ``day_type``, which core-api derives from the
organisation calendar (BLD-05), so a shutdown weekday counts. The day of ``resolved_at`` belongs to neither
period: the fault may have been fixed half-way through it.

Energy only: core-api prices it with the tariff valid on each day (BLD-03).
"""

from __future__ import annotations

import datetime as dt
from zoneinfo import ZoneInfo

import numpy as np
import pandas as pd

from analytics import baseline, contracts, extract, integrity, robust_towt, towt

DUBLIN = ZoneInfo("Europe/Dublin")


def run(
    manifest: dict,
    data: bytes,
    model_version: str,
    *,
    separate_non_working: bool = True,
    model: str = "TOWT",
    location: tuple[float, float] | None = None,
    robust: bool = False,
    robust_config: robust_towt.Config | None = None,
    gbm_parameters: dict | None = None,
    integrity_guard: bool = False,
    integrity_config: integrity.IntegrityConfig | None = None,
    integrity_out: dict | None = None,
) -> dict:
    """``separate_non_working``: TOWT with the non-working days' unoccupied hours on temperature terms of
    their own, as detection (towt.temperature_groups); chosen for verification in Phase 6c. False only to
    compare with the shared-terms model. ``robust``/``integrity_guard``: optional M1 FDIA defenses."""
    contracts.validate(manifest, "verification-manifest.schema.json")
    digest = extract.sha256(data)
    if digest != manifest["extract"]["sha256"]:
        raise extract.ContractViolationError("extract SHA-256 doesn't match the manifest")
    frame = extract.read(data, expected_rows=manifest["extract"]["rows"])
    frame["complete"] = extract.complete(frame)
    p = manifest["parameters"]
    training_range = _dates(manifest["training"])
    fault_from = dt.date.fromisoformat(manifest["fault"]["from"])
    resolved_on = dt.datetime.fromisoformat(manifest["resolved_at"]).astimezone(DUBLIN).date()
    reporting_range = _dates(manifest["reporting"])

    in_training = frame["local_date"].between(*training_range)
    training = frame[in_training & frame["complete"] & ~frame["excluded"]]
    affected = frame[frame["day_type"].eq("NON_WORKING")].copy()
    fault = affected[(affected["local_date"] >= fault_from) & (affected["local_date"] < resolved_on)]
    in_reporting = affected["local_date"].between(*reporting_range) & (affected["local_date"] > resolved_on)
    reporting = affected[in_reporting]

    result = {
        "schema_version": 1,
        "job_id": manifest["job_id"],
        "kind": "VERIFICATION",
        "extract_sha256": digest,
        "model_version": model_version,
        "seed": p["seed"],
    }

    min_hours = int(p["min_training_weeks"] * 168 * 0.8)
    if len(training) < min_hours:
        result["model"] = {
            "type": model,
            "status": "INSUFFICIENT_TRAINING_DATA",
            "training_hours": len(training),
            "parameters": 0,
            "cv_rmse": None,
            "nmbe": None,
            "passes_ashrae_g14": False,
        }
        result["low_confidence"] = True
        fault_days = _days(fault, None, p)
        report_days = _days(reporting, None, p)
        result.update(
            recovery_outcome="INSUFFICIENT_DATA",
            fault=_fault_summary(fault_days),
            reporting=_reporting_summary(reporting, report_days, None, None, None, False),
            savings=_not_estimable("NO_VALID_BASELINE"),
            naive=_naive(fault_days, report_days, resolved_on, p),
            days=_day_rows(fault_days, "FAULT") + _day_rows(report_days, "REPORTING"),
        )
        contracts.validate(result, "verification-result.schema.json")
        return result

    chosen = baseline.choose(
        frame,
        model,
        separate_non_working=separate_non_working,
        location=location,
        robust=robust,
        robust_config=robust_config,
        gbm_parameters=gbm_parameters,
    )
    fitted = chosen.fit(training)
    train_assessment = None
    if integrity_guard:
        train_assessment = integrity.audit_training(training, fitted, chosen.predict, integrity_config)
        if train_assessment.quarantined_days:
            cleaned = integrity.quarantine_training(training, train_assessment, min_hours)
            if len(cleaned) < len(training):
                training = cleaned
                fitted = chosen.fit(training)
    result["model"] = {
        "type": chosen.name,
        "status": "FITTED",
        "training_hours": fitted.hours,
        "parameters": fitted.parameters,
        "cv_rmse": round(float(fitted.cv_rmse), 4),
        "nmbe": round(float(fitted.nmbe), 4),
        "passes_ashrae_g14": fitted.passes_ashrae_g14,
    }
    result["low_confidence"] = not fitted.passes_ashrae_g14

    fault = _with_prediction(fault, fitted, chosen.predict)
    reporting = _with_prediction(reporting, fitted, chosen.predict)
    fault_days = _days(fault, fitted, p)
    report_days = _days(reporting, fitted, p)
    rng = np.random.default_rng(p["seed"])

    persisting = _persisting_excess(fault, reporting, fault_days, report_days, p, robust=robust)
    recovery, e_r, ci, reference = _recovery(fault_days, report_days, reporting, persisting, p, rng)
    result["recovery_outcome"] = recovery
    result["fault"] = _fault_summary(fault_days)
    adjusted = persisting is not None
    result["reporting"] = _reporting_summary(reporting, report_days, e_r, ci, reference, adjusted)

    savings, avoided_by_day = _savings(
        fitted,
        fault,
        reporting,
        fault_days,
        report_days,
        recovery,
        result["reporting"]["estimated_read_share"],
        p,
        rng,
        robust=robust,
    )
    result["savings"] = savings
    result["naive"] = _naive(fault_days, report_days, resolved_on, p)
    result["days"] = _day_rows(fault_days, "FAULT") + _day_rows(report_days, "REPORTING", avoided_by_day)
    contracts.validate(result, "verification-result.schema.json")
    if integrity_guard:
        ver_assessment = integrity.audit_verification(
            frame,
            training,
            fault_from,
            resolved_on,
            reporting_range,
            fitted,
            chosen.predict,
            result,
            integrity_config,
        )
        if integrity_out is not None:
            integrity_out["training"] = train_assessment.as_dict() if train_assessment else None
            integrity_out["verification"] = ver_assessment.as_dict()
            integrity_out["flagged"] = bool(
                (train_assessment and train_assessment.flagged) or ver_assessment.flagged
            )
    return result


# --- Days -----------------------------------------------------------------------------------------


def _with_prediction(hours: pd.DataFrame, model, predict) -> pd.DataFrame:
    hours = hours.copy()
    predictable = hours[hours["air_temp_c"].notna()]
    prediction = (
        predict(model, predictable)
        if len(predictable)
        else pd.DataFrame(columns=["expected", "lower", "upper"])
    )
    return hours.join(prediction)


def _days(hours: pd.DataFrame, model: towt.Model | None, p: dict) -> list[dict]:
    """Per affected day: whether it is complete enough to use, and actual vs normal expected over its usable
    hours."""
    days = []
    for date, h in hours.groupby("local_date", sort=True):
        share = float(h["complete"].mean())
        usable = h[h["complete"]]
        actual = float(usable["kwh"].sum())
        expected = float(usable["expected"].sum()) if model is not None else None
        days.append(
            {
                "date": date,
                "complete": share >= p["min_complete_share"],
                "actual_kwh": actual if len(usable) else None,
                "expected_kwh": expected if len(usable) else None,
                "excess_kwh": actual - expected if expected is not None and len(usable) else None,
            }
        )
    return days


def _complete(days: list[dict]) -> list[dict]:
    return [d for d in days if d["complete"] and d["excess_kwh"] is not None]


# --- Recovery (§4.2) ------------------------------------------------------------------------------


def _recovery(fault_days, report_days, reporting, persisting, p, rng):
    """§4.2. The fault reference F is what the fault would add per reporting day: with enough fault days for a
    temperature term, its profile predicted at the reporting hours' times and temperatures (``persisting``);
    otherwise the mean fault-day excess E_f, which can't separate a worse fault from colder weather, so
    WORSENED is only ever claimed against the weather-adjusted reference."""
    used = _complete(report_days)
    hours = len(reporting)
    complete_share = float(reporting["complete"].sum()) / hours if hours else 0.0
    if complete_share < p["min_complete_share"] or len(used) < p["min_reporting_days"]:
        return "INSUFFICIENT_DATA", None, None, None
    excess = np.array([d["excess_kwh"] for d in used])
    e_r = float(excess.mean())
    means = excess[rng.integers(0, len(excess), size=(p["bootstrap_iterations"], len(excess)))].mean(axis=1)
    ci = (float(np.percentile(means, 5)), float(np.percentile(means, 95)))
    fault_used = _complete(fault_days)
    e_f = float(np.mean([d["excess_kwh"] for d in fault_used])) if fault_used else None
    reference = persisting if persisting is not None else e_f
    band = _band_share(reporting)

    limit = p["abs_threshold_kwh"]
    if reference is not None:
        limit = max(p["recovered_rel_excess"] * reference, limit)
    if band >= p["recovered_band_share"] and ci[1] <= limit:
        return "RECOVERED", e_r, ci, reference
    if persisting is not None and ci[0] > persisting:
        return "WORSENED", e_r, ci, reference
    if reference is not None and e_r <= p["partial_rel_excess"] * reference:
        return "PARTIALLY_RECOVERED", e_r, ci, reference
    return "NOT_RECOVERED", e_r, ci, reference


def _persisting_excess(fault, reporting, fault_days, report_days, p, *, robust: bool = False) -> float | None:
    """Mean excess per complete reporting day that the fault would have added had it persisted, from its
    profile with a temperature term at the reporting hours' times and temperatures; None with too few fault
    days for a reliable temperature term."""
    fault_used = _complete(fault_days)
    report_used = _complete(report_days)
    if len(fault_used) < p["temperature_term_min_fault_days"] or not report_used:
        return None
    profile = _profile([_arrays(fault, d["date"]) for d in fault_used], with_temperature=True, robust=robust)
    per_day = []
    for d in report_used:
        hour, temp, _, _ = _arrays(reporting, d["date"])
        per_day.append(float(profile(hour, temp).sum()))
    return float(np.mean(per_day))


# --- Savings (§4.3) -------------------------------------------------------------------------------


def _savings(
    model,
    fault,
    reporting,
    fault_days,
    report_days,
    recovery,
    estimated_share,
    p,
    rng,
    *,
    robust: bool = False,
):
    fault_used = _complete(fault_days)
    report_used = _complete(report_days)
    reason = _why_not_estimable(model, fault_used, recovery)
    if reason:
        return _not_estimable(reason, len(fault_used)), {}

    # Per day, the usable hours as arrays: the bootstrap below resamples whole days many times.
    fault_by_day = {d["date"]: _arrays(fault, d["date"]) for d in fault_used}
    report_by_day = {d["date"]: _arrays(reporting, d["date"]) for d in report_used}
    fault_dates, report_dates = list(fault_by_day), list(report_by_day)
    with_temperature = len(fault_used) >= p["temperature_term_min_fault_days"]

    def avoided(day: dt.date, profile) -> float:
        hour, temp, kwh, expected = report_by_day[day]
        return float((expected + profile(hour, temp) - kwh).sum())

    profile = _profile([fault_by_day[d] for d in fault_dates], with_temperature, robust=robust)
    by_day = {d: avoided(d, profile) for d in report_dates}
    total = float(sum(by_day.values()))
    weeks = len({d.isocalendar()[:2] for d in fault_dates})
    estimated = (
        len(fault_used) >= p["estimated_min_fault_days"]
        and weeks >= p["estimated_min_fault_weeks"]
        and estimated_share <= p["estimated_max_estimated_share"]
    )
    ci_low = ci_high = None
    if estimated:
        # Joint day-block bootstrap: fault days for the profile, reporting days for what it is applied to.
        totals = []
        for _ in range(p["bootstrap_iterations"]):
            drawn = rng.integers(0, len(fault_dates), len(fault_dates))
            sample = _profile([fault_by_day[fault_dates[i]] for i in drawn], with_temperature, robust=robust)
            totals.append(
                sum(
                    avoided(report_dates[i], sample)
                    for i in rng.integers(0, len(report_dates), len(report_dates))
                )
            )
        ci_low, ci_high = float(np.percentile(totals, 5)), float(np.percentile(totals, 95))
    calibrated = _calibrated(total, ci_low, ci_high, p["ci_scale"]) if estimated else (None, None)
    return {
        "status": "ESTIMATED" if estimated else "INDICATIVE",
        "reason": None,
        "fault_days_used": len(fault_used),
        "fault_weeks": weeks,
        "temperature_term": with_temperature,
        "avoided_kwh": round(total, 3),
        "ci_low_kwh": None if calibrated[0] is None else round(calibrated[0], 3),
        "ci_high_kwh": None if calibrated[1] is None else round(calibrated[1], 3),
        "avoided_kwh_per_affected_day": round(total / len(report_dates), 3) if report_dates else None,
        "bootstrap_ci_low_kwh": None if ci_low is None else round(ci_low, 3),
        "bootstrap_ci_high_kwh": None if ci_high is None else round(ci_high, 3),
        "ci_scale": p["ci_scale"] if estimated else None,
    }, by_day


def _calibrated(estimate: float, low: float, high: float, scale: float) -> tuple[float, float]:
    """§4.3: the bootstrap interval with its half-widths times the split-conformal ``ci_scale``. The
    bootstrap only resamples days, so it misses systematic error (the fault period's weather isn't the
    reporting period's); the scale is fitted on independent benchmark cases so that 90 % of their true
    savings fall inside."""
    return estimate - scale * (estimate - low), estimate + scale * (high - estimate)


def _arrays(hours: pd.DataFrame, day: dt.date) -> tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    """A day's complete hours: local hour of day, temperature, actual and normal expected kWh."""
    h = hours[hours["complete"] & (hours["local_date"] == day)]
    return (
        (h["local_hour_of_week"] % 24).to_numpy(dtype=int),
        h["air_temp_c"].to_numpy(dtype=float),
        h["kwh"].to_numpy(dtype=float),
        h["expected"].to_numpy(dtype=float),
    )


def _profile(days: list, with_temperature: bool, *, robust: bool = False):
    """The fault excess profile x(h): mean excess by local hour of day over the given fault days, or, with
    enough fault days, by hour of day plus a linear temperature term (HVAC excess depends on the weather).

    With ``robust=True``, replaces OLS / mean with Huber IRLS / per-hour median so single-day fault-period
    inflation spikes cannot distort avoided savings.
    """
    hour = np.concatenate([d[0] for d in days])
    temp = np.concatenate([d[1] for d in days])
    excess = np.concatenate([d[2] - d[3] for d in days])
    if with_temperature:
        x = np.zeros((len(hour), 25))
        x[np.arange(len(hour)), hour] = 1.0
        x[:, 24] = temp
        beta, *_ = np.linalg.lstsq(x, excess, rcond=None)
        if robust and len(excess) > 25:
            for _ in range(5):
                r = excess - x @ beta
                scale = 1.4826 * float(np.median(np.abs(r)))
                if scale <= 1e-9:
                    break
                abs_u = np.abs(r) / scale
                w = np.clip(np.where(abs_u <= 1.345, 1.0, 1.345 / np.maximum(abs_u, 1e-12)), 1e-4, 1.0)
                sw = np.sqrt(w)
                beta, *_ = np.linalg.lstsq(x * sw[:, None], excess * sw, rcond=None)

        def with_weather(h: np.ndarray, t: np.ndarray) -> np.ndarray:
            return beta[h] + beta[24] * t

        return with_weather
    if robust:
        hours_0_23 = np.arange(24)
        if all(len(d[0]) == 24 and np.array_equal(d[0], hours_0_23) for d in days):
            matrix = np.vstack([d[2] - d[3] for d in days])
            means = np.median(matrix, axis=0)
        else:
            means = np.zeros(24)
            for h_idx in range(24):
                vals = excess[hour == h_idx]
                if vals.size:
                    means[h_idx] = float(np.median(vals))
    else:
        sums = np.bincount(hour, weights=excess, minlength=24)
        counts = np.bincount(hour, minlength=24)
        means = np.divide(sums, counts, out=np.zeros(24), where=counts > 0)

    def by_hour(h: np.ndarray, t: np.ndarray) -> np.ndarray:
        return means[h]

    return by_hour


def _why_not_estimable(model, fault_used: list[dict], recovery: str) -> str | None:
    """The first §4.3 NOT_ESTIMABLE rule that applies, or None. A fault still present saves nothing yet: the
    difference from "fault persisted" only measures how the fault changed, so it isn't reported as savings."""
    if not model.passes_ashrae_g14:
        return "NO_VALID_BASELINE"
    if not fault_used:
        return "NO_FAULT_DAYS"
    if recovery == "INSUFFICIENT_DATA":
        return "INSUFFICIENT_DATA"
    if recovery in ("NOT_RECOVERED", "WORSENED"):
        return "FAULT_NOT_RECOVERED"
    return None


def _not_estimable(reason: str, fault_days: int = 0) -> dict:
    return {
        "status": "NOT_ESTIMABLE",
        "reason": reason,
        "fault_days_used": fault_days,
        "fault_weeks": 0,
        "temperature_term": False,
        "avoided_kwh": None,
        "ci_low_kwh": None,
        "ci_high_kwh": None,
        "avoided_kwh_per_affected_day": None,
        "bootstrap_ci_low_kwh": None,
        "bootstrap_ci_high_kwh": None,
        "ci_scale": None,
    }


# --- Summaries ------------------------------------------------------------------------------------


def _fault_summary(fault_days: list[dict]) -> dict:
    used = _complete(fault_days)
    return {
        "affected_days": len(fault_days),
        "complete_days": len(used),
        "mean_excess_kwh": round(float(np.mean([d["excess_kwh"] for d in used])), 3) if used else None,
    }


def _reporting_summary(reporting: pd.DataFrame, report_days, e_r, ci, reference, weather_adjusted) -> dict:
    hours = len(reporting)
    present = float(reporting["intervals_present"].sum())
    return {
        "affected_days": len(report_days),
        "complete_days": len(_complete(report_days)),
        "complete_share": round(float(reporting["complete"].sum()) / hours, 4) if hours else 0.0,
        "mean_excess_kwh": None if e_r is None else round(e_r, 3),
        "ci_low_kwh": None if ci is None else round(ci[0], 3),
        "ci_high_kwh": None if ci is None else round(ci[1], 3),
        "band_share": None if e_r is None else round(_band_share(reporting), 4),
        "fault_reference_kwh": None if reference is None else round(reference, 3),
        "weather_adjusted": weather_adjusted,
        "estimated_read_share": (
            round(float(reporting["intervals_estimated"].sum()) / present, 4) if present else 0.0
        ),
    }


def _band_share(reporting: pd.DataFrame) -> float:
    usable = reporting[reporting["complete"]]
    return float(((usable["kwh"] >= usable["lower"]) & (usable["kwh"] <= usable["upper"])).mean())


def _naive(fault_days, report_days, resolved_on: dt.date, p: dict) -> dict:
    """Mean affected-day kWh in the window before vs after the fix, without weather adjustment (VER-05)."""
    window = dt.timedelta(days=p["naive_window_days"])
    before = [
        d["actual_kwh"]
        for d in fault_days
        if d["complete"] and d["actual_kwh"] is not None and d["date"] >= resolved_on - window
    ]
    after = [
        d["actual_kwh"]
        for d in report_days
        if d["complete"] and d["actual_kwh"] is not None and d["date"] <= resolved_on + window
    ]
    return {
        "before_mean_kwh": round(float(np.mean(before)), 3) if before else None,
        "after_mean_kwh": round(float(np.mean(after)), 3) if after else None,
        "before_days": len(before),
        "after_days": len(after),
    }


def _day_rows(days: list[dict], period: str, avoided: dict | None = None) -> list[dict]:
    def r(value):
        return None if value is None else round(value, 3)

    return [
        {
            "date": d["date"].isoformat(),
            "period": period,
            "complete": d["complete"],
            "actual_kwh": r(d["actual_kwh"]),
            "expected_kwh": r(d["expected_kwh"]),
            "excess_kwh": r(d["excess_kwh"]),
            "avoided_kwh": r((avoided or {}).get(d["date"])),
        }
        for d in days
    ]


def _dates(date_range: dict) -> tuple[dt.date, dt.date]:
    return dt.date.fromisoformat(date_range["from"]), dt.date.fromisoformat(date_range["to"])
