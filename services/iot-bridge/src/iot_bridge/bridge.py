"""IoT edge ingestion bridge daemon: MQTT TLS 1.3 mTLS -> verify -> SQLite spool -> core-api."""

from __future__ import annotations

import json
import logging
import os
import signal
import ssl
import threading
from dataclasses import dataclass
from datetime import UTC, datetime
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import paho.mqtt.client as mqtt
from paho.mqtt.enums import CallbackAPIVersion
from prometheus_client import CONTENT_TYPE_LATEST, CollectorRegistry, generate_latest

from iot_bridge import logs
from iot_bridge.metrics import BridgeMetrics
from iot_bridge.store import BridgeStore
from iot_bridge.uploader import CoreApiTarget, CoreApiUploader, partition_non_conflicting
from iot_bridge.verifier import ALL_REJECT_REASONS, DeviceRegistry, TelemetryVerifier

log = logging.getLogger("iot_bridge.bridge")


@dataclass(frozen=True)
class BridgeConfig:
    mqtt_host: str
    mqtt_port: int
    mqtt_topic: str
    client_id: str
    ca_cert_path: Path
    crl_path: Path
    client_cert_path: Path
    client_key_path: Path
    registry_path: Path
    state_db_path: Path
    api_url: str
    token_url: str
    oidc_client_id: str
    oidc_client_secret: str
    flush_interval_seconds: float = 2.0
    max_batch_size: int = 100
    max_clock_skew_seconds: int = 300
    metrics_host: str = "127.0.0.1"
    metrics_port: int = 9101
    tls_insecure: bool = False

    @classmethod
    def from_env(cls) -> BridgeConfig:
        pki_dir = Path(os.environ.get("IOT_BRIDGE_PKI_DIR", "/pki/bridge"))
        return cls(
            mqtt_host=os.environ.get("IOT_BRIDGE_MQTT_HOST", "mosquitto"),
            mqtt_port=int(os.environ.get("IOT_BRIDGE_MQTT_PORT", "8883")),
            mqtt_topic=os.environ.get("IOT_BRIDGE_MQTT_TOPIC", "meters/+/telemetry"),
            client_id=os.environ.get("IOT_BRIDGE_MQTT_CLIENT_ID", "iot-bridge"),
            ca_cert_path=Path(os.environ.get("IOT_BRIDGE_CA_CERT", str(pki_dir / "ca.crt"))),
            crl_path=Path(os.environ.get("IOT_BRIDGE_CRL_PATH", str(pki_dir / "ca.crl"))),
            client_cert_path=Path(os.environ.get("IOT_BRIDGE_CLIENT_CERT", str(pki_dir / "bridge.crt"))),
            client_key_path=Path(os.environ.get("IOT_BRIDGE_CLIENT_KEY", str(pki_dir / "bridge.key"))),
            registry_path=Path(os.environ.get("IOT_BRIDGE_REGISTRY_PATH", str(pki_dir / "registry.json"))),
            state_db_path=Path(os.environ.get("IOT_BRIDGE_STATE_DB", "/var/lib/iot-bridge/state.db")),
            api_url=os.environ.get("IOT_BRIDGE_CORE_API_URL", "http://core-api:8080"),
            token_url=os.environ.get(
                "IOT_BRIDGE_TOKEN_URL",
                "http://keycloak:8080/realms/energyops/protocol/openid-connect/token",
            ),
            oidc_client_id=os.environ.get("IOT_BRIDGE_OIDC_CLIENT_ID", "iot-bridge"),
            oidc_client_secret=os.environ.get("IOT_BRIDGE_OIDC_CLIENT_SECRET", "iot-bridge-dev-secret"),
            flush_interval_seconds=float(os.environ.get("IOT_BRIDGE_FLUSH_INTERVAL_SECONDS", "2.0")),
            max_batch_size=int(os.environ.get("IOT_BRIDGE_MAX_BATCH_SIZE", "100")),
            max_clock_skew_seconds=int(os.environ.get("IOT_BRIDGE_MAX_CLOCK_SKEW_SECONDS", "300")),
            metrics_host=os.environ.get("IOT_BRIDGE_METRICS_HOST", "127.0.0.1"),
            metrics_port=int(os.environ.get("IOT_BRIDGE_METRICS_PORT", "9101")),
        )


def build_mtls_context(
    *,
    ca_cert_path: Path,
    client_cert_path: Path,
    client_key_path: Path,
    check_hostname: bool = True,
) -> ssl.SSLContext:
    """Builds a strict TLS 1.3 mTLS client SSLContext."""
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    ctx.verify_mode = ssl.CERT_REQUIRED
    ctx.check_hostname = check_hostname
    ctx.load_verify_locations(cafile=str(ca_cert_path))
    ctx.load_cert_chain(certfile=str(client_cert_path), keyfile=str(client_key_path))
    return ctx


class IoTBridge:
    """Runs the MQTT mTLS subscriber, verification pipeline, spool flusher, and health/metrics endpoint."""

    def __init__(
        self,
        config: BridgeConfig,
        *,
        uploader: CoreApiUploader | None = None,
        registry: DeviceRegistry | None = None,
        store: BridgeStore | None = None,
    ):
        self.config = config
        self.store = store or BridgeStore(config.state_db_path)
        self.registry = registry or DeviceRegistry.from_files(
            config.registry_path,
            ca_cert_path=config.ca_cert_path,
            crl_path=config.crl_path,
        )
        self.verifier = TelemetryVerifier(
            self.registry,
            self.store,
            max_clock_skew_seconds=config.max_clock_skew_seconds,
        )
        self.uploader = uploader or CoreApiUploader(
            CoreApiTarget(
                api_url=config.api_url,
                token_url=config.token_url,
                client_id=config.oidc_client_id,
                client_secret=config.oidc_client_secret,
            )
        )
        self.prom_registry = CollectorRegistry()
        self.metrics = BridgeMetrics(self.prom_registry, ALL_REJECT_REASONS)
        self.metrics.set_pending(self.store.pending_count())

        self._connected = threading.Event()
        self._stop = threading.Event()
        self._flush_signal = threading.Event()
        self._flush_lock = threading.Lock()
        self._http_server: ThreadingHTTPServer | None = None
        self._http_thread: threading.Thread | None = None
        self._flush_thread: threading.Thread | None = None
        self._mqtt: mqtt.Client | None = None

    @property
    def is_connected(self) -> bool:
        return self._connected.is_set()

    def _on_connect(
        self,
        client: mqtt.Client,
        userdata: object,
        flags: mqtt.ConnectFlags,
        reason_code: mqtt.ReasonCode,
        properties: mqtt.Properties | None,
    ) -> None:
        if reason_code == 0:
            client.subscribe(self.config.mqtt_topic, qos=1)
            self._connected.set()
            self.metrics.set_mqtt_connected(True)
            log.info(
                "MQTT mTLS connected to %s:%d; subscribed to %s",
                self.config.mqtt_host,
                self.config.mqtt_port,
                self.config.mqtt_topic,
            )
        else:
            self._connected.clear()
            self.metrics.set_mqtt_connected(False)
            log.warning("MQTT connection rejected: %s", reason_code)

    def _on_disconnect(
        self,
        client: mqtt.Client,
        userdata: object,
        disconnect_flags: mqtt.DisconnectFlags,
        reason_code: mqtt.ReasonCode,
        properties: mqtt.Properties | None,
    ) -> None:
        self._connected.clear()
        self.metrics.set_mqtt_connected(False)
        log.warning("MQTT disconnected: %s", reason_code)

    def _on_message(self, client: mqtt.Client, userdata: object, msg: mqtt.MQTTMessage) -> None:
        result = self.verifier.verify_and_accept(msg.topic, bytes(msg.payload))
        if result.accepted and result.reading is not None:
            self.metrics.record_accepted()
            pending = self.store.pending_count()
            self.metrics.set_pending(pending)
            log.info(
                "Accepted reading device=%s mprn=%s interval=%s seq=%d",
                result.reading.device_id,
                result.reading.mprn,
                result.reading.interval_start,
                result.reading.seq,
                extra={
                    "iot_fields": {
                        "device_id": result.reading.device_id,
                        "mprn": result.reading.mprn,
                        "seq": result.reading.seq,
                        "outcome": "accepted",
                    }
                },
            )
            if pending >= self.config.max_batch_size:
                self._flush_signal.set()
        else:
            reason = result.reason.value if result.reason is not None else "UNKNOWN"
            self.metrics.record_rejected(reason)
            log.warning(
                "Rejected telemetry topic=%s device=%s seq=%s reason=%s detail=%s",
                msg.topic,
                result.device_id,
                result.seq,
                reason,
                result.detail,
                extra={
                    "iot_fields": {
                        "device_id": result.device_id,
                        "seq": result.seq,
                        "outcome": "rejected",
                        "reason": reason,
                    }
                },
            )

    def flush_once(self) -> int:
        """Flushes pending verified readings from SQLite to core-api. Returns count of readings flushed."""
        with self._flush_lock:
            pending = self.store.fetch_pending(limit=self.config.max_batch_size)
            if not pending:
                self.metrics.set_pending(0)
                return 0
            flushed_total = 0
            for chunk in partition_non_conflicting(pending):
                try:
                    outcome = self.uploader.upload_readings(chunk)
                except Exception:
                    self.metrics.record_batch("failed")
                    log.exception("Failed flushing %d IoT readings to core-api", len(chunk))
                    break
                self.store.mark_flushed([r.id for r in chunk], outcome.batch_id, datetime.now(UTC))
                self.metrics.record_batch("duplicate" if outcome.duplicate else "accepted")
                flushed_total += len(chunk)
                log.info(
                    "Flushed %d IoT reading(s) -> core-api batch=%s status=%d",
                    len(chunk),
                    outcome.batch_id,
                    outcome.status_code,
                    extra={
                        "iot_fields": {
                            "batch_id": outcome.batch_id,
                            "readings": len(chunk),
                            "duplicate": outcome.duplicate,
                        }
                    },
                )
            self.metrics.set_pending(self.store.pending_count())
            return flushed_total

    def _flush_loop(self) -> None:
        while not self._stop.is_set():
            self._flush_signal.wait(timeout=self.config.flush_interval_seconds)
            self._flush_signal.clear()
            if self._stop.is_set():
                break
            self.flush_once()

    def _start_http_server(self) -> None:
        bridge = self

        class Handler(BaseHTTPRequestHandler):
            def do_GET(self) -> None:  # noqa: N802
                if self.path == "/health":
                    connected = bridge.is_connected
                    payload = json.dumps(
                        {
                            "status": "UP" if connected else "DOWN",
                            "mqtt_connected": connected,
                            "pending_readings": bridge.store.pending_count(),
                        }
                    ).encode("utf-8")
                    code = HTTPStatus.OK if connected else HTTPStatus.SERVICE_UNAVAILABLE
                    self.send_response(code)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                elif self.path == "/metrics":
                    payload = generate_latest(bridge.prom_registry)
                    self.send_response(HTTPStatus.OK)
                    self.send_header("Content-Type", CONTENT_TYPE_LATEST)
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                else:
                    self.send_response(HTTPStatus.NOT_FOUND)
                    self.end_headers()

            def log_message(self, format: str, *args: object) -> None:  # noqa: A002
                return

        self._http_server = ThreadingHTTPServer((self.config.metrics_host, self.config.metrics_port), Handler)
        self._http_thread = threading.Thread(
            target=self._http_server.serve_forever, name="iot-bridge-http", daemon=True
        )
        self._http_thread.start()

    def start(self, *, start_http: bool = True) -> None:
        if start_http:
            self._start_http_server()

        self._flush_thread = threading.Thread(target=self._flush_loop, name="iot-bridge-flush", daemon=True)
        self._flush_thread.start()

        client = mqtt.Client(
            callback_api_version=CallbackAPIVersion.VERSION2,
            client_id=self.config.client_id,
            protocol=mqtt.MQTTv311,
            clean_session=True,
        )
        client.tls_set_context(
            build_mtls_context(
                ca_cert_path=self.config.ca_cert_path,
                client_cert_path=self.config.client_cert_path,
                client_key_path=self.config.client_key_path,
                check_hostname=not self.config.tls_insecure,
            )
        )
        client.on_connect = self._on_connect
        client.on_disconnect = self._on_disconnect
        client.on_message = self._on_message
        client.reconnect_delay_set(min_delay=1, max_delay=15)
        self._mqtt = client
        client.connect_async(self.config.mqtt_host, self.config.mqtt_port, keepalive=30)
        client.loop_start()

    def wait_until_connected(self, timeout: float = 15.0) -> bool:
        return self._connected.wait(timeout=timeout)

    def stop(self) -> None:
        self._stop.set()
        self._flush_signal.set()
        if self._mqtt is not None:
            self._mqtt.disconnect()
            self._mqtt.loop_stop()
        if self._flush_thread is not None:
            self._flush_thread.join(timeout=5.0)
        # Final best-effort flush on graceful shutdown.
        self.flush_once()
        if self._http_server is not None:
            self._http_server.shutdown()
            self._http_server.server_close()
        self.store.close()


def main() -> int:
    logs.configure("iot-bridge")
    config = BridgeConfig.from_env()
    bridge = IoTBridge(config)
    stop_event = threading.Event()

    def _handle_signal(signum: int, frame: object) -> None:
        log.info("Received signal %d; shutting down iot-bridge", signum)
        stop_event.set()

    signal.signal(signal.SIGTERM, _handle_signal)
    signal.signal(signal.SIGINT, _handle_signal)

    bridge.start(start_http=True)
    try:
        while not stop_event.is_set():
            stop_event.wait(timeout=1.0)
    finally:
        bridge.stop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
