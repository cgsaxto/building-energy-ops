"""Security unit tests for TelemetryVerifier and transactional SQLite BridgeStore."""

from __future__ import annotations

import json
from datetime import UTC, datetime, timedelta
from pathlib import Path

from cryptography.hazmat.primitives.asymmetric import ed25519

from iot_bridge.envelope import format_iso_utc, sign_envelope
from iot_bridge.pki import MeterSpec, generate_dev_pki
from iot_bridge.simulator import load_ed25519_private_key
from iot_bridge.store import BridgeStore
from iot_bridge.verifier import DeviceRegistry, RejectReason, TelemetryVerifier


def _setup_fixture(tmp_path: Path, *, meters: tuple[MeterSpec, ...] | None = None):
    pki = generate_dev_pki(
        broker_dir=tmp_path / "broker",
        bridge_dir=tmp_path / "bridge",
        edge_dir=tmp_path / "edge",
        meters=meters,
    )
    store = BridgeStore(tmp_path / "state.db")
    registry = DeviceRegistry.from_files(
        pki.registry_path, ca_cert_path=pki.ca_cert_path, crl_path=pki.crl_path
    )
    now = datetime(2026, 10, 15, 11, 0, 5, tzinfo=UTC)
    verifier = TelemetryVerifier(registry, store, max_clock_skew_seconds=300, clock=lambda: now)
    return pki, store, registry, verifier, now


def _signed_bytes(
    edge_dir: Path,
    device_id: str,
    mprn: str,
    *,
    seq: int,
    now: datetime,
    interval_start: str = "2026-10-15T10:30:00Z",
    kwh: str = "14.25",
    quality: str = "ACTUAL",
    sent_at: datetime | None = None,
    mutate: dict | None = None,
) -> bytes:
    key = load_ed25519_private_key(edge_dir / "devices" / device_id / "ed25519.key")
    env = sign_envelope(
        device_id=device_id,
        mprn=mprn,
        interval_start=interval_start,
        kwh=kwh,
        quality=quality,
        seq=seq,
        sent_at=format_iso_utc(now if sent_at is None else sent_at),
        private_key=key,
    )
    if mutate:
        env.update(mutate)
    return json.dumps(env).encode("utf-8")


def test_happy_path_and_replay_persists_across_restart(tmp_path: Path) -> None:
    pki, store, registry, verifier, now = _setup_fixture(tmp_path)
    topic = "meters/meter-10000000201/telemetry"

    r1 = verifier.verify_and_accept(
        topic, _signed_bytes(pki.edge_dir, "meter-10000000201", "10000000201", seq=1, now=now)
    )
    r2 = verifier.verify_and_accept(
        topic,
        _signed_bytes(
            pki.edge_dir,
            "meter-10000000201",
            "10000000201",
            seq=2,
            now=now,
            interval_start="2026-10-15T10:00:00Z",
        ),
    )
    assert r1.accepted and r2.accepted
    assert store.last_seq("meter-10000000201") == 2
    assert store.pending_count() == 2

    # Exact duplicate seq=2 and rollback seq=1 are both rejected.
    dup = verifier.verify_and_accept(
        topic, _signed_bytes(pki.edge_dir, "meter-10000000201", "10000000201", seq=2, now=now)
    )
    old = verifier.verify_and_accept(
        topic, _signed_bytes(pki.edge_dir, "meter-10000000201", "10000000201", seq=1, now=now)
    )
    assert not dup.accepted and dup.reason == RejectReason.REPLAY_DETECTED
    assert not old.accepted and old.reason == RejectReason.REPLAY_DETECTED

    # Simulate bridge process restart: reopen SQLite DB and verify replay protection + spool survive.
    store.close()
    reopened = BridgeStore(tmp_path / "state.db")
    verifier_after_restart = TelemetryVerifier(registry, reopened, clock=lambda: now)
    after_restart_replay = verifier_after_restart.verify_and_accept(
        topic, _signed_bytes(pki.edge_dir, "meter-10000000201", "10000000201", seq=2, now=now)
    )
    assert not after_restart_replay.accepted and after_restart_replay.reason == RejectReason.REPLAY_DETECTED
    assert reopened.pending_count() == 2
    reopened.close()


def test_tampered_frame_cannot_exhaust_sequence_number(tmp_path: Path) -> None:
    pki, store, _reg, verifier, now = _setup_fixture(tmp_path)
    topic = "meters/meter-10000000201/telemetry"

    assert verifier.verify_and_accept(
        topic, _signed_bytes(pki.edge_dir, "meter-10000000201", "10000000201", seq=1, now=now)
    ).accepted

    # Attacker sends tampered kWh with huge seq=999999999: must be rejected WITHOUT advancing last_seq!
    tampered = _signed_bytes(
        pki.edge_dir,
        "meter-10000000201",
        "10000000201",
        seq=999_999_999,
        now=now,
        kwh="20.0",
        mutate={"kwh": "1.0"},
    )
    res = verifier.verify_and_accept(topic, tampered)
    assert not res.accepted and res.reason == RejectReason.INVALID_SIGNATURE
    assert store.last_seq("meter-10000000201") == 1

    # Legitimate next frame seq=2 must still succeed.
    assert verifier.verify_and_accept(
        topic, _signed_bytes(pki.edge_dir, "meter-10000000201", "10000000201", seq=2, now=now)
    ).accepted
    store.close()


def test_revoked_device_rejected_by_registry_and_by_crl_alone(tmp_path: Path) -> None:
    # Registry says status="active", yet certificate serial is in ca.crl -> defense-in-depth must reject!
    pki, store, _reg, verifier, now = _setup_fixture(
        tmp_path,
        meters=(
            MeterSpec("meter-10000000201", "10000000201", revoked=False),
            MeterSpec("meter-10000000888", "10000000888", revoked=True, registry_status="active"),
            MeterSpec("meter-10000000999", "10000000999", revoked=True, registry_status="revoked"),
        ),
    )

    crl_only = verifier.verify_and_accept(
        "meters/meter-10000000888/telemetry",
        _signed_bytes(pki.edge_dir, "meter-10000000888", "10000000888", seq=1, now=now),
    )
    assert not crl_only.accepted and crl_only.reason == RejectReason.DEVICE_REVOKED

    reg_revoked = verifier.verify_and_accept(
        "meters/meter-10000000999/telemetry",
        _signed_bytes(pki.edge_dir, "meter-10000000999", "10000000999", seq=1, now=now),
    )
    assert not reg_revoked.accepted and reg_revoked.reason == RejectReason.DEVICE_REVOKED
    assert store.pending_count() == 0
    store.close()


def test_forged_crl_fails_closed(tmp_path: Path) -> None:
    pki, store, _reg, verifier, now = _setup_fixture(tmp_path)
    # Overwrite ca.crl with garbage (and ensure mtime changes) -> bridge must fail closed!
    pki.crl_path.write_bytes(b"NOT A VALID CRL")
    res = verifier.verify_and_accept(
        "meters/meter-10000000201/telemetry",
        _signed_bytes(pki.edge_dir, "meter-10000000201", "10000000201", seq=1, now=now),
    )
    assert not res.accepted and res.reason == RejectReason.CRL_INVALID
    store.close()


def test_identity_mismatch_unknown_device_and_freshness_rejections(tmp_path: Path) -> None:
    pki, store, _reg, verifier, now = _setup_fixture(tmp_path)

    # Cross-meter topic spoofing
    res = verifier.verify_and_accept(
        "meters/meter-10000000101/telemetry",
        _signed_bytes(pki.edge_dir, "meter-10000000201", "10000000201", seq=1, now=now),
    )
    assert not res.accepted and res.reason == RejectReason.IDENTITY_MISMATCH

    # MPRN spoofing (meter-10000000101 signs a payload claiming Cork's MPRN 10000000201)
    res = verifier.verify_and_accept(
        "meters/meter-10000000101/telemetry",
        _signed_bytes(pki.edge_dir, "meter-10000000101", "10000000201", seq=1, now=now),
    )
    assert not res.accepted and res.reason == RejectReason.IDENTITY_MISMATCH

    # Unknown unregistered device
    rogue_key = ed25519.Ed25519PrivateKey.generate()
    unknown_env = sign_envelope(
        device_id="meter-99999999999",
        mprn="99999999999",
        interval_start="2026-10-15T10:30:00Z",
        kwh="5.0",
        quality="ACTUAL",
        seq=1,
        sent_at=format_iso_utc(now),
        private_key=rogue_key,
    )
    res = verifier.verify_and_accept(
        "meters/meter-99999999999/telemetry", json.dumps(unknown_env).encode("utf-8")
    )
    assert not res.accepted and res.reason == RejectReason.UNKNOWN_DEVICE

    # Stale sent_at (delayed holdback attack)
    stale = verifier.verify_and_accept(
        "meters/meter-10000000201/telemetry",
        _signed_bytes(
            pki.edge_dir,
            "meter-10000000201",
            "10000000201",
            seq=1,
            now=now,
            sent_at=now - timedelta(seconds=301),
        ),
    )
    assert not stale.accepted and stale.reason == RejectReason.STALE_TIMESTAMP

    # Future sent_at
    future = verifier.verify_and_accept(
        "meters/meter-10000000201/telemetry",
        _signed_bytes(
            pki.edge_dir,
            "meter-10000000201",
            "10000000201",
            seq=1,
            now=now,
            sent_at=now + timedelta(seconds=301),
        ),
    )
    assert not future.accepted and future.reason == RejectReason.FUTURE_TIMESTAMP

    # Future interval_start (beyond sent_at)
    future_interval = verifier.verify_and_accept(
        "meters/meter-10000000201/telemetry",
        _signed_bytes(
            pki.edge_dir,
            "meter-10000000201",
            "10000000201",
            seq=1,
            now=now,
            interval_start="2026-10-15T12:00:00Z",
        ),
    )
    assert not future_interval.accepted and future_interval.reason == RejectReason.FUTURE_TIMESTAMP
    store.close()


def test_dos_bounds_schema_and_domain_validation(tmp_path: Path) -> None:
    pki, store, _reg, verifier, now = _setup_fixture(tmp_path)
    topic = "meters/meter-10000000201/telemetry"

    assert verifier.verify_and_accept(topic, b"x" * 5000).reason == RejectReason.PAYLOAD_TOO_LARGE
    assert verifier.verify_and_accept("wrong/topic", b"{}").reason == RejectReason.INVALID_TOPIC
    assert verifier.verify_and_accept(topic, b"{not-json").reason == RejectReason.INVALID_JSON
    assert (
        verifier.verify_and_accept(topic, b'{"device_id":"meter-10000000201"}').reason
        == RejectReason.SCHEMA_INVALID
    )

    # Misaligned 15-minute interval
    misaligned = _signed_bytes(
        pki.edge_dir,
        "meter-10000000201",
        "10000000201",
        seq=1,
        now=now,
        interval_start="2026-10-15T10:15:00Z",
    )
    assert verifier.verify_and_accept(topic, misaligned).reason == RejectReason.MISALIGNED_INTERVAL

    # Value above sanity cap (bypass sign_envelope cap manually to test verifier defense)
    key = load_ed25519_private_key(pki.edge_dir / "devices" / "meter-10000000201" / "ed25519.key")
    import base64

    from iot_bridge.envelope import canonical_signing_bytes

    raw_env = {
        "schema_version": "1.0",
        "device_id": "meter-10000000201",
        "mprn": "10000000201",
        "interval_start": "2026-10-15T10:30:00Z",
        "kwh": "1500.5",
        "quality": "ACTUAL",
        "seq": 1,
        "sent_at": format_iso_utc(now),
        "sig_alg": "Ed25519",
    }
    raw_env["signature"] = base64.b64encode(key.sign(canonical_signing_bytes(raw_env))).decode("ascii")
    assert (
        verifier.verify_and_accept(topic, json.dumps(raw_env).encode("utf-8")).reason
        == RejectReason.VALUE_OUT_OF_RANGE
    )
    store.close()
