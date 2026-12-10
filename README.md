# Building Energy Ops

An electricity monitoring, anomaly-handling, and adversarial-resilient Measurement & Verification (M&V)
platform built on an empirically validated Irish multi-building reference dataset with EU / Spain
portability. It closes the loop from **"meter data arrived"** to **"someone fixed the problem, and we can
prove it worked — even under upstream telemetry tampering."**

```mermaid
flowchart LR
    A["Meter ingestion<br/>ESB HDF · Spain Datadis CUPS<br/>or IoT MQTT TLS 1.3 mTLS + Ed25519"] --> B["Expected-vs-actual baseline<br/>& integrity guard (M1)"]
    B --> C["Anomaly case<br/>created & assigned"]
    C --> D["Facility manager<br/>investigates & fixes"]
    D --> E["Monitoring period"]
    E --> F{"Recovered vs<br/>normal baseline?"}
    F -- yes --> G["Case closed + PDF report<br/>estimated or indicative savings"]
    F -- no --> C
```

> **Status:**
> - **Core platform (Phases 0–7d) ✅:** Batch ingestion (Phase 2 HDF acceptance gate closed on ESB Networks'
>   Dec 2026 official kWh sample — [`docs/hdf-sample-check.md`](docs/hdf-sample-check.md)), weather-adjusted
>   baselines & anomaly detection, working-day SLAs, recovery + labelled savings verification, 50-building
>   held-out benchmark ([evaluation report](docs/evaluation-report.md)), React PKCE staff console, SHA-256
>   PDFBox reports, and Prometheus/Grafana/Tempo 8-span tracing.
> - **Cloud IaC (Phase 7e) ✅ (US$0 spent):** Two-stack AWS Terraform (`eu-west-1` Ireland default +
>   `eu-south-2` Spain), zero-NAT VPC, Trivy `0.77.0`, TFLint, mock tests (`10/10` persistent, `35/35` demo),
>   115 offline IAM semantics checks, ADOT `v0.47.0` validation, and OIDC read-only `plan`
>   ([deployment & teardown runbook](docs/aws-deployment.md); awaiting a live AWS account for the 🧪
>   acceptance gate).
> - **M1 — AI Security (Adversarial FDIA) ✅:** Training poisoning, detection evasion, and verification
>   spoofing benchmark across TOWT vs LightGBM + two-layer statistical & physics-consistent defense
>   ([AI security report](docs/ai-security-evaluation.md)).
> - **M2 — IoT Secure Edge Ingestion Gateway ✅:** Real-time MQTT over TLS 1.3 mTLS (`:8883`), X.509 CRL,
>   CN-bound topic ACLs, Ed25519 canonical signing, and atomic SQLite WAL anti-replay bridge
>   ([IoT edge gateway](docs/iot-edge-gateway.md)).
> - **M3 — EU / Spain Portability ✅:** Pluggable Spain Datadis (CUPS) CSV parser with CNMC Mod-529 check
>   letters & `Europe/Madrid` DST handling + dual-region AWS `eu-south-2` Terraform support
>   ([ADR-0027](docs/adr/0027-eu-smart-grid-and-region-portability.md)).
>
> Full progress and gates: [`docs/roadmap.md`](docs/roadmap.md).

## The scenario

*Brightwater Consulting Ltd* (fictional) runs three offices: Dublin, Cork and Galway. Every morning the
platform imports the previous day's half-hourly smart-meter readings (and also accepts real-time signed
edge frames via the M2 IoT gateway). On Monday 5 October 2026 it notices that the **Cork office used three
to four times its expected energy all weekend**. It opens a case and assigns it to the Cork facility
manager. She finds the HVAC weekend schedule was overwritten during a building-management-system update,
restores it, and records the root cause. Two weekends later the platform compares consumption with the
building's normal, weather-adjusted baseline and **confirms it has recovered**. It also estimates the
energy, cost and carbon avoided, and **labels that estimate as indicative**, because the fault was only
observed for one weekend.

Full walkthrough: [`docs/demo-scenario.md`](docs/demo-scenario.md).

## Security, AI Robustness & IoT Edge Architecture

Beyond standard CRUD and monitoring, the platform implements defence-in-depth across the full
**Edge → Ingestion → Analytics → Cloud** trust boundary ([STRIDE threat model T1–T18](docs/threat-model.md)):

### 1. Adversarial AI Security & FDIA Defenses (M1)

Even when IAM, TLS, and SHA-256 object integrity hold, compromised upstream telemetry can poison baseline
training windows, evade detectors, or forge **Fraudulent Verified Savings**. M1 evaluates 8 stealth-verified
False Data Injection Attacks (`A1a`, `A1b`, `A2`, `B1a`, `B1b`, `C1`, `C2a`, `C2b`; 100 % passing
ADR-0021 contract, positivity, and non-flatline invariants) across **TOWT vs LightGBM** on the 50-building
benchmark — tuned and frozen strictly on `dev` and scored **once** on held-out `test`
([full report](docs/ai-security-evaluation.md)):

- **Two-layer defense (`analytics.robust_towt` + `analytics.integrity`):** Combines per-regime
  bounded-leverage MM-IRLS (Huber/Tukey biweight) with an early-anchored CUSUM training audit and a
  Conformal-Physics Verification Guard (`OVER_SHAVING`, `WORKING_OCCUPIED_SHIFT`,
  `UNOCCUPIED_CROSS_DAY_MISMATCH`, `CONFORMAL_SHIFT`, `VARIANCE_ANOMALY`, `FAULT_INFLATION_SPIKE`).
- **Held-out `test` impact:** Preserves clean weekend fault recall (`0.962`, `0.079` false cases/b-yr) and
  improves clean `ESTIMATED` savings median error (`2.8 % → 2.2 %`); cuts warm-tail temperature poisoning
  P90 CV(RMSE) (`23.4 % → 6.6 %`); cuts fault-day spike inflation bias nearly 10× (`42.6 % → 4.6 %`);
  drives effective False-Verification Rate to **0.0 %** on proportional shaving, oracle shaving, and global
  meter scaling; and flags **91.7 %** of bilateral coverage-collapse shifts ($\delta = 0.20$).
- **Honest failure analysis:** Documents where statistical defenses cannot win alone — single-day
  intermittent weekend evasion (`B1a`, structural `min_consecutive_days = 2` blind spot), weather-matched
  synthetic replay on 2/6 `C1` cases, and clean guard false-flag overhead (`7.4 %` detection / `6.1 %`
  verification) — directly motivating cryptographic edge authenticity in M2.

### 2. IoT Secure Edge Ingestion Gateway (M2)

A real-time edge ingestion path operating alongside daily batch HDF drops with **zero changes to
`core-api`** ([architecture & security drills](docs/iot-edge-gateway.md)):

- **Transport & broker isolation:** Pinned `eclipse-mosquitto:2.0.22` listening exclusively on **TLS 1.3
  mTLS (`:8883`, no plaintext `:1883`)**, enforcing X.509 CRL revocation at handshake and certificate-CN
  (`%u`, ignoring ClientID `%c`) write-only topic ACLs (`meters/%u/telemetry`).
- **End-to-end authenticity & fail-closed revocation:** Three-way PKI volume isolation (`iot-pki-broker`,
  `iot-pki-bridge`, `iot-pki-edge`) ensures neither broker nor bridge ever holds meter signing keys.
  `iot-bridge` validates strict JSON Schema (`contracts/iot/telemetry-envelope.schema.json`), dual
  CA-verified CRL + registry revocation, topic ↔ `device_id` ↔ `mprn` binding, and domain-separated
  **Ed25519** (`energyops-iot-v1`) canonical signatures.
- **Anti-replay & lineage reuse:** Atomic SQLite WAL transactions enforce strictly monotonic `seq` across
  restarts (verifying signatures *before* advancing `last_seq` to prevent sequence-exhaustion DoS) plus a
  `±300 s` `sent_at` freshness window, then spool deterministic `GENERIC` CSV micro-batches with
  `sourceAsOf` into `core-api` via a dedicated Keycloak `iot-bridge` OIDC client. Verified by **32/32**
  Mosquitto mTLS security integration tests (`T14`–`T18`) and **34/34** end-to-end Compose smoke checks.

### 3. EU / Spain Smart-Grid & Region Portability (M3)

- **Pluggable Spain Datadis (CUPS) CSV parser:** Coexists with Ireland's untouched `MeterFileParser` behind
  `EuMeterCsvParser` / `EuMeterParserRegistry` (`ingestion.domain`), validating official Spanish CNMC
  20/22-character **CUPS** Mod-529 control letters (`TRWAGMYFPDXBNJZSQVHLCKE`), semicolon-delimited
  `CUPS;Fecha;Hora;Consumo_kWh;Metodo_obtencion`, Spanish decimal commas/dots, `Real`/`Estimada`, and
  `Europe/Madrid` CET/CEST `Hora=01:00..24:00` transitions.
- **Dual-region EU Terraform:** Expands strict EU data-residency validation across `persistent`, `demo`,
  and all child modules to support **`eu-west-1` (Ireland, default)** and **`eu-south-2` (Spain / Aragon)**
  with cross-variable AZ/KMS consistency checks and region-parameterised SES/RDS-CA/ADOT configs
  ([ADR-0027](docs/adr/0027-eu-smart-grid-and-region-portability.md)).

## The console

Staff sign in with Keycloak and land on the portfolio overview: one sentence for what needs attention and what
verified fixes save, then a row per building. After the story above, the energy manager sees Cork's fix
counted as an **indicative** saving, kept apart from estimated ones, and Dublin's open data-quality case
on track. A facility manager sees only their own buildings.

![The console's portfolio overview after the Cork story, signed in as the energy manager](docs/img/console/overview.png)

Each building has its actual against expected consumption, by hour or by day, with non-working days shaded and
the 95 % band around the expectation. Cork's bad weekend stands out against the hours around it:

![Cork's hourly consumption around the fault weekend: two weekend days far above the expected line and band](docs/img/console/building.png)

Each case answers "did the fix work?": the recovery result, the saving with its label, and a before/after chart
of the days the verification judged, each against the normal baseline it used
([full page](docs/img/console/case.png)). Each verification also produces a PDF report, made when it completes
and kept with its SHA-256, which every download is checked against:

![Page 1 of Cork's verification report: recovered, an indicative saving of 683 kWh, the case and the before/after chart](docs/img/console/report.png)

## Seeing it run

One trace follows a file from its import, through the queue and the Python worker, to the result core-api applies.
This is the job that verified Cork's fix:

![One trace of 8 spans across core-api and analytics-worker, from the import batch to the applied result](docs/img/observability/trace.png)

Grafana also shows how old each building's data is, the analysis jobs and their queues
([dashboard](docs/img/observability/pipeline.png)), and the open cases by SLA status. Both services log JSON with the
same trace and job ids, and Prometheus scrapes `core-api`, `analytics-worker`, and `iot-bridge` (`:9101`).
More in [observability](docs/observability.md).

## What makes it different from a threshold alerter

| Typical sensor alerting | This platform |
|---|---|
| Unauthenticated plaintext readings, fixed thresholds ("> 50 kW") | **Signed edge telemetry** (MQTT TLS 1.3 mTLS + Ed25519 + anti-replay) and **validated daily batch files**, judged against a **weather- and calendar-aware baseline** ("3.5× what this building normally uses on a Saturday at 12 °C") |
| Alert fires, then nothing | **Case workflow** with assignment, working-day SLAs, root-cause taxonomy, and building-scoped RBAC |
| No feedback | **Verification**, reported as two separate answers: *is it back to normal?* and *how much did it save?*, the second labelled by how much data supports it and archived as a SHA-256 PDF report |
| Thresholds set by feel, blind to data tampering | **Measured on a 50-building benchmark** tuned on `dev` and scored once on held-out `test`: 25/26 faults found, 0.08 false cases/b-yr, savings within 3 % with a calibrated 90 % interval ([Phase 6 report](docs/evaluation-report.md)), plus **adversarial FDIA stress testing and Robust-TOWT + Conformal-Physics defenses** ([M1 report](docs/ai-security-evaluation.md)) |

## Regional context: Irish reference dataset & EU / Spain portability

- **Irish reference dataset (empirically validated):**
  - Parses **ESB Networks Harmonised Downloadable File (HDF)** 30-minute smart-meter CSVs (`MPRN`,
    `Europe/Dublin`, 46/48/50-interval DST days), verified against historical household kW exports and
    ESB Networks Customer Service's December 2026 official kWh confirmation
    ([`docs/hdf-sample-check.md`](docs/hdf-sample-check.md)).
  - **Met Éireann** hourly station temperatures (Dublin Airport, Cork Airport, Athenry) drive the weather
    adjustment; Open-Meteo fills the most recent days until Met Éireann's monthly release.
  - The **Irish public holiday** calendar (including St Brigid's Day) drives both detection and SLA deadlines.
- **EU / Spain portability layer (M3, [ADR-0027](docs/adr/0027-eu-smart-grid-and-region-portability.md)):**
  - Pluggable **Spain Datadis (CUPS)** CSV parser (`EuMeterCsvParser` / `DatadisCupsCsvParser`) supporting
    official CNMC Mod-529 CUPS validation and `Europe/Madrid` CET/CEST hourly DST transitions alongside
    ESB HDF without breaking any Irish contract or benchmark provenance.
  - Terraform EU data-residency allowlist supports both **`eu-west-1` (Ireland)** and **`eu-south-2`
    (Spain / Aragon)**.

## Architecture at a glance

```mermaid
flowchart LR
    UI["React console"] -- OIDC --> KC["Keycloak"]
    UI --> CORE
    EDGE["Edge smart meters<br/>(iot-edge-sim)"] -- "TLS 1.3 mTLS<br/>Ed25519" --> MQTT["Mosquitto :8883"]
    MQTT --> BRIDGE["iot-bridge :9101<br/>Ed25519 · SQLite anti-replay"]
    BRIDGE -- "OIDC · GENERIC CSV" --> CORE
    DROP[("S3 drop bucket<br/>ESB HDF · Datadis CUPS")] --> CORE
    MET["Met Éireann /<br/>Open-Meteo"] --> CORE
    subgraph CORE ["core-api · Java 25 / Spring Boot 4 · modular monolith"]
        BLD["buildings"] --- ING["ingestion"] --- ANA["analysis"] --- CASE["cases"] --- VER["verification"]
    end
    CORE --> PG[("PostgreSQL 17")]
    CORE -- jobs via outbox --> SQS[["SQS"]]
    SQS --> PY["analytics<br/>Python / FastAPI<br/>TOWT · Robust-TOWT · Integrity Guard"]
    PY -- results --> SQS
    PY <--> S3[("S3<br/>extracts · results · reports")]
```

Details: [`docs/architecture.md`](docs/architecture.md) and [`docs/iot-edge-gateway.md`](docs/iot-edge-gateway.md).

## Getting started

Requirements: Docker, JDK 25, Python 3.12 with [uv](https://docs.astral.sh/uv/), Node.js 24 (console development only).

```bash
make up              # build and start the full stack (incl. Mosquitto mTLS & iot-bridge), wait until healthy
make smoke           # 34 end-to-end checks: health, tokens, queues, bucket, console, IoT mTLS + anti-replay
make test            # core-api (Testcontainers), analytics, iot-bridge, simulator, evaluation & console tests
make test-iot        # iot-bridge unit + Mosquitto TLS 1.3 mTLS security integration tests (32 tests)
make lint            # static checks across Python, Java, console, and Terraform (fmt, validate, TFLint, Trivy)
make test-terraform  # US$0 Terraform lint, mock tests (10 persistent + 35 demo), 115 IAM checks & ADOT validation
make demo            # generate the demo scenario and replay its 493 meter files into the stack
make demo-check      # on a fresh stack: play the demo story end to end and check every outcome
make iot-demo        # publish signed 30-min telemetry frames from Cork meter over MQTT TLS 1.3 mTLS
make security-dev    # M1: run adversarial FDIA benchmark & defense calibration on dev split
make security-test   # M1: score frozen adversarial FDIA defenses once on held-out test split
make help            # all targets
```

| Service | URL / Endpoint | Notes |
|---|---|---|
| Console | http://localhost:3000 | sign in as a demo user below; `make web-dev` serves it with hot reload on :5173 |
| core-api | http://localhost:8080 | `/swagger-ui.html`; actuator on http://localhost:8081 (localhost only): `/actuator/health`, `/actuator/prometheus` |
| analytics | http://localhost:8001 | `/health`, `/docs` |
| Mosquitto (MQTT) | `tls://localhost:8883` | TLS 1.3 mTLS only (CRL + X.509 CN ACLs; no plaintext `:1883`) |
| iot-bridge | http://localhost:9101/metrics | Prometheus metrics & `/health` for signed edge ingestion (`iot-bridge` OIDC client) |
| Keycloak | http://localhost:8180 | admin / admin · demo users `energy.manager`, `fm.dublin`, `fm.cork`, `fm.galway`, `viewer` (password `demo`) |
| Mailpit | http://localhost:8025 | catches all outgoing email |
| Grafana | http://localhost:3001 | admin / admin · dashboards *Data pipeline* and *Cases and API* ([observability](docs/observability.md)) |
| Prometheus | http://localhost:9095 | targets (`core-api`, `analytics`, `iot-bridge`), alert rules (`/alerts`) |
| Tempo | http://localhost:3200 | traces; browse them in Grafana (*Explore*, data source *Tempo*) |
| PostgreSQL | localhost:5433 | db `energyops` |

All credentials are for local development only.

## Documentation

- [Demo scenario](docs/demo-scenario.md) — the end-to-end story, with dates and expected outputs
- [Requirements](docs/requirements.md)
- [Architecture](docs/architecture.md)
- [Case lifecycle](docs/case-lifecycle.md) — state machine and working-day SLAs
- [Analytics methods](docs/analytics.md) — baseline model, detectors, verification maths
- [Evaluation report (Phase 6)](docs/evaluation-report.md) — results on held-out weeks, TOWT vs LightGBM, failure-case gallery
- [AI Security Evaluation (M1)](docs/ai-security-evaluation.md) — adversarial FDIA taxonomy, TOWT vs LightGBM fragility, Robust-TOWT + Conformal-Physics Guard held-out results
- [IoT Secure Edge Ingestion Gateway (M2)](docs/iot-edge-gateway.md) — TLS 1.3 mTLS, 3-way PKI separation, Ed25519 signing, SQLite anti-replay, threat-to-test matrix
- [Threat model (STRIDE T1–T18)](docs/threat-model.md) — end-to-end security controls from edge meters to cloud storage
- [Data model](docs/data-model.md)
- [Irish HDF sample check](docs/hdf-sample-check.md) — historical kW verification and ESB Networks Dec 2026 kWh confirmation
- [Observability](docs/observability.md) — metrics, Grafana dashboards, alerts, JSON logs and traces across services
- [AWS deployment & teardown runbook](docs/aws-deployment.md) — step-by-step `eu-west-1` / `eu-south-2` bootstrap, OIDC CI setup, 🧪 verification log, and zero-leak teardown checklist
- [AWS & Terraform infrastructure](infra/terraform/README.md) — persistent vs disposable demo state isolation, dual EU regions, US$0 verification matrix, cost estimates, and IAM architecture
- [Roadmap](docs/roadmap.md)
- [Architecture Decision Records (ADR 0001–0027)](docs/adr/README.md) — including [ADR-0027](docs/adr/0027-eu-smart-grid-and-region-portability.md) (EU/Spain portability)

## Tech stack

**Core API:** Java 25 · Spring Boot 4 · Spring Modulith · Spring Security · Spring Data JPA · Flyway · PostgreSQL 17 · Apache PDFBox (reports)
**Analytics & AI Security:** Python 3.12 · FastAPI · pandas · NumPy (TOWT OLS & Robust MM-IRLS) · Split-Conformal & Physics Integrity Guard · LightGBM (challenger, evaluated only) · matplotlib (reports)
**IoT Edge & Security:** Eclipse Mosquitto 2.0 (TLS 1.3 mTLS, CRL, CN ACL) · Python 3.12 `iot-bridge` · `paho-mqtt` · `cryptography` (ECDSA P-256 / Ed25519) · SQLite WAL anti-replay & spool · JSON Schema
**Console:** React 19 · TypeScript · Vite · TanStack Query · React Router · oidc-client-ts (code + PKCE) · d3-scale/d3-shape (SVG charts) · nginx
**Infra:** Docker Compose · Keycloak · S3Mock · ElasticMQ · Terraform (`eu-west-1` + `eu-south-2`) · Trivy · TFLint · ADOT Collector · GitHub Actions
**Testing:** JUnit 5 · Testcontainers · jqwik · REST Assured · Spring Modulith verification · pytest · Vitest · Testing Library · Terraform mock tests & offline IAM semantics evaluator

## Data

Meter data is **synthetic**, generated by [`tools/simulator`](docs/architecture.md#7-repository-layout)
with known injected faults, so detection, savings estimates, and adversarial FDIA defenses can be checked
against ground truth. Real ESB Networks samples used to validate the HDF parser stay strictly outside the
repository ([`docs/hdf-sample-check.md`](docs/hdf-sample-check.md)).
Weather data: Met Éireann (CC BY 4.0, source: Met Éireann) and Open-Meteo.com (CC BY 4.0).
