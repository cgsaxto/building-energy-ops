"""Detection jobs: fit the baseline, then run ``NON_WORKING_DAY_HIGH_USAGE`` (docs/analytics.md §3).

``run`` takes a validated manifest and the extract bytes and returns ``results.json`` content, validated
against contracts/analysis/result.schema.json. Pure: no I/O, no clock.
"""

from __future__ import annotations

import datetime as dt

from analytics import baseline, contracts, creep, extract, integrity, robust_towt

CANDIDATE_TYPE = "NON_WORKING_DAY_HIGH_USAGE"
# Below this many complete non-working training days, the 24 non-working hour indicators have (almost) nothing
# to learn from, e.g. when every weekend of the window was an earlier candidate's (docs/analytics.md §3).
MIN_NON_WORKING_TRAINING_DAYS = 2
ROBUST_CREEP_QUANTILE = 25.0  # resists single-hour suppression within 00:00-05:00 (5 hours)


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
    their own (towt.temperature_groups), chosen in Phase 6b-2 together with the thresholds core-api sends.
    False only to compare with the shared-terms model. ``model``/``location``: the baseline (baseline.choose);
    LIGHTGBM is the ADR-0012 challenger, for evaluation. ``robust``/``integrity_guard``: optional M1 FDIA
    defenses (bounded-leverage IRLS, training-window drift quarantine, and night-hour consistency)."""
    contracts.validate(manifest, "manifest.schema.json")
    digest = extract.sha256(data)
    if digest != manifest["extract"]["sha256"]:
        raise extract.ContractViolationError("extract SHA-256 doesn't match the manifest")
    frame = extract.read(data, expected_rows=manifest["extract"]["rows"])  # ADR-0021: row count must match
    frame["complete"] = extract.complete(frame)
    p = manifest["parameters"]
    training_range = _dates(manifest["training"])
    evaluation_range = _dates(manifest["evaluation"])

    in_training = frame["local_date"].between(*training_range)
    training = frame[in_training & frame["complete"] & ~frame["excluded"]]
    evaluation = frame[frame["local_date"].between(*evaluation_range)].copy()

    min_hours = int(p["min_training_weeks"] * 168 * 0.8)
    result = {
        "schema_version": 1,
        "job_id": manifest["job_id"],
        "kind": manifest["kind"],
        "extract_sha256": digest,
        "model_version": model_version,
        "expected": [],
        "evaluated_days": [],
        "candidates": [],
        "skipped_days": [],
    }
    creep_quantile = ROBUST_CREEP_QUANTILE if integrity_guard else 10.0
    creep_candidate = creep.detect(frame, evaluation_range[1], p, quantile=creep_quantile)
    if integrity_guard and creep.enabled(p) and evaluation_range[1].weekday() == 6:
        creep_assessment = integrity.audit_creep_nights(
            frame, evaluation_range[1], int(p["creep_weeks"]), integrity_config
        )
        if integrity_out is not None:
            integrity_out["creep"] = creep_assessment.as_dict()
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
        result["skipped_days"] = [
            {"date": d.isoformat(), "reason": "NO_MODEL"} for d in sorted(evaluation["local_date"].unique())
        ]
        result["candidates"] = [creep_candidate] if creep_candidate else []
        contracts.validate(result, "result.schema.json")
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
    if integrity_guard:
        train_assessment = integrity.audit_training(training, fitted, chosen.predict, integrity_config)
        if train_assessment.quarantined_days:
            cleaned = integrity.quarantine_training(training, train_assessment, min_hours)
            if len(cleaned) < len(training):
                training = cleaned
                fitted = chosen.fit(training)
        if integrity_out is not None:
            integrity_out["training"] = train_assessment.as_dict()
            integrity_out["flagged"] = train_assessment.flagged or (
                integrity_out.get("creep", {}).get("status") == "SUSPECTED_TAMPERING"
            )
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

    non_working_days = _complete_non_working_days(frame[in_training], training, p)
    learnt_non_working = non_working_days >= MIN_NON_WORKING_TRAINING_DAYS
    predictable = evaluation[evaluation["air_temp_c"].notna()]
    if not learnt_non_working:  # no basis for non-working hours: don't publish them as expected consumption
        predictable = predictable[predictable["day_type"].ne("NON_WORKING")]
    prediction = chosen.predict(fitted, predictable)
    evaluation = evaluation.join(prediction)
    result["expected"] = [
        {
            "hour_start_utc": row.hour_start_utc.strftime("%Y-%m-%dT%H:%M:%SZ"),
            "expected_kwh": round(row.expected, 4),
            "lower_kwh": round(row.lower, 4),
            "upper_kwh": round(row.upper, 4),
        }
        for row in evaluation[evaluation["expected"].notna()].itertuples()
    ]

    days = []
    for date, hours in evaluation[evaluation["day_type"].eq("NON_WORKING")].groupby("local_date", sort=True):
        if not learnt_non_working:
            skipped = {"date": date.isoformat(), "reason": "NO_NON_WORKING_TRAINING_DAYS"}
            result["skipped_days"].append(skipped)
            continue
        share = float(hours["complete"].mean())
        if share < p["min_complete_share"]:
            result["skipped_days"].append({"date": date.isoformat(), "reason": "INCOMPLETE_DATA"})
            continue
        usable = hours[hours["complete"]]
        actual, expected = float(usable["kwh"].sum()), float(usable["expected"].sum())
        excess = actual - expected
        above = int((usable["kwh"] > usable["upper"]).sum())
        flagged = (
            excess >= max(p["rel_threshold"] * expected, p["abs_threshold_kwh"])
            and above >= p["min_hours_above"]
        )
        days.append(
            {
                "date": date,
                "actual_kwh": actual,
                "expected_kwh": expected,
                "excess_kwh": excess,
                "hours_above_upper": above,
                "complete_share": share,
                "flagged": flagged,
            }
        )

    result["evaluated_days"] = [_rounded(d) for d in days]
    skipped = result["skipped_days"]
    incomplete = {dt.date.fromisoformat(d["date"]) for d in skipped if d["reason"] == "INCOMPLETE_DATA"}
    result["candidates"] = [
        _candidate(evidence, unassessed)
        for evidence, unassessed in _flagged_runs(days, incomplete)
        if len(evidence) >= p["min_consecutive_days"]
    ]
    if creep_candidate:
        result["candidates"].append(creep_candidate)
    contracts.validate(result, "result.schema.json")
    return result


def _complete_non_working_days(window, training, p: dict) -> int:
    """Non-working days of the training window whose usable (complete, not excluded) hours are at least
    ``min_complete_share`` of the day's hours."""
    hours = window[window["day_type"].eq("NON_WORKING")].groupby("local_date").size()
    usable = training[training["day_type"].eq("NON_WORKING")].groupby("local_date").size()
    share = usable.reindex(hours.index, fill_value=0) / hours
    return int((share >= p["min_complete_share"]).sum())


def _dates(date_range: dict) -> tuple[dt.date, dt.date]:
    return dt.date.fromisoformat(date_range["from"]), dt.date.fromisoformat(date_range["to"])


def _flagged_runs(days: list[dict], incomplete: set[dt.date]) -> list[tuple[list[dict], list[dt.date]]]:
    """Runs of flagged non-working days on consecutive calendar dates (Sat + Sun, or a holiday weekend), each
    with the days inside it that couldn't be judged.

    A day skipped for ``INCOMPLETE_DATA`` between two flagged days of the same run of non-working dates
    doesn't break the run: the clock change's rejected HDF rows (ADR-0019) or a meter gap say nothing either
    way. It is part of the run's span but not of its evidence: it adds no kWh and doesn't count towards
    ``min_consecutive_days``. Only ``INCOMPLETE_DATA`` bridges; an evaluated day that isn't flagged, or a gap
    in the dates, ends the run. A run starts and ends on flagged days.
    """
    judged = [(d["date"], d) for d in days]
    entries = sorted(judged + [(date, None) for date in incomplete], key=lambda e: e[0])
    runs: list[tuple[list[dict], list[dt.date]]] = []
    evidence: list[dict] = []
    unassessed: list[dt.date] = []
    pending: list[dt.date] = []  # incomplete days after the run's last flagged day
    previous: dt.date | None = None

    def close() -> None:
        if evidence:
            runs.append((list(evidence), list(unassessed)))
        evidence.clear()
        unassessed.clear()
        pending.clear()

    for date, day in entries:
        consecutive = previous is not None and date == previous + dt.timedelta(days=1)
        if not consecutive:
            close()
        if day is None:
            if evidence:
                pending.append(date)
        elif day["flagged"]:
            unassessed.extend(pending)
            pending.clear()
            evidence.append(day)
        else:
            close()
        previous = date
    close()
    return runs


def _candidate(days: list[dict], unassessed: list[dt.date]) -> dict:
    """``days``: the evidence, one entry per judged day; ``unassessed``: inside first..last, not judged."""
    actual = sum(d["actual_kwh"] for d in days)
    expected = sum(d["expected_kwh"] for d in days)
    return {
        "type": CANDIDATE_TYPE,
        "first_day": days[0]["date"].isoformat(),
        "last_day": days[-1]["date"].isoformat(),
        "actual_kwh": round(actual, 3),
        "expected_kwh": round(expected, 3),
        "excess_kwh": round(actual - expected, 3),
        "score": round((actual - expected) / expected, 4) if expected > 0 else 0.0,
        "days": [_rounded(d) for d in days],
        "unassessed_days": [d.isoformat() for d in unassessed],
    }


def _rounded(day: dict) -> dict:
    return {
        **day,
        "date": day["date"].isoformat(),
        "actual_kwh": round(day["actual_kwh"], 3),
        "expected_kwh": round(day["expected_kwh"], 3),
        "excess_kwh": round(day["excess_kwh"], 3),
        "complete_share": round(day["complete_share"], 4),
    }
