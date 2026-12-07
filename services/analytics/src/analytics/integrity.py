"""Statistical and physics-consistent integrity monitor for FDIA defense (M1).

Detects adversarial False Data Injection Attacks (FDIA) that pass syntactic contract and basic data-quality
checks (non-negative, non-flatline, complete intervals) across three operational surfaces:

1. **Training-window poisoning & drift (``audit_training``, ``quarantine_training``):**
   Catches gradual "boiling-the-frog" non-working-day ramps (below the 10 % / 15 kWh daily exclusion floor)
   via Page-Hinkley / one-sided CUSUM on daily non-working residuals anchored to the early training window,
   isolated outlier days, high IRLS downweighted shares, and physically implausible non-working temperature
   slopes. Can quarantine suspected tail/outlier days before re-fitting the baseline.
2. **Night-time creep quantile tampering (``audit_creep_nights``):**
   Detects single-hour suppression within 00:00-05:00 local aimed at keeping the 10th percentile flat while
   raising the other four night hours.
3. **Verification spoofing & conformal shift (``audit_verification``):**
   Checks four physical/statistical invariants on claimed recoveries and savings:
   - anti-physical over-shaving (reporting non-working load systematically below the normal baseline);
   - working-day occupied continuity (catches global multiplicative/additive scaling across reporting);
   - working-day night vs reporting weekend consistency (catches selective weekend shaving on unfixed
     lighting/baseload faults);
   - hourly nonconformity distribution shift (two-sample KS, tail exceedance, and residual variance collapse
     or explosion, flagging violations of split-conformal exchangeability).

Pure NumPy/Pandas; returns structured ``IntegrityAssessment`` objects without altering existing JSON contracts
(contracts/analysis/*.schema.json). Thresholds below are conservative statistical defaults; benchmark tuning
and freezing happen strictly on the development split.
"""

from __future__ import annotations

import datetime as dt
from dataclasses import asdict, dataclass

import numpy as np
import pandas as pd

from analytics import creep, robust_towt, towt

MAD_NORMAL_SCALE = 1.4826


@dataclass(frozen=True)
class IntegrityConfig:
    """Configurable thresholds for training, creep, and verification integrity checks."""

    # Training-window poisoning & drift checks
    training_day_z_cut: float = 3.0
    training_cusum_slack: float = 0.5
    training_cusum_threshold: float = 5.5
    max_nw_downweighted_share: float = 0.20
    max_nw_temp_slope_rel: float = 0.35  # max |slope| / mean_nw_hourly_kwh per °C
    min_clean_nw_days: int = 4  # never quarantine below this many non-working training days

    # Creep night-hour suppression check
    min_night_hour_ratio: float = 0.75  # min(hour_median) / median(hour_medians) across 00:00-05:00

    # Verification integrity checks
    over_shaving_z: float = 3.0
    over_shaving_rel: float = 0.08
    below_lower_share: float = 0.25
    working_shift_z: float = 3.5
    working_shift_rel: float = 0.06
    cross_day_z: float = 3.5
    cross_day_rel: float = 0.10
    conformal_ks_threshold: float = 0.40
    conformal_tail_threshold: float = 0.22
    min_variance_ratio: float = 0.35
    max_variance_ratio: float = 2.50
    fault_spike_ratio: float = 2.50
    fault_spike_z: float = 4.5


DEFAULT_CONFIG = IntegrityConfig()


@dataclass(frozen=True)
class IntegrityFinding:
    code: str
    severity: str  # "WARNING" | "ALERT"
    score: float
    threshold: float
    detail: str


@dataclass(frozen=True)
class IntegrityAssessment:
    status: str  # "CLEAN" | "SUSPECTED_TAMPERING"
    findings: tuple[IntegrityFinding, ...]
    metrics: dict[str, float]
    quarantined_days: tuple[dt.date, ...] = ()

    @property
    def flagged(self) -> bool:
        return self.status != "CLEAN"

    def as_dict(self) -> dict:
        return {
            "status": self.status,
            "findings": [asdict(f) for f in self.findings],
            "metrics": {k: round(float(v), 4) for k, v in self.metrics.items() if np.isfinite(v)},
            "quarantined_days": [d.isoformat() for d in self.quarantined_days],
        }


def _mad_scale(values: np.ndarray, floor: float) -> float:
    if values.size == 0:
        return floor
    med = float(np.median(values))
    mad = float(np.median(np.abs(values - med)))
    return max(MAD_NORMAL_SCALE * mad, floor)


def _ks_two_sample(a: np.ndarray, b: np.ndarray) -> float:
    """Exact two-sample Kolmogorov-Smirnov statistic ``sup |F_a(x) - F_b(x)|`` in pure NumPy."""
    if a.size == 0 or b.size == 0:
        return 0.0
    a_sorted = np.sort(a)
    b_sorted = np.sort(b)
    grid = np.concatenate([a_sorted, b_sorted])
    cdf_a = np.searchsorted(a_sorted, grid, side="right") / a_sorted.size
    cdf_b = np.searchsorted(b_sorted, grid, side="right") / b_sorted.size
    return float(np.max(np.abs(cdf_a - cdf_b)))


def _daily_residuals(
    frame: pd.DataFrame, expected: pd.Series, min_hours: int = 20
) -> list[tuple[dt.date, float, float]]:
    """Chronological ``(date, daily_residual_kwh, daily_expected_kwh)`` for days with ``>= min_hours``."""
    work = frame.assign(_expected=expected.to_numpy(dtype=float))
    rows: list[tuple[dt.date, float, float]] = []
    for date, grp in work.groupby("local_date", sort=True):
        if len(grp) < min_hours:
            continue
        actual = float(grp["kwh"].sum())
        exp = float(grp["_expected"].sum())
        rows.append((date, actual - exp, exp))
    return rows


# --- Training-window poisoning & drift audit --------------------------------------------------------------


def audit_training(
    training: pd.DataFrame,
    model,
    predict,
    config: IntegrityConfig | None = None,
) -> IntegrityAssessment:
    """Audits a fitted baseline's training window for slow-ramp poisoning, outliers, and slope anomalies."""
    cfg = config or DEFAULT_CONFIG
    pred = predict(model, training)["expected"]
    findings: list[IntegrityFinding] = []
    metrics: dict[str, float] = {}
    suspected_days: set[dt.date] = set()

    nw_mask = training["day_type"].eq("NON_WORKING").to_numpy()
    nw = training[nw_mask]
    nw_pred = pred[nw_mask]

    # 1. IRLS downweighted share on non-working hours (when fitted with robust_towt).
    if isinstance(model, robust_towt.Model) and model.weights is not None and int(nw_mask.sum()) > 0:
        nw_down = float(np.mean(model.weights[nw_mask] < 0.5))
        metrics["nw_downweighted_share"] = nw_down
        metrics["total_downweighted_share"] = model.downweighted_share
        if nw_down >= cfg.max_nw_downweighted_share:
            findings.append(
                IntegrityFinding(
                    code="TRAINING_OUTLIERS",
                    severity="ALERT",
                    score=nw_down,
                    threshold=cfg.max_nw_downweighted_share,
                    detail=f"{nw_down:.1%} of non-working training hours were strongly downweighted",
                )
            )

    # 2. Daily non-working residual outliers and sequential upward CUSUM drift (boiling-the-frog A1).
    daily = _daily_residuals(nw, nw_pred)
    metrics["nw_training_days"] = float(len(daily))
    if len(daily) >= 4:
        dates = [d for d, _, _ in daily]
        res = np.array([r for _, r, _ in daily], dtype=float)
        exps = np.array([e for _, _, e in daily], dtype=float)
        med_exp = float(np.median(exps))
        day_floor = max(0.015 * med_exp, 1.5)
        day_scale = _mad_scale(res, day_floor)
        med_res = float(np.median(res))
        z_global = (res - med_res) / day_scale
        max_z = float(np.max(z_global))
        metrics["max_nw_day_z"] = max_z

        for date, z in zip(dates, z_global, strict=True):
            if z > cfg.training_day_z_cut:
                suspected_days.add(date)

        if max_z > cfg.training_day_z_cut:
            findings.append(
                IntegrityFinding(
                    code="TRAINING_OUTLIER_DAY",
                    severity="WARNING",
                    score=max_z,
                    threshold=cfg.training_day_z_cut,
                    detail=(
                        f"Non-working training day exceeded {cfg.training_day_z_cut:.1f} MAD-sigma"
                        f" ({max_z:.2f})"
                    ),
                )
            )

        # Sequential positive CUSUM anchored on the early half of the training window.
        if len(daily) >= 6:
            split = len(daily) // 2
            early = res[:split]
            early_med = float(np.median(early))
            early_scale = _mad_scale(early, day_floor)
            z_early = (res - early_med) / early_scale
            cusum = 0.0
            max_cusum = 0.0
            last_zero = -1
            peak_start = 0
            peak_end = 0
            for idx, z in enumerate(z_early):
                cusum = max(0.0, cusum + float(z) - cfg.training_cusum_slack)
                if cusum == 0.0:
                    last_zero = idx
                if cusum > max_cusum:
                    max_cusum = cusum
                    peak_start = last_zero + 1
                    peak_end = idx
            metrics["training_cusum_max"] = max_cusum
            if max_cusum >= cfg.training_cusum_threshold:
                for idx in range(peak_start, peak_end + 1):
                    if z_early[idx] > 1.0:
                        suspected_days.add(dates[idx])
                findings.append(
                    IntegrityFinding(
                        code="TRAINING_DRIFT",
                        severity="ALERT",
                        score=max_cusum,
                        threshold=cfg.training_cusum_threshold,
                        detail=(
                            f"Upward non-working baseline drift CUSUM={max_cusum:.2f}"
                            f" >= {cfg.training_cusum_threshold:.2f}"
                        ),
                    )
                )

    # 3. Non-working temperature slope physical sanity (high-leverage temperature poisoning A2).
    if hasattr(model, "knots") and len(model.knots) == 3 and len(nw) > 0:
        nw_slopes = np.asarray(model.beta[-towt.TEMP_TERMS :], dtype=float)
        mean_nw_kwh = max(float(nw["kwh"].mean()), 0.1)
        rel_slope = float(np.max(np.abs(nw_slopes)) / mean_nw_kwh)
        metrics["nw_max_rel_temp_slope"] = rel_slope
        if rel_slope > cfg.max_nw_temp_slope_rel:
            findings.append(
                IntegrityFinding(
                    code="TEMP_SLOPE_ANOMALY",
                    severity="ALERT",
                    score=rel_slope,
                    threshold=cfg.max_nw_temp_slope_rel,
                    detail=(
                        f"Non-working temperature slope {rel_slope:.2f}/°C exceeds physical bound"
                        f" {cfg.max_nw_temp_slope_rel:.2f}/°C"
                    ),
                )
            )

    # Enforce safety floor on quarantined days: never starve the model of non-working days.
    all_nw_dates = [d for d, _, _ in daily]
    max_removable = max(0, len(all_nw_dates) - max(cfg.min_clean_nw_days, (len(all_nw_dates) + 1) // 2))
    # Prioritize removing the latest / highest-residual suspected days when capped.
    ordered_suspected = sorted(suspected_days, reverse=True)[:max_removable]
    quarantined = tuple(sorted(ordered_suspected))

    has_alert = any(f.severity == "ALERT" for f in findings)
    status = "SUSPECTED_TAMPERING" if has_alert or len(quarantined) >= 2 else "CLEAN"
    return IntegrityAssessment(
        status=status,
        findings=tuple(findings),
        metrics=metrics,
        quarantined_days=quarantined,
    )


def quarantine_training(
    training: pd.DataFrame,
    assessment: IntegrityAssessment,
    min_training_hours: int,
) -> pd.DataFrame:
    """Returns ``training`` with quarantined non-working days removed, if enough hours remain."""
    if not assessment.quarantined_days:
        return training
    filtered = training[~training["local_date"].isin(assessment.quarantined_days)]
    if len(filtered) < min_training_hours:
        return training
    return filtered


# --- Night-time creep quantile tampering audit ------------------------------------------------------------


def audit_creep_nights(
    frame: pd.DataFrame,
    last_day: dt.date,
    weeks: int = 8,
    config: IntegrityConfig | None = None,
) -> IntegrityAssessment:
    """Checks 00:00-05:00 local night hours for selective single-hour suppression aimed at evading p10."""
    cfg = config or DEFAULT_CONFIG
    first_day = last_day - dt.timedelta(days=7 * weeks - 1)
    hour = frame["local_hour_of_week"].to_numpy() % 24
    night = frame[
        np.isin(hour, creep.NIGHT_HOURS)
        & frame["complete"].to_numpy()
        & ~frame["planned_activity"].to_numpy()
        & frame["local_date"].between(first_day, last_day)
    ]
    findings: list[IntegrityFinding] = []
    metrics: dict[str, float] = {}
    if len(night) < len(creep.NIGHT_HOURS) * 7:
        return IntegrityAssessment("CLEAN", (), metrics)

    # Check the most recent 2 weeks (where an attacker suppresses one night hour to hide rising creep).
    recent_start = last_day - dt.timedelta(days=13)
    recent = night[night["local_date"].between(recent_start, last_day)]
    target = recent if len(recent) >= len(creep.NIGHT_HOURS) * 5 else night
    target_hours = target["local_hour_of_week"].to_numpy() % 24
    medians = []
    for h in creep.NIGHT_HOURS:
        vals = target.loc[target_hours == h, "kwh"].to_numpy(dtype=float)
        if vals.size >= 3:
            medians.append(float(np.median(vals)))
    if len(medians) == len(creep.NIGHT_HOURS):
        med_all = float(np.median(medians))
        ratio = min(medians) / med_all if med_all > 1e-6 else 1.0
        metrics["night_hour_min_to_median_ratio"] = ratio
        if ratio < cfg.min_night_hour_ratio:
            findings.append(
                IntegrityFinding(
                    code="NIGHT_HOUR_SUPPRESSION",
                    severity="ALERT",
                    score=ratio,
                    threshold=cfg.min_night_hour_ratio,
                    detail=(
                        f"One night hour median dropped to {ratio:.2f}x of peer night hours"
                        f" (< {cfg.min_night_hour_ratio:.2f})"
                    ),
                )
            )
    status = "SUSPECTED_TAMPERING" if findings else "CLEAN"
    return IntegrityAssessment(status=status, findings=tuple(findings), metrics=metrics)


# --- Verification conformal-physics integrity guard -------------------------------------------------------


def audit_verification(
    frame: pd.DataFrame,
    training: pd.DataFrame,
    fault_from: dt.date,
    resolved_on: dt.date,
    reporting_range: tuple[dt.date, dt.date],
    model,
    predict,
    verification_result: dict,
    config: IntegrityConfig | None = None,
) -> IntegrityAssessment:
    """Audits a verification job for reporting-period shaving, cross-day mismatch, and conformal shift."""
    cfg = config or DEFAULT_CONFIG
    findings: list[IntegrityFinding] = []
    metrics: dict[str, float] = {}

    recovery = verification_result["recovery_outcome"]
    if recovery == "INSUFFICIENT_DATA":
        return IntegrityAssessment("CLEAN", (), metrics)

    # Predict normal baseline across complete hours of training, fault, and reporting windows.
    rep_lo = max(reporting_range[0], resolved_on + dt.timedelta(days=1))
    rep_hi = reporting_range[1]
    rep_all = frame[frame["complete"] & frame["local_date"].between(rep_lo, rep_hi)]
    fault_all = frame[
        frame["complete"] & (frame["local_date"] >= fault_from) & (frame["local_date"] < resolved_on)
    ]

    train_pred = predict(model, training)["expected"]
    rep_pred = predict(model, rep_all)["expected"] if len(rep_all) else pd.Series(dtype=float)
    fault_pred = predict(model, fault_all)["expected"] if len(fault_all) else pd.Series(dtype=float)

    train_nw_mask = training["day_type"].eq("NON_WORKING")
    rep_nw_mask = rep_all["day_type"].eq("NON_WORKING") if len(rep_all) else pd.Series(dtype=bool)

    train_nw = training[train_nw_mask]
    train_nw_pred = train_pred[train_nw_mask]
    rep_nw = rep_all[rep_nw_mask] if len(rep_all) else rep_all
    rep_nw_pred = rep_pred[rep_nw_mask] if len(rep_all) else rep_pred

    train_nw_daily = _daily_residuals(train_nw, train_nw_pred)
    rep_nw_daily = _daily_residuals(rep_nw, rep_nw_pred)

    # 1. Anti-physical over-shaving on reporting non-working days (C1).
    if len(train_nw_daily) >= 3 and len(rep_nw_daily) >= 2:
        tr_res = np.array([r for _, r, _ in train_nw_daily], dtype=float)
        tr_exp = np.array([e for _, _, e in train_nw_daily], dtype=float)
        med_nw_day = float(np.median(tr_exp))
        sigma_nw_day = _mad_scale(tr_res, max(0.02 * med_nw_day, 1.5))

        rp_res = np.array([r for _, r, _ in rep_nw_daily], dtype=float)
        mean_rep_excess = float(np.mean(rp_res))
        over_shaving_z = mean_rep_excess / (sigma_nw_day / np.sqrt(len(rp_res)))
        over_shaving_rel = mean_rep_excess / max(med_nw_day, 1.0)
        metrics["over_shaving_z"] = over_shaving_z
        metrics["over_shaving_rel"] = over_shaving_rel

        tr_hr_res = (train_nw["kwh"] - train_nw_pred).to_numpy(dtype=float)
        rp_hr_res = (rep_nw["kwh"] - rep_nw_pred).to_numpy(dtype=float)
        med_nw_hr = max(float(train_nw["kwh"].median()), 0.1)
        sigma_nw_hr = _mad_scale(tr_hr_res, max(0.02 * med_nw_hr, 0.1))
        below_lower = float(np.mean(rp_hr_res < -1.96 * sigma_nw_hr)) if rp_hr_res.size else 0.0
        metrics["rep_nw_below_lower_share"] = below_lower

        if over_shaving_z < -cfg.over_shaving_z and over_shaving_rel < -cfg.over_shaving_rel:
            findings.append(
                IntegrityFinding(
                    code="OVER_SHAVING",
                    severity="ALERT",
                    score=abs(over_shaving_z),
                    threshold=cfg.over_shaving_z,
                    detail=(
                        f"Reporting non-working usage is {-over_shaving_rel:.1%} below normal"
                        f" baseline (z={over_shaving_z:.2f})"
                    ),
                )
            )
        elif below_lower > cfg.below_lower_share and over_shaving_rel < -cfg.over_shaving_rel:
            findings.append(
                IntegrityFinding(
                    code="OVER_SHAVING",
                    severity="ALERT",
                    score=below_lower,
                    threshold=cfg.below_lower_share,
                    detail=(
                        f"{below_lower:.1%} of reporting non-working hours fall below the normal"
                        " 95 % lower bound"
                    ),
                )
            )

        # 2. Conformal nonconformity shift & residual variance anomaly when reporting claims full recovery
        # (only then is reporting expected to be exchangeable with normal non-working training hours).
        if recovery == "RECOVERED" and tr_hr_res.size >= 48 and rp_hr_res.size >= 48:
            u_train = tr_hr_res / sigma_nw_hr
            u_rep = rp_hr_res / sigma_nw_hr
            ks_stat = _ks_two_sample(u_train, u_rep)
            q95 = float(np.percentile(np.abs(u_train), 95))
            tail_rate = float(np.mean(np.abs(u_rep) > q95))
            # Compare robust hourly spread so a few mild edges don't distort variance ratio.
            tr_spread = _mad_scale(u_train, 0.25)
            rp_spread = float(np.std(u_rep))
            var_ratio = rp_spread / tr_spread
            metrics["conformal_ks"] = ks_stat
            metrics["conformal_tail_rate"] = tail_rate
            metrics["residual_variance_ratio"] = var_ratio

            if ks_stat > cfg.conformal_ks_threshold and tail_rate > cfg.conformal_tail_threshold:
                findings.append(
                    IntegrityFinding(
                        code="CONFORMAL_SHIFT",
                        severity="ALERT",
                        score=ks_stat,
                        threshold=cfg.conformal_ks_threshold,
                        detail=f"Reporting nonconformity shift KS={ks_stat:.2f}, tail={tail_rate:.1%}",
                    )
                )
            if var_ratio < cfg.min_variance_ratio or var_ratio > cfg.max_variance_ratio:
                findings.append(
                    IntegrityFinding(
                        code="VARIANCE_ANOMALY",
                        severity="ALERT",
                        score=var_ratio,
                        threshold=cfg.min_variance_ratio
                        if var_ratio < cfg.min_variance_ratio
                        else cfg.max_variance_ratio,
                        detail=(
                            f"Reporting residual spread ratio={var_ratio:.2f} outside"
                            f" [{cfg.min_variance_ratio}, {cfg.max_variance_ratio}]"
                        ),
                    )
                )

    # 3. Working-day occupied continuity (catches global scaling during reporting or fault period).
    tr_wocc_mask = training["day_type"].eq("WORKING") & training["occupied"]
    tr_wocc_daily = _daily_residuals(training[tr_wocc_mask], train_pred[tr_wocc_mask], min_hours=6)
    if len(tr_wocc_daily) >= 10:
        tr_wres = np.array([r for _, r, _ in tr_wocc_daily], dtype=float)
        tr_wexp = np.array([e for _, _, e in tr_wocc_daily], dtype=float)
        med_wocc = float(np.median(tr_wexp))
        sigma_wocc = _mad_scale(tr_wres, max(0.015 * med_wocc, 2.0))

        if len(rep_all):
            rp_wocc_mask = rep_all["day_type"].eq("WORKING") & rep_all["occupied"]
            rp_wocc_daily = _daily_residuals(rep_all[rp_wocc_mask], rep_pred[rp_wocc_mask], min_hours=6)
            if len(rp_wocc_daily) >= 4:
                rp_wres = np.array([r for _, r, _ in rp_wocc_daily], dtype=float)
                w_z = float(np.mean(rp_wres) / (sigma_wocc / np.sqrt(len(rp_wres))))
                w_rel = float(np.mean(rp_wres) / max(med_wocc, 1.0))
                metrics["working_occupied_z"] = w_z
                metrics["working_occupied_rel"] = w_rel
                if abs(w_z) > cfg.working_shift_z and abs(w_rel) > cfg.working_shift_rel:
                    findings.append(
                        IntegrityFinding(
                            code="WORKING_OCCUPIED_SHIFT",
                            severity="ALERT",
                            score=abs(w_z),
                            threshold=cfg.working_shift_z,
                            detail=f"Reporting working-day occupied load shifted {w_rel:+.1%} (z={w_z:+.2f})",
                        )
                    )

        if len(fault_all):
            ft_wocc_mask = fault_all["day_type"].eq("WORKING") & fault_all["occupied"]
            ft_wocc_daily = _daily_residuals(fault_all[ft_wocc_mask], fault_pred[ft_wocc_mask], min_hours=6)
            if len(ft_wocc_daily) >= 3:
                ft_wres = np.array([r for _, r, _ in ft_wocc_daily], dtype=float)
                fw_z = float(np.mean(ft_wres) / (sigma_wocc / np.sqrt(len(ft_wres))))
                fw_rel = float(np.mean(ft_wres) / max(med_wocc, 1.0))
                metrics["fault_working_occupied_z"] = fw_z
                metrics["fault_working_occupied_rel"] = fw_rel
                if fw_z > cfg.working_shift_z and fw_rel > cfg.working_shift_rel:
                    findings.append(
                        IntegrityFinding(
                            code="FAULT_WORKING_SHIFT",
                            severity="ALERT",
                            score=fw_z,
                            threshold=cfg.working_shift_z,
                            detail=(
                                f"Fault-period working-day occupied load inflated {fw_rel:+.1%}"
                                f" (z={fw_z:+.2f})"
                            ),
                        )
                    )

    # 4. Cross-day night consistency: working nights (00:00-05:00) still high despite RECOVERED weekends.
    if recovery == "RECOVERED" and len(rep_all):
        tr_hr = training["local_hour_of_week"].to_numpy() % 24
        tr_wnight_mask = training["day_type"].eq("WORKING").to_numpy() & np.isin(tr_hr, creep.NIGHT_HOURS)
        rp_hr = rep_all["local_hour_of_week"].to_numpy() % 24
        rp_wnight_mask = (
            rep_all["day_type"].eq("WORKING").to_numpy()
            & np.isin(rp_hr, creep.NIGHT_HOURS)
            & ~rep_all["planned_activity"].to_numpy()
        )
        tr_wnight = _daily_residuals(training[tr_wnight_mask], train_pred[tr_wnight_mask], min_hours=4)
        rp_wnight = _daily_residuals(rep_all[rp_wnight_mask], rep_pred[rp_wnight_mask], min_hours=4)
        if len(tr_wnight) >= 10 and len(rp_wnight) >= 4:
            tr_nres = np.array([r for _, r, _ in tr_wnight], dtype=float)
            tr_nexp = np.array([e for _, _, e in tr_wnight], dtype=float)
            med_wnight = float(np.median(tr_nexp))
            sigma_wnight = _mad_scale(tr_nres, max(0.02 * med_wnight, 0.5))
            rp_nres = np.array([r for _, r, _ in rp_wnight], dtype=float)
            cross_z = float(np.mean(rp_nres) / (sigma_wnight / np.sqrt(len(rp_nres))))
            cross_rel = float(np.mean(rp_nres) / max(med_wnight, 0.5))
            metrics["cross_day_night_z"] = cross_z
            metrics["cross_day_night_rel"] = cross_rel
            if cross_z > cfg.cross_day_z and cross_rel > cfg.cross_day_rel:
                findings.append(
                    IntegrityFinding(
                        code="UNOCCUPIED_CROSS_DAY_MISMATCH",
                        severity="ALERT",
                        score=cross_z,
                        threshold=cfg.cross_day_z,
                        detail=(
                            f"Working-day nights remain {cross_rel:+.1%} above baseline"
                            f" (z={cross_z:.2f}) despite RECOVERED weekend claim"
                        ),
                    )
                )

    # 5. Fault-period extreme outlier spike check (targeted fault inflation on a subset of fault days).
    fault_days_excess = [
        d["excess_kwh"]
        for d in verification_result.get("days", [])
        if d["period"] == "FAULT" and d["complete"] and d["excess_kwh"] is not None
    ]
    if len(fault_days_excess) >= 4:
        arr = np.array(fault_days_excess, dtype=float)
        med_f = float(np.median(arr))
        if med_f > 10.0:
            scale_f = _mad_scale(arr, max(0.05 * med_f, 5.0))
            max_f = float(np.max(arr))
            spike_z = (max_f - med_f) / scale_f
            spike_ratio = max_f / med_f
            metrics["fault_max_spike_z"] = spike_z
            metrics["fault_max_spike_ratio"] = spike_ratio
            if spike_z > cfg.fault_spike_z and spike_ratio > cfg.fault_spike_ratio:
                findings.append(
                    IntegrityFinding(
                        code="FAULT_INFLATION_SPIKE",
                        severity="ALERT",
                        score=spike_z,
                        threshold=cfg.fault_spike_z,
                        detail=(
                            f"Fault-period day excess peaked at {spike_ratio:.2f}x median (z={spike_z:.2f})"
                        ),
                    )
                )

    status = "SUSPECTED_TAMPERING" if any(f.severity == "ALERT" for f in findings) else "CLEAN"
    return IntegrityAssessment(status=status, findings=tuple(findings), metrics=metrics)
