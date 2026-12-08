"""Tests for canonical Ed25519 telemetry envelope signing and schema enforcement."""

from __future__ import annotations

from datetime import UTC, datetime
from decimal import Decimal

import jsonschema
import pytest
from cryptography.hazmat.primitives.asymmetric import ed25519

from iot_bridge import contracts
from iot_bridge.envelope import format_iso_utc, format_kwh, parse_iso_utc, sign_envelope, verify_signature


def test_sign_and_verify_round_trip() -> None:
    key = ed25519.Ed25519PrivateKey.generate()
    envelope = sign_envelope(
        device_id="meter-10000000201",
        mprn="10000000201",
        interval_start=datetime(2026, 1, 5, 10, 30, tzinfo=UTC),
        kwh=Decimal("12.450000"),
        quality="ACTUAL",
        seq=1,
        sent_at=datetime(2026, 1, 5, 11, 0, 5, tzinfo=UTC),
        private_key=key,
    )
    assert envelope["kwh"] == "12.45"
    assert verify_signature(envelope, key.public_key())

    other_key = ed25519.Ed25519PrivateKey.generate()
    assert not verify_signature(envelope, other_key.public_key())


@pytest.mark.parametrize(
    ("field", "mutated"),
    [
        ("kwh", "1.25"),
        ("interval_start", "2026-01-05T11:00:00Z"),
        ("quality", "ESTIMATED"),
        ("seq", 2),
        ("sent_at", "2026-01-05T11:00:06Z"),
        ("device_id", "meter-10000000101"),
        ("mprn", "10000000101"),
        ("schema_version", "2.0"),
    ],
)
def test_tampering_any_signed_field_breaks_signature(field: str, mutated: object) -> None:
    key = ed25519.Ed25519PrivateKey.generate()
    envelope = sign_envelope(
        device_id="meter-10000000201",
        mprn="10000000201",
        interval_start="2026-01-05T10:30:00Z",
        kwh="12.45",
        quality="ACTUAL",
        seq=1,
        sent_at="2026-01-05T11:00:05Z",
        private_key=key,
    )
    envelope[field] = mutated
    assert not verify_signature(envelope, key.public_key())


def test_schema_rejects_additional_properties_and_bad_formats() -> None:
    key = ed25519.Ed25519PrivateKey.generate()
    envelope = sign_envelope(
        device_id="meter-10000000201",
        mprn="10000000201",
        interval_start="2026-01-05T10:30:00Z",
        kwh="0",
        quality="ACTUAL",
        seq=1,
        sent_at="2026-01-05T11:00:05Z",
        private_key=key,
    )
    with pytest.raises(jsonschema.ValidationError):
        contracts.validate_envelope({**envelope, "injected": True})


def test_kwh_and_timestamp_validation() -> None:
    assert format_kwh("0.000000") == "0"
    assert format_kwh(Decimal("15.500")) == "15.5"
    with pytest.raises(ValueError, match="non-negative"):
        format_kwh("-1.0")
    with pytest.raises(ValueError, match="sanity cap"):
        format_kwh("1000.000001")
    with pytest.raises(ValueError, match="timezone-aware"):
        format_iso_utc(datetime(2026, 1, 5, 10, 0))
    with pytest.raises(ValueError, match="timezone offset"):
        parse_iso_utc("2026-01-05T10:00:00")
