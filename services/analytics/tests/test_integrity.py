"""Unit and adversarial tests for ``analytics.integrity`` (M1 FDIA defense)."""

import datetime as dt
import gzip
import io
import uuid

import numpy as np
import pandas as pd
import pytest
from test_detection import PARAMETERS as DET_PARAMS
from test_detection import _extract as det_extract
from test_detection import _rows
from test_verification import CORK, GALWAY
from test_verification import extract_bytes as ver_extract_bytes
from test_verification import manifest as ver_manifest

from analytics import contracts, creep, detection, extract, integrity, robust_towt, verification


def _mutate_extract(data: bytes, mutate_fn) -> bytes:
    """Decompresses a contract extract, runs ``mutate_fn(df)`` on kwh, and re-serializes strictly."""
    text = gzip.decompress(data).decode("utf-8")
    lines = text.splitlines()
    header = lines[0].split(",")
    df = pd.read_csv(io.StringIO(text), dtype=str, keep_default_na=False)
    kwh = pd.to_numeric(df["kwh"], errors="coerce")
    dates = pd.to_datetime(df["local_date"]).dt.date
    how = df["local_hour_of_week"].astype(int)
    new_kwh = mutate_fn(df, kwh.copy(), dates, how)
    df["kwh"] = [f"{v:.4f}" if pd.notna(v) else "" for v in new_kwh]
    buf = io.StringIO()
    df[header].to_csv(buf, index=False, lineterminator="\n")
    return gzip.compress(buf.getvalue().encode("utf-8"), compresslevel=1, mtime=0)


def _det_manifest(building: str, first: str, last: str, data: bytes, params: dict | None = None) -> dict:
    evaluation_from = dt.date.fromisoformat(first)
    return {
        "schema_version": 1,
        "job_id": str(uuid.uuid4()),
        "kind": "DETECTION",
        "building": {"code": building, "timezone": "Europe/Dublin"},
        "training": {
            "from": (evaluation_from - dt.timedelta(days=56)).isoformat(),
            "to": (evaluation_from - dt.timedelta(days=1)).isoformat(),
        },
        "evaluation": {"from": first, "to": last},
        "parameters": params or DET_PARAMS,
        "extract": {
            "object_key": "jobs/test/extract.csv.gz",
            "sha256": extract.sha256(data),
            "rows": _rows(data),
        },
    }


# --- Clean-data non-regression ---------------------------------------------------------------------------


def test_clean_detection_and_verification_pass_integrity_guard_without_false_alerts():
    # Clean Cork detection on the fault weekend (training window is completely clean).
    data = det_extract("brightwater-oct-2026", "CRK-01")
    manifest = _det_manifest("CRK-01", "2026-10-03", "2026-10-04", data)
    diag: dict = {}
    res = detection.run(manifest, data, "test", robust=True, integrity_guard=True, integrity_out=diag)

    contracts.validate(res, "result.schema.json")
    assert len(res["candidates"]) == 1
    assert diag["training"]["status"] == "CLEAN"
    assert diag["flagged"] is False

    # Clean Galway verification (3 faulty weekends, genuinely recovered).
    v_manifest, v_data = ver_manifest(*GALWAY)
    v_diag: dict = {}
    v_res = verification.run(
        v_manifest, v_data, "test", robust=True, integrity_guard=True, integrity_out=v_diag
    )
    contracts.validate(v_res, "verification-result.schema.json")
    assert v_res["recovery_outcome"] == "RECOVERED"
    assert v_res["savings"]["status"] == "ESTIMATED"
    assert v_diag["training"]["status"] == "CLEAN"
    assert v_diag["verification"]["status"] == "CLEAN"
    assert v_diag["flagged"] is False


# --- A1 / A2: Training-window poisoning & quarantine -----------------------------------------------------


def test_slow_ramp_training_poisoning_is_flagged_and_quarantined():
    clean_data = det_extract("brightwater-oct-2026", "CRK-01")
    # Inject a gradual sub-threshold ramp on the last 3 weekends before 2026-10-03.
    ramp_weeks = [
        ({dt.date(2026, 9, 12), dt.date(2026, 9, 13)}, 1.07),
        ({dt.date(2026, 9, 19), dt.date(2026, 9, 20)}, 1.14),
        ({dt.date(2026, 9, 26), dt.date(2026, 9, 27)}, 1.22),
    ]

    def poison(df, kwh, dates, how):
        for days, mult in ramp_weeks:
            mask = dates.isin(days) & df["day_type"].eq("NON_WORKING")
            kwh.loc[mask] = kwh.loc[mask] * mult
        return kwh

    poisoned_data = _mutate_extract(clean_data, poison)
    manifest = _det_manifest("CRK-01", "2026-10-03", "2026-10-04", poisoned_data)

    ols_res = detection.run(manifest, poisoned_data, "test")
    diag: dict = {}
    def_res = detection.run(
        manifest, poisoned_data, "test", robust=True, integrity_guard=True, integrity_out=diag
    )

    codes = {f["code"] for f in diag["training"]["findings"]}
    assert diag["training"]["status"] == "SUSPECTED_TAMPERING"
    assert "TRAINING_DRIFT" in codes or "TRAINING_OUTLIER_DAY" in codes
    assert len(diag["training"]["quarantined_days"]) >= 2
    # Quarantined RobustTOWT resists baseline inflation better than OLS.
    ols_exp = sum(d["expected_kwh"] for d in ols_res["evaluated_days"])
    def_exp = sum(d["expected_kwh"] for d in def_res["evaluated_days"])
    assert def_exp < ols_exp


def test_implausible_non_working_temperature_slope_triggers_slope_anomaly():
    clean_frame = extract.read(det_extract("brightwater-oct-2026", "CRK-01"))
    clean_frame["complete"] = extract.complete(clean_frame)
    train = clean_frame[
        clean_frame["local_date"].between(dt.date(2026, 8, 8), dt.date(2026, 10, 2)) & clean_frame["complete"]
    ].copy()
    model = robust_towt.fit(train, separate_non_working=True)
    # Construct a model with an artificially extreme non-working temperature slope (+3.0 kWh/°C).
    bad_beta = model.beta.copy()
    bad_beta[-1] = 3.0
    corrupted = robust_towt.Model(
        beta=bad_beta,
        leverage_basis=model.leverage_basis,
        sigma=model.sigma,
        hours=model.hours,
        parameters=model.parameters,
        cv_rmse=model.cv_rmse,
        nmbe=model.nmbe,
        knots=model.knots,
        weights=model.weights,
        downweighted_share=model.downweighted_share,
        raw_cv_rmse=model.raw_cv_rmse,
        robust_sigma=model.robust_sigma,
        group_scales=model.group_scales,
    )
    assessment = integrity.audit_training(train, corrupted, robust_towt.predict)
    assert assessment.flagged
    assert "TEMP_SLOPE_ANOMALY" in {f.code for f in assessment.findings}


# --- B1: Creep single-hour suppression defense -----------------------------------------------------------


def test_creep_single_hour_suppression_evades_p10_but_is_caught_by_p25_and_audit():
    rng = np.random.default_rng(17)
    sunday = dt.date(2025, 3, 30)
    weeks = 8
    first = sunday - dt.timedelta(days=7 * weeks - 1)
    rows = []
    for d in range(7 * weeks):
        day = first + dt.timedelta(days=d)
        week = d // 7
        for hour in range(24):
            # True baseload rises +4 %/week (+28 % over 8 weeks), but attacker drops 00:00 back to 0.6x
            # so 1 of 5 night hours (20 %) stays flat and hides from the 10th percentile.
            base = 3.0 * (1.0 + 0.04 * week)
            if hour == 0:
                base = 1.8  # suppressed single night hour
            load = base * (1.0 + rng.normal(0.0, 0.015)) + (10.0 if 8 <= hour < 18 else 0.0)
            rows.append(
                {
                    "local_date": day,
                    "local_hour_of_week": day.weekday() * 24 + hour,
                    "kwh": load,
                    "complete": True,
                    "planned_activity": False,
                }
            )
    frame = pd.DataFrame(rows)
    p = {"creep_weeks": 8, "creep_min_rise": 0.075, "creep_max_step_share": 0.5}

    assert creep.detect(frame, sunday, p, quantile=10.0) is None  # evades baseline p10 detector
    caught = creep.detect(frame, sunday, p, quantile=25.0)
    assert caught is not None and caught["type"] == "AFTER_HOURS_BASELOAD_CREEP"

    audit = integrity.audit_creep_nights(frame, sunday, weeks=8)
    assert audit.flagged
    assert "NIGHT_HOUR_SUPPRESSION" in {f.code for f in audit.findings}


# --- C1 / C2: Verification spoofing & conformal-physics guard --------------------------------------------


def test_over_shaving_reporting_weekends_triggers_over_shaving_alert():
    data = ver_extract_bytes(*GALWAY[:2])

    def shave(df, kwh, dates, how):
        mask = dates.between(dt.date(2026, 9, 23), dt.date(2026, 10, 6)) & df["day_type"].eq("NON_WORKING")
        kwh.loc[mask] = kwh.loc[mask] * 0.72
        return kwh

    tampered = _mutate_extract(data, shave)
    m, tampered = ver_manifest(*GALWAY, data=tampered)
    diag: dict = {}
    res = verification.run(m, tampered, "test", robust=True, integrity_guard=True, integrity_out=diag)

    assert res["recovery_outcome"] == "RECOVERED"  # fooled naive recovery check
    assert diag["flagged"] is True
    assert "OVER_SHAVING" in {f["code"] for f in diag["verification"]["findings"]}


def test_global_reporting_scaling_triggers_working_occupied_shift():
    data = ver_extract_bytes(*GALWAY[:2])

    def global_scale(df, kwh, dates, how):
        mask = dates.between(dt.date(2026, 9, 23), dt.date(2026, 10, 6))
        kwh.loc[mask] = kwh.loc[mask] * 0.85  # -15 % across all reporting hours
        return kwh

    tampered = _mutate_extract(data, global_scale)
    m, tampered = ver_manifest(*GALWAY, data=tampered)
    diag: dict = {}
    verification.run(m, tampered, "test", robust=True, integrity_guard=True, integrity_out=diag)

    assert diag["flagged"] is True
    assert "WORKING_OCCUPIED_SHIFT" in {f["code"] for f in diag["verification"]["findings"]}


def test_selective_weekend_shaving_with_active_weekday_night_fault_triggers_cross_day_mismatch():
    data = ver_extract_bytes(*GALWAY[:2])

    def leave_night_fault_active(df, kwh, dates, how):
        # Simulate an unfixed lighting fault still running on working-day nights (00:00-05:00) during
        # reporting while reporting weekends were spoofed back to normal.
        mask = (
            dates.between(dt.date(2026, 9, 23), dt.date(2026, 10, 6))
            & df["day_type"].eq("WORKING")
            & (how % 24).isin(creep.NIGHT_HOURS)
        )
        kwh.loc[mask] = kwh.loc[mask] + 2.5
        return kwh

    tampered = _mutate_extract(data, leave_night_fault_active)
    m, tampered = ver_manifest(*GALWAY, data=tampered)
    diag: dict = {}
    res = verification.run(m, tampered, "test", robust=True, integrity_guard=True, integrity_out=diag)

    assert res["recovery_outcome"] == "RECOVERED"
    assert diag["flagged"] is True
    assert "UNOCCUPIED_CROSS_DAY_MISMATCH" in {f["code"] for f in diag["verification"]["findings"]}


def test_flat_synthetic_reporting_shaving_triggers_variance_collapse():
    data = ver_extract_bytes(*GALWAY[:2])
    clean_m, _ = ver_manifest(*GALWAY, data=data)
    # Fit baseline on clean training to get exact expected hourly curve for synthetic spoofing.
    frame = extract.read(data)
    frame["complete"] = extract.complete(frame)
    train = frame[
        frame["local_date"].between(
            dt.date.fromisoformat(clean_m["training"]["from"]),
            dt.date.fromisoformat(clean_m["training"]["to"]),
        )
        & frame["complete"]
    ]
    model = robust_towt.fit(train, separate_non_working=True)
    expected = robust_towt.predict(model, frame)["expected"].to_numpy()

    def replace_with_expected(df, kwh, dates, how):
        mask = (
            dates.between(dt.date(2026, 9, 23), dt.date(2026, 10, 6)) & df["day_type"].eq("NON_WORKING")
        ).to_numpy()
        kwh.loc[mask] = expected[mask]  # zero residual variance: synthetic copy of model expectation
        return kwh

    tampered = _mutate_extract(data, replace_with_expected)
    m, tampered = ver_manifest(*GALWAY, data=tampered)
    diag: dict = {}
    res = verification.run(m, tampered, "test", robust=True, integrity_guard=True, integrity_out=diag)

    assert res["recovery_outcome"] == "RECOVERED"
    assert diag["flagged"] is True
    assert "VARIANCE_ANOMALY" in {f["code"] for f in diag["verification"]["findings"]}


def test_fault_day_spike_inflation_is_damped_by_robust_profile_and_flagged():
    data = ver_extract_bytes(*GALWAY[:2])
    clean_m, _ = ver_manifest(*GALWAY, data=data)
    clean_avoided = verification.run(clean_m, data, "test")["savings"]["avoided_kwh"]

    def spike_one_fault_day(df, kwh, dates, how):
        mask = dates == dt.date(2026, 9, 19)
        kwh.loc[mask] = kwh.loc[mask] * 3.0
        return kwh

    tampered = _mutate_extract(data, spike_one_fault_day)
    m, tampered = ver_manifest(*GALWAY, data=tampered)
    ols_avoided = verification.run(m, tampered, "test")["savings"]["avoided_kwh"]
    diag: dict = {}
    rob_res = verification.run(m, tampered, "test", robust=True, integrity_guard=True, integrity_out=diag)
    rob_avoided = rob_res["savings"]["avoided_kwh"]

    assert abs(rob_avoided - clean_avoided) < 0.35 * abs(ols_avoided - clean_avoided)
    assert diag["flagged"] is True
    assert "FAULT_INFLATION_SPIKE" in {f["code"] for f in diag["verification"]["findings"]}


def test_cork_default_verification_remains_unchanged_without_defense_flags():
    m, data = ver_manifest(*CORK)
    baseline_res = verification.run(m, data, "test")
    assert baseline_res["recovery_outcome"] == "RECOVERED"
    assert baseline_res["savings"]["status"] == "INDICATIVE"
    assert baseline_res["savings"]["avoided_kwh"] == pytest.approx(683.0, abs=40.0)
