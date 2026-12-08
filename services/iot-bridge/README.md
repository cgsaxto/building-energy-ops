# IoT Edge Ingestion Bridge (`services/iot-bridge`)

Defense-in-depth MQTT-to-HTTP ingestion gateway connecting edge smart meters to `core-api`'s existing
idempotent, revisioned import pipeline (`POST /api/v1/imports`).

## Components

- `iot-pki-init`: Generates ephemeral local/test X.509 mTLS PKI, X.509 CRL, and per-device Ed25519 keys with
  three-way privilege separation (`broker`, `bridge`, `edge`). No private keys are committed to Git.
- `iot-bridge`: Subscribes over TLS 1.3 mTLS to Mosquitto (`meters/+/telemetry`), enforces payload bounds,
  strict JSON Schema (`contracts/iot/telemetry-envelope.schema.json`), device registry & CRL revocation,
  topic/MPRN binding, domain-separated Ed25519 signature verification, timestamp freshness, and atomic SQLite
  WAL monotonic-sequence anti-replay + store-and-forward spooling into `core-api`.
- `iot-edge-sim`: Edge smart-meter CLI for publishing signed 30-minute telemetry frames and exercising
  tampering, replay, and revoked-certificate rejection flows.

## Local development

```bash
uv sync --locked
uv run ruff check .
uv run ruff format --check .
uv run pytest
```
