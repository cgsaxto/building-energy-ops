"""Edge smart-meter MQTT mTLS simulator & security test CLI (``iot-edge-sim``)."""

from __future__ import annotations

import argparse
import json
import os
import sys
import threading
import time
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any

import paho.mqtt.client as mqtt
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ed25519
from paho.mqtt.enums import CallbackAPIVersion

from iot_bridge.bridge import build_mtls_context
from iot_bridge.envelope import format_iso_utc, parse_iso_utc, sign_envelope


def load_ed25519_private_key(path: Path) -> ed25519.Ed25519PrivateKey:
    key = serialization.load_pem_private_key(path.read_bytes(), password=None)
    if not isinstance(key, ed25519.Ed25519PrivateKey):
        raise ValueError(f"{path} is not an Ed25519 private key")
    return key


def publish_frame(
    *,
    host: str,
    port: int,
    ca_cert: Path,
    client_cert: Path,
    client_key: Path,
    topic: str,
    payload: bytes,
    client_id: str,
    timeout: float = 10.0,
) -> None:
    """Connects over TLS 1.3 mTLS, publishes one QoS-1 frame, waits for PUBACK, and disconnects."""
    connected = threading.Event()
    connect_rc: list[object] = []

    def on_connect(
        client: mqtt.Client,
        userdata: object,
        flags: mqtt.ConnectFlags,
        reason_code: mqtt.ReasonCode,
        properties: mqtt.Properties | None,
    ) -> None:
        connect_rc.append(reason_code)
        connected.set()

    def on_disconnect(
        client: mqtt.Client,
        userdata: object,
        disconnect_flags: mqtt.DisconnectFlags,
        reason_code: mqtt.ReasonCode,
        properties: mqtt.Properties | None,
    ) -> None:
        if not connected.is_set():
            connect_rc.append(reason_code)
            connected.set()

    client = mqtt.Client(
        callback_api_version=CallbackAPIVersion.VERSION2,
        client_id=client_id,
        protocol=mqtt.MQTTv311,
        clean_session=True,
    )
    client.tls_set_context(
        build_mtls_context(
            ca_cert_path=ca_cert,
            client_cert_path=client_cert,
            client_key_path=client_key,
            check_hostname=True,
        )
    )
    client.on_connect = on_connect
    client.on_disconnect = on_disconnect
    client.connect(host, port, keepalive=30)
    client.loop_start()
    try:
        if not connected.wait(timeout=timeout):
            raise TimeoutError(f"MQTT connect timed out to {host}:{port}")
        if not connect_rc or connect_rc[0] != 0:
            raise ConnectionRefusedError(f"MQTT broker refused connection: {connect_rc}")
        info = client.publish(topic, payload=payload, qos=1)
        info.wait_for_publish(timeout=timeout)
        if not info.is_published():
            raise RuntimeError(f"MQTT publish to {topic} did not complete (rc={info.rc})")
    finally:
        client.disconnect()
        client.loop_stop()


def _next_auto_seq(state_file: Path | None, device_id: str) -> int:
    # Monotonic millisecond epoch floor ensures repeated runs stay strictly increasing even without state.
    now_ms = int(time.time() * 1000)
    if state_file is None:
        return now_ms
    data: dict[str, int] = {}
    if state_file.exists():
        data = json.loads(state_file.read_text(encoding="utf-8"))
    seq = max(int(data.get(device_id, 0)) + 1, now_ms)
    data[device_id] = seq
    state_file.parent.mkdir(parents=True, exist_ok=True)
    state_file.write_text(json.dumps(data, indent=2), encoding="utf-8")
    return seq


def _run(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Publish signed smart-meter telemetry over MQTT TLS 1.3 mTLS."
    )
    parser.add_argument("--host", default=os.environ.get("IOT_MQTT_HOST", "mosquitto"))
    parser.add_argument("--port", type=int, default=int(os.environ.get("IOT_MQTT_PORT", "8883")))
    parser.add_argument(
        "--edge-dir", type=Path, default=Path(os.environ.get("IOT_PKI_EDGE_DIR", "/pki/edge"))
    )
    parser.add_argument("--device-id", default="meter-10000000201")
    parser.add_argument(
        "--mprn", default=None, help="Override envelope MPRN (defaults to device's registered MPRN)."
    )
    parser.add_argument(
        "--topic", default=None, help="Override MQTT topic (defaults to meters/<device_id>/telemetry)."
    )
    parser.add_argument("--interval-start", default="2026-01-05T10:30:00Z")
    parser.add_argument("--kwh", default="2.25")
    parser.add_argument("--quality", default="ACTUAL", choices=("ACTUAL", "ESTIMATED"))
    parser.add_argument("--seq", default="auto", help="Monotonic integer seq or 'auto'.")
    parser.add_argument(
        "--count", type=int, default=1, help="Number of consecutive 30-min intervals to publish."
    )
    parser.add_argument(
        "--state-file", type=Path, default=None, help="Optional JSON file persisting auto seq."
    )
    parser.add_argument(
        "--sent-at-offset-seconds", type=int, default=0, help="Shift sent_at for freshness tests."
    )
    parser.add_argument(
        "--tamper-kwh", default=None, help="Modify kwh AFTER signing to simulate payload tampering."
    )
    parser.add_argument("--replay", action="store_true", help="Publish the last signed frame a second time.")
    parser.add_argument(
        "--use-rogue", action="store_true", help="Authenticate with the untrusted rogue CA cert."
    )
    parser.add_argument("--timeout", type=float, default=10.0)
    args = parser.parse_args(argv)

    ca_cert = args.edge_dir / "ca.crt"
    if args.use_rogue:
        cred_dir = args.edge_dir / "rogue"
        mprn = args.mprn or "10000000201"
    else:
        cred_dir = args.edge_dir / "devices" / args.device_id
        meta = json.loads((cred_dir / "meta.json").read_text(encoding="utf-8"))
        mprn = args.mprn or str(meta["mprn"])

    client_cert = cred_dir / "client.crt"
    client_key = cred_dir / "client.key"
    signing_key = load_ed25519_private_key(cred_dir / "ed25519.key")
    topic = args.topic or f"meters/{args.device_id}/telemetry"

    base_start = parse_iso_utc(args.interval_start)
    base_seq = _next_auto_seq(args.state_file, args.device_id) if args.seq == "auto" else int(args.seq)

    last_payload: bytes | None = None
    for idx in range(args.count):
        seq = base_seq + idx
        interval_start = base_start + timedelta(minutes=30 * idx)
        sent_at = datetime.now(UTC) + timedelta(seconds=args.sent_at_offset_seconds)
        envelope: dict[str, Any] = sign_envelope(
            device_id=args.device_id,
            mprn=mprn,
            interval_start=format_iso_utc(interval_start),
            kwh=args.kwh,
            quality=args.quality,
            seq=seq,
            sent_at=format_iso_utc(sent_at),
            private_key=signing_key,
        )
        if args.tamper_kwh is not None:
            envelope["kwh"] = str(args.tamper_kwh)

        payload = json.dumps(envelope, separators=(",", ":")).encode("utf-8")
        publish_frame(
            host=args.host,
            port=args.port,
            ca_cert=ca_cert,
            client_cert=client_cert,
            client_key=client_key,
            topic=topic,
            payload=payload,
            client_id=f"{args.device_id}-sim",
            timeout=args.timeout,
        )
        last_payload = payload
        print(
            json.dumps(
                {
                    "event": "published",
                    "topic": topic,
                    "device_id": args.device_id,
                    "mprn": mprn,
                    "interval_start": envelope["interval_start"],
                    "kwh": envelope["kwh"],
                    "seq": seq,
                    "tampered": args.tamper_kwh is not None,
                }
            )
        )

    if args.replay and last_payload is not None:
        publish_frame(
            host=args.host,
            port=args.port,
            ca_cert=ca_cert,
            client_cert=client_cert,
            client_key=client_key,
            topic=topic,
            payload=last_payload,
            client_id=f"{args.device_id}-replay",
            timeout=args.timeout,
        )
        print(
            json.dumps(
                {
                    "event": "replayed",
                    "topic": topic,
                    "device_id": args.device_id,
                    "seq": base_seq + args.count - 1,
                }
            )
        )

    return 0


def main(argv: list[str] | None = None) -> int:
    try:
        return _run(argv)
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
