"""Domain-separated Ed25519 signing and canonicalization for IoT telemetry envelopes."""

from __future__ import annotations

import base64
import binascii
import json
from collections.abc import Mapping
from datetime import UTC, datetime
from decimal import Decimal, InvalidOperation
from typing import Any

from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric import ed25519

from iot_bridge import contracts

SCHEMA_VERSION = "1.0"
SIG_ALG = "Ed25519"
SIGNING_DOMAIN = b"energyops-iot-v1\n"
SIGNED_FIELDS: tuple[str, ...] = (
    "schema_version",
    "device_id",
    "mprn",
    "interval_start",
    "kwh",
    "quality",
    "seq",
    "sent_at",
    "sig_alg",
)
INTERVAL_SECONDS = 1800  # 30-minute interval alignment (MeterFileParser.INTERVAL)
MAX_KWH_PER_INTERVAL = Decimal("1000")
MAX_PAYLOAD_BYTES = 4096


def format_iso_utc(ts: datetime) -> str:
    """Formats an aware datetime as canonical UTC ISO-8601 ending with ``Z``."""
    if ts.tzinfo is None or ts.utcoffset() is None:
        raise ValueError("timestamp must be timezone-aware")
    return ts.astimezone(UTC).replace(microsecond=0).isoformat().replace("+00:00", "Z")


def parse_iso_utc(text: str) -> datetime:
    """Parses an ISO-8601 timestamp with mandatory explicit timezone offset and normalizes to UTC."""
    if not isinstance(text, str):
        raise ValueError("timestamp must be a string")
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError as exc:
        raise ValueError(f"invalid ISO-8601 timestamp: {text!r}") from exc
    if parsed.tzinfo is None or parsed.utcoffset() is None:
        raise ValueError(f"timestamp missing explicit timezone offset: {text!r}")
    return parsed.astimezone(UTC)


def format_kwh(value: Decimal | str | int | float) -> str:
    """Formats a non-negative kWh value as a canonical fixed decimal string (max 6 decimal places)."""
    try:
        dec = Decimal(str(value))
    except InvalidOperation as exc:
        raise ValueError(f"invalid kWh value: {value!r}") from exc
    if not dec.is_finite() or dec < 0:
        raise ValueError(f"kWh must be finite and non-negative: {value!r}")
    if dec > MAX_KWH_PER_INTERVAL:
        raise ValueError(f"kWh exceeds sanity cap ({MAX_KWH_PER_INTERVAL}): {value!r}")
    quantized = dec.quantize(Decimal("0.000001"))
    text = format(quantized, "f").rstrip("0").rstrip(".")
    return text if text else "0"


def canonical_signing_bytes(payload: Mapping[str, Any]) -> bytes:
    """Returns deterministic domain-separated bytes signed by the edge device's Ed25519 key."""
    body = {field: payload[field] for field in SIGNED_FIELDS}
    encoded = json.dumps(body, sort_keys=True, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
    return SIGNING_DOMAIN + encoded


def sign_envelope(
    *,
    device_id: str,
    mprn: str,
    interval_start: datetime | str,
    kwh: Decimal | str | int | float,
    quality: str,
    seq: int,
    sent_at: datetime | str,
    private_key: ed25519.Ed25519PrivateKey,
) -> dict[str, Any]:
    """Builds, signs, and schema-validates an edge smart-meter telemetry envelope."""
    start_str = format_iso_utc(interval_start) if isinstance(interval_start, datetime) else interval_start
    sent_str = format_iso_utc(sent_at) if isinstance(sent_at, datetime) else sent_at
    payload: dict[str, Any] = {
        "schema_version": SCHEMA_VERSION,
        "device_id": device_id,
        "mprn": mprn,
        "interval_start": start_str,
        "kwh": format_kwh(kwh),
        "quality": quality,
        "seq": seq,
        "sent_at": sent_str,
        "sig_alg": SIG_ALG,
    }
    signature = private_key.sign(canonical_signing_bytes(payload))
    payload["signature"] = base64.b64encode(signature).decode("ascii")
    contracts.validate_envelope(payload)
    return payload


def verify_signature(envelope: Mapping[str, Any], public_key: ed25519.Ed25519PublicKey) -> bool:
    """Verifies the envelope's Ed25519 signature over its domain-separated canonical fields."""
    sig_text = envelope.get("signature")
    if not isinstance(sig_text, str):
        return False
    try:
        raw_sig = base64.b64decode(sig_text.encode("ascii"), validate=True)
    except (UnicodeEncodeError, binascii.Error, ValueError):
        return False
    if len(raw_sig) != 64:
        return False
    try:
        public_key.verify(raw_sig, canonical_signing_bytes(envelope))
    except (InvalidSignature, KeyError, TypeError):
        return False
    return True
