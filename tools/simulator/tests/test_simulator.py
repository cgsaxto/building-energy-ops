import csv
import datetime as dt
import hashlib
import http.server
import json
import threading
import urllib.parse
from pathlib import Path

import pytest

import simulator
from simulator import DEFAULT_WEATHER, calendar, output, presets, replay, scenario
from simulator.weather import Weather


@pytest.fixture(scope="module")
def weather() -> Weather:
    return Weather.load(DEFAULT_WEATHER)


@pytest.fixture(scope="module")
def demo(tmp_path_factory, weather) -> Path:
    out = tmp_path_factory.mktemp("demo")
    output.generate(presets.brightwater_oct_2026(), weather, out)
    return out


def totals(folder: Path) -> dict[tuple[str, str], tuple[float, float]]:
    with (folder / "daily_totals.csv").open() as f:
        return {(r["building"], r["day"]): (float(r["kwh"]), float(r["kwh_without_events"])) for r in csv.DictReader(f)}


def labels(folder: Path) -> dict[str, dict]:
    return {label["type"]: label for label in json.loads((folder / "labels.json").read_text())}


# --- Calendar mirrors core-api (same table as IrishPublicHolidaysTests) ------------------------------------


def test_irish_public_holidays_2026_match_core_api():
    assert calendar.public_holidays(2026) == {
        dt.date(2026, m, d)
        for m, d in [(1, 1), (2, 2), (3, 17), (4, 6), (5, 4), (6, 1), (8, 3), (10, 26), (12, 25), (12, 26)]
    }


@pytest.mark.parametrize(
    ("year", "expected"),
    [
        (2023, dt.date(2023, 2, 6)),
        (2024, dt.date(2024, 2, 5)),
        (2027, dt.date(2027, 2, 1)),
        (2030, dt.date(2030, 2, 1)),
    ],
)
def test_st_brigids_day_rule(year, expected):
    assert expected in calendar.public_holidays(year)


def test_no_st_brigids_day_before_2023():
    assert not any(d.month == 2 for d in calendar.public_holidays(2022))


@pytest.mark.parametrize(
    ("year", "expected"),
    [
        (2024, dt.date(2024, 3, 31)),
        (2026, dt.date(2026, 4, 5)),
        (2038, dt.date(2038, 4, 25)),
        (2285, dt.date(2285, 3, 22)),
    ],
)
def test_easter(year, expected):
    assert calendar.easter_sunday(year) == expected


# --- Calibration against docs/demo-scenario.md -------------------------------------------------------------


def test_cork_normal_weekend_is_about_60_kwh_and_the_fault_weekend_about_230(demo):
    t = totals(demo)
    for day in ("2026-09-26", "2026-09-27", "2026-10-10", "2026-10-11"):
        assert 50 <= t[("CRK-01", day)][0] <= 70
    faulty = [t[("CRK-01", d)][0] for d in ("2026-10-03", "2026-10-04")]
    assert 200 <= sum(faulty) / 2 <= 260


def test_fault_label_is_the_exact_difference_and_high_severity(demo):
    t = totals(demo)
    label = labels(demo)["hvac_weekend_schedule"]
    by_days = sum(t[("CRK-01", d)][0] - t[("CRK-01", d)][1] for d in label["affected_days"])
    assert label["affected_days"] == ["2026-10-03", "2026-10-04"]
    assert label["effect_kwh"] == pytest.approx(by_days, abs=0.01)
    assert label["effect_kwh"] * 0.25 >= 75  # >= EUR 75 per week -> High (CASE-04)


def test_weekdays_are_unaffected_by_the_weekend_fault(demo):
    t = totals(demo)
    assert t[("CRK-01", "2026-10-05")][0] == pytest.approx(t[("CRK-01", "2026-10-05")][1])


def test_planned_activity_raises_only_its_saturday(demo):
    t = totals(demo)
    label = labels(demo)["planned_activity"]
    assert label["affected_days"] == ["2026-10-17"]
    assert label["effect_kwh"] > 100
    assert t[("GWY-01", "2026-10-24")][0] == pytest.approx(t[("GWY-01", "2026-10-24")][1])


# --- File format -------------------------------------------------------------------------------------------


def read_hdf(path: Path) -> list[list[str]]:
    lines = path.read_text().splitlines()
    assert lines[0] == "MPRN,Read Value,Read Type,Read Date and End Time"
    return [line.split(",") for line in lines[1:]]


def test_files_look_like_real_hdf_exports(demo):
    rows = read_hdf(demo / "files" / "HDF_kW_10000000201_20261003.csv")
    assert len(rows) == 48
    assert rows[0][3] == "04-10-2026 00:00"  # newest first; the midnight end belongs to 3 Oct
    assert rows[-1][3] == "03-10-2026 00:30"
    assert {r[2] for r in rows} == {"Active Import Interval (kW)"}


def test_autumn_clock_change_repeats_wall_times_like_the_real_files(demo):
    rows = read_hdf(demo / "files" / "HDF_kW_10000000201_20261025.csv")
    walls = [r[3] for r in rows]
    assert len(rows) == 50
    i = walls.index("25-10-2026 02:00")
    assert walls[i : i + 6] == [
        "25-10-2026 02:00",
        "25-10-2026 01:30",
        "25-10-2026 01:00",
        "25-10-2026 01:30",
        "25-10-2026 01:00",
        "25-10-2026 00:30",
    ]


def test_meter_gap_removes_ten_hours(demo):
    rows = read_hdf(demo / "files" / "HDF_kW_10000000102_20261013.csv")
    assert len(rows) == 28
    assert not any(r[3] in ("13-10-2026 00:30", "13-10-2026 10:00") for r in rows)


def test_estimate_arrives_first_and_the_actual_later(demo):
    files = json.loads((demo / "manifest.json").read_text())["files"]
    day = [f for f in files if f["mprn"] == "10000000201" and f["day"] == "2026-10-14"]
    assert [f["format"] for f in day] == ["GENERIC", "HDF"]  # manifest is in delivery order
    assert day[0]["deliver_at"] == "2026-10-15T04:00:00Z" and day[1]["deliver_at"] == "2026-10-18T04:00:00Z"
    assert "ESTIMATED" in (demo / day[0]["path"]).read_text()


def test_manifest_is_in_delivery_order_and_complete(demo):
    files = json.loads((demo / "manifest.json").read_text())["files"]
    assert [f["deliver_at"] for f in files] == sorted(f["deliver_at"] for f in files)
    assert len(files) == 123 * 4 + 1  # Jul-Oct, four meters, plus one estimate


# --- Determinism and variants ------------------------------------------------------------------------------


def digest(folder: Path) -> str:
    h = hashlib.sha256()
    for p in sorted(folder.rglob("*")):
        if p.is_file():
            h.update(p.relative_to(folder).as_posix().encode() + p.read_bytes())
    return h.hexdigest()


def test_same_seed_gives_byte_identical_output(tmp_path, weather, demo):
    output.generate(presets.brightwater_oct_2026(), weather, tmp_path)
    assert digest(tmp_path) == digest(demo)


def test_a_different_seed_changes_values_but_not_the_ground_truth_structure(tmp_path, weather, demo):
    scenario = presets.brightwater_oct_2026()
    scenario.seed = 7
    output.generate(scenario, weather, tmp_path)
    assert digest(tmp_path) != digest(demo)
    assert labels(tmp_path).keys() == labels(demo).keys()


def test_not_fixed_variant_keeps_the_fault_on_later_weekends(tmp_path, weather):
    output.generate(presets.brightwater_oct_2026_not_fixed(), weather, tmp_path)
    assert "2026-10-10" in labels(tmp_path)["hvac_weekend_schedule"]["affected_days"]


def test_galway_september_fault_spans_three_weekends(tmp_path, weather):
    output.generate(presets.gwy_sep_2026(), weather, tmp_path)
    days = labels(tmp_path)["hvac_weekend_schedule"]["affected_days"]
    assert days == ["2026-09-05", "2026-09-06", "2026-09-12", "2026-09-13", "2026-09-19", "2026-09-20"]


# --- Replay ------------------------------------------------------------------------------------------------


class _Recorder(http.server.BaseHTTPRequestHandler):
    uploads: list[tuple[str, bytes]] = []
    token_requests: list[tuple[str, dict[str, str]]] = []
    api_calls: list[tuple[str, str, str]] = []
    weather_status: int = 200

    def do_POST(self):  # noqa: N802 (http.server naming)
        body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        if self.path.endswith("/token"):
            form = {k: v[0] for k, v in urllib.parse.parse_qs(body.decode()).items()}
            _Recorder.token_requests.append((self.path, form))
            payload = {"access_token": "t", "expires_in": 300}
            status = 200
        elif self.path == "/api/v1/weather/imports/met-eireann":
            _Recorder.api_calls.append(("POST", self.path, self.headers["Authorization"]))
            payload = [{"station": "DUBLIN_AIRPORT", "status": "IMPORTED", "rows": 8760}]
            status = _Recorder.weather_status
        else:
            _Recorder.uploads.append((self.headers["Authorization"], body))
            payload = {"id": str(len(_Recorder.uploads)), "status": "RECEIVED"}
            status = 202
        data = json.dumps(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):  # noqa: N802 (http.server naming)
        _Recorder.api_calls.append(("GET", self.path, self.headers["Authorization"]))
        data = json.dumps({"items": []}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass


def test_replay_uploads_in_delivery_order_with_source_as_of_until_the_cutoff(demo):
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _Recorder)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_address[1]}"
    try:
        _Recorder.uploads.clear()
        uploader = replay.Uploader(replay.Target(api=base, token_url=f"{base}/token"))
        sent = replay.replay(demo, uploader, until="2026-07-03T04:00:00Z", log=lambda _: None)
    finally:
        server.shutdown()
    assert sent == 8  # 1 and 2 July, four meters each
    assert all(auth == "Bearer t" for auth, _ in _Recorder.uploads)
    first = _Recorder.uploads[0][1].decode()
    assert 'name="sourceAsOf"\r\n\r\n2026-07-02T04:00:00Z' in first
    assert "HDF_kW_10000000101_20260701.csv" in first


def test_replay_resumes_after_a_checkpoint_without_resending(demo):
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _Recorder)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_address[1]}"
    try:
        _Recorder.uploads.clear()
        uploader = replay.Uploader(replay.Target(api=base, token_url=f"{base}/token"))
        first = replay.replay(demo, uploader, until="2026-07-02T04:00:00Z", log=lambda _: None)
        resumed = replay.replay(
            demo, uploader, until="2026-07-03T04:00:00Z", after="2026-07-02T04:00:00Z", log=lambda _: None
        )
    finally:
        server.shutdown()
    assert (first, resumed) == (4, 4)  # 1 July, then 2 July, never 1 July twice
    names = [body.decode().split('filename="')[1].split('"')[0] for _, body in _Recorder.uploads]
    assert len(set(names)) == 8


def test_the_story_truth_is_the_mean_fault_effect_over_four_reporting_days(demo):
    story = scenario.STORIES["brightwater-oct-2026"]

    truth = scenario.true_avoided_kwh(demo, story)

    labels = [lb for lb in json.loads((demo / "labels.json").read_text()) if lb["type"] == "hvac_weekend_schedule"]
    assert labels[0]["affected_days"] == ["2026-10-03", "2026-10-04"]
    assert truth == pytest.approx(labels[0]["effect_kwh"] / 2 * 4)  # docs: "≈ 680 kWh"


def test_every_story_resolves_after_detection_and_verifies_after_resolution():
    for story in scenario.STORIES.values():
        assert story.detected_by < story.resolved_at < story.verified_by
        assert story.preset in presets.PRESETS


def test_token_url_strips_trailing_slash_and_uses_realm():
    assert replay.token_url_for("https://auth.example.ie/") == (
        "https://auth.example.ie/realms/energyops/protocol/openid-connect/token"
    )
    assert replay.token_url_for("https://auth.example.ie", "custom") == (
        "https://auth.example.ie/realms/custom/protocol/openid-connect/token"
    )


def test_scenario_api_uses_configured_client_secret_and_password():
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _Recorder)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_address[1]}"
    try:
        _Recorder.token_requests.clear()
        _Recorder.api_calls.clear()
        public_api = scenario.Api(f"{base}/", replay.token_url_for(base))
        assert public_api.call("GET", "/api/v1/cases", "fm.cork")[0] == 200

        confidential_api = scenario.Api(
            f"{base}/",
            replay.token_url_for(base),
            client_id="demo-runner",
            client_secret="runner-secret",
            password="aws-password",
        )
        assert confidential_api.call("GET", "/api/v1/cases", "energy.manager")[0] == 200
    finally:
        server.shutdown()

    assert _Recorder.token_requests == [
        (
            "/realms/energyops/protocol/openid-connect/token",
            {
                "grant_type": "password",
                "client_id": "energyops-console",
                "username": "fm.cork",
                "password": "demo",
            },
        ),
        (
            "/realms/energyops/protocol/openid-connect/token",
            {
                "grant_type": "password",
                "client_id": "demo-runner",
                "client_secret": "runner-secret",
                "username": "energy.manager",
                "password": "aws-password",
            },
        ),
    ]
    assert _Recorder.api_calls == [
        ("GET", "/api/v1/cases", "Bearer t"),
        ("GET", "/api/v1/cases", "Bearer t"),
    ]


def test_replay_cli_reads_keycloak_url_and_client_credentials_from_env(demo, monkeypatch):
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _Recorder)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_address[1]}"
    monkeypatch.setenv("API_URL", f"{base}/")
    monkeypatch.setenv("KEYCLOAK_URL", f"{base}/")
    monkeypatch.setenv("INGESTION_CLIENT_ID", "aws-uploader")
    monkeypatch.setenv("INGESTION_CLIENT_SECRET", "aws-secret")
    monkeypatch.delenv("TOKEN_URL", raising=False)
    try:
        _Recorder.uploads.clear()
        _Recorder.token_requests.clear()
        rc = simulator.main(["replay", "--from", str(demo), "--until", "2026-07-02T04:00:00Z"])
    finally:
        server.shutdown()

    assert rc == 0
    assert len(_Recorder.uploads) == 4
    assert _Recorder.token_requests == [
        (
            "/realms/energyops/protocol/openid-connect/token",
            {
                "grant_type": "client_credentials",
                "client_id": "aws-uploader",
                "client_secret": "aws-secret",
                "scope": "readings:write",
            },
        )
    ]


def test_play_story_cli_wires_configurable_demo_and_ingestion_clients(demo, monkeypatch):
    captured: dict[str, object] = {}

    def fake_play(story, folder, api, uploader, timeout):
        captured["story"] = story.preset
        captured["api"] = api
        captured["uploader"] = uploader

    monkeypatch.setattr(scenario, "play", fake_play)
    monkeypatch.setenv("API_URL", "https://energyops.example.ie/")
    monkeypatch.setenv("KEYCLOAK_URL", "https://auth.example.ie/")
    monkeypatch.setenv("INGESTION_CLIENT_ID", "meter-ingestion")
    monkeypatch.setenv("INGESTION_CLIENT_SECRET", "ing-secret")
    monkeypatch.setenv("DEMO_CLIENT_ID", "demo-runner")
    monkeypatch.setenv("DEMO_CLIENT_SECRET", "runner-secret")
    monkeypatch.setenv("DEMO_PASSWORD", "str0ng-pass")
    monkeypatch.delenv("TOKEN_URL", raising=False)

    rc = simulator.main(["play-story", "--from", str(demo), "--story", "brightwater-oct-2026"])

    assert rc == 0
    api = captured["api"]
    uploader = captured["uploader"]
    assert isinstance(api, scenario.Api)
    assert isinstance(uploader, replay.Uploader)
    assert api.api == "https://energyops.example.ie"
    assert api.token_url == "https://auth.example.ie/realms/energyops/protocol/openid-connect/token"
    assert api.client_id == "demo-runner"
    assert api.client_secret == "runner-secret"
    assert api.password == "str0ng-pass"
    assert uploader.target == replay.Target(
        api="https://energyops.example.ie/",
        token_url="https://auth.example.ie/realms/energyops/protocol/openid-connect/token",
        client_id="meter-ingestion",
        client_secret="ing-secret",
    )


def test_import_weather_cli_posts_directly_to_core_api_with_demo_runner_token(monkeypatch, capsys):
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _Recorder)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_address[1]}"
    monkeypatch.setenv("API_URL", base)
    monkeypatch.setenv("KEYCLOAK_URL", base)
    monkeypatch.setenv("DEMO_CLIENT_ID", "demo-runner")
    monkeypatch.setenv("DEMO_CLIENT_SECRET", "runner-secret")
    monkeypatch.setenv("DEMO_PASSWORD", "aws-password")
    monkeypatch.delenv("TOKEN_URL", raising=False)
    try:
        _Recorder.token_requests.clear()
        _Recorder.api_calls.clear()
        _Recorder.weather_status = 200
        rc = simulator.main(["import-weather", "--timeout", "600"])
    finally:
        server.shutdown()

    assert rc == 0
    assert _Recorder.token_requests == [
        (
            "/realms/energyops/protocol/openid-connect/token",
            {
                "grant_type": "password",
                "client_id": "demo-runner",
                "client_secret": "runner-secret",
                "username": "energy.manager",
                "password": "aws-password",
            },
        )
    ]
    assert _Recorder.api_calls == [("POST", "/api/v1/weather/imports/met-eireann", "Bearer t")]
    printed = json.loads(capsys.readouterr().out)
    assert printed == [{"station": "DUBLIN_AIRPORT", "status": "IMPORTED", "rows": 8760}]


def test_import_weather_cli_returns_nonzero_on_http_error(monkeypatch, capsys):
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _Recorder)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_address[1]}"
    monkeypatch.setenv("API_URL", base)
    monkeypatch.setenv("KEYCLOAK_URL", base)
    monkeypatch.setenv("DEMO_CLIENT_ID", "demo-runner")
    monkeypatch.setenv("DEMO_CLIENT_SECRET", "runner-secret")
    monkeypatch.setenv("DEMO_PASSWORD", "aws-password")
    monkeypatch.delenv("TOKEN_URL", raising=False)
    try:
        _Recorder.token_requests.clear()
        _Recorder.api_calls.clear()
        _Recorder.weather_status = 403
        rc = simulator.main(["import-weather"])
    finally:
        _Recorder.weather_status = 200
        server.shutdown()

    assert rc == 1
    assert "HTTP 403" in capsys.readouterr().err
