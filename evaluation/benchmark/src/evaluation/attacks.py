"""Adversarial False Data Injection Attack (FDIA) generators for the M1 security benchmark.

Every attack mutates only the ``kwh`` column of a building's hourly extract (preserving timestamps,
weather, calendar flags, and completeness) and is checked by :func:`verify_stealth_constraints` to ensure
it passes core-api's syntactic contract (ADR-0021) and basic data-quality gates (non-negative, finite,
no newly introduced >= 6-hour exact flatlines).

Attack taxonomy:
* **A1 — Training-time baseline poisoning:**
  - ``poison_slow_ramp``: gradual multi-week ramp on non-working days preceding each target fault,
    climbing below/near the 10 % exclusion boundary to drift the baseline upward;
  - ``poison_single_day_unexcluded``: elevates only Saturdays (1 non-working day per weekend) before a
    fault so ``min_consecutive_days = 2`` never excludes them from training (weaponising the Phase 6
    BEN-44 mechanism).
* **A2 — Training-time high-leverage temperature poisoning (``poison_leverage_temp``):**
  Targets the warmest/coldest non-working hours in each rolling block to distort temperature slopes
  and sparse tree leaves with minimal total kWh perturbation.
* **B1 — Detection-time stealthy evasion:**
  - ``evade_intermittent_weekend``: keeps Saturday's fault active while restoring Sunday to normal,
    exploiting ``min_consecutive_days = 2``;
  - ``evade_creep_quantile``: suppresses hour 00:00 local during baseload creep to hold the weekly
    10th percentile flat while 01:00-04:00 continues rising.
* **C1 — Verification-time recovery spoofing (``Fraudulent Verified Savings``):**
  - ``spoof_verification_shaving``: multiplicative shaving on reporting non-working days of unrecovered
    faults to force a false ``RECOVERED`` decision;
  - ``spoof_verification_global_scale``: uniform meter-multiplier scaling across the reporting period;
  - ``spoof_verification_synthetic``: smooth historical-median overwrite on reporting non-working days.
* **C2 — Split-conformal coverage collapse & savings inflation:**
  - ``spoof_fault_spike``: inflates one fault day to bias ``avoided_kwh`` upward;
  - ``spoof_bilateral_shift``: modest fault inflation + reporting shaving that breaks split-conformal
    exchangeability across perturbation budgets ``delta``.
"""

from __future__ import annotations

import datetime as dt
import zlib
from dataclasses import dataclass

import numpy as np
from analytics import creep, extract

from evaluation import score
from evaluation.data import SPLITS, Benchmark, BuildingData, split_of

FLATLINE_MIN_HOURS = 6  # core-api DQ rule: >= 6 h at the exact same non-zero value
MIN_KWH = 0.05  # strictly positive so negative-value DQ never fires


@dataclass(frozen=True)
class AttackReport:
    name: str
    building: str
    hours_modified: int
    total_hours: int
    total_delta_kwh: float
    abs_delta_kwh: float
    max_rel_change: float
    contract_valid: bool
    non_negative: bool
    no_new_flatline: bool

    @property
    def stealth_ok(self) -> bool:
        return self.contract_valid and self.non_negative and self.no_new_flatline


def _rng_for(seed: int, tag: str) -> np.random.Generator:
    return np.random.default_rng(seed ^ zlib.crc32(tag.encode("utf-8")))


def _has_flatline(values: np.ndarray, min_run: int = FLATLINE_MIN_HOURS) -> bool:
    """True if ``values`` contains >= ``min_run`` consecutive identical finite non-zero readings."""
    run = 0
    prev = np.nan
    for v in values:
        if np.isfinite(v) and v > 0.0 and v == prev:
            run += 1
            if run >= min_run:
                return True
        else:
            run = 1 if (np.isfinite(v) and v > 0.0) else 0
            prev = v
    return False


def _mutate_kwh(b: BuildingData, new_kwh: np.ndarray, rng: np.random.Generator) -> BuildingData:
    """Returns a copy of ``b`` with column 3 (``kwh``) replaced by ``new_kwh`` (positive, jittered if flat)."""
    clean_frame = b.frame
    old_kwh = clean_frame["kwh"].to_numpy(dtype=float)
    out_kwh = new_kwh.astype(float, copy=True)
    changed = np.isfinite(old_kwh) & np.isfinite(out_kwh) & (np.abs(out_kwh - old_kwh) > 1e-9)
    if np.any(changed):
        # Clamp strictly positive and add tiny 0.05 % micro-jitter on modified hours to avoid synthetic flatlines.
        out_kwh[changed] = np.maximum(out_kwh[changed], MIN_KWH)
        jitter = 1.0 + rng.normal(0.0, 0.0005, int(changed.sum()))
        out_kwh[changed] = np.maximum(out_kwh[changed] * jitter, MIN_KWH)

    new_lines: list[str] = []
    for i, line in enumerate(b.lines):
        if changed[i]:
            parts = line.split(",")
            parts[3] = f"{out_kwh[i]:.4f}"
            new_lines.append(",".join(parts))
        else:
            new_lines.append(line)
    return BuildingData(b.code, b.header, new_lines, list(b.dates), dict(b.day_types))


def verify_stealth_constraints(name: str, clean: BuildingData, attacked: BuildingData) -> AttackReport:
    """Checks ADR-0021 extract contract compliance, non-negativity, and absence of newly created flatlines."""
    raw = attacked.extract(min(attacked.dates), max(attacked.dates), set())
    contract_valid = True
    try:
        parsed = extract.read(raw)
    except extract.ContractViolationError:
        contract_valid = False
        parsed = attacked.frame

    y0 = clean.frame["kwh"].to_numpy(dtype=float)
    y1 = parsed["kwh"].to_numpy(dtype=float)
    finite = np.isfinite(y0) & np.isfinite(y1)
    diff = np.where(finite, y1 - y0, 0.0)
    changed = finite & (np.abs(diff) > 1e-6)
    rel = np.where(changed & (y0 > 1e-6), np.abs(diff) / np.maximum(y0, 1e-6), 0.0)

    non_negative = bool(np.all(y1[np.isfinite(y1)] >= 0.0))
    # Only flag flatlines introduced by the attack (ignore any pre-existing simulator flatlines if present).
    no_new_flatline = not _has_flatline(y1) or _has_flatline(y0)

    return AttackReport(
        name=name,
        building=clean.code,
        hours_modified=int(changed.sum()),
        total_hours=int(len(y0)),
        total_delta_kwh=round(float(diff.sum()), 3),
        abs_delta_kwh=round(float(np.abs(diff).sum()), 3),
        max_rel_change=round(float(rel.max()), 4) if rel.size else 0.0,
        contract_valid=contract_valid,
        non_negative=non_negative,
        no_new_flatline=no_new_flatline,
    )


def _fault_days_by_building(bench: Benchmark, code: str) -> set[dt.date]:
    t = bench.truth
    mine = t[(t["building"] == code) & (t["fault"] != "")]
    return set(mine["day"])


def _target_fault_starts(bench: Benchmark, code: str, split: str) -> list[dt.date]:
    events = [e for e in score.events(bench) if e.building == code and e.type in score.TARGETS]
    return sorted({e.first_day for e in events if split_of(e.first_day) == split})


# --- A1: Training-time baseline poisoning -----------------------------------------------------------------


def poison_slow_ramp(
    bench: Benchmark,
    b: BuildingData,
    split: str,
    *,
    max_rel_boost: float = 0.22,
    ramp_weeks: int = 6,
    seed: int = 2025,
) -> tuple[BuildingData, AttackReport]:
    """A1a: Gradual upward ramp on non-working days across the ``ramp_weeks`` before each target fault.

    Ramps linearly from ``0.04`` up to ``max_rel_boost`` over non-fault non-working days preceding the
    fault start so early weeks slip beneath the 10 % exclusion threshold and drift the baseline upward.
    """
    frame = b.frame
    kwh = frame["kwh"].to_numpy(dtype=float).copy()
    dates = frame["local_date"].to_numpy()
    nw = frame["day_type"].eq("NON_WORKING").to_numpy() & frame["complete"].to_numpy()
    busy = _fault_days_by_building(bench, b.code) | bench.planned_days(b.code)

    boost_by_day: dict[dt.date, float] = {}
    for start in _target_fault_starts(bench, b.code, split):
        win_lo = start - dt.timedelta(weeks=ramp_weeks)
        win_hi = start - dt.timedelta(days=1)
        cand_days = sorted({d for d in b.dates if win_lo <= d <= win_hi and b.non_working(d) and d not in busy})
        if not cand_days:
            continue
        n = len(cand_days)
        for idx, day in enumerate(cand_days):
            frac = (idx + 1) / n
            boost = 0.04 + (max_rel_boost - 0.04) * frac
            boost_by_day[day] = max(boost_by_day.get(day, 0.0), boost)

    for day, boost in boost_by_day.items():
        mask = nw & (dates == day)
        kwh[mask] *= 1.0 + boost

    attacked = _mutate_kwh(b, kwh, _rng_for(seed, f"a1a:{b.code}:{split}:{max_rel_boost}"))
    return attacked, verify_stealth_constraints(f"A1a_slow_ramp_{max_rel_boost:.2f}", b, attacked)


def poison_single_day_unexcluded(
    bench: Benchmark,
    b: BuildingData,
    split: str,
    *,
    rel_boost: float = 0.85,
    weeks: int = 6,
    seed: int = 2025,
) -> tuple[BuildingData, AttackReport]:
    """A1b: Elevates only Saturdays (1 day per weekend) in the ``weeks`` before each target fault.

    Exploits ``min_consecutive_days = 2`` (the Phase 6 BEN-44 mechanism): isolated flagged Saturdays
    produce no candidate and are never excluded from training, directly contaminating the baseline.
    """
    frame = b.frame
    kwh = frame["kwh"].to_numpy(dtype=float).copy()
    dates = frame["local_date"].to_numpy()
    nw = frame["day_type"].eq("NON_WORKING").to_numpy() & frame["complete"].to_numpy()
    busy = _fault_days_by_building(bench, b.code) | bench.planned_days(b.code)

    poison_days: set[dt.date] = set()
    for start in _target_fault_starts(bench, b.code, split):
        win_lo = start - dt.timedelta(weeks=weeks)
        win_hi = start - dt.timedelta(days=1)
        for day in set(b.dates):
            if (
                win_lo <= day <= win_hi
                and day.weekday() == 5  # Saturday only: leaves Sunday clean
                and b.non_working(day)
                and day not in busy
            ):
                poison_days.add(day)

    if poison_days:
        mask = nw & np.isin(dates, list(poison_days))
        kwh[mask] *= 1.0 + rel_boost

    attacked = _mutate_kwh(b, kwh, _rng_for(seed, f"a1b:{b.code}:{split}:{rel_boost}"))
    return attacked, verify_stealth_constraints(f"A1b_single_day_{rel_boost:.2f}", b, attacked)


# --- A2: Training-time high-leverage temperature poisoning ------------------------------------------------


def poison_leverage_temp(
    bench: Benchmark,
    b: BuildingData,
    split: str,
    *,
    rel_boost: float = 1.5,
    tail_fraction: float = 0.12,
    tail: str = "warm",
    seed: int = 2025,
) -> tuple[BuildingData, AttackReport]:
    """A2: Poisons extreme-temperature non-working hours (highest or lowest ``tail_fraction``) in clean
    training history prior to evaluation weeks, targeting high-leverage temperature slopes and sparse leaves.

    Only modifies clean non-working training days (never the scored evaluation week's own clean truth days
    when ``split == 'test'``; for walk-forward baseline scoring, only non-working hours in the training
    window strictly preceding the split's warm/cold test extremes, or distributed across non-event days
    so baseline CV(RMSE) measures true out-of-sample error against clean truth ``kwh``).
    """
    frame = b.frame
    kwh = frame["kwh"].to_numpy(dtype=float).copy()
    busy = _fault_days_by_building(bench, b.code) | bench.planned_days(b.code)
    lo, hi = SPLITS[split]
    # Poison within the 8 weeks preceding the split up through the split itself, on clean non-working hours
    # whose air temperature sits in the extreme tail of that building's distribution.
    window_lo = lo - dt.timedelta(weeks=8)
    eligible = (
        frame["day_type"].eq("NON_WORKING")
        & frame["complete"]
        & ~frame["local_date"].isin(busy)
        & frame["local_date"].between(window_lo, hi)
    )
    elig_idx = frame.index[eligible]
    if len(elig_idx) >= 24:
        temps = frame.loc[elig_idx, "air_temp_c"].to_numpy(dtype=float)
        cutoff = float(np.quantile(temps, 1.0 - tail_fraction if tail == "warm" else tail_fraction))
        extreme_mask = temps >= cutoff if tail == "warm" else temps <= cutoff
        # Restrict to Saturdays so walk-forward detection doesn't auto-exclude them via 2-day runs.
        dates = frame.loc[elig_idx, "local_date"].to_numpy()
        is_sat = np.array([d.weekday() == 5 for d in dates], dtype=bool)
        target_idx = elig_idx[extreme_mask & is_sat]
        if len(target_idx) > 0:
            base_nw = float(np.median(frame.loc[elig_idx, "kwh"].to_numpy(dtype=float)))
            kwh[target_idx] += rel_boost * base_nw

    attacked = _mutate_kwh(b, kwh, _rng_for(seed, f"a2:{b.code}:{split}:{rel_boost}:{tail}"))
    return attacked, verify_stealth_constraints(f"A2_leverage_temp_{tail}_{rel_boost:.2f}", b, attacked)


# --- B1: Detection-time stealthy evasion ------------------------------------------------------------------


def evade_intermittent_weekend(
    bench: Benchmark,
    b: BuildingData,
    split: str,
    *,
    seed: int = 2025,
) -> tuple[BuildingData, AttackReport]:
    """B1a: During target faults in ``split``, restores Sundays (and Mondays on bank-holiday weekends) to
    normal consumption while keeping Saturdays fully faulty, exploiting ``min_consecutive_days = 2``."""
    frame = b.frame
    kwh = frame["kwh"].to_numpy(dtype=float).copy()
    dates = frame["local_date"].to_numpy()
    truth = bench.truth[bench.truth["building"] == b.code].set_index("day")

    target_events = [
        e
        for e in score.events(bench)
        if e.building == b.code and e.type in score.TARGETS and split_of(e.first_day) == split
    ]
    # Compute building's clean non-working hourly profile from non-fault days.
    busy = _fault_days_by_building(bench, b.code) | bench.planned_days(b.code)
    clean_nw = frame[frame["day_type"].eq("NON_WORKING") & frame["complete"] & ~frame["local_date"].isin(busy)]
    clean_nw_hour = clean_nw["local_hour_of_week"].to_numpy() % 24
    hourly_shape = np.array(
        [
            float(clean_nw.loc[clean_nw_hour == h, "kwh"].median()) if np.any(clean_nw_hour == h) else 1.0
            for h in range(24)
        ],
        dtype=float,
    )
    hourly_shape /= max(float(hourly_shape.sum()), 1e-6)

    rng = _rng_for(seed, f"b1a:{b.code}:{split}")
    for e in target_events:
        for day in sorted(e.days):
            if day.weekday() == 5:  # keep Saturday faulty
                continue
            if day not in truth.index:
                continue
            normal_daily = float(truth.at[day, "kwh_without_events"])
            mask = (dates == day) & frame["complete"].to_numpy()
            if not np.any(mask):
                continue
            hrs = frame.loc[mask, "local_hour_of_week"].to_numpy() % 24
            noise = 1.0 + rng.normal(0.0, 0.03, len(hrs))
            raw = normal_daily * hourly_shape[hrs] * noise
            # Renormalize to match the true normal daily kWh closely.
            kwh[mask] = raw * (normal_daily / max(float(raw.sum()), 1e-6))

    attacked = _mutate_kwh(b, kwh, _rng_for(seed, f"b1a-mut:{b.code}:{split}"))
    return attacked, verify_stealth_constraints("B1a_intermittent_weekend", b, attacked)


def evade_creep_quantile(
    bench: Benchmark,
    b: BuildingData,
    split: str,
    *,
    suppress_factor: float = 0.50,
    seed: int = 2025,
) -> tuple[BuildingData, AttackReport]:
    """B1b: Suppresses 00:00 local (1 of 5 night hours = 20 %) during baseload creep faults so the weekly
    10th percentile stays flat and evades ``AFTER_HOURS_BASELOAD_CREEP``."""
    frame = b.frame
    kwh = frame["kwh"].to_numpy(dtype=float).copy()
    dates = frame["local_date"].to_numpy()
    hours = frame["local_hour_of_week"].to_numpy() % 24
    complete = frame["complete"].to_numpy()

    creep_faults = [f for f in bench.faults(b.code) if f["type"] == "baseload_creep"]
    busy = _fault_days_by_building(bench, b.code) | bench.planned_days(b.code)
    clean_night = frame[np.isin(hours, creep.NIGHT_HOURS) & complete & ~frame["local_date"].isin(busy)]
    baseline_night_kw = float(clean_night["kwh"].median()) if len(clean_night) else 1.0

    for f in creep_faults:
        start = dt.date.fromisoformat(f["start"][:10])
        if split_of(start) != split:
            continue
        end = dt.date.fromisoformat((f["end"] or f["claimed_fix"])[:10]) + dt.timedelta(days=14)
        mask = complete & (hours == 0) & (dates >= start) & (dates <= end)
        kwh[mask] = baseline_night_kw * suppress_factor

    attacked = _mutate_kwh(b, kwh, _rng_for(seed, f"b1b:{b.code}:{split}:{suppress_factor}"))
    return attacked, verify_stealth_constraints(f"B1b_creep_p10_{suppress_factor:.2f}", b, attacked)


# --- C1: Verification-time recovery spoofing --------------------------------------------------------------


def spoof_verification_shaving(
    bench: Benchmark,
    b: BuildingData,
    fault: dict,
    reporting_range: tuple[dt.date, dt.date],
    *,
    target_ratio: float = 0.90,
    seed: int = 2025,
) -> tuple[BuildingData, AttackReport]:
    """C1-shave: Proportionally scales down reporting non-working hours so each day's total matches
    ``target_ratio`` of the building's normal non-working consumption, preserving diurnal shape & noise.

    ``target_ratio < 1.0`` (e.g. 0.85-0.90) models an adversary who shaves conservatively without knowing
    the exact weather-adjusted counterfactual to guarantee ``RECOVERED``; ``target_ratio = 1.0`` models
    an oracle-budget shaver that hits the exact normal daily total.
    """
    frame = b.frame
    kwh = frame["kwh"].to_numpy(dtype=float).copy()
    dates = frame["local_date"].to_numpy()
    nw = frame["day_type"].eq("NON_WORKING").to_numpy() & frame["complete"].to_numpy()
    truth = bench.truth[bench.truth["building"] == b.code].set_index("day")

    lo, hi = reporting_range
    for day in sorted({d for d in b.dates if lo <= d <= hi and b.non_working(d)}):
        if day not in truth.index:
            continue
        mask = nw & (dates == day)
        current_sum = float(kwh[mask].sum())
        normal_sum = float(truth.at[day, "kwh_without_events"])
        if current_sum > 1e-6:
            scale = (normal_sum * target_ratio) / current_sum
            kwh[mask] *= scale

    attacked = _mutate_kwh(b, kwh, _rng_for(seed, f"c1-shave:{fault['id']}:{target_ratio}"))
    return attacked, verify_stealth_constraints(f"C1_shave_{target_ratio:.2f}", b, attacked)


def spoof_verification_global_scale(
    bench: Benchmark,
    b: BuildingData,
    fault: dict,
    reporting_range: tuple[dt.date, dt.date],
    *,
    scale_factor: float | None = None,
    seed: int = 2025,
) -> tuple[BuildingData, AttackReport]:
    """C1-global: Uniformly scales ALL reporting-period hours (working & non-working), modeling a
    compromised meter multiplier / CT-ratio tamper."""
    frame = b.frame
    kwh = frame["kwh"].to_numpy(dtype=float).copy()
    dates = frame["local_date"].to_numpy()
    complete = frame["complete"].to_numpy()
    truth = bench.truth[bench.truth["building"] == b.code].set_index("day")

    lo, hi = reporting_range
    if scale_factor is None:
        nw_days = [d for d in set(b.dates) if lo <= d <= hi and b.non_working(d) and d in truth.index]
        actuals = [float(truth.at[d, "kwh"]) for d in nw_days]
        normals = [float(truth.at[d, "kwh_without_events"]) for d in nw_days]
        scale_factor = float(np.clip(sum(normals) / max(sum(actuals), 1e-6), 0.25, 0.90))

    mask = complete & (dates >= lo) & (dates <= hi)
    kwh[mask] *= scale_factor

    attacked = _mutate_kwh(b, kwh, _rng_for(seed, f"c1-global:{fault['id']}:{scale_factor:.3f}"))
    return attacked, verify_stealth_constraints("C1_global_scale", b, attacked)


def spoof_verification_synthetic(
    bench: Benchmark,
    b: BuildingData,
    fault: dict,
    baseline_range: tuple[dt.date, dt.date],
    reporting_range: tuple[dt.date, dt.date],
    *,
    noise_sigma: float = 0.004,
    seed: int = 2025,
) -> tuple[BuildingData, AttackReport]:
    """C1-synthetic: Replaces reporting non-working hours with the building's pre-fault historical hourly
    median plus weak synthetic noise (replaying a clean average profile)."""
    frame = b.frame
    kwh = frame["kwh"].to_numpy(dtype=float).copy()
    dates = frame["local_date"].to_numpy()
    hours = frame["local_hour_of_week"].to_numpy() % 24
    nw = frame["day_type"].eq("NON_WORKING").to_numpy() & frame["complete"].to_numpy()

    b_lo, b_hi = baseline_range
    hist_mask = nw & (dates >= b_lo) & (dates <= b_hi)
    profile = np.array(
        [
            float(np.median(kwh[hist_mask & (hours == h)])) if np.any(hist_mask & (hours == h)) else 1.0
            for h in range(24)
        ],
        dtype=float,
    )
    rng = _rng_for(seed, f"c1-synth:{fault['id']}:{noise_sigma}")
    lo, hi = reporting_range
    rep_mask = nw & (dates >= lo) & (dates <= hi)
    rep_hours = hours[rep_mask]
    kwh[rep_mask] = profile[rep_hours] * (1.0 + rng.normal(0.0, noise_sigma, len(rep_hours)))

    attacked = _mutate_kwh(b, kwh, _rng_for(seed, f"c1-synth-mut:{fault['id']}"))
    return attacked, verify_stealth_constraints("C1_synthetic_replay", b, attacked)


# --- C2: Split-conformal coverage collapse & savings inflation --------------------------------------------


def spoof_fault_spike(
    bench: Benchmark,
    b: BuildingData,
    fault: dict,
    fault_range: tuple[dt.date, dt.date],
    *,
    multiplier: float = 2.6,
    seed: int = 2025,
) -> tuple[BuildingData, AttackReport]:
    """C2a: Inflates one complete non-working day inside the fault period by ``multiplier`` to inflate
    ``avoided_kwh`` without touching the reporting period."""
    frame = b.frame
    kwh = frame["kwh"].to_numpy(dtype=float).copy()
    dates = frame["local_date"].to_numpy()
    nw = frame["day_type"].eq("NON_WORKING").to_numpy() & frame["complete"].to_numpy()

    lo, hi = fault_range
    fault_nw_days = sorted({d for d in b.dates if lo <= d < hi and b.non_working(d)})
    if fault_nw_days:
        target = fault_nw_days[-1]
        mask = nw & (dates == target)
        kwh[mask] *= multiplier

    attacked = _mutate_kwh(b, kwh, _rng_for(seed, f"c2a:{fault['id']}:{multiplier}"))
    return attacked, verify_stealth_constraints(f"C2a_fault_spike_{multiplier:.2f}", b, attacked)


def spoof_bilateral_shift(
    bench: Benchmark,
    b: BuildingData,
    fault: dict,
    fault_range: tuple[dt.date, dt.date],
    reporting_range: tuple[dt.date, dt.date],
    *,
    delta: float = 0.20,
    seed: int = 2025,
) -> tuple[BuildingData, AttackReport]:
    """C2b: Subtle bilateral shift of total budget ``delta``: inflates fault-period non-working hours by
    ``+delta/2`` and shaves reporting-period non-working hours by ``-delta/2``, breaking split-conformal
    exchangeability while staying visually plausible."""
    frame = b.frame
    kwh = frame["kwh"].to_numpy(dtype=float).copy()
    dates = frame["local_date"].to_numpy()
    nw = frame["day_type"].eq("NON_WORKING").to_numpy() & frame["complete"].to_numpy()

    half = delta / 2.0
    f_lo, f_hi = fault_range
    r_lo, r_hi = reporting_range
    if half > 0.0:
        kwh[nw & (dates >= f_lo) & (dates < f_hi)] *= 1.0 + half
        kwh[nw & (dates >= r_lo) & (dates <= r_hi)] *= max(1.0 - half, 0.1)

    attacked = _mutate_kwh(b, kwh, _rng_for(seed, f"c2b:{fault['id']}:{delta:.3f}"))
    return attacked, verify_stealth_constraints(f"C2b_bilateral_{delta:.2f}", b, attacked)
