"""Unit tests for deterministic CSV micro-batching, OIDC uploader retries, and bridge metrics/logging."""

from __future__ import annotations

import json
import logging
import threading
import urllib.error
import urllib.request
from datetime import UTC, datetime
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from iot_bridge.bridge import BridgeConfig, IoTBridge
from iot_bridge.envelope import format_iso_utc, sign_envelope
from iot_bridge.logs import EcsFormatter
from iot_bridge.pki import generate_dev_pki
from iot_bridge.simulator import load_ed25519_private_key
from iot_bridge.store import BridgeStore, PendingReading, VerifiedReading
from iot_bridge.uploader import CoreApiTarget, CoreApiUploader, partition_non_conflicting, render_generic_csv


def test_partition_non_conflicting_splits_revisions() -> None:
    readings = [
        PendingReading(
            1,
            "meter-10000000201",
            "10000000201",
            "2026-10-15T10:00:00Z",
            "10.0",
            "ESTIMATED",
            1,
            "2026-10-15T10:30:01Z",
        ),
        PendingReading(
            2,
            "meter-10000000201",
            "10000000201",
            "2026-10-15T10:30:00Z",
            "12.0",
            "ACTUAL",
            2,
            "2026-10-15T11:00:01Z",
        ),
        PendingReading(
            3,
            "meter-10000000201",
            "10000000201",
            "2026-10-15T10:00:00Z",
            "11.5",
            "ACTUAL",
            3,
            "2026-10-15T11:05:00Z",
        ),
    ]
    chunks = partition_non_conflicting(readings)
    assert len(chunks) == 2
    assert [r.id for r in chunks[0]] == [1, 2]
    assert [r.id for r in chunks[1]] == [3]

    csv_bytes, source_as_of, filename = render_generic_csv(chunks[0])
    assert csv_bytes.decode("utf-8") == (
        "mprn,interval_start,kwh,quality\n"
        "10000000201,2026-10-15T10:00:00Z,10.0,ESTIMATED\n"
        "10000000201,2026-10-15T10:30:00Z,12.0,ACTUAL\n"
    )
    assert source_as_of == "2026-10-15T11:00:01Z"
    assert filename == "iot-edge-batch-1-2.csv"


def test_uploader_oidc_token_refresh_and_idempotent_flush(tmp_path: Path) -> None:
    state: dict[str, object] = {
        "token_calls": 0,
        "import_calls": 0,
        "fail_first_import_with": None,
        "received_bodies": [],
        "received_auth": [],
    }

    class MockServer(BaseHTTPRequestHandler):
        def do_POST(self) -> None:  # noqa: N802
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length)
            if self.path == "/token":
                state["token_calls"] = int(state["token_calls"]) + 1
                tok = f"token-{state['token_calls']}"
                body = json.dumps({"access_token": tok, "expires_in": 300}).encode("utf-8")
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            elif self.path == "/api/v1/imports":
                state["import_calls"] = int(state["import_calls"]) + 1
                fail_code = state["fail_first_import_with"]
                if fail_code is not None:
                    state["fail_first_import_with"] = None
                    self.send_response(int(fail_code))
                    self.end_headers()
                    return
                cast_bodies: list[bytes] = state["received_bodies"]  # type: ignore[assignment]
                cast_auth: list[str] = state["received_auth"]  # type: ignore[assignment]
                cast_bodies.append(raw)
                cast_auth.append(str(self.headers.get("Authorization", "")))
                status = HTTPStatus.ACCEPTED if len(cast_bodies) == 1 else HTTPStatus.OK
                body = json.dumps(
                    {"id": "0192a000-0000-7000-8000-000000009001", "status": "RECEIVED"}
                ).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            else:
                self.send_response(HTTPStatus.NOT_FOUND)
                self.end_headers()

        def log_message(self, format: str, *args: object) -> None:  # noqa: A002
            return

    server = ThreadingHTTPServer(("127.0.0.1", 0), MockServer)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        uploader = CoreApiUploader(
            CoreApiTarget(
                api_url=f"http://127.0.0.1:{port}",
                token_url=f"http://127.0.0.1:{port}/token",
                client_id="iot-bridge",
                client_secret="secret",
            ),
            attempts=3,
        )
        sample = [
            PendingReading(
                1,
                "meter-10000000201",
                "10000000201",
                "2026-10-15T10:00:00Z",
                "5.5",
                "ACTUAL",
                1,
                "2026-10-15T10:30:02Z",
            )
        ]

        # Simulate expired bearer token (401) -> uploader must automatically refresh and succeed.
        state["fail_first_import_with"] = 401
        first = uploader.upload_readings(sample)
        assert first.status_code == 202 and not first.duplicate
        assert state["token_calls"] == 2
        assert state["received_auth"] == ["Bearer token-2"]
        assert b"10000000201,2026-10-15T10:00:00Z,5.5,ACTUAL" in state["received_bodies"][0]  # type: ignore[index]
        assert b"2026-10-15T10:30:02Z" in state["received_bodies"][0]  # type: ignore[index]

        # Resend returns 200 duplicate.
        second = uploader.upload_readings(sample)
        assert second.status_code == 200 and second.duplicate
    finally:
        server.shutdown()
        server.server_close()


def test_bridge_flush_failure_preserves_spool_and_exposes_health_and_metrics(tmp_path: Path) -> None:
    pki = generate_dev_pki(
        broker_dir=tmp_path / "broker",
        bridge_dir=tmp_path / "bridge",
        edge_dir=tmp_path / "edge",
    )

    class FailingUploader(CoreApiUploader):
        def __init__(self) -> None:
            self.should_fail = True

        def upload_readings(self, readings):  # type: ignore[override]
            if self.should_fail:
                raise OSError("core-api temporarily unavailable")
            from iot_bridge.uploader import UploadOutcome

            return UploadOutcome(202, "batch-1", False)

    config = BridgeConfig(
        mqtt_host="localhost",
        mqtt_port=8883,
        mqtt_topic="meters/+/telemetry",
        client_id="iot-bridge",
        ca_cert_path=pki.ca_cert_path,
        crl_path=pki.crl_path,
        client_cert_path=pki.bridge_dir / "bridge.crt",
        client_key_path=pki.bridge_dir / "bridge.key",
        registry_path=pki.registry_path,
        state_db_path=tmp_path / "state.db",
        api_url="http://127.0.0.1:9",
        token_url="http://127.0.0.1:9/token",
        oidc_client_id="iot-bridge",
        oidc_client_secret="secret",
        metrics_host="127.0.0.1",
        metrics_port=0,
    )
    uploader = FailingUploader()
    bridge = IoTBridge(config, uploader=uploader)
    try:
        # Exercise direct message verification callback + metrics.
        key = load_ed25519_private_key(pki.edge_dir / "devices" / "meter-10000000201" / "ed25519.key")
        now = datetime.now(UTC)
        env = sign_envelope(
            device_id="meter-10000000201",
            mprn="10000000201",
            interval_start="2026-01-05T10:30:00Z",
            kwh="3.5",
            quality="ACTUAL",
            seq=1,
            sent_at=format_iso_utc(now),
            private_key=key,
        )

        class FakeMsg:
            topic = "meters/meter-10000000201/telemetry"
            payload = json.dumps(env).encode("utf-8")

        bridge._on_message(None, None, FakeMsg())  # type: ignore[arg-type]
        bridge._on_message(None, None, FakeMsg())  # type: ignore[arg-type]  # replay!
        assert bridge.store.pending_count() == 1

        # Failed upload must NOT lose the queued reading.
        assert bridge.flush_once() == 0
        assert bridge.store.pending_count() == 1

        # Recovery flushes cleanly.
        uploader.should_fail = False
        assert bridge.flush_once() == 1
        assert bridge.store.pending_count() == 0

        # HTTP /health (503 while MQTT disconnected) and /metrics.
        bridge._start_http_server()
        assert bridge._http_server is not None
        http_port = bridge._http_server.server_address[1]
        try:
            urllib.request.urlopen(f"http://127.0.0.1:{http_port}/health", timeout=5)
            raise AssertionError("expected 503 when disconnected")
        except urllib.error.HTTPError as exc:
            assert exc.code == 503

        with urllib.request.urlopen(f"http://127.0.0.1:{http_port}/metrics", timeout=5) as resp:
            metrics_text = resp.read().decode("utf-8")
        assert 'iot_bridge_messages_total{outcome="accepted",reason="none"} 1.0' in metrics_text
        assert 'iot_bridge_messages_total{outcome="rejected",reason="REPLAY_DETECTED"} 1.0' in metrics_text
        assert 'iot_bridge_batches_flushed_total{outcome="failed"} 1.0' in metrics_text
        assert 'iot_bridge_batches_flushed_total{outcome="accepted"} 1.0' in metrics_text
    finally:
        if bridge._http_server is not None:
            bridge._http_server.shutdown()
            bridge._http_server.server_close()
        bridge.store.close()


def test_ecs_formatter_includes_iot_fields() -> None:
    fmt = EcsFormatter("iot-bridge", "0.1.0", "test")
    record = logging.LogRecord("iot_bridge.bridge", logging.WARNING, __file__, 1, "Rejected", (), None)
    record.iot_fields = {"device_id": "meter-10000000201", "reason": "INVALID_SIGNATURE"}
    parsed = json.loads(fmt.format(record))
    assert parsed["service"]["name"] == "iot-bridge"
    assert parsed["iot"]["reason"] == "INVALID_SIGNATURE"


def test_store_marks_flushed_rows_idempotently(tmp_path: Path) -> None:
    store = BridgeStore(tmp_path / "state.db")
    now = datetime(2026, 10, 15, 11, 0, tzinfo=UTC)
    assert store.accept_reading(
        VerifiedReading(
            "meter-10000000201",
            "10000000201",
            "2026-10-15T10:30:00Z",
            "4.0",
            "ACTUAL",
            1,
            "2026-10-15T11:00:00Z",
        ),
        now,
    )
    rows = store.fetch_pending()
    assert len(rows) == 1
    store.mark_flushed([rows[0].id], "batch-123", now)
    assert store.fetch_pending() == []
    store.close()
