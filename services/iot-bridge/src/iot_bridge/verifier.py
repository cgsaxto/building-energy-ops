"""Defense-in-depth telemetry verifier for incoming MQTT frames (M2).

Verification order is deliberately structured so no untrusted input can advance monotonic anti-replay state:
payload size -> topic syntax -> JSON decode -> strict JSON Schema -> topic/device binding -> device registry
lookup -> registry & X.509 CRL revocation -> device/MPRN binding -> Ed25519 signature -> domain bounds &
timestamp freshness -> atomic SQLite monotonic seq + spool insert.
"""

from __future__ import annotations

import json
import re
from collections.abc import Callable
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from decimal import Decimal, InvalidOperation
from enum import StrEnum
from pathlib import Path

import jsonschema
from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ed25519

from iot_bridge import contracts
from iot_bridge.envelope import (
    INTERVAL_SECONDS,
    MAX_KWH_PER_INTERVAL,
    MAX_PAYLOAD_BYTES,
    format_iso_utc,
    parse_iso_utc,
    verify_signature,
)
from iot_bridge.pki import load_crl_revoked_serials
from iot_bridge.store import BridgeStore, VerifiedReading

TOPIC_PATTERN = re.compile(r"^meters/([a-z0-9][a-z0-9_-]{2,63})/telemetry$")


class RejectReason(StrEnum):
    PAYLOAD_TOO_LARGE = "PAYLOAD_TOO_LARGE"
    INVALID_TOPIC = "INVALID_TOPIC"
    INVALID_JSON = "INVALID_JSON"
    SCHEMA_INVALID = "SCHEMA_INVALID"
    IDENTITY_MISMATCH = "IDENTITY_MISMATCH"
    UNKNOWN_DEVICE = "UNKNOWN_DEVICE"
    DEVICE_REVOKED = "DEVICE_REVOKED"
    CRL_INVALID = "CRL_INVALID"
    INVALID_SIGNATURE = "INVALID_SIGNATURE"
    INVALID_TIMESTAMP = "INVALID_TIMESTAMP"
    MISALIGNED_INTERVAL = "MISALIGNED_INTERVAL"
    VALUE_OUT_OF_RANGE = "VALUE_OUT_OF_RANGE"
    STALE_TIMESTAMP = "STALE_TIMESTAMP"
    FUTURE_TIMESTAMP = "FUTURE_TIMESTAMP"
    REPLAY_DETECTED = "REPLAY_DETECTED"


ALL_REJECT_REASONS: tuple[str, ...] = tuple(reason.value for reason in RejectReason)


@dataclass(frozen=True)
class RegisteredDevice:
    device_id: str
    mprn: str
    status: str
    cert_serial: int
    public_key: ed25519.Ed25519PublicKey


@dataclass(frozen=True)
class VerificationResult:
    accepted: bool
    reason: RejectReason | None = None
    detail: str = ""
    reading: VerifiedReading | None = None
    device_id: str | None = None
    seq: int | None = None


class DeviceRegistry:
    """Loads public-only meter identities from ``registry.json`` and tracks a CA-verified X.509 CRL."""

    def __init__(
        self,
        devices: dict[str, RegisteredDevice],
        *,
        ca_cert_path: Path | None = None,
        crl_path: Path | None = None,
    ):
        self._devices = dict(devices)
        self._ca_cert_path = ca_cert_path
        self._crl_path = crl_path
        self._crl_mtime: float | None = None
        self._revoked_serials: frozenset[int] = frozenset()

    @classmethod
    def from_files(
        cls,
        registry_path: Path,
        *,
        ca_cert_path: Path | None = None,
        crl_path: Path | None = None,
    ) -> DeviceRegistry:
        raw = json.loads(registry_path.read_text(encoding="utf-8"))
        devices: dict[str, RegisteredDevice] = {}
        for device_id, entry in raw.get("devices", {}).items():
            pub = serialization.load_pem_public_key(entry["ed25519_public_key_pem"].encode("ascii"))
            if not isinstance(pub, ed25519.Ed25519PublicKey):
                raise ValueError(f"Device {device_id} public key is not Ed25519")
            devices[device_id] = RegisteredDevice(
                device_id=device_id,
                mprn=str(entry["mprn"]),
                status=str(entry["status"]),
                cert_serial=int(str(entry["cert_serial"]), 16),
                public_key=pub,
            )
        registry = cls(devices, ca_cert_path=ca_cert_path, crl_path=crl_path)
        if crl_path is not None and ca_cert_path is not None:
            registry.revoked_serials(datetime.now(UTC))
        return registry

    def get(self, device_id: str) -> RegisteredDevice | None:
        return self._devices.get(device_id)

    def revoked_serials(self, now: datetime) -> frozenset[int]:
        if self._crl_path is None or self._ca_cert_path is None:
            return frozenset()
        stat = self._crl_path.stat()
        if self._crl_mtime != stat.st_mtime:
            self._revoked_serials = load_crl_revoked_serials(self._crl_path, self._ca_cert_path, now=now)
            self._crl_mtime = stat.st_mtime
        return self._revoked_serials


class TelemetryVerifier:
    """Validates signed MQTT frames and atomically commits accepted readings to ``BridgeStore``."""

    def __init__(
        self,
        registry: DeviceRegistry,
        store: BridgeStore,
        *,
        max_clock_skew_seconds: int = 300,
        max_payload_bytes: int = MAX_PAYLOAD_BYTES,
        clock: Callable[[], datetime] | None = None,
    ):
        self.registry = registry
        self.store = store
        self.max_clock_skew = timedelta(seconds=max_clock_skew_seconds)
        self.max_payload_bytes = max_payload_bytes
        self._clock = clock or (lambda: datetime.now(UTC))

    def verify_and_accept(self, topic: str, raw_payload: bytes) -> VerificationResult:
        if len(raw_payload) > self.max_payload_bytes:
            return VerificationResult(
                False,
                RejectReason.PAYLOAD_TOO_LARGE,
                f"payload size {len(raw_payload)} exceeds {self.max_payload_bytes} bytes",
            )

        topic_match = TOPIC_PATTERN.match(topic)
        if topic_match is None:
            return VerificationResult(False, RejectReason.INVALID_TOPIC, f"unexpected topic {topic!r}")
        topic_device_id = topic_match.group(1)

        try:
            doc = json.loads(raw_payload.decode("utf-8"))
        except (UnicodeDecodeError, json.JSONDecodeError) as exc:
            return VerificationResult(False, RejectReason.INVALID_JSON, str(exc), device_id=topic_device_id)

        if not isinstance(doc, dict):
            return VerificationResult(
                False, RejectReason.SCHEMA_INVALID, "payload must be a JSON object", device_id=topic_device_id
            )

        try:
            contracts.validate_envelope(doc)
        except jsonschema.ValidationError as exc:
            return VerificationResult(
                False, RejectReason.SCHEMA_INVALID, exc.message, device_id=topic_device_id
            )

        device_id = str(doc["device_id"])
        seq = int(doc["seq"])
        if device_id != topic_device_id:
            return VerificationResult(
                False,
                RejectReason.IDENTITY_MISMATCH,
                f"topic device {topic_device_id!r} != envelope device {device_id!r}",
                device_id=device_id,
                seq=seq,
            )

        device = self.registry.get(device_id)
        if device is None:
            return VerificationResult(
                False,
                RejectReason.UNKNOWN_DEVICE,
                f"device {device_id!r} not in registry",
                device_id=device_id,
                seq=seq,
            )

        now = self._clock()
        try:
            revoked_serials = self.registry.revoked_serials(now)
        except (OSError, ValueError) as exc:
            return VerificationResult(
                False,
                RejectReason.CRL_INVALID,
                f"CRL verification failed: {exc}",
                device_id=device_id,
                seq=seq,
            )

        if device.status != "active" or device.cert_serial in revoked_serials:
            return VerificationResult(
                False,
                RejectReason.DEVICE_REVOKED,
                f"device {device_id!r} is revoked (status={device.status})",
                device_id=device_id,
                seq=seq,
            )

        mprn = str(doc["mprn"])
        if mprn != device.mprn:
            return VerificationResult(
                False,
                RejectReason.IDENTITY_MISMATCH,
                f"envelope mprn {mprn!r} != registered mprn {device.mprn!r}",
                device_id=device_id,
                seq=seq,
            )

        if not verify_signature(doc, device.public_key):
            return VerificationResult(
                False,
                RejectReason.INVALID_SIGNATURE,
                "Ed25519 signature verification failed",
                device_id=device_id,
                seq=seq,
            )

        try:
            interval_start = parse_iso_utc(str(doc["interval_start"]))
            sent_at = parse_iso_utc(str(doc["sent_at"]))
        except ValueError as exc:
            return VerificationResult(
                False, RejectReason.INVALID_TIMESTAMP, str(exc), device_id=device_id, seq=seq
            )

        if interval_start.microsecond != 0 or int(interval_start.timestamp()) % INTERVAL_SECONDS != 0:
            return VerificationResult(
                False,
                RejectReason.MISALIGNED_INTERVAL,
                f"interval_start {doc['interval_start']!r} not aligned to 30-minute boundary",
                device_id=device_id,
                seq=seq,
            )

        try:
            kwh_dec = Decimal(str(doc["kwh"]))
        except InvalidOperation:
            return VerificationResult(
                False,
                RejectReason.VALUE_OUT_OF_RANGE,
                f"invalid kwh {doc['kwh']!r}",
                device_id=device_id,
                seq=seq,
            )
        if not kwh_dec.is_finite() or kwh_dec < 0 or kwh_dec > MAX_KWH_PER_INTERVAL:
            return VerificationResult(
                False,
                RejectReason.VALUE_OUT_OF_RANGE,
                f"kwh {doc['kwh']!r} outside [0, {MAX_KWH_PER_INTERVAL}]",
                device_id=device_id,
                seq=seq,
            )

        if now - sent_at > self.max_clock_skew:
            return VerificationResult(
                False,
                RejectReason.STALE_TIMESTAMP,
                f"sent_at {doc['sent_at']} older than {int(self.max_clock_skew.total_seconds())}s window",
                device_id=device_id,
                seq=seq,
            )
        if sent_at - now > self.max_clock_skew:
            return VerificationResult(
                False,
                RejectReason.FUTURE_TIMESTAMP,
                f"sent_at {doc['sent_at']} exceeds future clock skew window",
                device_id=device_id,
                seq=seq,
            )
        if interval_start > sent_at + self.max_clock_skew:
            return VerificationResult(
                False,
                RejectReason.FUTURE_TIMESTAMP,
                f"interval_start {doc['interval_start']} lies after sent_at",
                device_id=device_id,
                seq=seq,
            )

        reading = VerifiedReading(
            device_id=device_id,
            mprn=mprn,
            interval_start=format_iso_utc(interval_start),
            kwh=str(doc["kwh"]),
            quality=str(doc["quality"]),
            seq=seq,
            sent_at=format_iso_utc(sent_at),
        )
        if not self.store.accept_reading(reading, accepted_at=now):
            return VerificationResult(
                False,
                RejectReason.REPLAY_DETECTED,
                f"seq {seq} <= last accepted seq for {device_id!r}",
                device_id=device_id,
                seq=seq,
            )

        return VerificationResult(True, None, "accepted", reading=reading, device_id=device_id, seq=seq)
