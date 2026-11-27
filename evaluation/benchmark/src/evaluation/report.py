"""Phase 6f-2: the figures of docs/evaluation-report.md, from the committed results and the benchmark.

    evaluation report --data .benchmark --artifacts evaluation/artifacts --out docs/img/evaluation

Reads the development and test results already scored (nothing is tuned or re-scored) and re-walks only the few
buildings the failure-case gallery shows, to plot what the detector expected on each day. Static PNGs on a white
surface; every number they show is also in the report's tables.
"""

from __future__ import annotations

import datetime as dt
import json
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402
import numpy as np  # noqa: E402

from evaluation import detect  # noqa: E402
from evaluation.data import Benchmark  # noqa: E402

# Validated categorical slots 1-2 (dataviz reference palette, light): series identity only.
BLUE, ORANGE = "#257de0", "#f47230"
TEXT, MUTED, GRID, SHADE = "#191919", "#666666", "#e6e6e6", "#f2f2f2"


def _style(ax, title: str, ylabel: str) -> None:
    ax.set_title(title, loc="left", fontsize=11, color=TEXT, pad=10)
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


def baseline_error(test: dict, out: Path) -> None:
    towt = {r["building"]: r["cv_rmse"] for r in test["baseline_per_building"]["TOWT"]}
    gbm = {r["building"]: r["cv_rmse"] for r in test["baseline_per_building"]["LIGHTGBM"]}
    x = np.array([towt[b] for b in towt]) * 100
    y = np.array([gbm[b] for b in towt]) * 100
    fig, ax = plt.subplots(figsize=(5.2, 4.6))
    hi = max(x.max(), y.max()) * 1.08
    ax.plot([0, hi], [0, hi], color=MUTED, linewidth=1, linestyle=(0, (4, 3)))
    ax.text(hi * 0.12, hi * 0.2, "same error", color=MUTED, fontsize=8, rotation=38)
    ax.scatter(x, y, s=34, color=BLUE, edgecolor="white", linewidth=1.5, zorder=3)
    better = int((y < x).sum())
    ax.text(
        hi * 0.97,
        hi * 0.06,
        f"below the line: LightGBM better ({better} of {len(x)})",
        color=MUTED,
        fontsize=8,
        ha="right",
    )
    ax.set_xlim(0, hi)
    ax.set_ylim(0, hi)
    ax.set_xlabel("TOWT CV(RMSE), %", color=MUTED, fontsize=9)
    _style(ax, "Out-of-sample baseline error per building, test split", "LightGBM CV(RMSE), %")
    ax.grid(axis="x", color=GRID, linewidth=0.8)
    _save(fig, out / "baseline-error.png")


def recall_by_size(dev: dict, test: dict, out: Path) -> None:
    buckets = list(dev["detection"]["recall_by_size"])
    fig, ax = plt.subplots(figsize=(6.4, 3.6))
    width = 0.36
    x = np.arange(len(buckets))
    for offset, (name, result, color) in zip(
        (-width / 2 - 0.01, width / 2 + 0.01), (("Development", dev, BLUE), ("Test", test, ORANGE)), strict=True
    ):
        detection = result["detection"].get("TOWT", result["detection"])  # test results are per model
        groups = detection["recall_by_size"]
        values = [groups[b]["recall"] or 0 for b in buckets]
        bars = ax.bar(x + offset, values, width, color=color, label=name, zorder=3)
        for bar, b in zip(bars, buckets, strict=True):
            g = groups[b]
            ax.text(
                bar.get_x() + bar.get_width() / 2,
                bar.get_height() + 0.02,
                f"{g['detected']}/{g['events']}",
                ha="center",
                fontsize=8,
                color=TEXT,
            )
    ax.set_xticks(x, [f"extra {b}" for b in buckets])
    ax.set_ylim(0, 1.15)
    ax.legend(frameon=False, fontsize=8, loc="upper left")
    _style(ax, "Weekend detector recall by fault size (extra kWh over a normal day)", "Recall")
    _save(fig, out / "recall-by-size.png")


def interval_coverage(calibration: dict, test: dict, out: Path) -> None:
    held = calibration["held_out_by_group"]["all"]
    t = test["verification"]["TOWT"]
    groups = [
        ("Development, held out", held["raw"]["coverage"], held["calibrated"]["coverage"], held["raw"]["n"]),
        ("Test", t["bootstrap"]["coverage"], t["calibrated"]["coverage"], t["calibrated"]["n"]),
    ]
    fig, ax = plt.subplots(figsize=(6.0, 3.6))
    width = 0.34
    x = np.arange(len(groups))
    for offset, idx, name, color in (
        (-width / 2 - 0.01, 1, "Raw bootstrap interval", BLUE),
        (width / 2 + 0.01, 2, "Calibrated (ci_scale 2.099)", ORANGE),
    ):
        bars = ax.bar(x + offset, [g[idx] for g in groups], width, color=color, label=name, zorder=3)
        for bar, g in zip(bars, groups, strict=True):
            ax.text(  # inside the bar's top, clear of the target line: white on blue, near-black on orange
                bar.get_x() + bar.get_width() / 2,
                bar.get_height() - 0.07,
                f"{g[idx]:.2f}",
                ha="center",
                fontsize=8,
                color="white" if color == BLUE else TEXT,
            )
    ax.axhline(0.9, color=MUTED, linewidth=1, linestyle=(0, (4, 3)))
    ax.text(-0.62, 0.915, "target 0.90", color=MUTED, fontsize=8)
    ax.set_xticks(x, [f"{g[0]} ({g[3]} cases)" for g in groups])
    ax.set_ylim(0, 1.15)
    ax.legend(frameon=False, fontsize=8, loc="upper left")
    _style(ax, "Share of true savings inside the nominal 90 % interval (ESTIMATED)", "Coverage")
    _save(fig, out / "interval-coverage.png")


def savings_vs_truth(dev_rows: list[dict], test_rows: list[dict], out: Path) -> list[dict]:
    fig, ax = plt.subplots(figsize=(5.6, 4.8))
    worst = []
    hi = 0.0
    for name, rows, color, end in (
        ("Development", dev_rows, BLUE, "2025-09-30"),
        ("Test", test_rows, ORANGE, "2025-12-31"),
    ):
        lo_split = "2025-01-01" if name == "Development" else "2025-10-01"
        cases = [
            r
            for r in rows
            if r["savings"] == "ESTIMATED"
            and r["true_avoided_kwh"]
            and lo_split <= r["resolved_on"]
            and r["reporting_to"] <= end
            and r["true_recovery"] in ("RECOVERED", "PARTIALLY_RECOVERED")
        ]
        x = np.array([r["true_avoided_kwh"] for r in cases])
        y = np.array([r["avoided_kwh"] for r in cases])
        err = np.array([[r["avoided_kwh"] - r["ci_low_kwh"], r["ci_high_kwh"] - r["avoided_kwh"]] for r in cases]).T
        ax.errorbar(
            x,
            y,
            yerr=err,
            fmt="o",
            markersize=5,
            color=color,
            ecolor=color,
            elinewidth=1,
            alpha=0.9,
            markeredgecolor="white",
            markeredgewidth=1,
            label=f"{name} ({len(cases)} cases)",
            zorder=3,
        )
        hi = max(hi, x.max(), (y + err[1]).max())
        worst += [
            {**r, "split": name, "error": (r["avoided_kwh"] - r["true_avoided_kwh"]) / r["true_avoided_kwh"]}
            for r in cases
        ]
    ax.plot([0, hi * 1.05], [0, hi * 1.05], color=MUTED, linewidth=1, linestyle=(0, (4, 3)))
    ax.set_xlim(0, hi * 1.05)
    ax.set_ylim(0, hi * 1.05)
    ax.set_xlabel("True avoided kWh (fault persisted − metered)", color=MUTED, fontsize=9)
    ax.legend(frameon=False, fontsize=8, loc="upper left")
    _style(ax, "ESTIMATED savings against the truth, calibrated 90 % intervals", "Estimated avoided kWh")
    ax.grid(axis="x", color=GRID, linewidth=0.8)
    _save(fig, out / "savings-vs-truth.png")
    return sorted(worst, key=lambda r: -abs(r["error"]))[:3]


def gallery_day(
    bench: Benchmark,
    code: str,
    first: dt.date,
    last: dt.date,
    title: str,
    path: Path,
    fault: str | None = None,
    alert: tuple[dt.date, dt.date] | None = None,
) -> dict:
    """The non-working days around an event, as the production detector judged them: metered, its expectation,
    the band up to its flag threshold, and the normal building (truth). Walked from the start of the year, so the
    training exclusions are those of the scored run."""
    record: dict = {}
    detect.walk(bench.building(code), last=last, record=record)
    days = sorted(d for d in record if first <= d <= last)
    truth = bench.truth[bench.truth["building"] == code].set_index("day")
    p = detect.DEFAULTS
    x = np.arange(len(days))
    expected = np.array([record[d]["expected_kwh"] for d in days])
    actual = np.array([record[d]["actual_kwh"] for d in days])
    normal = np.array([truth.at[d, "kwh_without_events"] for d in days])
    threshold = expected + np.maximum(p["rel_threshold"] * expected, p["abs_threshold_kwh"])
    fig, ax = plt.subplots(figsize=(7.2, 3.6))
    faulty = [i for i, d in enumerate(days) if fault and truth.at[d, "fault"] == fault]
    alerted = [i for i, d in enumerate(days) if alert and alert[0] <= d <= alert[1]]
    for i in faulty:
        ax.axvspan(i - 0.45, i + 0.45, color=SHADE, zorder=0, linewidth=0)
    ax.vlines(
        x,
        expected,
        threshold,
        color="#cfcfcf",
        linewidth=7,
        zorder=1,
        label=f"Up to the flag threshold (+max({p['rel_threshold']:.0%}, {p['abs_threshold_kwh']:g} kWh))",
    )
    ax.scatter(x, normal, marker="_", s=180, color=MUTED, linewidth=2, zorder=2, label="Normal building (truth)")
    ax.scatter(
        x, expected, s=36, color=ORANGE, edgecolor="white", linewidth=1.5, zorder=3, label="Detector's expectation"
    )
    ax.scatter(x, actual, s=36, color=BLUE, edgecolor="white", linewidth=1.5, zorder=4, label="Metered")
    flagged = [i for i, d in enumerate(days) if record[d]["flagged"]]
    top = max(threshold.max(), actual.max(), normal.max())
    if flagged:
        ax.scatter(flagged, [top * 1.12] * len(flagged), marker="v", s=40, color=TEXT, zorder=5, label="Flagged")
    for i in alerted:
        ax.annotate("alert", (i, top * 1.2), ha="center", fontsize=7, color=TEXT)
    if faulty:
        ax.annotate("fault days shaded", (faulty[0] - 0.4, top * 1.28), fontsize=7, color=MUTED)
    ax.set_xticks(x, [d.strftime("%a %d %b") for d in days], rotation=60, ha="right", fontsize=7)
    ax.set_xlim(-0.7, len(days) - 0.3)
    ax.set_ylim(0, top * 1.6)
    ax.legend(frameon=False, fontsize=7, loc="upper left", ncols=2)
    _style(ax, title, "kWh per day")
    _save(fig, path)
    return {
        d.isoformat(): {
            "actual": round(float(a), 1),
            "expected": round(float(e), 1),
            "normal": round(float(n), 1),
            "threshold": round(float(t), 1),
            "flagged": record[d]["flagged"],
        }
        for d, a, e, n, t in zip(days, actual, expected, normal, threshold, strict=True)
    }


def creep_weeks(bench: Benchmark, code: str, fault: str, title: str, path: Path) -> list[tuple[str, float]]:
    from analytics import creep

    b = bench.building(code)
    frame = b.frame
    f = next(x for x in bench.faults(code) if x["id"] == fault)
    start = dt.date.fromisoformat(f["start"][:10])
    fix = dt.date.fromisoformat(f["claimed_fix"][:10])
    sundays = [start - dt.timedelta(days=(start.weekday() + 1) % 7) + dt.timedelta(weeks=w) for w in range(-6, 14)]
    levels = [(s, creep.weekly_levels(frame, s, 1)[0]["level_kw"]) for s in sundays]
    fig, ax = plt.subplots(figsize=(7.2, 3.2))
    ax.axvspan(start, fix, color=SHADE, zorder=0, linewidth=0, label="Creep, until the claimed fix")
    ax.plot(
        [s for s, v in levels if v],
        [v for _, v in levels if v],
        "-o",
        color=BLUE,
        linewidth=2,
        markersize=5,
        markeredgecolor="white",
        markeredgewidth=1.5,
        label="Night-time level (10th percentile)",
    )
    ax.set_ylim(0, max(v for _, v in levels if v) * 1.3)
    ax.legend(frameon=False, fontsize=7, loc="lower left")
    _style(ax, title, "kW")
    fig.autofmt_xdate()
    _save(fig, path)
    return [(s.isoformat(), round(v, 3)) for s, v in levels if v]


def build(folder: Path, artifacts: Path, out: Path) -> dict:
    out.mkdir(parents=True, exist_ok=True)
    dev = json.loads((artifacts / "dev.json").read_text())
    test = json.loads((artifacts / "test.json").read_text())
    calibration = json.loads((artifacts / "calibration.json").read_text())
    dev_rows = json.loads((artifacts / "verification-dev.json").read_text())["models"]["separate_non_working"][
        "verifications"
    ]
    test_rows = test["verification"]["TOWT"]["verifications"]
    bench = Benchmark.load(folder)
    baseline_error(test, out)
    recall_by_size(dev, test, out)
    interval_coverage(calibration, test, out)
    facts: dict = {
        "worst_savings": [
            {
                k: r[k]
                for k in (
                    "fault",
                    "split",
                    "type",
                    "fault_days_used",
                    "avoided_kwh",
                    "true_avoided_kwh",
                    "ci_low_kwh",
                    "ci_high_kwh",
                    "error",
                )
            }
            for r in savings_vs_truth(dev_rows, test_rows, out)
        ]
    }
    d = dt.date.fromisoformat
    cases = {
        "test-miss-BEN-50-F4": (
            "BEN-50",
            d("2025-09-20"),
            d("2025-10-26"),
            "BEN-50-F4",
            None,
            "Test miss: lights left on, +30 %, BEN-50",
        ),
        "test-false-BEN-34": (
            "BEN-34",
            d("2025-11-08"),
            d("2025-12-14"),
            None,
            (d("2025-11-29"), d("2025-11-30")),
            "Test false case: BEN-34, 29-30 November",
        ),
        "dev-false-BEN-44": (
            "BEN-44",
            d("2025-04-26"),
            d("2025-06-08"),
            None,
            (d("2025-05-17"), d("2025-05-18")),
            "Development false case: BEN-44, warm weekends in late May",
        ),
        "dev-miss-BEN-20-F3": (
            "BEN-20",
            d("2025-06-21"),
            d("2025-08-17"),
            "BEN-20-F3",
            None,
            "Development miss: a small building's lights, BEN-20",
        ),
        "dev-miss-BEN-23-F3": (
            "BEN-23",
            d("2025-09-06"),
            d("2025-10-05"),
            "BEN-23-F3",
            None,
            "Development miss: a short 13 % fault, BEN-23",
        ),
    }
    for name, (code, first, last, fault, alert, title) in cases.items():
        facts[name] = gallery_day(bench, code, first, last, title, out / f"gallery-{name}.png", fault, alert)
    facts["creep-miss-BEN-14-F3"] = creep_weeks(
        bench, "BEN-14", "BEN-14-F3", "Creep miss: 2.4 % a week, BEN-14", out / "gallery-creep-BEN-14-F3.png"
    )
    (artifacts / "report-facts.json").write_text(json.dumps(facts, indent=2, default=str) + "\n", encoding="utf-8")
    return facts
