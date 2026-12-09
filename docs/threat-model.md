# Threat Model (STRIDE)

The system's value lies in **trustworthy numbers**: which buildings waste energy, and how much a fix
saved. The headline risks are therefore manipulated data producing false "verified savings", and leaked
consumption patterns revealing when buildings are empty.

## Assets

1. Meter readings and their revision history
2. Verification results (used to justify spending and report savings)
3. Case records (who did what, when)
4. Building occupancy patterns implied by consumption
5. Staff credentials; the `meter-ingestion` and `iot-bridge` OIDC client secrets; per-meter X.509 mTLS and Ed25519 signing keys

## Trust boundaries

`File drop → ingestion` · `Edge smart meter → MQTT broker (TLS 1.3 mTLS + CRL + CN ACL)` ·
`MQTT broker → IoT bridge (Ed25519 + monotonic seq) → core-api (OIDC)` · `Internet → console (OIDC)` ·
`Machine client → upload API` · `core-api ↔ analytics (queue + S3)` ·
`core-api → Met Éireann / Open-Meteo` · `application → database / object storage`

## Threats and mitigations

| # | STRIDE | Threat | Mitigation | Ref |
|---|---|---|---|---|
| T1 | **S**poofing | Someone uploads a forged meter file to hide or fake consumption | Upload restricted to the ingestion client (client-credentials scope) and the Energy Manager; S3 drop bucket write access via IAM only; MPRN must match a configured meter | ING-02 |
| T2 | **T**ampering | An insider edits readings so a fix looks "verified" | No update path for readings, only new revisions from imports; verification is computed server-side and can't be edited; revisions inside a verified period mark it `STALE` and trigger a re-run | ING-05, VER-05 |
| T3 | Tampering | Forged or replayed analysis result message | IAM-scoped queues; results must reference an existing `QUEUED/RUNNING` job; idempotent on `job_id`; the result object's S3 key must sit under that job's prefix | ADR-0005 |
| T4 | **R**epudiation | "I never closed that case" / "I never changed the threshold" | `case_event` and `audit_entry` are append-only (trigger), with actor = authenticated subject | AUD-01 |
| T5 | **I**nformation disclosure | Consumption data shows when offices are empty, which is a physical security risk | No public dashboards; building-scoped access for facility managers; the viewer role only sees daily aggregates | NFR-01 |
| T6 | Information disclosure | Exported CSV opened in Excel executes a formula (CSV injection) | Exports escape cells starting with `=`, `+`, `-`, `@`, tab or CR | — |
| T7 | Information disclosure | S3 bucket misconfigured as public | Block Public Access at the account level, SSE-KMS, bucket policies deny non-TLS | ADR-0011 |
| T8 | **D**enial of service | Huge or malformed file exhausts memory | Streaming CSV parser; 20 MB size cap; row cap; per-batch timeout; failed batches don't block the next day's import | ING-06 |
| T9 | DoS | Weather source unavailable, so analysis stalls | Retry with backoff; after 24 h, analysis runs with a `weather_missing` flag (temperature terms dropped) and lower confidence; alert to Energy Manager | ING-08 |
| T10 | **E**levation of privilege | A facility manager reads another building's data or changes thresholds | Building scoping enforced in the application layer (repository filters + method security); role × endpoint × building test matrix | ADR-0007 |
| T11 | **T**ampering | Compromised upstream meter data poisons the 8-week training window (slow ramp, unexcluded Saturday-only boosts, or high-leverage extreme-temperature hours) to drift baselines and hide future faults | Opt-in Layer-1 per-regime bounded-leverage MM-IRLS (`analytics.robust_towt`) resists high-leverage temperature poisoning (P90 NW CV(RMSE) 23.4 % → 6.6 %); Layer-2 early-anchored CUSUM training quarantine (`analytics.integrity.audit_training`) cuts Saturday-only poisoning evasion by >50 % and flags 96–100 % of attacked buildings | [AI Security §5](ai-security-evaluation.md#5-training-time-poisoning-a1-and-a2) |
| T12 | **T**ampering | Stealthy detection-time evasion: suppressing a single night hour (`00:00`) to flatten `AFTER_HOURS_BASELOAD_CREEP`'s `p10` level, or running single-day weekend faults to evade `min_consecutive_days = 2` | Opt-in `p25` night level (`analytics.creep`) plus `audit_creep_nights` (`NIGHT_HOUR_SUPPRESSION`) halves `dev` creep evasion (94.1 % → 47.1 %) with 100 % attacked-building flagging; intermittent single-day weekend evasion remains a structural rule blind spot requiring edge authenticity (M2) | [AI Security §6](ai-security-evaluation.md#6-detection-time-stealthy-evasion-b1) |
| T13 | **T**ampering | Verification-time **Fraudulent Verified Savings**: shaving reporting weekends, scaling the reporting meter, replaying synthetic averages, or spiking fault days to forge `RECOVERED` / inflated `ESTIMATED` savings and collapse split-conformal 90 % coverage | Robust fault excess profiles (`verification._profile(..., robust=True)`) cut fault-spike bias ~10× (42.6 % → 4.6 %); Conformal-Physics Verification Guard (`analytics.integrity.audit_verification`: `OVER_SHAVING`, `WORKING_OCCUPIED_SHIFT`, `UNOCCUPIED_CROSS_DAY_MISMATCH`, `CONFORMAL_SHIFT`, `VARIANCE_ANOMALY`, `FAULT_INFLATION_SPIKE`) cuts `test` effective FVR to 0 % on proportional/oracle shaving and global scaling, and blocks 83–96 % of bilateral shifts once $\delta \ge 0.15$ | [AI Security §7](ai-security-evaluation.md#7-verification-spoofing-and-conformal-coverage-collapse-c1-and-c2) |
| T14 | **S**poofing | Rogue/untrusted IoT device connects to the MQTT broker, or a compromised meter impersonates another meter's topic, MQTT ClientID, or MPRN | Mosquitto enforces TLS 1.3 mTLS (`require_certificate true`, `allow_anonymous false`, no plaintext `:1883`) and binds ACL `%u` to the verified X.509 CN (`pattern write meters/%u/telemetry`, ignoring ClientID `%c`); `iot-bridge` additionally enforces topic ↔ `device_id` ↔ registered `mprn` binding (`IDENTITY_MISMATCH`, `UNKNOWN_DEVICE`) | [IoT Edge §3](iot-edge-gateway.md#3-pki-privilege-separation-and-dual-layer-revocation), [§5](iot-edge-gateway.md#5-threat-to-test-traceability-matrix) |
| T15 | **S**poofing / **T**ampering | A stolen, compromised, or decommissioned smart meter continues publishing readings with its old credentials | Dual-layer revocation: Mosquitto rejects revoked certificates at TLS 1.3 handshake (`crlfile`); `iot-bridge` independently verifies `ca.crl`'s CA signature and validity window (failing closed on `CRL_INVALID`) and rejects both registry-revoked and CRL-revoked devices (`DEVICE_REVOKED`) even under simulated broker bypass | [IoT Edge §3](iot-edge-gateway.md#3-pki-privilege-separation-and-dual-layer-revocation), [§5](iot-edge-gateway.md#5-threat-to-test-traceability-matrix) |
| T16 | **T**ampering | In-transit attacker or compromised MQTT broker modifies telemetry values (`kwh`, `interval_start`, `quality`, `seq`, `sent_at`) before ingestion | End-to-end domain-separated Ed25519 signature (`energyops-iot-v1`) over canonical fixed-decimal JSON validated against strict schema (`contracts/iot/telemetry-envelope.schema.json`, `additionalProperties: false`); three-way PKI isolation ensures neither broker nor bridge holds meter private signing keys | [IoT Edge §4](iot-edge-gateway.md#4-telemetry-contract-verification-order-and-atomic-store-and-forward), [§5](iot-edge-gateway.md#5-threat-to-test-traceability-matrix) |
| T17 | **T**ampering / **R**epudiation | Attacker replays previously signed meter frames (including across bridge restarts) or holds back legitimate readings to inject during a later verification window | Atomic SQLite WAL `BEGIN IMMEDIATE` transaction enforces strict monotonic `seq > last_seq` per device (surviving restarts, `REPLAY_DETECTED`) paired with a `±300 s` `sent_at` freshness window (`STALE_TIMESTAMP` / `FUTURE_TIMESTAMP`) and `core-api` SHA-256 + `sourceAsOf` idempotency | [IoT Edge §4](iot-edge-gateway.md#4-telemetry-contract-verification-order-and-atomic-store-and-forward), [§5](iot-edge-gateway.md#5-threat-to-test-traceability-matrix) |
| T18 | **I**nformation disclosure / **D**oS | Eavesdropping on edge telemetry, sibling meter subscribing to another building's load (T5 occupancy leakage), oversized/malformed payloads, or forged high-`seq` packets exhausting a meter's sequence window | TLS 1.3-only transport, write-only per-CN meter ACL (no sibling subscribe), 8 KB broker / 4 KB bridge payload caps (`PAYLOAD_TOO_LARGE`), strict JSON/schema bounds, and verify-before-advance ordering so invalid/tampered frames never update `last_seq` | [IoT Edge §3](iot-edge-gateway.md#3-pki-privilege-separation-and-dual-layer-revocation), [§4](iot-edge-gateway.md#4-telemetry-contract-verification-order-and-atomic-store-and-forward), [§5](iot-edge-gateway.md#5-threat-to-test-traceability-matrix) |

## Residual risks (accepted)

- **Physically compromised, unrevoked edge meter and sub-noise FDIA:** M2's cryptographic edge gateway
  ([iot-edge-gateway.md](iot-edge-gateway.md)) closes unauthorized/revoked device injection, broker/MITM
  tampering, sibling eavesdropping, and replay/holdback attacks (T14–T18). However, software cryptography
  cannot stop a **physically compromised, unrevoked meter** (or analog tampering ahead of the meter's ADC)
  from signing falsified readings with its own intact key. Against such insider/physical-layer manipulation,
  M1's statistical and physics-consistent defenses (`analytics.robust_towt`, `analytics.integrity`, currently
  opt-in and benchmarked in [ai-security-evaluation.md](ai-security-evaluation.md)) serve as the second line
  of defense, while coherent sub-noise perturbations ($\le 5\%$ per side, C2b $\delta=0.10$), weather-matched
  synthetic replay on HVAC-only weekend faults (`2/6` residual cases on `test`), and single-day intermittent
  rule evasion (`B1a`) remain accepted residual risks mitigated operationally via periodic reconciliation
  against monthly utility supplier bills ([AI Security §8](ai-security-evaluation.md#8-failure-and-adaptive-attacker-analysis)).
- Building scoping is application-level, not database-level ([ADR-0008](adr/0008-postgresql-flyway-jpa.md)
  explains why RLS was not chosen).
