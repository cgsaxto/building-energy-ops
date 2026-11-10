"""Synthetic meter data with known injected faults (ADR-0015)."""

from __future__ import annotations

import argparse
import datetime as dt
import sys
from pathlib import Path

DEFAULT_WEATHER = Path(__file__).resolve().parents[2] / "data" / "met-eireann-hourly-2026-07-01_2026-10-31.csv"


def main(argv: list[str] | None = None) -> int:
    from simulator import output, presets, replay, weather

    parser = argparse.ArgumentParser(prog="simulator", description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    gen = sub.add_parser("generate", help="write a scenario's files, manifest and ground truth")
    gen.add_argument("--preset", choices=sorted(presets.PRESETS), default="brightwater-oct-2026")
    gen.add_argument("--out", type=Path, required=True)
    gen.add_argument("--seed", type=int)
    gen.add_argument("--weather", type=Path, default=DEFAULT_WEATHER)

    rep = sub.add_parser("replay", help="upload generated files to core-api in delivery order")
    rep.add_argument("--from", dest="folder", type=Path, required=True)
    rep.add_argument("--until", help="stop after files delivered at this ISO instant, e.g. 2026-10-23T05:00:00Z")
    rep.add_argument("--interval", type=float, default=0.0, help="seconds between uploads")
    rep.add_argument("--api", default=replay.Target.api)
    rep.add_argument("--token-url", default=replay.Target.token_url)

    fetch = sub.add_parser("fetch-weather", help="re-create the committed Met Éireann extract")
    fetch.add_argument("--start", type=dt.date.fromisoformat, required=True)
    fetch.add_argument("--end", type=dt.date.fromisoformat, required=True)
    fetch.add_argument("--out", type=Path, required=True)

    args = parser.parse_args(argv)
    if args.command == "generate":
        scenario = presets.PRESETS[args.preset]()
        if args.seed is not None:
            scenario.seed = args.seed
        manifest = output.generate(scenario, weather.Weather.load(args.weather), args.out)
        print(f"{scenario.name}: {len(manifest['files'])} files in {args.out}")
    elif args.command == "replay":
        uploader = replay.Uploader(replay.Target(api=args.api, token_url=args.token_url))
        sent = replay.replay(args.folder, uploader, until=args.until, interval=args.interval)
        print(f"uploaded {sent} files")
    else:
        print(f"{weather.fetch(args.start, args.end, args.out)} rows written to {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
