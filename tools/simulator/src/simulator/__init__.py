"""Synthetic meter data with known injected faults (ADR-0015)."""

from __future__ import annotations

import argparse
import datetime as dt
import json
import os
import sys
import tempfile
from pathlib import Path

DATA = Path(__file__).resolve().parents[2] / "data"
DEFAULT_WEATHER = DATA / "met-eireann-hourly-2026-07-01_2026-10-31.csv"
BENCHMARK_WEATHER = DATA / "met-eireann-hourly-2024-11-01_2025-12-31.csv"


def scenario_names() -> list[str]:
    from simulator import scenario

    return list(scenario.STORIES)


def main(argv: list[str] | None = None) -> int:
    from simulator import benchmark, output, presets, replay, weather

    parser = argparse.ArgumentParser(prog="simulator", description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)

    gen = sub.add_parser("generate", help="write a scenario's files, manifest and ground truth")
    gen.add_argument("--preset", choices=sorted(presets.PRESETS), default="brightwater-oct-2026")
    gen.add_argument("--out", type=Path, required=True)
    gen.add_argument("--seed", type=int)
    gen.add_argument("--weather", type=Path, default=DEFAULT_WEATHER)

    def add_target_args(cmd: argparse.ArgumentParser) -> None:
        cmd.add_argument("--api", default=os.environ.get("API_URL") or replay.DEFAULT_API)
        cmd.add_argument("--keycloak-url", default=os.environ.get("KEYCLOAK_URL") or replay.DEFAULT_KEYCLOAK_URL)
        cmd.add_argument("--keycloak-realm", default=os.environ.get("KEYCLOAK_REALM") or replay.DEFAULT_REALM)
        cmd.add_argument("--token-url", default=os.environ.get("TOKEN_URL") or None)
        cmd.add_argument(
            "--ingestion-client-id",
            "--client-id",
            dest="ingestion_client_id",
            default=os.environ.get("INGESTION_CLIENT_ID") or replay.Target.client_id,
        )
        cmd.add_argument(
            "--ingestion-client-secret",
            "--client-secret",
            dest="ingestion_client_secret",
            default=os.environ.get("INGESTION_CLIENT_SECRET") or replay.Target.client_secret,
        )

    rep = sub.add_parser("replay", help="upload generated files to core-api in delivery order")
    rep.add_argument("--from", dest="folder", type=Path, required=True)
    rep.add_argument("--until", help="stop after files delivered at this ISO instant, e.g. 2026-10-23T05:00:00Z")
    rep.add_argument("--interval", type=float, default=0.0, help="seconds between uploads")
    add_target_args(rep)

    story = sub.add_parser("play-story", help="play a demo story against a fresh stack and check its outcomes")
    story.add_argument("--from", dest="folder", type=Path, required=True)
    story.add_argument("--story", choices=sorted(scenario_names()), default="brightwater-oct-2026")
    add_target_args(story)
    story.add_argument("--demo-client-id", default=os.environ.get("DEMO_CLIENT_ID") or "energyops-console")
    story.add_argument("--demo-client-secret", default=os.environ.get("DEMO_CLIENT_SECRET") or None)
    story.add_argument("--demo-password", default=os.environ.get("DEMO_PASSWORD") or "demo")
    story.add_argument("--timeout", type=float, default=600.0, help="seconds to wait at each checkpoint")

    bench = sub.add_parser("benchmark", help="write the Phase 6 multi-building benchmark (extracts + truth)")
    bench.add_argument("--out", type=Path, required=True)
    bench.add_argument("--seed", type=int, default=benchmark.SEED)
    bench.add_argument("--buildings", type=int, default=50)
    bench.add_argument("--weather", type=Path, default=BENCHMARK_WEATHER)

    fetch = sub.add_parser("fetch-weather", help="re-create a committed Met Éireann extract")
    fetch.add_argument("--start", type=dt.date.fromisoformat, required=True)
    fetch.add_argument("--end", type=dt.date.fromisoformat, required=True)
    fetch.add_argument("--out", type=Path, required=True)
    fetch.add_argument(
        "--tail-bytes", type=int, default=900_000, help="how much of each station file to read, from its end"
    )

    imp_weather = sub.add_parser(
        "import-weather",
        help="trigger Met Éireann station import directly against core-api (avoids ALB/nginx 60 s timeout in VPC)",
    )
    imp_weather.add_argument("--api", default=os.environ.get("API_URL") or replay.DEFAULT_API)
    imp_weather.add_argument("--keycloak-url", default=os.environ.get("KEYCLOAK_URL") or replay.DEFAULT_KEYCLOAK_URL)
    imp_weather.add_argument("--keycloak-realm", default=os.environ.get("KEYCLOAK_REALM") or replay.DEFAULT_REALM)
    imp_weather.add_argument("--token-url", default=os.environ.get("TOKEN_URL") or None)
    imp_weather.add_argument("--demo-client-id", default=os.environ.get("DEMO_CLIENT_ID") or "energyops-console")
    imp_weather.add_argument("--demo-client-secret", default=os.environ.get("DEMO_CLIENT_SECRET") or None)
    imp_weather.add_argument("--user", default=os.environ.get("DEMO_USER") or "energy.manager")
    imp_weather.add_argument("--demo-password", default=os.environ.get("DEMO_PASSWORD") or "demo")
    imp_weather.add_argument("--timeout", type=float, default=600.0, help="HTTP read timeout in seconds (default 600)")

    run_story = sub.add_parser(
        "run-story",
        help="fresh-DB check, weather import, generate, play-story, and annual savings check (one VPC task)",
    )
    run_story.add_argument("--story", choices=sorted(scenario_names()), default="brightwater-oct-2026")
    run_story.add_argument("--weather", type=Path, default=DEFAULT_WEATHER)
    run_story.add_argument("--skip-weather-import", action="store_true", help="skip Met Éireann weather import")
    run_story.add_argument("--weather-timeout", type=float, default=600.0, help="weather import timeout (seconds)")
    run_story.add_argument("--timeout", type=float, default=600.0, help="seconds to wait at each story checkpoint")
    run_story.add_argument("--expected-annual-kwh", type=float, default=None)
    add_target_args(run_story)
    run_story.add_argument("--demo-client-id", default=os.environ.get("DEMO_CLIENT_ID") or "energyops-console")
    run_story.add_argument("--demo-client-secret", default=os.environ.get("DEMO_CLIENT_SECRET") or None)
    run_story.add_argument("--demo-password", default=os.environ.get("DEMO_PASSWORD") or "demo")

    verify = sub.add_parser(
        "verify-acceptance",
        help="run automated Phase 7f Step 4 acceptance checks (story, rbac, report, external, revocation)",
    )
    verify.add_argument(
        "--checks",
        default="story,rbac,report",
        help="checks: story,rbac,report,external,demo-runner-disabled,revocation-before,revocation-after",
    )
    verify.add_argument("--case-ref", default="EN-2026-0001")
    verify.add_argument("--expected-annual-kwh", type=float, default=19303.0)
    verify.add_argument("--console-url", default=os.environ.get("CONSOLE_URL") or None)
    verify.add_argument("--auth-url", default=os.environ.get("AUTH_URL") or None)
    verify.add_argument("--expected-csp-origin", default=os.environ.get("EXPECTED_CSP_ORIGIN") or None)
    verify.add_argument("--revoke-user", default=os.environ.get("REVOKE_TEST_USER") or "revoke.test")
    verify.add_argument("--revoke-password", default=os.environ.get("REVOKE_TEST_PASSWORD") or None)
    verify.add_argument("--revoke-role", default="FACILITY_MANAGER")
    add_target_args(verify)
    verify.add_argument("--demo-client-id", default=os.environ.get("DEMO_CLIENT_ID") or "energyops-console")
    verify.add_argument("--demo-client-secret", default=os.environ.get("DEMO_CLIENT_SECRET") or None)
    verify.add_argument("--demo-password", default=os.environ.get("DEMO_PASSWORD") or "demo")

    args = parser.parse_args(argv)
    if args.command == "generate":
        scenario = presets.PRESETS[args.preset]()
        if args.seed is not None:
            scenario.seed = args.seed
        manifest = output.generate(scenario, weather.Weather.load(args.weather), args.out)
        print(f"{scenario.name}: {len(manifest['files'])} files in {args.out}")
    elif args.command == "play-story":
        from simulator import scenario

        token_url = args.token_url or replay.token_url_for(args.keycloak_url, args.keycloak_realm)
        target = replay.Target(
            api=args.api,
            token_url=token_url,
            client_id=args.ingestion_client_id,
            client_secret=args.ingestion_client_secret,
        )
        api = scenario.Api(
            target.api,
            target.token_url,
            client_id=args.demo_client_id,
            client_secret=args.demo_client_secret,
            password=args.demo_password,
        )
        try:
            scenario.play(
                scenario.STORIES[args.story],
                args.folder,
                api,
                replay.Uploader(target),
                timeout=args.timeout,
            )
        except scenario.StoryMismatchError as e:
            print(f"FAILED  {e}")
            return 1
        print(f"{args.story}: every outcome matched the story")
    elif args.command == "replay":
        token_url = args.token_url or replay.token_url_for(args.keycloak_url, args.keycloak_realm)
        target = replay.Target(
            api=args.api,
            token_url=token_url,
            client_id=args.ingestion_client_id,
            client_secret=args.ingestion_client_secret,
        )
        uploader = replay.Uploader(target)
        sent = replay.replay(args.folder, uploader, until=args.until, interval=args.interval)
        print(f"uploaded {sent} files")
    elif args.command == "benchmark":
        b = benchmark.create(args.seed, args.buildings)
        benchmark.generate(b, weather.Weather.load(args.weather), args.out)
        print(f"benchmark: {len(b.buildings)} buildings, {len(b.faults)} faults in {args.out}")
    elif args.command == "import-weather":
        from simulator import scenario

        token_url = args.token_url or replay.token_url_for(args.keycloak_url, args.keycloak_realm)
        api = scenario.Api(
            args.api,
            token_url,
            client_id=args.demo_client_id,
            client_secret=args.demo_client_secret,
            password=args.demo_password,
        )
        status, payload, _ = api.call(
            "POST",
            "/api/v1/weather/imports/met-eireann",
            args.user,
            timeout=args.timeout,
        )
        if not (200 <= status < 300):
            print(f"FAILED  POST /api/v1/weather/imports/met-eireann returned HTTP {status}", file=sys.stderr)
            return 1
        print(json.dumps(payload, indent=2))
    elif args.command == "run-story":
        from simulator import acceptance, scenario

        token_url = args.token_url or replay.token_url_for(args.keycloak_url, args.keycloak_realm)
        target = replay.Target(
            api=args.api,
            token_url=token_url,
            client_id=args.ingestion_client_id,
            client_secret=args.ingestion_client_secret,
        )
        api = scenario.Api(
            target.api,
            target.token_url,
            client_id=args.demo_client_id,
            client_secret=args.demo_client_secret,
            password=args.demo_password,
        )
        # Fail fast before spending minutes importing weather if the database already contains cases.
        status, existing, _ = api.call("GET", "/api/v1/cases?limit=1", "energy.manager")
        if status != 200 or not isinstance(existing, dict) or existing.get("items"):
            print(
                f"FAILED  fresh database required before run-story (GET /api/v1/cases returned HTTP {status}, "
                f"items={len((existing or {}).get('items', [])) if isinstance(existing, dict) else 'invalid'})",
                file=sys.stderr,
            )
            return 1
        print("  ok  fresh database confirmed (0 existing cases)")

        if not args.skip_weather_import:
            print("Importing Met Éireann weather stations directly against core-api...")
            w_status, w_payload, _ = api.call(
                "POST",
                "/api/v1/weather/imports/met-eireann",
                "energy.manager",
                timeout=args.weather_timeout,
            )
            if not (200 <= w_status < 300):
                print(f"FAILED  weather import returned HTTP {w_status}", file=sys.stderr)
                return 1
            stations = len(w_payload) if isinstance(w_payload, list) else "ok"
            print(f"  ok  weather import completed ({stations} stations)")

        chosen = scenario.STORIES[args.story]
        with tempfile.TemporaryDirectory(prefix="energyops-story-") as tmp:
            folder = Path(tmp)
            manifest = output.generate(presets.PRESETS[chosen.preset](), weather.Weather.load(args.weather), folder)
            print(f"  ok  generated {chosen.preset}: {len(manifest['files'])} files")
            try:
                scenario.play(chosen, folder, api, replay.Uploader(target), timeout=args.timeout)
                expected_annual = args.expected_annual_kwh
                if expected_annual is None and args.story == "brightwater-oct-2026":
                    expected_annual = acceptance.EXPECTED_BRIGHTWATER_ANNUAL_KWH
                if expected_annual is not None:
                    acceptance.check_story_outcome(api, expected_annual_kwh=expected_annual)
            except (scenario.StoryMismatchError, acceptance.AcceptanceError) as e:
                print(f"FAILED  {e}", file=sys.stderr)
                return 1
        print(f"{args.story}: weather imported and every outcome matched the story")
    elif args.command == "verify-acceptance":
        from simulator import acceptance, scenario

        token_url = args.token_url or replay.token_url_for(args.keycloak_url, args.keycloak_realm)
        api = scenario.Api(
            args.api,
            token_url,
            client_id=args.demo_client_id,
            client_secret=args.demo_client_secret,
            password=args.demo_password,
        )
        requested = [c.strip() for c in args.checks.split(",") if c.strip()]
        valid = {
            "story",
            "rbac",
            "report",
            "external",
            "demo-runner-disabled",
            "revocation-before",
            "revocation-after",
        }
        unknown = [c for c in requested if c not in valid]
        if unknown:
            print(f"FAILED  unknown acceptance check(s): {unknown} (valid: {sorted(valid)})", file=sys.stderr)
            return 1
        try:
            for chk in requested:
                if chk == "story":
                    acceptance.check_story_outcome(
                        api, case_ref=args.case_ref, expected_annual_kwh=args.expected_annual_kwh
                    )
                elif chk == "rbac":
                    acceptance.check_rbac(api)
                elif chk == "report":
                    acceptance.check_report_integrity(api, case_ref=args.case_ref)
                elif chk == "external":
                    if not args.console_url or not args.auth_url:
                        raise acceptance.AcceptanceError(
                            "external check requires --console-url and --auth-url (or CONSOLE_URL / AUTH_URL)"
                        )
                    acceptance.check_external_security(
                        console_url=args.console_url,
                        auth_url=args.auth_url,
                        realm=args.keycloak_realm,
                        demo_client_id=args.demo_client_id,
                        demo_client_secret=args.demo_client_secret,
                        real_password=args.demo_password,
                        expected_csp_origin=args.expected_csp_origin,
                    )
                elif chk == "demo-runner-disabled":
                    auth_target = args.auth_url or args.keycloak_url
                    acceptance.check_demo_runner_disabled(
                        auth_url=auth_target,
                        realm=args.keycloak_realm,
                        demo_client_id=args.demo_client_id,
                        demo_client_secret=args.demo_client_secret,
                        real_password=args.demo_password,
                    )
                elif chk in ("revocation-before", "revocation-after"):
                    if not args.revoke_password:
                        raise acceptance.AcceptanceError(f"{chk} requires --revoke-password (or REVOKE_TEST_PASSWORD)")
                    acceptance.check_revocation_state(
                        api,
                        username=args.revoke_user,
                        user_password=args.revoke_password,
                        expect_active=(chk == "revocation-before"),
                        role=args.revoke_role,
                    )
        except acceptance.AcceptanceError as e:
            print(f"FAILED  {e}", file=sys.stderr)
            return 1
        print(f"PASS  acceptance checks completed: {', '.join(requested)}")
    else:
        rows = weather.fetch(args.start, args.end, args.out, tail_bytes=args.tail_bytes)
        print(f"{rows} rows written to {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
