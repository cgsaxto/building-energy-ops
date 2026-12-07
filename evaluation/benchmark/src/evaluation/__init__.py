"""Phase 6 benchmark evaluation (docs/analytics.md §5, ADR-0012).

    evaluation run --data .benchmark --split dev --out evaluation/artifacts
    evaluation tune --data .benchmark --out evaluation/artifacts      (development split only)
    evaluation verify --data .benchmark --split dev --out evaluation/artifacts
    evaluation calibrate --verification evaluation/artifacts/verification-dev.json --out evaluation/artifacts

The development split (January-September) is for looking and tuning. The test split (October-December) is
scored once, at the end of Phase 6, with the parameters and model chosen on the development split.
"""

from __future__ import annotations

import argparse
import json
import sys
from concurrent.futures import ProcessPoolExecutor
from pathlib import Path

from analytics import towt

from evaluation import baseline, calibrate, challenger, creep_tune, detect, final, score, security, tune, verify
from evaluation.data import SPLITS, Benchmark


def _building(folder: Path, code: str, split: str, parameters: dict, separate: bool) -> tuple[detect.BuildingRun, dict]:
    bench = Benchmark.load(folder)
    b = bench.building(code)

    def fit(training):
        return towt.fit(training, separate_non_working=separate)

    run = detect.walk(b, parameters, separate_non_working=separate)
    return run, baseline.building_error(bench, b, split, fit=fit)


def evaluate(
    folder: Path,
    split: str,
    parameters: dict | None = None,
    workers: int | None = None,
    separate_non_working: bool = True,
) -> dict:
    bench = Benchmark.load(folder)
    codes = bench.codes
    with ProcessPoolExecutor(max_workers=workers) as pool:
        results = list(
            pool.map(
                _building,
                [folder] * len(codes),
                codes,
                [split] * len(codes),
                [parameters or {}] * len(codes),
                [separate_non_working] * len(codes),
            )
        )
    runs, errors = [r for r, _ in results], [e for _, e in results]
    alerts = [a for r in runs for a in r.alerts]
    return {
        "split": split,
        "model": "separate_non_working" if separate_non_working else "shared",
        "parameters": {**detect.DEFAULTS, **(parameters or {})},
        "baseline": {"summary": baseline.summary(errors), "buildings": errors},
        "detection": score.score(bench, alerts, split),
        "jobs": sum(r.jobs for r in runs),
        "low_confidence_jobs": sum(r.low_confidence_jobs for r in runs),
    }


def markdown(r: dict) -> str:
    b, d = r["baseline"]["summary"], r["detection"]
    lines = [
        f"## Split `{r['split']}` ({d['building_years']} building-years)",
        "",
        f"Parameters: `{json.dumps(r['parameters'])}`; {r['jobs']} detection jobs, "
        f"{r['low_confidence_jobs']} low-confidence.",
        "",
        "| Baseline (out of sample) | Median | P90 |",
        "|---|---|---|",
        f"| CV(RMSE) | {b['cv_rmse']['median']:.1%} | {b['cv_rmse']['p90']:.1%} |",
        f"| abs(NMBE) | {b['abs_nmbe']['median']:.1%} | {b['abs_nmbe']['p90']:.1%} |",
        "",
        f"Buildings passing ASHRAE Guideline 14 out of sample: {b['share_passing_ashrae']:.0%} of {b['buildings']}.",
        "",
        "| Detection | Value |",
        "|---|---|",
        f"| Target events | {d['events']} |",
        f"| Detected / misses | {d['detected']} / {d['misses']} ({d['misses_per_building_year']} per building-year) |",
        f"| Alerts: true / other anomaly / false | {d['true_alerts']} / {d['other_anomaly_alerts']} / "
        f"{d['false_alarms']} ({d['false_alarms_per_building_year']} false per building-year) |",
        f"| Cases: true / other anomaly / false | {d['cases']['true']} / {d['cases']['other']} / "
        f"{d['cases']['false']} (precision {d['case_precision']}) |",
        f"| Alert precision / event recall / F1 | {d['precision']} / {d['recall']} / {d['f1']} |",
        f"| Delay, days (median / P90) | {d['delay_days']['median']} / {d['delay_days']['p90']} |",
        f"| Alerts bridging a day that couldn't be judged | {d['alerts_bridging_unjudged_days']} |",
        "",
        "| Recall by | Events | Detected | Recall |",
        "|---|---|---|---|",
    ]
    for group in ("recall_by_type", "recall_by_size"):
        for k, v in d[group].items():
            lines.append(f"| {k} | {v['events']} | {v['detected']} | {v['recall']} |")
    return "\n".join(lines) + "\n"


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="evaluation", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter
    )
    sub = parser.add_subparsers(dest="command", required=True)
    run = sub.add_parser("run", help="walk-forward detection and baseline error on one split")
    run.add_argument("--data", type=Path, required=True, help="a folder written by `simulator benchmark`")
    run.add_argument("--split", choices=sorted(SPLITS), required=True)
    run.add_argument("--out", type=Path, required=True)
    run.add_argument("--workers", type=int)
    tuning = sub.add_parser("tune", help="both TOWT variants over the threshold grid, on the development split")
    tuning.add_argument("--data", type=Path, required=True)
    tuning.add_argument("--out", type=Path, required=True)
    tuning.add_argument("--workers", type=int)
    tuning.add_argument("--reuse", type=Path, help="an earlier tuning.json on the same benchmark and code")
    checking = sub.add_parser("verify", help="verification of every case against the truth, both TOWT variants")
    checking.add_argument("--data", type=Path, required=True)
    checking.add_argument("--split", choices=sorted(SPLITS), required=True)
    checking.add_argument("--out", type=Path, required=True)
    checking.add_argument("--workers", type=int)
    cal = sub.add_parser("calibrate", help="split-conformal ci_scale from the development verifications")
    cal.add_argument("--verification", type=Path, required=True, help="verification-dev.json from `verify`")
    cal.add_argument("--model", default="separate_non_working")
    cal.add_argument("--out", type=Path, required=True)
    for name, what in (
        ("challenger-hyperparameters", "LightGBM settings by out-of-sample baseline error"),
        ("challenger", "LightGBM vs TOWT: baseline, detection, verification"),
    ):
        ch = sub.add_parser(name, help=f"6d, development split: {what}")
        ch.add_argument("--data", type=Path, required=True)
        ch.add_argument("--out", type=Path, required=True)
        ch.add_argument("--workers", type=int)
    ct = sub.add_parser("tune-creep", help="6e-1: AFTER_HOURS_BASELOAD_CREEP thresholds, development split only")
    ct.add_argument("--data", type=Path, required=True)
    ct.add_argument("--out", type=Path, required=True)
    ct.add_argument("--workers", type=int)
    fin = sub.add_parser("final", help="6f: the test split, once, with everything frozen on the development split")
    fin.add_argument("--data", type=Path, required=True)
    fin.add_argument("--out", type=Path, required=True)
    fin.add_argument("--workers", type=int)
    rep = sub.add_parser("report", help="6f-2: the figures of docs/evaluation-report.md from the scored results")
    rep.add_argument("--data", type=Path, required=True)
    rep.add_argument("--artifacts", type=Path, required=True)
    rep.add_argument("--out", type=Path, required=True)
    sdev = sub.add_parser("security-dev", help="M1: adversarial FDIA benchmark on the development split only")
    sdev.add_argument("--data", type=Path, required=True)
    sdev.add_argument("--out", type=Path, required=True)
    sdev.add_argument("--workers", type=int)
    stest = sub.add_parser("security-test", help="M1: held-out test split, scored once with frozen defense parameters")
    stest.add_argument("--data", type=Path, required=True)
    stest.add_argument("--out", type=Path, required=True)
    stest.add_argument("--workers", type=int)
    srep = sub.add_parser("security-report", help="M1: render figures of docs/ai-security-evaluation.md")
    srep.add_argument("--artifacts", type=Path, required=True)
    srep.add_argument("--out", type=Path, required=True)
    srep.add_argument("--split", choices=sorted(SPLITS), default="test")
    args = parser.parse_args(argv)

    if args.command == "security-report":
        from evaluation import security_report

        files = security_report.build(args.artifacts, args.out, split=args.split)
        print(json.dumps({"figures": files}, indent=2))
        return 0

    if args.command == "security-dev":
        r = security.run_dev(args.data, workers=args.workers)
        args.out.mkdir(parents=True, exist_ok=True)
        (args.out / "security-dev.json").write_text(json.dumps(r, indent=2, default=str) + "\n", encoding="utf-8")
        text = security.markdown(r)
        (args.out / "security-dev.md").write_text(text, encoding="utf-8")
        print(text)
        return 0

    if args.command == "security-test":
        r = security.run_test(args.data, args.out, workers=args.workers)
        args.out.mkdir(parents=True, exist_ok=True)
        (args.out / "security-test.json").write_text(json.dumps(r, indent=2, default=str) + "\n", encoding="utf-8")
        text = security.markdown(r)
        (args.out / "security-test.md").write_text(text, encoding="utf-8")
        print(text)
        return 0

    if args.command == "report":
        from evaluation import report

        facts = report.build(args.data, args.artifacts, args.out)
        print(json.dumps(facts, indent=2, default=str))
        return 0

    if args.command == "final":
        r = final.run(args.data, args.out, workers=args.workers)
        args.out.mkdir(parents=True, exist_ok=True)
        (args.out / "test.json").write_text(json.dumps(r, indent=2, default=str) + "\n", encoding="utf-8")
        text = final.markdown(r)
        (args.out / "test.md").write_text(text, encoding="utf-8")
        print(text)
        return 0

    if args.command == "tune-creep":
        t = creep_tune.grid(args.data, "dev", workers=args.workers)
        args.out.mkdir(parents=True, exist_ok=True)
        (args.out / "tuning-creep.json").write_text(json.dumps(t, indent=2, default=str) + "\n", encoding="utf-8")
        text = creep_tune.markdown(t)
        (args.out / "tuning-creep.md").write_text(text, encoding="utf-8")
        print(text)
        print(f"selected: {t['selected'] and t['selected']['parameters']}")
        return 0

    if args.command in ("challenger-hyperparameters", "challenger"):
        args.out.mkdir(parents=True, exist_ok=True)
        if args.command == "challenger-hyperparameters":
            result, text, name = None, None, "challenger-hyperparameters"
            result = challenger.hyperparameters(args.data, "dev", workers=args.workers)
            text = challenger.markdown_hyperparameters(result)
        else:
            name = "challenger"
            result = challenger.compare(args.data, "dev", workers=args.workers)
            text = challenger.markdown(result)
        (args.out / f"{name}.json").write_text(json.dumps(result, indent=2, default=str) + "\n", encoding="utf-8")
        (args.out / f"{name}.md").write_text(text, encoding="utf-8")
        print(text)
        return 0

    if args.command == "calibrate":
        v = json.loads(args.verification.read_text(encoding="utf-8"))
        if v["split"] != "dev":
            parser.error("calibrate on the development split only")
        c = calibrate.calibrate(v["models"][args.model]["verifications"])
        args.out.mkdir(parents=True, exist_ok=True)
        (args.out / "calibration.json").write_text(json.dumps(c, indent=2) + "\n", encoding="utf-8")
        text = calibrate.markdown(c)
        (args.out / "calibration.md").write_text(text, encoding="utf-8")
        print(text)
        return 0

    if args.command == "verify":
        v = verify.run(args.data, args.split, workers=args.workers)
        args.out.mkdir(parents=True, exist_ok=True)
        (args.out / f"verification-{args.split}.json").write_text(json.dumps(v, indent=2) + "\n", encoding="utf-8")
        text = verify.markdown(v)
        (args.out / f"verification-{args.split}.md").write_text(text, encoding="utf-8")
        print(text)
        return 0

    if args.command == "tune":
        reuse = json.loads(args.reuse.read_text(encoding="utf-8")) if args.reuse else None
        t = tune.grid(args.data, "dev", workers=args.workers, reuse=reuse)
        args.out.mkdir(parents=True, exist_ok=True)
        (args.out / "tuning.json").write_text(json.dumps(t, indent=2) + "\n", encoding="utf-8")
        text = tune.markdown(t)
        (args.out / "tuning.md").write_text(text, encoding="utf-8")
        print(text)
        print(f"selected: {json.dumps(t['selected'])}")
        return 0
    result = evaluate(args.data, args.split, workers=args.workers)
    args.out.mkdir(parents=True, exist_ok=True)
    (args.out / f"{args.split}.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    text = markdown(result)
    (args.out / f"{args.split}.md").write_text(text, encoding="utf-8")
    print(text)
    return 0


if __name__ == "__main__":
    sys.exit(main())
