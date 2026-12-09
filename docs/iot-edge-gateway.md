# IoT Secure Edge Ingestion Gateway (M2)

This document specifies the real-time IoT edge ingestion path added in Milestone 2 alongside the existing
daily batch HDF pipeline ([ADR-0009](adr/0009-idempotent-daily-batch-ingestion.md),
[ADR-0020](adr/0020-reading-revision-semantics.md)). It establishes a cryptographic root of trust from
smart meters to `core-api` without altering `core-api`'s Java domain, Flyway schema, or Spring Modulith
boundaries.

---

## 1. Motivation and Defense-in-Depth with M1

Milestone 1 ([AI Security Evaluation](ai-security-evaluation.md)) showed that statistical and
physics-consistent analytics defenses (`analytics.robust_towt` and `analytics.integrity`) substantially
raise the cost of upstream False Data Injection Attacks (FDIA), yet cannot by themselves eliminate
coherent sub-noise perturbations ($\le 5\%$ per side), weather-matched replay on HVAC-only weekend faults,
or single-day intermittent rule evasion.

Milestone 2 closes the **upstream authenticity, integrity, revocation, and freshness gap** at the edge so
the platform operates as a two-layer defense-in-depth stack:

| Threat surface | Primary defense | Secondary defense |
|---|---|---|
| Unauthorized / rogue device, unencrypted eavesdropping, sibling-meter spying | **M2 Layer 1–2**: TLS 1.3 mTLS only (`:8883`), X.509 CN-bound Mosquitto ACL (`%u`) | Network isolation (`127.0.0.1` / VPC private subnets) |
| Revoked or decommissioned meter key | **M2 Layer 1 & 3**: Mosquitto `crlfile` handshake check **plus** Bridge CA-verified CRL + registry check (fail-closed) | Audit trail (`import_batch.submitted_by` = `iot-bridge`) |
| In-transit or compromised-broker payload tampering | **M2 Layer 3**: Domain-separated Ed25519 canonical signing (`energyops-iot-v1`) + strict JSON Schema | **M1**: Robust TOWT + Conformal-Physics Verification Guard |
| Packet replay, rollback, or verification-window holdback | **M2 Layer 4**: Atomic SQLite WAL monotonic `seq` (survives restart) + `sent_at` freshness window (`±300 s`) | `core-api` SHA-256 + `sourceAsOf` `ResendPolicy` (ADR-0020) |
| Physically compromised, **unrevoked** meter signing sub-noise false readings with its own intact key | **M1**: Per-regime MM-IRLS, early-anchored CUSUM training audit, Conformal-Physics Verification Guard | Periodic reconciliation against monthly utility supplier bills |

---

## 2. Architecture and Data Flow

```mermaid
flowchart LR
    EDGE["Edge Smart Meter (iot-edge-sim)"]
    BROKER["Mosquitto Broker (TLS 1.3 mTLS :8883)"]
    BRIDGE["IoT Ingestion Bridge (services/iot-bridge)"]
    SQLITE[("SQLite WAL (last_seq + spool)")]
    KC["Keycloak OIDC (iot-bridge client)"]
    CORE["core-api (/api/v1/imports)"]
    PROM["Prometheus (:9101/metrics)"]

    EDGE -- "MQTT QoS 1 + Ed25519 envelope" --> BROKER
    BROKER -- "mTLS + CN ACL (%u)" --> BRIDGE
    BRIDGE <--> SQLITE
    BRIDGE -. "client_credentials (readings:write)" .-> KC
    BRIDGE -- "Deterministic GENERIC CSV + sourceAsOf" --> CORE
    PROM -. "scrape 15s" .-> BRIDGE
```

Key architectural properties:

- **Zero `core-api` changes and full lineage reuse:** Verified telemetry frames are micro-batched into
  canonical `GENERIC` CSV (`mprn,interval_start,kwh,quality`) and submitted to the existing
  `POST /api/v1/imports` endpoint with explicit `sourceAsOf = max(sent_at)`. Every reading inherits
  `core-api`'s S3 `raw-archive/` archive, SHA-256 + `sourceAsOf` idempotency (ADR-0020), append-only
  revision precedence (`ACTUAL` > `ESTIMATED`, ADR-0006), per-meter advisory locks, `DataQualityChecker`
  (whose `dayIsOver` cutoff natively avoids false `MISSING_INTERVALS` alerts during in-progress days), and
  downstream `analysis → cases → verification`.
- **Separate OIDC machine identity:** `iot-bridge` authenticates to Keycloak using its own confidential
  `client_credentials` client (`iot-bridge`, scope `readings:write`, audience `energyops-api`) in
  [`infra/compose/keycloak/realm-energyops.json`](../infra/compose/keycloak/realm-energyops.json), keeping
  real-time IoT gateway credentials and `import_batch.submitted_by` audit trails isolated from daily batch
  uploads (`meter-ingestion`). Edge meters never hold Keycloak secrets or talk directly to `core-api`.

---

## 3. PKI Privilege Separation and Dual-Layer Revocation

No static private keys are committed to Git. In Docker Compose and automated tests,
[`iot_bridge.pki`](../services/iot-bridge/src/iot_bridge/pki.py) uses Python `cryptography` directly
(avoiding LibreSSL vs OpenSSL CLI divergence across macOS and Linux) to generate ECDSA P-256 X.509 v3
certificates, an X.509 CRL, and per-meter Ed25519 signing keypairs split across **three isolated volumes**:

| Volume / Directory | Mounted by | Contents | Explicitly excluded |
|---|---|---|---|
| `iot-pki-broker` | `mosquitto` (`:ro`) | `ca.crt`, `ca.crl`, `broker.crt`, `broker.key` (`uid 1883`, `0600`) | CA private key, bridge key, all meter private keys |
| `iot-pki-bridge` | `iot-bridge` (`:ro`) | `ca.crt`, `ca.crl`, `bridge.crt`, `bridge.key` (`uid 10001`, `0600`), public-only `registry.json` | CA private key, all meter X.509 & Ed25519 private keys |
| `iot-pki-edge` | `iot-edge-sim` (`profiles: ["tools"]`, on-demand `:ro`) | `ca.crt`, per-meter `client.crt/key` & `ed25519.key` (`uid 10001`, `0600`), rogue-CA test fixture | Broker key, bridge key |

**Transport & broker controls** ([`infra/compose/mosquitto/mosquitto.conf`](../infra/compose/mosquitto/mosquitto.conf),
[`acl`](../infra/compose/mosquitto/acl)):

- **TLS 1.3 mTLS only:** `listener 8883`, `tls_version tlsv1.3`, `allow_anonymous false`,
  `require_certificate true`, `crlfile /mosquitto/certs/ca.crl`, `max_packet_size 8192`. Plaintext port
  `1883` is completely absent.
- **Certificate-CN topic isolation (`%u`, not `%c`):** `use_identity_as_username true` binds the ACL
  username `%u` to the cryptographically verified X.509 Common Name rather than the client-chosen MQTT
  ClientID `%c`:
  - `pattern write meters/%u/telemetry` — a meter can only publish to its own topic and cannot subscribe
    to sibling meters' consumption (protecting occupancy privacy, Threat T5).
  - `user iot-bridge` → `topic read meters/+/telemetry` — read-only subscriber.

**Dual-layer revocation and fail-closed CRL validation:**

- At transport setup, Mosquitto enforces `ca.crl` during the TLS 1.3 handshake (`meter-10000000999` is
  pre-revoked with `key_compromise`).
- At the application layer, `DeviceRegistry` checks **both** `registry.json` (`status == "active"`) **and**
  the certificate serial number against `ca.crl` (hot-reloaded on mtime change via
  `load_crl_revoked_serials`). Before trusting `ca.crl`, the bridge cryptographically verifies the CRL's
  signature against the pinned `ca.crt` and checks its validity window (`last_update` / `next_update`). If
  the CRL is forged, corrupted, or expired, verification **fails closed** (`CRL_INVALID`).

---

## 4. Telemetry Contract, Verification Order, and Atomic Store-and-Forward

### 4.1 Signed Telemetry Envelope Contract

Every MQTT frame must conform to
[`contracts/iot/telemetry-envelope.schema.json`](../contracts/iot/telemetry-envelope.schema.json)
(`"additionalProperties": false`):

```json
{
  "schema_version": "1.0",
  "device_id": "meter-10000000201",
  "mprn": "10000000201",
  "interval_start": "2026-01-05T10:30:00Z",
  "kwh": "2.25",
  "quality": "ACTUAL",
  "seq": 1767609005123,
  "sent_at": "2026-12-09T06:48:05Z",
  "sig_alg": "Ed25519",
  "signature": "<88-char standard base64 of 64-byte Ed25519 signature>"
}
```

- `kwh` is serialized as a canonical non-negative fixed decimal string (`^(0|[1-9][0-9]{0,7})(\.[0-9]{1,6})?$`),
  matching PostgreSQL `NUMERIC(14, 6)` and eliminating IEEE-754 float canonicalization ambiguity across
  languages.
- Signatures cover the domain-separated byte string
  `b"energyops-iot-v1\n" + canonical_json(signed_fields)` (`sort_keys=True`, compact separators), preventing
  cross-protocol signature reuse.

### 4.2 Ordered 11-Step Verification Pipeline

[`TelemetryVerifier.verify_and_accept`](../services/iot-bridge/src/iot_bridge/verifier.py) enforces a strict
order so **no unauthenticated, tampered, revoked, or stale input can advance anti-replay state**:

1. **Payload size cap:** `len(raw_payload) <= 4096` bytes (`PAYLOAD_TOO_LARGE`) before JSON parsing.
2. **Topic syntax:** `^meters/([a-z0-9][a-z0-9_-]{2,63})/telemetry$` (`INVALID_TOPIC`).
3. **JSON decode:** UTF-8 JSON object (`INVALID_JSON`).
4. **Strict JSON Schema:** Draft 2020-12 contract check (`SCHEMA_INVALID`).
5. **Topic ↔ envelope binding:** `topic_device_id == envelope.device_id` (`IDENTITY_MISMATCH`).
6. **Registry lookup:** device exists in `registry.json` (`UNKNOWN_DEVICE`).
7. **Dual revocation check:** `ca.crl` CA signature & freshness (`CRL_INVALID`), then
   `status == "active"` and `cert_serial not in revoked_serials` (`DEVICE_REVOKED`).
8. **Device ↔ MPRN binding:** `envelope.mprn == registry[device_id].mprn` (`IDENTITY_MISMATCH`).
9. **End-to-end Ed25519 signature:** verifies canonical bytes against pinned device public key
   (`INVALID_SIGNATURE`).
10. **Domain & freshness bounds:** explicit UTC/offset timestamps (`INVALID_TIMESTAMP`), 30-minute boundary
    alignment (`MISALIGNED_INTERVAL`), `0 <= kwh <= 1000` (`VALUE_OUT_OF_RANGE`),
    `|now - sent_at| <= 300 s` (`STALE_TIMESTAMP` / `FUTURE_TIMESTAMP`), and
    `interval_start <= sent_at + 300 s`.
11. **Atomic monotonic sequence + spool commit:** single SQLite WAL `BEGIN IMMEDIATE` transaction
    verifying `seq > device_state.last_seq` (`REPLAY_DETECTED`), updating `last_seq`, and inserting into
    `pending_readings`.

### 4.3 Transactional Store-and-Forward and Revision-Safe Micro-Batching

[`BridgeStore`](../services/iot-bridge/src/iot_bridge/store.py) and
[`CoreApiUploader`](../services/iot-bridge/src/iot_bridge/uploader.py) provide crash-safe, exactly-once
delivery across transient `core-api` or network outages:

- Verified readings remain durable in SQLite (`PRAGMA journal_mode=WAL`, `PRAGMA synchronous=FULL`) until
  `POST /api/v1/imports` returns HTTP `202` (new batch) or `200` (idempotent duplicate resend).
- If two pending frames revise the same `(mprn, interval_start)` within a single flush window,
  `partition_non_conflicting` splits them into consecutive ordered CSV batches so `core-api`'s
  `MeterFileParser` never rejects them as `CONFLICTING_DUPLICATE` and `RevisionPlanner` records every
  revision cleanly.
- Each chunk's CSV rows are sorted by `(mprn, interval_start, id)` with deterministic filename and
  `sourceAsOf = max(sent_at)`, guaranteeing byte-identical retries hit `core-api`'s `ResendPolicy`.

---

## 5. Threat-to-Test Traceability Matrix

All M2 controls are continuously verified in CI by `iot-bridge` (unit + real `eclipse-mosquitto:2.0.22`
Docker integration tests, failing closed if Docker is unavailable in CI) and `Compose stack smoke test`
([`.github/workflows/ci.yml`](../.github/workflows/ci.yml)):

| Threat | Control verified | Unit tests (`services/iot-bridge/tests/`) | Real-Mosquitto IT (`test_mqtt_security_it.py`) | Live Compose smoke (`scripts/smoke.sh`) |
|---|---|---|---|---|
| **T14** Spoofing (rogue CA, missing cert, topic/ClientID/MPRN impersonation) | TLS 1.3 `require_certificate`, Mosquitto `%u` ACL, Bridge topic & MPRN binding | `test_identity_mismatch_unknown_device_and_freshness_rejections` | `test_unauthorized_rogue_ca_missing_cert_and_plaintext_rejected`, `test_cross_meter_topic_spoofing_sibling_subscribe_and_mprn_mismatch_blocked` | Rogue CA rejected at TLS 1.3 handshake |
| **T15** Revoked / compromised device key | Broker `crlfile`, Bridge CA-verified CRL + registry check, fail-closed CRL | `test_load_crl_rejects_wrong_ca_and_expired_crl`, `test_revoked_device_rejected_by_registry_and_by_crl_alone`, `test_forged_crl_fails_closed` | `test_revoked_certificate_rejected_by_broker_crl_and_bridge_layer` | `meter-10000000999` rejected at TLS 1.3 CRL |
| **T16** In-transit / broker payload tampering | Domain-separated Ed25519 signature over canonical JSON, strict schema | `test_tampering_any_signed_field_breaks_signature` (8 fields), `test_schema_rejects_additional_properties_and_bad_formats` | `test_tampered_payload_rejected_and_does_not_exhaust_sequence` | `--tamper-kwh 0.01` rejected (`INVALID_SIGNATURE`) |
| **T17** Packet replay, rollback, & delayed holdback | SQLite WAL atomic `seq > last_seq` (persists across restart), `sent_at` `±300 s` window | `test_happy_path_and_replay_persists_across_restart`, `test_identity_mismatch_unknown_device_and_freshness_rejections` | `test_replay_before_and_after_restart_and_stale_timestamp_rejected` | `--replay` rejected (`REPLAY_DETECTED`) |
| **T18** Eavesdropping, sibling spying (T5), & payload/seq DoS | TLS 1.3 only (no `:1883`), `%u` write-only ACL, 8 KB / 4 KB caps, verify-before-advance `last_seq`, three-way PKI isolation | `test_generate_dev_pki_enforces_privilege_separation`, `test_tampered_frame_cannot_exhaust_sequence_number`, `test_dos_bounds_schema_and_domain_validation` | `test_unauthorized_rogue_ca_missing_cert_and_plaintext_rejected`, `test_cross_meter_topic_spoofing_sibling_subscribe_and_mprn_mismatch_blocked`, `test_malformed_and_oversized_payloads_rejected_cleanly` | End-to-end mTLS + Prometheus scrape (`iot-bridge`) |
| **Happy path & resilience** | End-to-end mTLS → Bridge → OIDC → `core-api` revisioned batch + crash-safe spool | `test_partition_non_conflicting_splits_revisions`, `test_uploader_oidc_token_refresh_and_idempotent_flush`, `test_bridge_flush_failure_preserves_spool_and_exposes_health_and_metrics` | `test_authorized_meter_end_to_end_delivery_to_core_api` | Signed frame ingested → `core-api` `COMPLETED` (idempotent across reruns) |

---

## 6. Local Verification and Security Drills

```bash
# 1. Run all 32 unit + real-Mosquitto Docker security integration tests (~7 s)
make test-iot

# 2. Boot the full local stack (including iot-pki-init, mosquitto, and iot-bridge) and run smoke checks
make up
make smoke

# 3. Publish a 4-interval signed burst from the demo Cork meter (10000000201)
make iot-demo

# 4. Inspect live bridge health and security rejection counters
curl -s http://localhost:9101/health
curl -s http://localhost:9101/metrics | grep '^iot_bridge_'

# 5. Manually trigger negative security drills against the live Compose broker
docker compose run --rm --no-deps iot-edge-sim --device-id meter-10000000999 --timeout 5   # revoked cert (TLS CRL reject)
docker compose run --rm --no-deps iot-edge-sim --use-rogue --timeout 5                     # untrusted CA (TLS reject)
docker compose run --rm --no-deps iot-edge-sim --device-id meter-10000000201 --kwh 5.0 --tamper-kwh 0.01 --seq auto  # INVALID_SIGNATURE
docker compose run --rm --no-deps iot-edge-sim --device-id meter-10000000201 --kwh 2.25 --seq auto --replay          # REPLAY_DETECTED
```

---

## 7. Cloud Production Mapping (AWS, Zero Spend)

The local Compose implementation keeps AWS spend at **USD 0** (no IoT cloud resources are provisioned by
`infra/terraform/`). In a production AWS deployment, each local component maps 1-to-1 to a managed
counterpart without changing the envelope contract or `core-api`:

| Local Compose component | AWS production equivalent |
|---|---|
| `iot-pki-init` (ephemeral dev CA + CRL) | AWS Private CA (or Hardware Security Module CA) + automated X.509 device provisioning / JITR + OCSP/CRL revocation |
| `mosquitto` (TLS 1.3 mTLS + `%u` ACL) | AWS IoT Core (X.509 Thing certificates + IoT Policy restricting `iot:Publish` to `meters/${iot:Connection.Thing.ThingName}/telemetry`) |
| `iot-bridge` (SQLite WAL + Ed25519 verifier) | ECS Fargate service (or IoT Rule → SQS → verifier worker) backed by PostgreSQL / DynamoDB conditional `last_seq` update + AWS KMS / Secrets Manager for OIDC credentials |
| Edge meter private keys (`iot-pki-edge`) | Hardware secure element / TPM 2.0 on the smart-meter gateway (non-exportable signing keys) |
