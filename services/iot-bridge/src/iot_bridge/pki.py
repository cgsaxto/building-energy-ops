"""Ephemeral dev/test X.509 mTLS PKI, CRL, and Ed25519 device registry generator (M2).

Uses ``cryptography`` directly (zero OpenSSL/LibreSSL CLI platform drift) and enforces three-way
least-privilege separation across output directories:

- ``broker_dir``: CA cert, CRL, broker cert & key (no CA key, no device keys).
- ``bridge_dir``: CA cert, CRL, bridge client cert & key, public-only ``registry.json``.
- ``edge_dir``:   CA cert, per-meter client certs/keys & Ed25519 signing keys, plus rogue-CA fixtures.
"""

from __future__ import annotations

import argparse
import ipaddress
import json
import os
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import Path

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, ed25519
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID

DEFAULT_DEMO_METERS: tuple[tuple[str, str], ...] = (
    ("meter-10000000101", "10000000101"),
    ("meter-10000000102", "10000000102"),
    ("meter-10000000201", "10000000201"),
    ("meter-10000000301", "10000000301"),
)
DEFAULT_REVOKED_METER: tuple[str, str] = ("meter-10000000999", "10000000999")
BRIDGE_IDENTITY = "iot-bridge"


@dataclass(frozen=True)
class MeterSpec:
    device_id: str
    mprn: str
    revoked: bool = False
    registry_status: str | None = None  # defaults to "revoked" if revoked else "active"


@dataclass(frozen=True)
class GeneratedPki:
    broker_dir: Path
    bridge_dir: Path
    edge_dir: Path
    ca_cert_path: Path
    crl_path: Path
    registry_path: Path


def _ec_key() -> ec.EllipticCurvePrivateKey:
    return ec.generate_private_key(ec.SECP256R1())


def _write_bytes(path: Path, data: bytes, mode: int, uid: int | None = None, gid: int | None = None) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    os.chmod(path, mode)
    if uid is not None and os.geteuid() == 0:
        os.chown(path, uid, uid if gid is None else gid)


def _cert_pem(cert: x509.Certificate) -> bytes:
    return cert.public_bytes(serialization.Encoding.PEM)


def _key_pem(key: ec.EllipticCurvePrivateKey | ed25519.Ed25519PrivateKey) -> bytes:
    return key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )


def _pub_pem(pub: ed25519.Ed25519PublicKey) -> bytes:
    return pub.public_bytes(
        serialization.Encoding.PEM,
        serialization.PublicFormat.SubjectPublicKeyInfo,
    )


def _build_ca(
    common_name: str, now: datetime, validity_days: int
) -> tuple[x509.Certificate, ec.EllipticCurvePrivateKey]:
    key = _ec_key()
    subject = x509.Name(
        [
            x509.NameAttribute(NameOID.ORGANIZATION_NAME, "Building Energy Ops (Dev PKI)"),
            x509.NameAttribute(NameOID.COMMON_NAME, common_name),
        ]
    )
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(minutes=5))
        .not_valid_after(now + timedelta(days=validity_days))
        .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
        .add_extension(
            x509.KeyUsage(
                digital_signature=True,
                content_commitment=False,
                key_encipherment=False,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=True,
                crl_sign=True,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
        .sign(key, hashes.SHA256())
    )
    return cert, key


def _issue_server_cert(
    ca_cert: x509.Certificate,
    ca_key: ec.EllipticCurvePrivateKey,
    common_name: str,
    dns_names: tuple[str, ...],
    ip_addrs: tuple[str, ...],
    now: datetime,
    validity_days: int,
) -> tuple[x509.Certificate, ec.EllipticCurvePrivateKey]:
    key = _ec_key()
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, common_name)])
    san_entries: list[x509.GeneralName] = [x509.DNSName(name) for name in dns_names]
    san_entries.extend(x509.IPAddress(ipaddress.ip_address(addr)) for addr in ip_addrs)
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(ca_cert.subject)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(minutes=5))
        .not_valid_after(now + timedelta(days=validity_days))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(
            x509.KeyUsage(
                digital_signature=True,
                content_commitment=False,
                key_encipherment=True,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=False,
                crl_sign=False,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.SERVER_AUTH]), critical=False)
        .add_extension(x509.SubjectAlternativeName(san_entries), critical=False)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
        .add_extension(
            x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), critical=False
        )
        .sign(ca_key, hashes.SHA256())
    )
    return cert, key


def _issue_client_cert(
    ca_cert: x509.Certificate,
    ca_key: ec.EllipticCurvePrivateKey,
    common_name: str,
    now: datetime,
    validity_days: int,
) -> tuple[x509.Certificate, ec.EllipticCurvePrivateKey]:
    key = _ec_key()
    subject = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, common_name)])
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(ca_cert.subject)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(minutes=5))
        .not_valid_after(now + timedelta(days=validity_days))
        .add_extension(x509.BasicConstraints(ca=False, path_length=None), critical=True)
        .add_extension(
            x509.KeyUsage(
                digital_signature=True,
                content_commitment=False,
                key_encipherment=False,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=False,
                crl_sign=False,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .add_extension(x509.ExtendedKeyUsage([ExtendedKeyUsageOID.CLIENT_AUTH]), critical=False)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
        .add_extension(
            x509.AuthorityKeyIdentifier.from_issuer_public_key(ca_key.public_key()), critical=False
        )
        .sign(ca_key, hashes.SHA256())
    )
    return cert, key


def _build_crl(
    ca_cert: x509.Certificate,
    ca_key: ec.EllipticCurvePrivateKey,
    revoked_serials: list[int],
    now: datetime,
    crl_days: int = 30,
) -> x509.CertificateRevocationList:
    builder = (
        x509.CertificateRevocationListBuilder()
        .issuer_name(ca_cert.subject)
        .last_update(now - timedelta(minutes=1))
        .next_update(now + timedelta(days=crl_days))
    )
    for serial in revoked_serials:
        entry = (
            x509.RevokedCertificateBuilder()
            .serial_number(serial)
            .revocation_date(now - timedelta(seconds=30))
            .add_extension(x509.CRLReason(x509.ReasonFlags.key_compromise), critical=False)
            .build()
        )
        builder = builder.add_revoked_certificate(entry)
    return builder.sign(private_key=ca_key, algorithm=hashes.SHA256())


def load_crl_revoked_serials(
    crl_path: Path, ca_cert_path: Path, *, now: datetime | None = None
) -> frozenset[int]:
    """Loads an X.509 CRL, verifies its signature against the pinned CA and its validity window, and returns
    the set of revoked certificate serial numbers. Raises ``ValueError`` on forged or expired CRLs."""
    ca_cert = x509.load_pem_x509_certificate(ca_cert_path.read_bytes())
    crl = x509.load_pem_x509_crl(crl_path.read_bytes())
    if crl.issuer != ca_cert.subject:
        raise ValueError("CRL issuer does not match pinned CA certificate")
    if not crl.is_signature_valid(ca_cert.public_key()):
        raise ValueError("CRL signature verification failed against pinned CA certificate")
    current = datetime.now(UTC) if now is None else now
    if crl.last_update_utc > current + timedelta(minutes=5):
        raise ValueError("CRL last_update is in the future")
    if crl.next_update_utc is not None and current > crl.next_update_utc:
        raise ValueError("CRL has expired (past next_update)")
    return frozenset(entry.serial_number for entry in crl)


def generate_dev_pki(
    *,
    broker_dir: Path,
    bridge_dir: Path,
    edge_dir: Path,
    meters: tuple[MeterSpec, ...] | None = None,
    broker_dns_names: tuple[str, ...] = ("mosquitto", "localhost"),
    broker_ip_addrs: tuple[str, ...] = ("127.0.0.1",),
    validity_days: int = 30,
    broker_uid: int | None = None,
    bridge_uid: int | None = None,
    edge_uid: int | None = None,
    force: bool = False,
) -> GeneratedPki:
    """Generates isolated dev/test PKI bundles into ``broker_dir``, ``bridge_dir``, and ``edge_dir``.

    Idempotent unless ``force=True``: if the registry and broker cert already exist, nothing is overwritten.
    """
    broker_cert_path = broker_dir / "broker.crt"
    registry_path = bridge_dir / "registry.json"
    ca_cert_path = bridge_dir / "ca.crt"
    crl_path = bridge_dir / "ca.crl"
    if not force and broker_cert_path.exists() and registry_path.exists() and crl_path.exists():
        return GeneratedPki(
            broker_dir=broker_dir,
            bridge_dir=bridge_dir,
            edge_dir=edge_dir,
            ca_cert_path=ca_cert_path,
            crl_path=crl_path,
            registry_path=registry_path,
        )

    if meters is None:
        meters = tuple(MeterSpec(device_id=dev, mprn=mprn) for dev, mprn in DEFAULT_DEMO_METERS) + (
            MeterSpec(device_id=DEFAULT_REVOKED_METER[0], mprn=DEFAULT_REVOKED_METER[1], revoked=True),
        )

    now = datetime.now(UTC)
    ca_cert, ca_key = _build_ca("energyops-iot-dev-ca", now, validity_days)
    broker_cert, broker_key = _issue_server_cert(
        ca_cert,
        ca_key,
        "mosquitto",
        broker_dns_names,
        broker_ip_addrs,
        now,
        validity_days,
    )
    bridge_cert, bridge_key = _issue_client_cert(ca_cert, ca_key, BRIDGE_IDENTITY, now, validity_days)

    revoked_serials: list[int] = []
    registry_devices: dict[str, dict[str, object]] = {}

    for spec in meters:
        client_cert, client_key = _issue_client_cert(ca_cert, ca_key, spec.device_id, now, validity_days)
        signing_key = ed25519.Ed25519PrivateKey.generate()
        signing_pub = signing_key.public_key()
        if spec.revoked:
            revoked_serials.append(client_cert.serial_number)

        status = (
            spec.registry_status
            if spec.registry_status is not None
            else ("revoked" if spec.revoked else "active")
        )
        fingerprint = client_cert.fingerprint(hashes.SHA256()).hex()
        registry_devices[spec.device_id] = {
            "mprn": spec.mprn,
            "status": status,
            "cert_serial": format(client_cert.serial_number, "x"),
            "cert_fingerprint_sha256": fingerprint,
            "ed25519_public_key_pem": _pub_pem(signing_pub).decode("ascii"),
        }

        dev_dir = edge_dir / "devices" / spec.device_id
        _write_bytes(dev_dir / "client.crt", _cert_pem(client_cert), 0o644, edge_uid)
        _write_bytes(dev_dir / "client.key", _key_pem(client_key), 0o600, edge_uid)
        _write_bytes(dev_dir / "ed25519.key", _key_pem(signing_key), 0o600, edge_uid)
        _write_bytes(dev_dir / "ed25519.pub", _pub_pem(signing_pub), 0o644, edge_uid)
        _write_bytes(
            dev_dir / "meta.json",
            json.dumps(
                {
                    "device_id": spec.device_id,
                    "mprn": spec.mprn,
                    "revoked": spec.revoked,
                    "cert_serial": format(client_cert.serial_number, "x"),
                },
                indent=2,
            ).encode("utf-8"),
            0o644,
            edge_uid,
        )

    # Rogue CA + unauthorized client credentials for negative mTLS integration checks (edge-only).
    rogue_ca_cert, rogue_ca_key = _build_ca("rogue-untrusted-ca", now, validity_days)
    rogue_client_cert, rogue_client_key = _issue_client_cert(
        rogue_ca_cert, rogue_ca_key, "meter-10000000201", now, validity_days
    )
    rogue_signing_key = ed25519.Ed25519PrivateKey.generate()
    rogue_dir = edge_dir / "rogue"
    _write_bytes(rogue_dir / "ca.crt", _cert_pem(rogue_ca_cert), 0o644, edge_uid)
    _write_bytes(rogue_dir / "client.crt", _cert_pem(rogue_client_cert), 0o644, edge_uid)
    _write_bytes(rogue_dir / "client.key", _key_pem(rogue_client_key), 0o600, edge_uid)
    _write_bytes(rogue_dir / "ed25519.key", _key_pem(rogue_signing_key), 0o600, edge_uid)

    crl = _build_crl(ca_cert, ca_key, revoked_serials, now)
    ca_pem = _cert_pem(ca_cert)
    crl_pem = crl.public_bytes(serialization.Encoding.PEM)

    # Broker volume: CA cert, CRL, broker cert & key ONLY (never CA key, never device keys).
    _write_bytes(broker_dir / "ca.crt", ca_pem, 0o644, broker_uid)
    _write_bytes(broker_dir / "ca.crl", crl_pem, 0o644, broker_uid)
    _write_bytes(broker_dir / "broker.crt", _cert_pem(broker_cert), 0o644, broker_uid)
    _write_bytes(broker_dir / "broker.key", _key_pem(broker_key), 0o600, broker_uid)

    # Bridge volume: CA cert, CRL, bridge mTLS identity, public-only device registry.
    _write_bytes(bridge_dir / "ca.crt", ca_pem, 0o644, bridge_uid)
    _write_bytes(bridge_dir / "ca.crl", crl_pem, 0o644, bridge_uid)
    _write_bytes(bridge_dir / "bridge.crt", _cert_pem(bridge_cert), 0o644, bridge_uid)
    _write_bytes(bridge_dir / "bridge.key", _key_pem(bridge_key), 0o600, bridge_uid)
    registry_doc = {
        "schema_version": "1.0",
        "generated_at": now.isoformat().replace("+00:00", "Z"),
        "devices": registry_devices,
    }
    _write_bytes(registry_path, json.dumps(registry_doc, indent=2).encode("utf-8"), 0o644, bridge_uid)

    # Edge volume gets the trusted CA cert for verifying the broker server cert.
    _write_bytes(edge_dir / "ca.crt", ca_pem, 0o644, edge_uid)

    return GeneratedPki(
        broker_dir=broker_dir,
        bridge_dir=bridge_dir,
        edge_dir=edge_dir,
        ca_cert_path=ca_cert_path,
        crl_path=crl_path,
        registry_path=registry_path,
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Initialize ephemeral dev/test mTLS PKI for Building Energy Ops IoT."
    )
    parser.add_argument(
        "--broker-dir", type=Path, default=Path(os.environ.get("IOT_PKI_BROKER_DIR", "/pki/broker"))
    )
    parser.add_argument(
        "--bridge-dir", type=Path, default=Path(os.environ.get("IOT_PKI_BRIDGE_DIR", "/pki/bridge"))
    )
    parser.add_argument(
        "--edge-dir", type=Path, default=Path(os.environ.get("IOT_PKI_EDGE_DIR", "/pki/edge"))
    )
    parser.add_argument("--broker-uid", type=int, default=int(os.environ.get("IOT_PKI_BROKER_UID", "1883")))
    parser.add_argument("--bridge-uid", type=int, default=int(os.environ.get("IOT_PKI_BRIDGE_UID", "10001")))
    parser.add_argument("--edge-uid", type=int, default=int(os.environ.get("IOT_PKI_EDGE_UID", "10001")))
    parser.add_argument(
        "--dns", action="append", default=None, help="Extra SAN DNS name for the broker certificate."
    )
    parser.add_argument("--force", action="store_true", help="Regenerate PKI even if files already exist.")
    args = parser.parse_args(argv)

    dns_names = tuple(dict.fromkeys(("mosquitto", "localhost", *(args.dns or ()))))
    result = generate_dev_pki(
        broker_dir=args.broker_dir,
        bridge_dir=args.bridge_dir,
        edge_dir=args.edge_dir,
        broker_dns_names=dns_names,
        broker_uid=args.broker_uid,
        bridge_uid=args.bridge_uid,
        edge_uid=args.edge_uid,
        force=args.force,
    )
    print(f"IoT dev PKI ready: broker={result.broker_dir} bridge={result.bridge_dir} edge={result.edge_dir}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
