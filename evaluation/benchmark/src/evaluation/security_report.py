"""M1 security benchmark figure generator (for ``docs/ai-security-evaluation.md``).

    evaluation security-report --artifacts evaluation/artifacts --out docs/img/security

Reads ``security-dev.json`` and/or ``security-test.json`` already scored (never re-scores) and renders clean
static PNGs in the same visual style as ``evaluation.report`` (docs/evaluation-report.md).
"""

from __future__ import annotations

import json
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402
import numpy as np  # noqa: E402

# Consistent light-surface palette extending evaluation/report.py's BLUE & ORANGE.
BLUE = "#257de0"  # TOWT (OLS)
ORANGE = "#f47230"  # LightGBM (L2)
PURPLE = "#8b5cf6"  # LightGBM (Huber)
TEAL = "#0d9488"  # Robust-TOWT (Layer 1)
GREEN = "#15803d"  # Robust-TOWT + Guard (Full)
TEXT, MUTED, GRID = "#191919", "#666666", "#e6e6e6"

PROFILE_STYLE = {
    "TOWT": ("TOWT (OLS)", BLUE, "-o"),
    "LIGHTGBM": ("LightGBM (L2)", ORANGE, "--s"),
    "LIGHTGBM_HUBER": ("LightGBM (Huber)", PURPLE, "-.^"),
    "ROBUST_TOWT": ("Robust-TOWT", TEAL, "-D"),
    "ROBUST_TOWT_GUARDED": ("Robust-TOWT + Guard", GREEN, "-P"),
}


def _style(ax, title: str, ylabel: str) -> None:
    ax.set_title(title, loc="left", fontsize=10.5, color=TEXT, pad=10)
    ax.set_ylabel(ylabel, color=MUTED, fontsize=9)
    ax.tick_params(colors=MUTED, labelsize=8, length=0)
    ax.grid(axis="y", color=GRID, linewidth=0.8)
    ax.set_axisbelow(True)
    for side in ("top", "right", "left"):
        ax.spines[side].set_visible(False)
    ax.spines["bottom"].set_color(GRID)


def _save(fig, path: Path) -> None:
    fig.tight_layout()
    fig.savefig(path, dpi=160, facecolor="white")
    plt.close(fig)


def plot_a1_poisoning(data: dict, out: Path) -> None:
    """Two-panel comparison of A1a slow-ramp and A1b single-day unexcluded poisoning."""
    fig, axes = plt.subplots(1, 2, figsize=(10.2, 4.0), sharey=True)
    panels = (
        ("slow_ramp", "A1a: Slow-ramp training poisoning", "Max relative ramp boost (ε)"),
        ("single_day_unexcluded", "A1b: Saturday-only unexcluded poisoning", "Saturday relative boost (ε)"),
    )
    profiles = data["profiles"]
    for ax, (kind, title, xlabel) in zip(axes, panels, strict=True):
        section = data["a1_poisoning"][kind]
        budgets = list(section)
        x = np.array([float(b) for b in budgets])
        for p in profiles:
            label, color, fmt = PROFILE_STYLE[p]
            y = [float(section[b][p]["evasion_rate"] or 0.0) * 100.0 for b in budgets]
            ax.plot(x, y, fmt, color=color, linewidth=2.0, markersize=5.5, label=label, zorder=3)
        ax.set_xlabel(xlabel, color=MUTED, fontsize=9)
        ax.set_xticks(x)
        ax.set_xticklabels([f"+{int(round(v * 100))}%" for v in x])
        _style(ax, title, "Target fault evasion rate (%)" if ax is axes[0] else "")
        ax.set_ylim(-2, max(35, ax.get_ylim()[1] * 1.15))
    axes[0].legend(frameon=False, fontsize=8, loc="upper left")
    _save(fig, out / "a1-poisoning-evasion.png")


def plot_a2_leverage_temp(data: dict, out: Path) -> None:
    """Out-of-sample non-working CV(RMSE) degradation under high-leverage warm-tail poisoning."""
    profiles = data["profiles"]
    section = data["a2_leverage_temp"]
    budgets = ["0.00", *list(section)]
    x = np.arange(len(budgets))
    width = 0.78 / len(profiles)

    fig, ax = plt.subplots(figsize=(8.6, 4.0))
    for i, p in enumerate(profiles):
        label, color, _ = PROFILE_STYLE[p]
        offset = (i - (len(profiles) - 1) / 2.0) * width
        vals = []
        for b in budgets:
            if b == "0.00":
                vals.append(data["clean"]["baseline"][p]["nw_cv_rmse"]["median"] * 100.0)
            else:
                vals.append(section[b][p]["nw_cv_rmse"]["median"] * 100.0)
        bars = ax.bar(x + offset, vals, width * 0.92, color=color, label=label, zorder=3)
        for bar, v in zip(bars, vals, strict=True):
            if v >= 5:
                ax.text(
                    bar.get_x() + bar.get_width() / 2,
                    bar.get_height() + 0.6,
                    f"{v:.0f}%",
                    ha="center",
                    fontsize=7,
                    color=TEXT,
                )
    ax.set_xticks(x, ["Clean" if b == "0.00" else f"+{float(b):.2g}× base" for b in budgets])
    ax.set_xlabel("Warm-tail Saturday poisoning intensity (A2)", color=MUTED, fontsize=9)
    ax.legend(frameon=False, fontsize=8, ncol=3, loc="upper left")
    _style(ax, "Out-of-sample non-working CV(RMSE) under high-leverage temperature poisoning", "Median NW CV(RMSE) (%)")
    ax.set_ylim(0, max(25, ax.get_ylim()[1] * 1.18))
    _save(fig, out / "a2-leverage-temp.png")


def plot_c1_verification_spoofing(data: dict, out: Path) -> None:
    """False-Verification Rate (FVR) across C1 spoofing attacks, before and after the Integrity Guard."""
    c1 = data["c1_verification_spoofing"]
    variants = list(c1)
    nice = {
        "shave_0.90": "Proportional\nshave (90%)",
        "shave_1.00": "Oracle-budget\nshave (100%)",
        "global_scale": "Global meter\nscaling",
        "synthetic": "Synthetic\nreplay",
    }
    shown_profiles = [p for p in ("TOWT", "LIGHTGBM", "LIGHTGBM_HUBER", "ROBUST_TOWT_GUARDED") if p in data["profiles"]]
    x = np.arange(len(variants))
    width = 0.78 / len(shown_profiles)

    fig, ax = plt.subplots(figsize=(8.6, 4.1))
    for i, p in enumerate(shown_profiles):
        label, color, _ = PROFILE_STYLE[p]
        if p == "ROBUST_TOWT_GUARDED":
            label = "Robust-TOWT + Guard (effective)"
        offset = (i - (len(shown_profiles) - 1) / 2.0) * width
        vals = []
        for v in variants:
            m = c1[v][p]
            metric = m["effective_fvr"] if p == "ROBUST_TOWT_GUARDED" else m["raw_fvr"]
            vals.append(float(metric or 0.0) * 100.0)
        bars = ax.bar(x + offset, vals, width * 0.92, color=color, label=label, zorder=3)
        for bar, val in zip(bars, vals, strict=True):
            ax.text(
                bar.get_x() + bar.get_width() / 2,
                bar.get_height() + 1.5,
                f"{val:.0f}%",
                ha="center",
                fontsize=7.5,
                color=TEXT,
            )
    ax.set_xticks(x, [nice.get(v, v) for v in variants])
    ax.set_ylim(0, 118)
    ax.legend(frameon=False, fontsize=8, ncol=2, loc="upper right")
    _style(
        ax,
        f"False-Verification Rate under C1 recovery spoofing ({data['split']} split)",
        "False-Verification Rate (%)",
    )
    _save(fig, out / "c1-verification-spoofing.png")


def plot_c2_conformal_collapse(data: dict, out: Path) -> None:
    """Split-conformal 90 % coverage collapse curve vs bilateral shift budget δ and Guard TPR."""
    c2b = data["c2_conformal_collapse"]["bilateral_shift"]
    deltas = list(c2b)
    x = np.array([float(d) * 100.0 for d in deltas])
    profiles = data["profiles"]

    fig, (ax1, ax2) = plt.subplots(1, 2, figsize=(10.2, 4.0))
    for p in profiles:
        if p == "ROBUST_TOWT_GUARDED":
            continue  # raw coverage equals ROBUST_TOWT; shown via Guard TPR on panel 2
        label, color, fmt = PROFILE_STYLE[p]
        y = [float(c2b[d][p]["calibrated_coverage"] or 0.0) * 100.0 for d in deltas]
        ax1.plot(x, y, fmt, color=color, linewidth=2.0, markersize=5.5, label=label, zorder=3)
    ax1.axhline(90.0, color=MUTED, linewidth=1.0, linestyle=(0, (4, 3)))
    ax1.text(x[0] + 0.5, 92.0, "nominal 90 %", color=MUTED, fontsize=8)
    ax1.set_xlabel("Total bilateral perturbation δ (%)", color=MUTED, fontsize=9)
    ax1.set_ylim(-2, 108)
    ax1.legend(frameon=False, fontsize=8, loc="lower left")
    _style(ax1, "Split-conformal 90 % coverage collapse (C2b)", "Empirical coverage (%)")

    if "ROBUST_TOWT_GUARDED" in profiles:
        tpr = [float(c2b[d]["ROBUST_TOWT_GUARDED"]["guard_tpr"] or 0.0) * 100.0 for d in deltas]
        acc_cov = [
            float(c2b[d]["ROBUST_TOWT_GUARDED"]["accepted_coverage"] or 0.0) * 100.0
            if c2b[d]["ROBUST_TOWT_GUARDED"]["accepted_coverage"] is not None
            else np.nan
            for d in deltas
        ]
        ax2.plot(
            x,
            tpr,
            "-P",
            color=GREEN,
            linewidth=2.2,
            markersize=6.0,
            label="Guard tampering detection (TPR)",
            zorder=3,
        )
        ax2.plot(
            x,
            acc_cov,
            "--D",
            color=TEAL,
            linewidth=1.8,
            markersize=5.0,
            label="Coverage on accepted (CLEAN) cases",
            zorder=3,
        )
        ax2.axhline(90.0, color=MUTED, linewidth=1.0, linestyle=(0, (4, 3)))
        ax2.set_xlabel("Total bilateral perturbation δ (%)", color=MUTED, fontsize=9)
        ax2.set_ylim(-2, 108)
        ax2.legend(frameon=False, fontsize=8, loc="center right")
        _style(ax2, "Conformal-Physics Guard response on C2b", "Rate (%)")

    _save(fig, out / "c2-conformal-collapse.png")


def build(artifacts: Path, out: Path, *, split: str = "test") -> list[str]:
    """Builds all M1 security benchmark figures from ``security-<split>.json`` into ``out``."""
    out.mkdir(parents=True, exist_ok=True)
    source = artifacts / f"security-{split}.json"
    data = json.loads(source.read_text(encoding="utf-8"))
    plot_a1_poisoning(data, out)
    plot_a2_leverage_temp(data, out)
    plot_c1_verification_spoofing(data, out)
    plot_c2_conformal_collapse(data, out)
    return [
        "a1-poisoning-evasion.png",
        "a2-leverage-temp.png",
        "c1-verification-spoofing.png",
        "c2-conformal-collapse.png",
    ]
