"""Robust TOWT baseline via group-heteroscedastic bounded-leverage IRLS (Schweppe GM-estimator).

Uses the exact same design matrix and CalTRACK sparse-segment merging as ``analytics.towt`` (docs/analytics.md
§2, ADR-0012), replacing ordinary least squares with a two-stage Iteratively Reweighted Least Squares (IRLS)
estimator designed to resist training-time False Data Injection Attacks (FDIA):

1. **Per-regime scale estimation:** Building electricity noise is strongly heteroscedastic (occupied working
   hours carry 5-10x higher load and noise than unoccupied weekend hours). Estimating finite-sample-corrected
   MAD scales separately per ``towt.temperature_groups`` regime prevents occupied-hour noise from masking
   weekend poisoning AND prevents quiet night hours from causing clean occupied hours to be downweighted.
2. **Stage 1 — Schweppe Huber M-estimation:** convex weighting on leverage-standardized residuals
   ``r_i / (s_{g(i)} * pi_i)``, where ``pi_i = (1 - min(h_i, h_cap))^p`` comes from the SVD of ``X``.
3. **Stage 2 — Tukey biweight redescending refinement (optional):** drives gross outliers and high-leverage
   poisoned hours (e.g. extreme temperature segments) down to ``min_weight``, preventing them from dragging
   either ``beta`` or the prediction-interval scale ``sigma``.

A small weight floor (``min_weight``) keeps weighted least squares numerically full-rank on sparse
hour-of-week slots while reducing outlier influence by four orders of magnitude. Pure NumPy; no extra runtime
dependencies.
"""

from __future__ import annotations

from dataclasses import dataclass

import numpy as np
import pandas as pd

from analytics import towt

MAD_NORMAL_SCALE = 1.4826  # 1 / Phi^{-1}(0.75): makes MAD consistent for Gaussian sigma


@dataclass(frozen=True)
class Config:
    """Tuning parameters for bounded-leverage IRLS. Defaults are standard 95 %-efficiency M-estimation
    constants; benchmark tuning happens on the development split only."""

    huber_k: float = 1.345
    tukey_c: float | None = 4.685
    leverage_power: float = 0.5
    max_leverage_cap: float = 0.90
    huber_iterations: int = 15
    tukey_iterations: int = 15
    tol: float = 1e-5
    min_weight: float = 1e-4


DEFAULT_CONFIG = Config()


@dataclass(frozen=True)
class Model:
    """Drop-in compatible with ``towt.Model`` (same fields read by ``towt.predict`` and job runners),
    plus robustness diagnostics consumed by ``analytics.integrity``."""

    beta: np.ndarray
    leverage_basis: np.ndarray
    sigma: float
    hours: int
    parameters: int
    cv_rmse: float
    nmbe: float
    knots: tuple = (towt.KNOTS, towt.KNOTS)
    weights: np.ndarray = None  # type: ignore[assignment]
    downweighted_share: float = 0.0
    raw_cv_rmse: float = 0.0
    robust_sigma: float = 0.0
    group_scales: tuple[float, ...] = ()
    iterations: int = 0
    converged: bool = True

    @property
    def passes_ashrae_g14(self) -> bool:
        return bool(self.cv_rmse <= towt.MAX_CV_RMSE and abs(self.nmbe) <= towt.MAX_ABS_NMBE)


def _solve_weighted_beta(x: np.ndarray, y: np.ndarray, weights: np.ndarray) -> np.ndarray:
    """Fast minimum-norm weighted least squares for IRLS inner iterations via ``eigh(X^T W X)``."""
    wx = x * weights[:, None]
    gram = x.T @ wx
    rhs = wx.T @ y
    eigvals, eigvecs = np.linalg.eigh(gram)
    if eigvals.size == 0 or eigvals[-1] <= 0.0:
        return np.zeros(x.shape[1])
    cut = eigvals[-1] * max(x.shape) * np.finfo(float).eps * 10.0
    keep = eigvals > cut
    if not np.any(keep):
        return np.zeros(x.shape[1])
    return eigvecs[:, keep] @ ((eigvecs[:, keep].T @ rhs) / eigvals[keep])


def _solve_weighted_svd(
    x: np.ndarray, y: np.ndarray, weights: np.ndarray
) -> tuple[np.ndarray, np.ndarray, int]:
    """Minimum-norm weighted least squares via SVD of ``W^{1/2} X``, with ``eigh`` fallback if LAPACK
    divide-and-conquer SVD fails to converge on ill-conditioned weighted designs."""
    sw = np.sqrt(weights)
    xw = x * sw[:, None]
    yw = y * sw
    try:
        u, s, vt = np.linalg.svd(xw, full_matrices=False)
        if s.size == 0 or s[0] == 0.0:
            return np.zeros(x.shape[1]), np.zeros((x.shape[1], 0)), 0
        keep = s > s[0] * max(xw.shape) * np.finfo(float).eps
        rank = int(keep.sum())
        beta = vt[keep].T @ ((u[:, keep].T @ yw) / s[keep])
        leverage_basis = vt[keep].T / s[keep]
        return beta, leverage_basis, rank
    except np.linalg.LinAlgError:
        wx = x * weights[:, None]
        eigvals, eigvecs = np.linalg.eigh(x.T @ wx)
        if eigvals.size == 0 or eigvals[-1] <= 0.0:
            return np.zeros(x.shape[1]), np.zeros((x.shape[1], 0)), 0
        cut = eigvals[-1] * max(x.shape) * np.finfo(float).eps * 10.0
        keep = eigvals > cut
        rank = int(keep.sum())
        s_keep = np.sqrt(eigvals[keep])
        v_keep = eigvecs[:, keep]
        beta = v_keep @ ((v_keep.T @ (wx.T @ y)) / eigvals[keep])
        leverage_basis = v_keep / s_keep
        return beta, leverage_basis, rank


def _design_leverage(x: np.ndarray) -> tuple[np.ndarray, int]:
    """Hat-matrix diagonal ``h_i`` from one unweighted SVD of ``X`` (always in ``[0, 1]``), with
    ``eigh`` fallback if LAPACK SVD does not converge."""
    try:
        u, s, _ = np.linalg.svd(x, full_matrices=False)
        if s.size == 0 or s[0] == 0.0:
            return np.zeros(len(x)), 0
        keep = s > s[0] * max(x.shape) * np.finfo(float).eps
        h = np.square(u[:, keep]).sum(axis=1)
        return np.clip(h, 0.0, 1.0), int(keep.sum())
    except np.linalg.LinAlgError:
        eigvals, eigvecs = np.linalg.eigh(x.T @ x)
        if eigvals.size == 0 or eigvals[-1] <= 0.0:
            return np.zeros(len(x)), 0
        cut = eigvals[-1] * max(x.shape) * np.finfo(float).eps * 10.0
        keep = eigvals > cut
        basis = eigvecs[:, keep] / np.sqrt(eigvals[keep])
        h = np.square(x @ basis).sum(axis=1)
        return np.clip(h, 0.0, 1.0), int(keep.sum())


def _robust_scale(residuals: np.ndarray, dof_correction: float) -> float:
    """Finite-sample-corrected MAD scale with safe fallback when many residuals are identically zero."""
    if residuals.size == 0:
        return 0.0
    abs_r = np.abs(residuals)
    mad = float(np.median(abs_r))
    if mad > 1e-12:
        return MAD_NORMAL_SCALE * mad * dof_correction
    nonzero = abs_r[abs_r > 1e-12]
    if nonzero.size > 0:
        return float(np.mean(nonzero)) * dof_correction
    return 0.0


def _group_scale_vector(
    residuals: np.ndarray, groups: list[np.ndarray], dof_correction: float
) -> tuple[np.ndarray, tuple[float, ...]]:
    """Per-regime robust scale vector ``s_{g(i)}`` and tuple of scalar group scales."""
    global_scale = _robust_scale(residuals, dof_correction)
    scales = np.full(len(residuals), global_scale, dtype=float)
    per_group: list[float] = []
    for mask in groups:
        if int(mask.sum()) >= 12:
            g_scale = _robust_scale(residuals[mask], dof_correction)
            # Floor tiny degenerate group scales against global scale to prevent division blow-ups.
            if g_scale <= 1e-12:
                g_scale = global_scale
        else:
            g_scale = global_scale
        scales[mask] = g_scale
        per_group.append(g_scale)
    return scales, tuple(per_group)


def _huber_weights(u: np.ndarray, k: float, min_weight: float) -> np.ndarray:
    abs_u = np.abs(u)
    w = np.where(abs_u <= k, 1.0, k / np.maximum(abs_u, 1e-12))
    return np.clip(w, min_weight, 1.0)


def _tukey_weights(u: np.ndarray, c: float, min_weight: float) -> np.ndarray:
    abs_u = np.abs(u)
    ratio = np.minimum(abs_u / c, 1.0)
    w = np.where(abs_u < c, np.square(1.0 - np.square(ratio)), 0.0)
    return np.clip(w, min_weight, 1.0)


def _initial_weights(
    frame: pd.DataFrame,
    y: np.ndarray,
    groups: list[np.ndarray],
    pi: np.ndarray,
    min_weight: float,
) -> np.ndarray:
    """High-breakdown starting weights from per-slot medians so gross spikes cannot distort iteration 1.

    Uses a generous cutoff (3.5 * group MAD) before temperature slopes are fitted, preserving genuine
    cold/warm heating variation while immediately damping severe single-slot poisoning spikes.
    """
    how = frame["local_hour_of_week"].to_numpy()
    hour, weekday = how % 24, how // 24
    working = frame["day_type"].eq("WORKING").to_numpy() & (weekday < 5)
    planned = frame["planned_activity"].to_numpy(dtype=bool) & ~working
    slots = np.where(working, weekday * 24 + hour, towt.WEEKDAY_BINS + hour)
    resid = np.zeros_like(y)
    regular = ~planned
    for slot_id in np.unique(slots[regular]):
        mask = regular & (slots == slot_id)
        resid[mask] = y[mask] - np.median(y[mask])
    scale_vec, _ = _group_scale_vector(resid, groups, 1.0)
    if float(np.max(scale_vec)) <= 1e-12:
        return np.ones(len(y))
    denom = np.maximum(scale_vec * pi, 1e-12)
    u = np.where(scale_vec > 1e-12, resid / denom, 0.0)
    return _huber_weights(u, k=3.5, min_weight=min_weight)


def _pooled_group_sigma(groups: list[np.ndarray], group_scales: tuple[float, ...], n: int) -> float:
    if n == 0 or not group_scales:
        return 0.0
    total = sum(int(mask.sum()) * (s**2) for mask, s in zip(groups, group_scales, strict=True))
    return float(np.sqrt(total / n))


def fit(
    training: pd.DataFrame,
    separate_non_working: bool = False,
    config: Config | None = None,
) -> Model:
    """Fits TOWT by group-heteroscedastic bounded-leverage IRLS on ``training``."""
    cfg = config or DEFAULT_CONFIG
    temperature = training["air_temp_c"].to_numpy(dtype=float)
    groups = towt.temperature_groups(training, separate_non_working)
    knots = tuple(towt.supported_knots(temperature[m]) for m in groups)
    x = towt.design(training, knots)
    y = training["kwh"].to_numpy(dtype=float)
    n = len(y)

    leverage, base_rank = _design_leverage(x)
    pi = np.power(1.0 - np.minimum(leverage, cfg.max_leverage_cap), cfg.leverage_power)
    dof_correction = float(np.sqrt(n / max(n - base_rank, 1)))

    weights = _initial_weights(training, y, groups, pi, cfg.min_weight)
    beta = _solve_weighted_beta(x, y, weights)

    iterations = 0
    converged = False
    # Stage 1: convex Huber IRLS on per-regime leverage-standardized residuals.
    for _ in range(cfg.huber_iterations):
        iterations += 1
        residuals = y - x @ beta
        scale_vec, _ = _group_scale_vector(residuals, groups, dof_correction)
        if float(np.max(scale_vec)) <= 1e-12:
            weights = np.ones(n)
            converged = True
            break
        u = np.where(scale_vec > 1e-12, residuals / np.maximum(scale_vec * pi, 1e-12), 0.0)
        new_weights = _huber_weights(u, cfg.huber_k, cfg.min_weight)
        new_beta = _solve_weighted_beta(x, y, new_weights)
        step = float(np.linalg.norm(new_beta - beta) / max(float(np.linalg.norm(beta)), 1.0))
        beta, weights = new_beta, new_weights
        if step <= cfg.tol:
            converged = True
            break

    # Stage 2: MM-estimation Tukey biweight refinement holding the Stage-1 per-regime scales fixed
    # (Yohai 1987: fixing the scale guarantees monotone descent of the redescending objective).
    if cfg.tukey_c is not None:
        residuals = y - x @ beta
        fixed_scale_vec, _ = _group_scale_vector(residuals, groups, dof_correction)
        if float(np.max(fixed_scale_vec)) > 1e-12:
            converged = False
            denom = np.maximum(fixed_scale_vec * pi, 1e-12)
            for _ in range(cfg.tukey_iterations):
                iterations += 1
                residuals = y - x @ beta
                u = np.where(fixed_scale_vec > 1e-12, residuals / denom, 0.0)
                new_weights = _tukey_weights(u, cfg.tukey_c, cfg.min_weight)
                new_beta = _solve_weighted_beta(x, y, new_weights)
                step = float(np.linalg.norm(new_beta - beta) / max(float(np.linalg.norm(beta)), 1.0))
                beta, weights = new_beta, new_weights
                if step <= cfg.tol:
                    converged = True
                    break

    # One final SVD (with eigh fallback) for exact minimum-norm beta and non-negative leverage basis.
    beta, leverage_basis, rank = _solve_weighted_svd(x, y, weights)

    residuals = y - x @ beta
    _, group_scales = _group_scale_vector(residuals, groups, dof_correction)
    pooled_mad = _pooled_group_sigma(groups, group_scales, n)

    eff_n = float(weights.sum())
    eff_dof = max(eff_n - rank, 1.0)
    raw_dof = max(n - rank, 1)

    weighted_sigma = float(np.sqrt(float(np.sum(weights * np.square(residuals))) / eff_dof))
    sigma = min(weighted_sigma, 1.5 * pooled_mad) if pooled_mad > 1e-12 else weighted_sigma

    weighted_mean = float(np.sum(weights * y) / max(eff_n, 1e-12))
    raw_mean = float(y.mean())
    raw_sigma = float(np.sqrt(float(residuals @ residuals) / raw_dof))
    cv_rmse = sigma / weighted_mean if weighted_mean > 1e-12 else float("inf")
    raw_cv_rmse = raw_sigma / raw_mean if raw_mean > 1e-12 else float("inf")
    nmbe = float(np.sum(weights * residuals)) / (eff_dof * weighted_mean) if weighted_mean > 1e-12 else 0.0

    return Model(
        beta=beta,
        leverage_basis=leverage_basis,
        sigma=sigma,
        hours=n,
        parameters=rank,
        cv_rmse=cv_rmse,
        nmbe=nmbe,
        knots=knots,
        weights=weights,
        downweighted_share=float(np.mean(weights < 0.5)),
        raw_cv_rmse=raw_cv_rmse,
        robust_sigma=pooled_mad,
        group_scales=group_scales,
        iterations=iterations,
        converged=converged,
    )


def predict(model: Model, frame: pd.DataFrame) -> pd.DataFrame:
    """Predictions and 95 % bands using the same formula as ``towt.predict``."""
    return towt.predict(model, frame)  # type: ignore[arg-type]
