"""Tests for ephemeral X.509 mTLS PKI, CRL verification, and three-way privilege separation."""

from __future__ import annotations

import json
from datetime import UTC, datetime, timedelta
from pathlib import Path

import pytest

from iot_bridge.pki import MeterSpec, generate_dev_pki, load_crl_revoked_serials


def test_generate_dev_pki_enforces_privilege_separation(tmp_path: Path) -> None:
    broker_dir = tmp_path / "broker"
    bridge_dir = tmp_path / "bridge"
    edge_dir = tmp_path / "edge"

    result = generate_dev_pki(broker_dir=broker_dir, bridge_dir=bridge_dir, edge_dir=edge_dir)

    # Broker directory contains only CA cert, CRL, and broker server keypair (never CA key or device keys).
    assert sorted(p.name for p in broker_dir.iterdir()) == ["broker.crt", "broker.key", "ca.crl", "ca.crt"]

    # Bridge directory contains only CA cert, CRL, bridge client keypair, and public-only device registry.
    assert sorted(p.name for p in bridge_dir.iterdir()) == [
        "bridge.crt",
        "bridge.key",
        "ca.crl",
        "ca.crt",
        "registry.json",
    ]
    registry_text = result.registry_path.read_text(encoding="utf-8")
    assert "PRIVATE KEY" not in registry_text
    registry = json.loads(registry_text)
    assert set(registry["devices"].keys()) == {
        "meter-10000000101",
        "meter-10000000102",
        "meter-10000000201",
        "meter-10000000301",
        "meter-10000000999",
    }
    assert registry["devices"]["meter-10000000201"]["status"] == "active"
    assert registry["devices"]["meter-10000000999"]["status"] == "revoked"

    # Edge directory holds per-device private credentials + rogue CA fixtures for negative tests.
    assert (edge_dir / "ca.crt").exists()
    assert (edge_dir / "devices" / "meter-10000000201" / "ed25519.key").exists()
    assert (edge_dir / "rogue" / "ca.crt").exists()
    assert (edge_dir / "rogue" / "client.crt").exists()

    # Revoked meter serial is present in the CA-verified CRL.
    revoked_serial = int(registry["devices"]["meter-10000000999"]["cert_serial"], 16)
    active_serial = int(registry["devices"]["meter-10000000201"]["cert_serial"], 16)
    revoked = load_crl_revoked_serials(result.crl_path, result.ca_cert_path)
    assert revoked == frozenset({revoked_serial})
    assert active_serial not in revoked


def test_generate_dev_pki_is_idempotent_unless_forced(tmp_path: Path) -> None:
    broker_dir = tmp_path / "broker"
    bridge_dir = tmp_path / "bridge"
    edge_dir = tmp_path / "edge"

    generate_dev_pki(broker_dir=broker_dir, bridge_dir=bridge_dir, edge_dir=edge_dir)
    first_cert = (broker_dir / "broker.crt").read_bytes()

    generate_dev_pki(broker_dir=broker_dir, bridge_dir=bridge_dir, edge_dir=edge_dir)
    assert (broker_dir / "broker.crt").read_bytes() == first_cert

    generate_dev_pki(broker_dir=broker_dir, bridge_dir=bridge_dir, edge_dir=edge_dir, force=True)
    assert (broker_dir / "broker.crt").read_bytes() != first_cert


def test_load_crl_rejects_wrong_ca_and_expired_crl(tmp_path: Path) -> None:
    result = generate_dev_pki(
        broker_dir=tmp_path / "broker",
        bridge_dir=tmp_path / "bridge",
        edge_dir=tmp_path / "edge",
        meters=(MeterSpec("meter-10000000201", "10000000201", revoked=True),),
    )

    rogue_ca = tmp_path / "edge" / "rogue" / "ca.crt"
    with pytest.raises(ValueError, match="issuer"):
        load_crl_revoked_serials(result.crl_path, rogue_ca)

    future = datetime.now(UTC) + timedelta(days=90)
    with pytest.raises(ValueError, match="expired"):
        load_crl_revoked_serials(result.crl_path, result.ca_cert_path, now=future)
