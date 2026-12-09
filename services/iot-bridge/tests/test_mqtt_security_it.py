"""Real-Mosquitto TLS 1.3 mTLS security integration tests (M2).

Runs against the repository's actual ``infra/compose/mosquitto/mosquitto.conf`` and ``acl`` inside a
pinned ``eclipse-mosquitto:2.0.22`` Docker container, verifying all defense-in-depth layers end to end:

1. Authorized meter mTLS + Ed25519 -> IoTBridge -> GENERIC CSV upload to core-api /api/v1/imports.
2. Unauthorized rogue-CA cert, missing client cert, and plaintext TCP -> rejected at TLS handshake.
3. Revoked meter cert -> rejected by Mosquitto CRL at TLS handshake AND by Bridge CRL/registry layer.
4. Cross-meter topic spoofing (even with spoofed MQTT client_id) & sibling subscribe -> blocked by
   Mosquitto ``%u`` ACL; cross-meter MPRN spoofing -> rejected by Bridge ``IDENTITY_MISMATCH``.
5. Tampered payload (modified kWh) -> rejected by Bridge ``INVALID_SIGNATURE`` without advancing ``last_seq``.
6. Replayed / older ``seq`` packets (including across Bridge restart) and stale ``sent_at`` -> rejected.
7. Malformed, schema-violating, and oversized payloads -> rejected without disrupting valid ingestion.
"""

from __future__ import annotations

import json
import os
import shutil
import socket
import ssl
import subprocess
import threading
import time
from collections.abc import Iterator
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import paho.mqtt.client as mqtt
import pytest
from paho.mqtt.enums import CallbackAPIVersion

from iot_bridge.bridge import BridgeConfig, IoTBridge, build_mtls_context
from iot_bridge.envelope import format_iso_utc, sign_envelope
from iot_bridge.pki import GeneratedPki, MeterSpec, generate_dev_pki
from iot_bridge.simulator import load_ed25519_private_key, publish_frame
from iot_bridge.verifier import RejectReason

MOSQUITTO_IMAGE = "eclipse-mosquitto:2.0.22"
REPO_ROOT = Path(__file__).resolve().parents[3]
MOSQUITTO_CONF_DIR = REPO_ROOT / "infra" / "compose" / "mosquitto"


@dataclass
class RecordedUpload:
    auth_header: str
    raw_body: bytes


@dataclass
class MockCoreApi:
    server: ThreadingHTTPServer
    port: int
    uploads: list[RecordedUpload] = field(default_factory=list)
    token_requests: int = 0
    _lock: threading.Lock = field(default_factory=threading.Lock)

    def snapshot_uploads(self) -> list[RecordedUpload]:
        with self._lock:
            return list(self.uploads)

    def clear_uploads(self) -> None:
        with self._lock:
            self.uploads.clear()

    def stop(self) -> None:
        self.server.shutdown()
        self.server.server_close()


def _start_mock_core_api() -> MockCoreApi:
    uploads: list[RecordedUpload] = []
    lock = threading.Lock()
    state = {"token_requests": 0, "batch_seq": 0}

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self) -> None:  # noqa: N802
            length = int(self.headers.get("Content-Length", "0"))
            raw = self.rfile.read(length)
            if self.path == "/token":
                with lock:
                    state["token_requests"] += 1
                    tok = f"mock-iot-token-{state['token_requests']}"
                body = json.dumps({"access_token": tok, "expires_in": 300}).encode("utf-8")
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            elif self.path == "/api/v1/imports":
                with lock:
                    state["batch_seq"] += 1
                    batch_id = f"0192a000-0000-7000-8000-{state['batch_seq']:012d}"
                    uploads.append(RecordedUpload(str(self.headers.get("Authorization", "")), raw))
                body = json.dumps({"id": batch_id, "status": "RECEIVED"}).encode("utf-8")
                self.send_response(HTTPStatus.ACCEPTED)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            else:
                self.send_response(HTTPStatus.NOT_FOUND)
                self.end_headers()

        def log_message(self, format: str, *args: object) -> None:  # noqa: A002
            return

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, name="mock-core-api", daemon=True)
    thread.start()
    mock = MockCoreApi(server=server, port=port, uploads=uploads, _lock=lock)
    return mock


def _wait_tcp(host: str, port: int, timeout: float = 15.0) -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            with socket.create_connection((host, port), timeout=1.0):
                return
        except OSError:
            time.sleep(0.1)
    raise TimeoutError(f"TCP port {host}:{port} did not open within {timeout}s")


def _wait_until(predicate, timeout: float = 10.0, message: str = "condition timed out") -> None:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return
        time.sleep(0.05)
    raise AssertionError(message)


def _metric_value(bridge: IoTBridge, *, outcome: str, reason: str) -> float:
    val = bridge.prom_registry.get_sample_value(
        "iot_bridge_messages_total",
        {"outcome": outcome, "reason": reason},
    )
    return 0.0 if val is None else float(val)


@dataclass
class LiveStack:
    pki: GeneratedPki
    mqtt_port: int
    mock_api: MockCoreApi
    state_db: Path
    bridge: IoTBridge
    container_id: str

    def make_bridge_config(self) -> BridgeConfig:
        return BridgeConfig(
            mqtt_host="127.0.0.1",
            mqtt_port=self.mqtt_port,
            mqtt_topic="meters/+/telemetry",
            client_id="iot-bridge",
            ca_cert_path=self.pki.ca_cert_path,
            crl_path=self.pki.crl_path,
            client_cert_path=self.pki.bridge_dir / "bridge.crt",
            client_key_path=self.pki.bridge_dir / "bridge.key",
            registry_path=self.pki.registry_path,
            state_db_path=self.state_db,
            api_url=f"http://127.0.0.1:{self.mock_api.port}",
            token_url=f"http://127.0.0.1:{self.mock_api.port}/token",
            oidc_client_id="iot-bridge",
            oidc_client_secret="iot-bridge-dev-secret",
            flush_interval_seconds=0.25,
            max_clock_skew_seconds=300,
        )

    def restart_bridge(self) -> IoTBridge:
        self.bridge.stop()
        new_bridge = IoTBridge(self.make_bridge_config())
        new_bridge.start(start_http=False)
        assert new_bridge.wait_until_connected(timeout=15.0), "restarted bridge failed to reconnect"
        self.bridge = new_bridge
        return new_bridge


@pytest.fixture(scope="module")
def live_stack(tmp_path_factory: pytest.TempPathFactory) -> Iterator[LiveStack]:
    in_ci = os.environ.get("CI", "").lower() == "true"
    if shutil.which("docker") is None:
        if in_ci:
            pytest.fail("docker binary not installed in CI")
        pytest.skip("docker binary not installed")
    probe = subprocess.run(["docker", "info"], capture_output=True, text=True, check=False)
    if probe.returncode != 0:
        msg = f"Docker daemon unavailable: {probe.stderr.strip()}"
        if in_ci:
            pytest.fail(msg)
        pytest.skip(msg)

    base = tmp_path_factory.mktemp("iot_mtls_it")
    broker_dir = base / "broker"
    bridge_dir = base / "bridge"
    edge_dir = base / "edge"
    state_db = base / "state.db"

    pki = generate_dev_pki(
        broker_dir=broker_dir,
        bridge_dir=bridge_dir,
        edge_dir=edge_dir,
        meters=(
            MeterSpec("meter-10000000101", "10000000101", revoked=False),
            MeterSpec("meter-10000000201", "10000000201", revoked=False),
            MeterSpec("meter-10000000888", "10000000888", revoked=True, registry_status="active"),
            MeterSpec("meter-10000000999", "10000000999", revoked=True, registry_status="revoked"),
        ),
        broker_dns_names=("mosquitto", "localhost"),
        broker_ip_addrs=("127.0.0.1",),
    )

    # On Linux CI, pytest runs unprivileged while mosquitto runs as uid 1883 inside the container.
    # Grant read access to the ephemeral test mount directory so Mosquitto can load the test keypair.
    os.chmod(broker_dir, 0o755)
    for item in broker_dir.iterdir():
        os.chmod(item, 0o644)

    run = subprocess.run(
        [
            "docker",
            "run",
            "-d",
            "--rm",
            "-p",
            "127.0.0.1:0:8883",
            "-v",
            f"{MOSQUITTO_CONF_DIR}:/mosquitto/config:ro",
            "-v",
            f"{broker_dir}:/mosquitto/certs:ro",
            MOSQUITTO_IMAGE,
        ],
        capture_output=True,
        text=True,
        check=True,
    )
    container_id = run.stdout.strip()
    mock_api = _start_mock_core_api()
    bridge: IoTBridge | None = None
    try:
        port_out = subprocess.run(
            ["docker", "port", container_id, "8883/tcp"],
            capture_output=True,
            text=True,
            check=True,
        ).stdout.strip()
        mqtt_port = int(port_out.splitlines()[0].rsplit(":", 1)[1])
        _wait_tcp("127.0.0.1", mqtt_port, timeout=15.0)

        stack = LiveStack(
            pki=pki,
            mqtt_port=mqtt_port,
            mock_api=mock_api,
            state_db=state_db,
            bridge=None,  # type: ignore[arg-type]
            container_id=container_id,
        )
        bridge = IoTBridge(stack.make_bridge_config())
        stack.bridge = bridge
        bridge.start(start_http=False)
        if not bridge.wait_until_connected(timeout=15.0):
            logs = subprocess.run(
                ["docker", "logs", container_id], capture_output=True, text=True, check=False
            )
            raise RuntimeError(
                f"Bridge failed to connect over mTLS. Mosquitto logs:\n{logs.stdout}\n{logs.stderr}"
            )
        yield stack
    finally:
        if bridge is not None:
            stack.bridge.stop()
        mock_api.stop()
        subprocess.run(["docker", "rm", "-f", container_id], capture_output=True, check=False)


def _publish_as_meter(
    stack: LiveStack,
    device_id: str,
    *,
    seq: int,
    interval_start: str,
    kwh: str = "12.5",
    mprn: str | None = None,
    topic: str | None = None,
    sent_at: datetime | None = None,
    mutate: dict | None = None,
    client_id: str | None = None,
    raw_override: bytes | None = None,
) -> bytes:
    dev_dir = stack.pki.edge_dir / "devices" / device_id
    meta = json.loads((dev_dir / "meta.json").read_text(encoding="utf-8"))
    if raw_override is not None:
        payload = raw_override
    else:
        key = load_ed25519_private_key(dev_dir / "ed25519.key")
        env = sign_envelope(
            device_id=device_id,
            mprn=mprn or str(meta["mprn"]),
            interval_start=interval_start,
            kwh=kwh,
            quality="ACTUAL",
            seq=seq,
            sent_at=format_iso_utc(datetime.now(UTC) if sent_at is None else sent_at),
            private_key=key,
        )
        if mutate:
            env.update(mutate)
        payload = json.dumps(env, separators=(",", ":")).encode("utf-8")

    publish_frame(
        host="127.0.0.1",
        port=stack.mqtt_port,
        ca_cert=stack.pki.edge_dir / "ca.crt",
        client_cert=dev_dir / "client.crt",
        client_key=dev_dir / "client.key",
        topic=topic or f"meters/{device_id}/telemetry",
        payload=payload,
        client_id=client_id or f"{device_id}-it",
        timeout=10.0,
    )
    return payload


@pytest.mark.integration
def test_authorized_meter_end_to_end_delivery_to_core_api(live_stack: LiveStack) -> None:
    live_stack.mock_api.clear_uploads()
    before_accepted = _metric_value(live_stack.bridge, outcome="accepted", reason="none")

    _publish_as_meter(
        live_stack, "meter-10000000201", seq=1, interval_start="2026-01-05T10:00:00Z", kwh="11.25"
    )
    _publish_as_meter(
        live_stack, "meter-10000000201", seq=2, interval_start="2026-01-05T10:30:00Z", kwh="12.75"
    )

    _wait_until(
        lambda: _metric_value(live_stack.bridge, outcome="accepted", reason="none") >= before_accepted + 2,
        message="bridge did not accept both authorized frames",
    )
    _wait_until(
        lambda: (
            live_stack.bridge.store.pending_count() == 0 and len(live_stack.mock_api.snapshot_uploads()) >= 1
        ),
        message="bridge did not flush verified readings to mock core-api",
    )

    uploads = live_stack.mock_api.snapshot_uploads()
    combined = b"".join(u.raw_body for u in uploads)
    assert all(u.auth_header.startswith("Bearer mock-iot-token-") for u in uploads)
    assert b"mprn,interval_start,kwh,quality\n" in combined
    assert b"10000000201,2026-01-05T10:00:00Z,11.25,ACTUAL\n" in combined
    assert b"10000000201,2026-01-05T10:30:00Z,12.75,ACTUAL\n" in combined
    assert b'name="sourceAsOf"' in combined


@pytest.mark.integration
def test_unauthorized_rogue_ca_missing_cert_and_plaintext_rejected(live_stack: LiveStack) -> None:
    rogue_dir = live_stack.pki.edge_dir / "rogue"

    # 1) Client certificate signed by an untrusted rogue CA must fail TLS handshake.
    with pytest.raises((ssl.SSLError, OSError, TimeoutError, ConnectionError)):
        publish_frame(
            host="127.0.0.1",
            port=live_stack.mqtt_port,
            ca_cert=live_stack.pki.edge_dir / "ca.crt",
            client_cert=rogue_dir / "client.crt",
            client_key=rogue_dir / "client.key",
            topic="meters/meter-10000000201/telemetry",
            payload=b"{}",
            client_id="rogue-meter",
            timeout=5.0,
        )

    # 2) Client presenting NO client certificate must fail mTLS handshake (require_certificate true).
    no_cert_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    no_cert_ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    no_cert_ctx.load_verify_locations(cafile=str(live_stack.pki.edge_dir / "ca.crt"))
    with (
        pytest.raises((ssl.SSLError, OSError)),
        socket.create_connection(("127.0.0.1", live_stack.mqtt_port), timeout=5.0) as sock,
        no_cert_ctx.wrap_socket(sock, server_hostname="localhost") as tls_sock,
    ):
        # In TLS 1.3 the server sends certificate_required alert as a post-handshake record.
        tls_sock.settimeout(3.0)
        tls_sock.sendall(b"\x10\x0c\x00\x04MQTT\x04\x02\x00\x1e\x00\x00")
        data = tls_sock.recv(1024)
        if data == b"":
            raise ConnectionResetError("broker closed connection for missing client certificate")

    # 3) Plaintext MQTT packet on 8883 must be rejected / closed by the TLS listener.
    with socket.create_connection(("127.0.0.1", live_stack.mqtt_port), timeout=5.0) as plain_sock:
        plain_sock.settimeout(3.0)
        plain_sock.sendall(b"\x10\x0c\x00\x04MQTT\x04\x02\x00\x1e\x00\x00")
        try:
            response = plain_sock.recv(1024)
        except ConnectionResetError:
            response = b""
        # Either EOF or a TLS alert record (content type 0x15), never an MQTT CONNACK (0x20).
        assert not response.startswith(b"\x20")


@pytest.mark.integration
def test_revoked_certificate_rejected_by_broker_crl_and_bridge_layer(live_stack: LiveStack) -> None:
    # Layer 1 (Transport / Mosquitto CRL): revoked cert must fail TLS handshake.
    with pytest.raises((ssl.SSLError, OSError, TimeoutError, ConnectionError)):
        _publish_as_meter(live_stack, "meter-10000000999", seq=1, interval_start="2026-01-05T11:00:00Z")

    # Layer 3 (Application / Bridge CRL defense-in-depth): even if broker were bypassed for a device whose
    # registry.json still says "active" while its cert serial is in ca.crl, the bridge rejects DEVICE_REVOKED.
    dev_dir = live_stack.pki.edge_dir / "devices" / "meter-10000000888"
    key = load_ed25519_private_key(dev_dir / "ed25519.key")
    env = sign_envelope(
        device_id="meter-10000000888",
        mprn="10000000888",
        interval_start="2026-01-05T11:00:00Z",
        kwh="9.0",
        quality="ACTUAL",
        seq=1,
        sent_at=format_iso_utc(datetime.now(UTC)),
        private_key=key,
    )
    res = live_stack.bridge.verifier.verify_and_accept(
        "meters/meter-10000000888/telemetry",
        json.dumps(env).encode("utf-8"),
    )
    assert not res.accepted and res.reason == RejectReason.DEVICE_REVOKED


@pytest.mark.integration
def test_cross_meter_topic_spoofing_sibling_subscribe_and_mprn_mismatch_blocked(
    live_stack: LiveStack,
) -> None:
    live_stack.mock_api.clear_uploads()
    before_accepted = _metric_value(live_stack.bridge, outcome="accepted", reason="none")
    before_mismatch = _metric_value(
        live_stack.bridge, outcome="rejected", reason=RejectReason.IDENTITY_MISMATCH.value
    )

    # 1) Authorized meter-10000000101 attempts to publish to meter-10000000201's topic while ALSO spoofing
    # MQTT ClientID="meter-10000000201". Mosquitto %u ACL binds to X.509 CN and blocks delivery to bridge!
    _publish_as_meter(
        live_stack,
        "meter-10000000101",
        seq=10,
        interval_start="2026-01-05T11:30:00Z",
        topic="meters/meter-10000000201/telemetry",
        client_id="meter-10000000201",
    )
    time.sleep(0.5)
    assert _metric_value(live_stack.bridge, outcome="accepted", reason="none") == before_accepted
    assert (
        _metric_value(live_stack.bridge, outcome="rejected", reason=RejectReason.IDENTITY_MISMATCH.value)
        == before_mismatch
    )

    # 2) Sibling meter-10000000101 cannot subscribe to meter-10000000201's telemetry (T5 occupancy privacy).
    eavesdropped: list[bytes] = []
    sub_connected = threading.Event()
    sub_dir = live_stack.pki.edge_dir / "devices" / "meter-10000000101"
    spy = mqtt.Client(
        callback_api_version=CallbackAPIVersion.VERSION2, client_id="spy-101", protocol=mqtt.MQTTv311
    )
    spy.tls_set_context(
        build_mtls_context(
            ca_cert_path=live_stack.pki.edge_dir / "ca.crt",
            client_cert_path=sub_dir / "client.crt",
            client_key_path=sub_dir / "client.key",
        )
    )
    spy.on_connect = lambda c, u, f, rc, p: (
        c.subscribe("meters/meter-10000000201/telemetry", qos=1),
        sub_connected.set(),
    )
    spy.on_message = lambda c, u, m: eavesdropped.append(bytes(m.payload))
    spy.connect("127.0.0.1", live_stack.mqtt_port, keepalive=30)
    spy.loop_start()
    try:
        assert sub_connected.wait(timeout=10.0)
        time.sleep(0.2)
        _publish_as_meter(
            live_stack, "meter-10000000201", seq=3, interval_start="2026-01-05T11:00:00Z", kwh="13.0"
        )
        _wait_until(
            lambda: (
                _metric_value(live_stack.bridge, outcome="accepted", reason="none") >= before_accepted + 1
            ),
            message="bridge did not receive legitimate 201 message",
        )
        time.sleep(0.3)
        assert eavesdropped == [], "sibling meter must NOT receive another meter's telemetry"
    finally:
        spy.disconnect()
        spy.loop_stop()

    # 3) Application-layer MPRN binding: meter-10000000101 publishes on its own topic
    #    while claiming Cork's MPRN 10000000201.
    _publish_as_meter(
        live_stack,
        "meter-10000000101",
        seq=1,
        interval_start="2026-01-05T11:30:00Z",
        mprn="10000000201",
    )
    _wait_until(
        lambda: (
            _metric_value(live_stack.bridge, outcome="rejected", reason=RejectReason.IDENTITY_MISMATCH.value)
            >= before_mismatch + 1
        ),
        message="bridge did not reject cross-meter MPRN claim",
    )


@pytest.mark.integration
def test_tampered_payload_rejected_and_does_not_exhaust_sequence(live_stack: LiveStack) -> None:
    before_sig_fail = _metric_value(
        live_stack.bridge, outcome="rejected", reason=RejectReason.INVALID_SIGNATURE.value
    )
    before_accepted = _metric_value(live_stack.bridge, outcome="accepted", reason="none")

    # Tamper kWh AFTER signing while also trying to jump seq to 999999.
    _publish_as_meter(
        live_stack,
        "meter-10000000201",
        seq=999_999,
        interval_start="2026-01-05T11:30:00Z",
        kwh="25.0",
        mutate={"kwh": "1.0"},
    )
    _wait_until(
        lambda: (
            _metric_value(live_stack.bridge, outcome="rejected", reason=RejectReason.INVALID_SIGNATURE.value)
            >= before_sig_fail + 1
        ),
        message="bridge did not reject tampered payload",
    )
    assert live_stack.bridge.store.last_seq("meter-10000000201") < 999_999

    # Subsequent legitimate frame seq=4 must still be accepted cleanly.
    _publish_as_meter(
        live_stack, "meter-10000000201", seq=4, interval_start="2026-01-05T11:30:00Z", kwh="14.5"
    )
    _wait_until(
        lambda: _metric_value(live_stack.bridge, outcome="accepted", reason="none") >= before_accepted + 1,
        message="subsequent valid frame failed after tampered frame",
    )


@pytest.mark.integration
def test_replay_before_and_after_restart_and_stale_timestamp_rejected(live_stack: LiveStack) -> None:
    before_replay = _metric_value(
        live_stack.bridge, outcome="rejected", reason=RejectReason.REPLAY_DETECTED.value
    )
    before_stale = _metric_value(
        live_stack.bridge, outcome="rejected", reason=RejectReason.STALE_TIMESTAMP.value
    )
    before_accepted = _metric_value(live_stack.bridge, outcome="accepted", reason="none")

    # Send valid seq=5 and capture exact signed bytes.
    valid_payload = _publish_as_meter(
        live_stack, "meter-10000000201", seq=5, interval_start="2026-01-05T12:00:00Z", kwh="15.0"
    )
    _wait_until(
        lambda: _metric_value(live_stack.bridge, outcome="accepted", reason="none") >= before_accepted + 1,
        message="valid seq=5 was not accepted",
    )

    # Replay exact same packet (seq=5) and older packet (seq=2).
    _publish_as_meter(
        live_stack,
        "meter-10000000201",
        seq=5,
        interval_start="2026-01-05T12:00:00Z",
        raw_override=valid_payload,
    )
    _publish_as_meter(
        live_stack, "meter-10000000201", seq=2, interval_start="2026-01-05T10:30:00Z", kwh="12.75"
    )
    _wait_until(
        lambda: (
            _metric_value(live_stack.bridge, outcome="rejected", reason=RejectReason.REPLAY_DETECTED.value)
            >= before_replay + 2
        ),
        message="bridge did not reject replayed and rollback packets",
    )

    # Stale timestamp (holdback attack): sent_at 10 minutes in the past.
    _publish_as_meter(
        live_stack,
        "meter-10000000201",
        seq=6,
        interval_start="2026-01-05T12:30:00Z",
        sent_at=datetime.now(UTC) - timedelta(minutes=10),
    )
    _wait_until(
        lambda: (
            _metric_value(live_stack.bridge, outcome="rejected", reason=RejectReason.STALE_TIMESTAMP.value)
            >= before_stale + 1
        ),
        message="bridge did not reject stale timestamp",
    )

    # Restart bridge with same SQLite state.db -> replaying seq=5 must STILL be rejected!
    restarted = live_stack.restart_bridge()
    _publish_as_meter(
        live_stack,
        "meter-10000000201",
        seq=5,
        interval_start="2026-01-05T12:00:00Z",
        raw_override=valid_payload,
    )
    _wait_until(
        lambda: _metric_value(restarted, outcome="rejected", reason=RejectReason.REPLAY_DETECTED.value) >= 1,
        message="restarted bridge failed to reject replayed packet",
    )


@pytest.mark.integration
def test_malformed_and_oversized_payloads_rejected_cleanly(live_stack: LiveStack) -> None:
    before_json = _metric_value(live_stack.bridge, outcome="rejected", reason=RejectReason.INVALID_JSON.value)
    before_schema = _metric_value(
        live_stack.bridge, outcome="rejected", reason=RejectReason.SCHEMA_INVALID.value
    )
    before_large = _metric_value(
        live_stack.bridge, outcome="rejected", reason=RejectReason.PAYLOAD_TOO_LARGE.value
    )
    before_accepted = _metric_value(live_stack.bridge, outcome="accepted", reason="none")

    _publish_as_meter(
        live_stack, "meter-10000000201", seq=1, interval_start="2026-01-05T12:30:00Z", raw_override=b"{bad"
    )
    _publish_as_meter(
        live_stack,
        "meter-10000000201",
        seq=1,
        interval_start="2026-01-05T12:30:00Z",
        raw_override=b'{"device_id":"meter-10000000201","extra":1}',
    )
    _publish_as_meter(
        live_stack,
        "meter-10000000201",
        seq=1,
        interval_start="2026-01-05T12:30:00Z",
        raw_override=b"x" * 5000,
    )

    _wait_until(
        lambda: (
            _metric_value(live_stack.bridge, outcome="rejected", reason=RejectReason.INVALID_JSON.value)
            >= before_json + 1
            and _metric_value(live_stack.bridge, outcome="rejected", reason=RejectReason.SCHEMA_INVALID.value)
            >= before_schema + 1
            and _metric_value(
                live_stack.bridge, outcome="rejected", reason=RejectReason.PAYLOAD_TOO_LARGE.value
            )
            >= before_large + 1
        ),
        message="bridge did not reject malformed/schema/oversized frames",
    )

    # Bridge must remain healthy and immediately process the next valid reading.
    _publish_as_meter(
        live_stack, "meter-10000000201", seq=6, interval_start="2026-01-05T12:30:00Z", kwh="16.25"
    )
    _wait_until(
        lambda: _metric_value(live_stack.bridge, outcome="accepted", reason="none") >= before_accepted + 1,
        message="bridge failed to process valid frame after malformed inputs",
    )
