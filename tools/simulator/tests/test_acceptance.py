"""Unit tests for Phase 7f Steps 3 & 4 CLI commands (`run-story`, `verify-acceptance`)."""

from __future__ import annotations

import base64
import hashlib
import http.server
import json
import threading
import urllib.parse

import pytest

import simulator
from simulator import acceptance, scenario

PDF_BYTES = b"%PDF-1.7\n1 0 obj <<>> endobj\n%%EOF\n"
PDF_SHA256 = hashlib.sha256(PDF_BYTES).hexdigest()
PDF_REPR_DIGEST = f"sha-256=:{base64.b64encode(hashlib.sha256(PDF_BYTES).digest()).decode()}:"


class _FakeStack(http.server.BaseHTTPRequestHandler):
    state: dict = {}

    def _send(
        self,
        status: int,
        body: bytes,
        content_type: str = "application/json",
        extra: dict[str, str] | None = None,
    ):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _user(self) -> str:
        auth = self.headers.get("Authorization", "")
        return auth.removeprefix("Bearer token-for-")

    def do_POST(self):  # noqa: N802
        body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
        if self.path.endswith("/token"):
            form = {k: v[0] for k, v in urllib.parse.parse_qs(body.decode()).items()}
            cid = form.get("client_id")
            if form.get("grant_type") == "client_credentials":
                if cid == "meter-ingestion" and form.get("client_secret") == "real-ing-secret":
                    self._send(200, json.dumps({"access_token": "token-for-ingestion", "expires_in": 300}).encode())
                else:
                    self._send(401, b'{"error":"unauthorized_client"}')
                return
            if cid == "energyops-console":
                self._send(400, b'{"error":"unauthorized_client"}')
                return
            if cid == "demo-runner":
                if not self.state.get("demo_runner_enabled", True):
                    self._send(400, b'{"error":"unauthorized_client"}')
                    return
                if form.get("client_secret") != "real-runner-secret":
                    self._send(401, b'{"error":"unauthorized_client"}')
                    return
                user = form.get("username", "")
                pw = form.get("password", "")
                expected_pw = "revoke-pw" if user == "revoke.test" else "real-user-pw"
                if pw != expected_pw and not self.state.get("allow_demo_password", False):
                    self._send(401, b'{"error":"invalid_grant"}')
                    return
                self._send(200, json.dumps({"access_token": f"token-for-{user}", "expires_in": 300}).encode())
                return
            self._send(401, b'{"error":"unauthorized_client"}')
            return

        if self.path == "/api/v1/weather/imports/met-eireann":
            self.state.setdefault("calls", []).append(("POST", self.path, self._user()))
            self._send(200, json.dumps([{"station": "DUBLIN_AIRPORT", "status": "IMPORTED"}]).encode())
            return

        self._send(404, b"{}")

    def do_GET(self):  # noqa: N802
        user = self._user()
        parsed = urllib.parse.urlsplit(self.path)
        qs = urllib.parse.parse_qs(parsed.query)

        if parsed.path in ("/admin/", "/admin/master/console/", "/realms/master/.well-known/openid-configuration"):
            self._send(404, b"Not Found", "text/plain")
            return
        if parsed.path.startswith("/actuator/"):
            if self.state.get("leak_actuator"):
                self._send(200, b'{"status":"UP"}')
            else:
                self._send(200, b"<!doctype html><html><body>console</body></html>", "text/html")
            return
        if parsed.path == "/":
            csp = self.state.get(
                "csp",
                f"default-src 'self'; connect-src 'self' {self.state['auth_url']}; frame-ancestors 'none'",
            )
            self._send(
                200,
                b"<!doctype html><html></html>",
                "text/html",
                extra={
                    "Content-Security-Policy": csp,
                    "X-Content-Type-Options": "nosniff",
                    "Referrer-Policy": "same-origin",
                },
            )
            return

        if parsed.path == "/api/v1/cases":
            if user == "fm.cork":
                items = [{"reference": "EN-2026-0001", "building": "CRK-01"}]
            else:
                items = list(self.state.get("cases", []))
            self._send(200, json.dumps({"items": items}).encode())
            return

        if parsed.path == "/api/v1/cases/EN-2026-0001":
            detail = {
                "reference": "EN-2026-0001",
                "state": "CLOSED",
                "verifications": [
                    {
                        "status": "COMPLETED",
                        "recoveryOutcome": "RECOVERED",
                        "savingsStatus": "INDICATIVE",
                        "annualKwh": self.state.get("annual_kwh", 19303.0),
                    }
                ],
            }
            self._send(200, json.dumps(detail).encode())
            return

        if parsed.path == "/api/v1/cases/EN-2026-0001/reports":
            reports = [
                {
                    "verificationId": "0192a000-0000-7000-8000-000000000001",
                    "generatedAt": "2026-10-23T06:00:00Z",
                    "sha256": PDF_SHA256,
                    "sizeBytes": len(PDF_BYTES),
                    "href": "/api/v1/cases/EN-2026-0001/reports/0192a000-0000-7000-8000-000000000001",
                }
            ]
            self._send(200, json.dumps(reports).encode())
            return

        if parsed.path == "/api/v1/cases/EN-2026-0001/reports/0192a000-0000-7000-8000-000000000001":
            payload = b"%PDF-tampered" if self.state.get("tamper_pdf") else PDF_BYTES
            self._send(
                200,
                payload,
                "application/pdf",
                extra={"ETag": f'"{PDF_SHA256}"', "Repr-Digest": PDF_REPR_DIGEST},
            )
            return

        if parsed.path == "/api/v1/buildings":
            if user == "revoke.test" and not self.state.get("revoke_user_active", True):
                self._send(403, b'{"title":"Forbidden"}')
                return
            if user == "fm.cork":
                self._send(200, json.dumps([{"code": "CRK-01", "name": "Cork"}]).encode())
                return
            self._send(200, json.dumps([{"code": "DUB-01"}, {"code": "CRK-01"}, {"code": "GWY-01"}]).encode())
            return

        if parsed.path == "/api/v1/buildings/DUB-01":
            self._send(404 if user == "fm.cork" else 200, b"{}")
            return

        if parsed.path == "/api/v1/buildings/DUB-01/consumption":
            self._send(404 if user == "fm.cork" else 200, b'{"granularity":"day","points":[]}')
            return

        if parsed.path == "/api/v1/buildings/CRK-01/consumption":
            gran = qs.get("granularity", ["day"])[0]
            if user == "viewer" and gran == "hour":
                self._send(403, b'{"title":"Forbidden"}')
                return
            body = json.dumps({"building": "CRK-01", "granularity": gran, "points": [{"t": "2026-10-03"}]}).encode()
            self._send(200, body)
            return

        if parsed.path == "/api/v1/staff":
            staff = [{"username": "fm.cork", "displayName": "Aoife", "email": "fm.cork@example.test"}]
            if self.state.get("revoke_user_in_staff", True):
                staff.append({"username": "revoke.test", "displayName": "Revoke Test", "email": "revoke@example.test"})
            self._send(200, json.dumps(staff).encode())
            return

        self._send(404, b"{}")

    def log_message(self, *args):
        pass


@pytest.fixture
def fake_stack():
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), _FakeStack)
    base = f"http://127.0.0.1:{server.server_address[1]}"
    _FakeStack.state = {
        "auth_url": "https://auth.example.test",
        "demo_runner_enabled": True,
        "cases": [{"reference": "EN-2026-0001", "building": "CRK-01"}],
        "annual_kwh": 19303.0,
        "revoke_user_active": True,
        "revoke_user_in_staff": True,
        "calls": [],
    }
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        yield base, _FakeStack.state
    finally:
        server.shutdown()


def _set_env(monkeypatch, base: str) -> None:
    monkeypatch.setenv("API_URL", base)
    monkeypatch.setenv("KEYCLOAK_URL", base)
    monkeypatch.setenv("CONSOLE_URL", base)
    monkeypatch.setenv("AUTH_URL", base)
    monkeypatch.setenv("EXPECTED_CSP_ORIGIN", "https://auth.example.test")
    monkeypatch.setenv("INGESTION_CLIENT_ID", "meter-ingestion")
    monkeypatch.setenv("INGESTION_CLIENT_SECRET", "real-ing-secret")
    monkeypatch.setenv("DEMO_CLIENT_ID", "demo-runner")
    monkeypatch.setenv("DEMO_CLIENT_SECRET", "real-runner-secret")
    monkeypatch.setenv("DEMO_PASSWORD", "real-user-pw")
    monkeypatch.setenv("REVOKE_TEST_USER", "revoke.test")
    monkeypatch.setenv("REVOKE_TEST_PASSWORD", "revoke-pw")
    monkeypatch.delenv("TOKEN_URL", raising=False)


def test_run_story_fails_fast_when_database_already_has_cases(fake_stack, monkeypatch, capsys):
    base, state = fake_stack
    _set_env(monkeypatch, base)
    rc = simulator.main(["run-story", "--story", "brightwater-oct-2026"])
    assert rc == 1
    assert "fresh database required" in capsys.readouterr().err
    assert state["calls"] == []  # did not waste minutes importing weather


def test_run_story_imports_weather_generates_plays_and_checks_annual_savings(fake_stack, monkeypatch):
    base, state = fake_stack
    state["cases"] = []
    _set_env(monkeypatch, base)
    played: dict[str, object] = {}

    def fake_play(story, folder, api, uploader, timeout):
        played["story"] = story.preset
        played["manifest_exists"] = (folder / "manifest.json").exists()
        state["cases"] = [{"reference": "EN-2026-0001", "building": "CRK-01"}]

    monkeypatch.setattr(scenario, "play", fake_play)
    rc = simulator.main(["run-story", "--story", "brightwater-oct-2026"])
    assert rc == 0
    assert played == {"story": "brightwater-oct-2026", "manifest_exists": True}
    assert state["calls"] == [("POST", "/api/v1/weather/imports/met-eireann", "energy.manager")]


def test_verify_acceptance_full_happy_path_including_revocation_and_disabled_demo_runner(fake_stack, monkeypatch):
    base, state = fake_stack
    _set_env(monkeypatch, base)

    # 1. Story, RBAC, report SHA-256, revocation-before, external security while demo-runner active
    rc = simulator.main(["verify-acceptance", "--checks", "story,rbac,report,revocation-before,external"])
    assert rc == 0

    # 2. Revoke test user's last platform role -> fresh token gets 403 and staff directory clears role
    state["revoke_user_active"] = False
    state["revoke_user_in_staff"] = False
    rc = simulator.main(["verify-acceptance", "--checks", "revocation-after"])
    assert rc == 0

    # 3. Disable demo-runner client -> rejects even valid credentials
    state["demo_runner_enabled"] = False
    rc = simulator.main(["verify-acceptance", "--checks", "demo-runner-disabled"])
    assert rc == 0


def test_verify_acceptance_fails_on_tampered_pdf_sha256(fake_stack, monkeypatch, capsys):
    base, state = fake_stack
    state["tamper_pdf"] = True
    _set_env(monkeypatch, base)
    rc = simulator.main(["verify-acceptance", "--checks", "report"])
    assert rc == 1
    assert "SHA-256" in capsys.readouterr().err


def test_verify_acceptance_fails_on_out_of_range_annual_savings(fake_stack, monkeypatch, capsys):
    base, state = fake_stack
    state["annual_kwh"] = 1000.0
    _set_env(monkeypatch, base)
    rc = simulator.main(["verify-acceptance", "--checks", "story"])
    assert rc == 1
    assert "annualKwh" in capsys.readouterr().err


def test_verify_acceptance_fails_on_leaked_actuator_or_localhost_csp(fake_stack, monkeypatch, capsys):
    base, state = fake_stack
    _set_env(monkeypatch, base)

    state["leak_actuator"] = True
    assert simulator.main(["verify-acceptance", "--checks", "external"]) == 1
    assert "Actuator" in capsys.readouterr().err

    state["leak_actuator"] = False
    state["csp"] = "default-src 'self'; connect-src 'self' http://localhost:8180; frame-ancestors 'none'"
    assert simulator.main(["verify-acceptance", "--checks", "external"]) == 1
    assert "localhost" in capsys.readouterr().err


def test_verify_acceptance_fails_when_staff_directory_not_cleared_after_revocation(fake_stack, monkeypatch, capsys):
    base, state = fake_stack
    state["revoke_user_active"] = False
    state["revoke_user_in_staff"] = True
    _set_env(monkeypatch, base)
    assert simulator.main(["verify-acceptance", "--checks", "revocation-after"]) == 1
    assert "staff directory cleared" in capsys.readouterr().err


def test_verify_acceptance_fails_when_demo_runner_still_enabled(fake_stack, monkeypatch):
    base, _ = fake_stack
    _set_env(monkeypatch, base)
    with pytest.raises(acceptance.AcceptanceError):
        acceptance.check_demo_runner_disabled(
            auth_url=base,
            demo_client_secret="real-runner-secret",
            real_password="real-user-pw",
        )
