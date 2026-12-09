# Architecture

## 1. Context

```mermaid
flowchart TB
    STAFF([Energy manager · Facility managers · Viewer]) -- console --> P
    P[Building Energy Ops]
    AMR[Meter data provider<br/><i>simulated: daily HDF files</i>] -- drops files --> P
    IOT[Edge smart meters<br/><i>M2: MQTT TLS 1.3 mTLS + Ed25519</i>] -- signed telemetry --> P
    MET[Met Éireann open data<br/><i>monthly, authoritative</i>] -- hourly temperature --> P
    OM[Open-Meteo<br/><i>daily</i>] -- hourly temperature --> P
    P -- emails --> MAIL[Email<br/><i>Mailpit locally · SES in AWS</i>]
    P -- authenticates --> KC[Keycloak]
```

## 2. Containers

| Container | Tech | Responsibility |
|---|---|---|
| `core-api` | Java 25, Spring Boot 4, Spring Modulith | Configuration, ingestion, job orchestration, case workflow, SLAs, verification scheduling, REST API |
| `analytics` | Python 3.12, FastAPI, pandas, NumPy | Baseline fitting, detectors, verification maths. Stateless: reads extracts from S3 and writes results back |
| `mosquitto` | Eclipse Mosquitto 2.0 (`:8883` TLS 1.3 mTLS only) | Edge MQTT broker enforcing X.509 mTLS, CRL revocation, and certificate-CN (`%u`) write-only topic ACLs ([iot-edge-gateway.md](iot-edge-gateway.md)) |
| `iot-bridge` | Python 3.12 (`uv`), `paho-mqtt`, `cryptography`, SQLite WAL | Verifies telemetry schema, dual CRL/registry revocation, topic/MPRN binding, Ed25519 signatures, freshness, and monotonic `seq`; spools deterministic `GENERIC` CSV micro-batches into `core-api` `/api/v1/imports` (`iot-pki-init` provisions isolated dev PKI volumes; `iot-edge-sim` runs on demand) |
| `web` | React 19, TypeScript, Vite, SVG charts with d3-scale/d3-shape; nginx in Compose ([ADR-0023](adr/0023-console-stack.md)) | Staff console (Phase 7): signs in with Keycloak (PKCE), calls `/api` on its own origin |
| `simulator` | Python CLI (`tools/simulator`) | Generates three Irish offices' HDF files with injected faults; *replay* mode drops one day per tick for demos |
| PostgreSQL 17 | — | System of record (readings, cases, results, outbox) |
| Keycloak | — | OIDC for staff; separate client-credentials clients for batch ingestion (`meter-ingestion`) and the IoT gateway (`iot-bridge`) |
| SQS (ElasticMQ locally, [ADR-0016](adr/0016-local-aws-emulation.md)) | — | `analysis-requests`, `analysis-results`, each with a DLQ |
| S3 (S3Mock locally, [ADR-0016](adr/0016-local-aws-emulation.md)) | — | `meter-drop/` incoming files · `raw-archive/` imported files · `jobs/` extracts and results · `reports/` |

## 3. core-api modules

```mermaid
flowchart LR
    ingestion -. ReadingsImported .-> analysis
    ingestion -. ReadingsRevised .-> verification
    ingestion -. DataQualityIssueFound .-> cases
    analysis -. AnomalyDetected .-> cases
    cases -- "VerificationScheduler (on resolve)" --> verification
    verification -. VerificationCompleted .-> cases
    verification -- VerificationJobs --> analysis
    analysis -. VerificationAnalysed .-> verification
    cases --> notification
    ingestion & analysis & verification --> buildings
    buildings & cases & notification --> staff
    staff -. StaffRolesRevoked .-> buildings
    subgraph shared
        calendar
        time
    end
```

| Module | Owns | Publishes |
|---|---|---|
| `buildings` | Buildings, meters (MPRN), tariffs, assignments, non-working days, planned activities; building scope of a caller ([ADR-0007](adr/0007-keycloak-rbac-building-scoping.md)) | `BuildingConfigChanged` |
| `ingestion` | Import batches and worker, revisioned readings and effective-reading rule, weather observations, file parsing (HDF / generic), **data-quality checks per meter × 30 min** | `ReadingsImported`, `ReadingsRevised`, `DataQualityIssueFound`, `ImportFailed` |
| `analysis` | Analysis jobs, S3 extracts (hourly + quality columns), result application (once per `job_id`), stuck-job watchdog, anomaly candidates | `AnomalyDetected` |
| `cases` | Case aggregate, state machine, occurrences, SLAs, root causes, comments | `CaseOpened`, `CaseOccurrenceAdded` (4b); `CaseAssigned`, `CaseStateChanged`, `CaseResolved` (4c); `CaseSlaApproaching`, `CaseSlaBreached` (4d); the query API `CaseRecords` (7c) |
| `verification` | Reporting-period scheduling (on the organisation calendar), running verifications once their data has arrived, results, staleness. `cases` calls its `VerificationScheduler` when a case is resolved and listens for `VerificationCompleted`, so the dependency runs one way only (Modulith forbids cycles) | `VerificationCompleted` |
| `reports` | Verification reports (VER-07, [ADR-0024](adr/0024-verification-reports.md)): a PDF per analysed, completed verification, rendered with PDFBox after `VerificationCompleted` and kept in S3 `reports/` with its SHA-256 (`verification_report`); an hourly catch-up; download checked against the hash. Reads `cases` through its `CaseRecords` query API, `verification` through `VerificationResults`, and `buildings` and `staff`; nothing depends on it | — |
| `staff` | Directory of people to assign and notify, provisioned from access tokens, newer tokens winning ([ADR-0022](adr/0022-staff-directory-from-tokens.md)) | `StaffRolesRevoked` (and the query API `StaffDirectory`) |
| `notification` | Who is emailed about what, grouping, plain-text emails, retried delivery ([case-lifecycle.md](case-lifecycle.md#notifications-not-01)) | — |
| `audit` | Append-only configuration audit from `BuildingConfigChanged` (`GET /api/v1/audit`, energy managers) | — |
| `shared.calendar` | Irish public holidays; organisation working calendar (SLAs); building occupancy calendar (analytics) ([ADR-0010](adr/0010-irish-working-day-calendar.md)) | — |
| `shared.time` | Local ↔ UTC interval conversion, DST-aware day boundaries | — |

Module internals: `api / application / domain / infrastructure`. `domain` has no Spring dependencies.

## 4. Key runtime flows

### 4.1 Daily import → analysis → case

```mermaid
sequenceDiagram
    participant SCH as Scheduler (06:00)
    participant ING as ingestion
    participant S3
    participant DB as PostgreSQL
    participant ANA as analysis
    participant Q as SQS
    participant PY as analytics (Python)
    participant C as cases
    SCH->>ING: scan meter-drop/ → enqueue batches
    ING->>ING: worker: SHA-256 check, parse, validate, DST-convert
    ING->>DB: one tx: batch + readings (revisions) + DQ findings + event_publication(ReadingsImported, DataQualityIssueFound)
    ING->>S3: move file → raw-archive/
    DB-->>C: DataQualityIssueFound → DATA_QUALITY case per meter
    DB-->>ANA: ReadingsImported (after commit)
    ANA->>S3: write extract (hourly kWh + quality columns, weather, day_type/occupied, exclusions)
    ANA->>Q: AnalysisRequested (via outbox)
    Q->>PY: consume (visibility heartbeat)
    PY->>S3: reuse results.json if valid, else fit TOWT → detect → write results.json
    PY->>Q: AnalysisCompleted {job_id, result_key, result_sha256}
    PY->>Q: delete request (only after send succeeded)
    Q->>ANA: consume → one tx: applied_job_result(job_id) + candidates + events
    ANA-->>C: AnomalyDetected
    C->>DB: open case or add occurrence; assign; compute SLA
```

### 4.2 Resolve → monitor → verify

```mermaid
sequenceDiagram
    participant FM as Facility manager
    participant C as cases
    participant V as verification
    participant Q as SQS
    participant PY as analytics
    FM->>C: resolve (root cause, action)
    C->>V: VerificationScheduler.schedule (same transaction)
    V->>V: schedule reporting period (14 d, ≥ 4 affected days of the organisation calendar)
    Note over V: each ReadingsImported → has the period's last day arrived for every meter?<br/>daily 07:00 fallback 3 days after the period
    V->>Q: VerificationJobs.request → analysis job (kind VERIFICATION, extract in S3)
    Q->>PY: fit normal baseline; recovery check; savings estimate (if enough fault days)
    PY->>Q: VerificationCompleted {recovery_outcome, savings_status, avoided_kwh, ci, metrics}
    Q->>V: analysis applies the result once per job_id → VerificationAnalysed → stored
    V-->>C: VerificationCompleted → VERIFIED or reopen (by recovery_outcome)
```

### 4.3 Late data revision

`ReadingsRevised` is emitted only when an interval's **effective** reading changes
([ADR-0006](adr/0006-revisioned-interval-data-in-postgresql.md)). It lists the affected meters and dates.
`verification` marks any completed verification that overlaps them as `STALE` and re-queues it. If the outcome changes, the case is notified, and a
case that was `VERIFIED` but not yet `CLOSED` can be reopened.

### 4.4 Real-time IoT edge ingestion (M2)

In parallel with daily batch HDF uploads, authenticated smart meters publish signed 30-minute frames to
`meters/<device_id>/telemetry` over MQTT TLS 1.3 mTLS ([iot-edge-gateway.md](iot-edge-gateway.md)).
Mosquitto enforces X.509 client certificates, CRL revocation, and CN-bound topic ACLs (`%u`); `iot-bridge`
re-verifies revocation (fail-closed CRL), topic/MPRN binding, domain-separated Ed25519 signatures,
`sent_at` freshness (`±300 s`), and atomic SQLite WAL monotonic `seq` before micro-batching deterministic
`GENERIC` CSV uploads into `POST /api/v1/imports` with explicit `sourceAsOf`. From that point forward,
readings share the exact same revision, data-quality, analysis, case, and verification pipeline (§4.1–4.3).

## 5. API conventions

- `/api/v1/...`, OpenAPI 3.1 via springdoc; the analytics job schemas live as JSON Schema in `contracts/`
  and are validated by both services in CI.
- RFC 9457 Problem Details; cursor pagination; `ETag` / `If-Match` on case updates.
- `GET /api/v1/buildings/{code}/consumption?from&to&granularity=hour|day` returns actual, expected and
  band, ready for charting. `from`/`to` are inclusive Europe/Dublin dates (hours: ≤ 31 days, days: ≤ 366). Without
  `to` the period ends on the building's last day with readings; without `from` it covers 14 days by hour or 90 by
  day up to `to`.
  Expected values come from `expected_consumption`, the newest applied analysis per building-hour; they are
  null where no analysis covered the hour (detection evaluates non-working days only). `plannedActivity` marks
  hours (and days) inside a planned activity, for shading. Days carry no band:
  hourly residuals are autocorrelated, so no valid daily interval follows from the hourly ones. Hourly data is
  for energy and facility managers (their own buildings); viewers get days (threat model T5).
- `GET /api/v1/cases/{reference}/reports` and `…/reports/{verificationId}` (VER-07,
  [ADR-0024](adr/0024-verification-reports.md)): a case's verification reports and each PDF, as stored in S3 when the
  verification completed, checked against its SHA-256 on every download (`Repr-Digest`, `ETag`).
- `GET /api/v1/cases/{reference}` (CASE-08) returns each verification with its `days`: every day of the fault and
  reporting periods with the actual and the normal baseline **the verification used** (`verification_day`, from
  the analysis result). The case's before/after chart (UI-03) draws these, not `expected_consumption`, which comes
  from detection's model and floor.
- Buildings and meters (BLD-01, BLD-02): `PUT /api/v1/buildings/{code}` changes every field but the code, including
  operating hours, which set occupancy in later extracts. `DELETE` removes only a building or meter registered by
  mistake: one with no meters (for a building), and nothing in other modules (readings, analyses, cases) that
  refers to it, which the database's foreign keys enforce (409 otherwise). All changes are audited.
- Tariffs (BLD-03): `GET|POST /api/v1/buildings/{code}/tariffs`, `PUT …/tariffs/{validFrom}` to correct a period's
  rates. A tariff from day D ends the period covering D; every consumer (case severity now, savings in Phase 5)
  prices a day with the version valid on that day.
- Cases: `GET /api/v1/cases?state&building&mine&cursor&limit` (newest first, keyset cursor) and
  `GET /api/v1/cases/{reference}` (occurrences, history, comments, daily actual vs expected a week either side;
  verification results join in Phase 5). Lifecycle actions are `POST /api/v1/cases/{reference}/{acknowledge |
  resolve | dismiss | assign | close | close-unverified}` with `If-Match: "<version>"` from the case's `ETag`:
  missing → 428, stale → 412, illegal transition → 409, wrong person → 403, invalid input → 400. Comments
  (`POST …/comments`) don't change the case and need no `If-Match`. Every read and action is building-scoped.

## 6. Deployment

**Local:** `docker compose up` starts core-api, analytics, mosquitto + iot-bridge (with ephemeral dev PKI
initialized by `iot-pki-init`), postgres, keycloak (realm with demo users and separate `meter-ingestion` /
`iot-bridge` machine clients), s3 (S3Mock), sqs (ElasticMQ), mailpit, the console (nginx), and Prometheus,
Grafana and Tempo for NFR-05 ([observability.md](observability.md), [ADR-0025](adr/0025-observability.md));
core-api's metrics and health are on its management port 8081 and `iot-bridge`'s on 9101. `make demo` runs
the batch simulator in replay mode, and `make iot-demo` publishes signed real-time readings over mTLS.

**AWS (`eu-west-1`, Phase 7e):** Public ALB (TLS 1.3; `/realms/energyops/*` + `/resources/*` path allowlist on
`auth.*`, `404` for `/admin` & `/realms/master`) → 4 ARM64 ECS Fargate services (`web`, `core-api`, `keycloak`,
`analytics-worker` scaling `0 ↔ 1`, plus one-off `db-init` task; the `analytics` FastAPI HTTP service is omitted in
AWS) with Cloud Map (`energyops.internal`), free S3 Gateway Endpoint, private RDS PostgreSQL 17, KMS-encrypted S3,
SQS + DLQs, SES STARTTLS, and non-essential ADOT sidecars exporting to CloudWatch OTLP / PromQL alarms and X-Ray
Transaction Search (`aws/spans`). Managed by two isolated Terraform stacks (`persistent` + disposable `demo`,
[ADR-0011](adr/0011-aws-eu-west-1-terraform.md), [ADR-0026](adr/0026-aws-network-without-nat.md)); CI runs read-only
OIDC `plan` on trusted branches while `apply` and immediate post-demo `destroy` are run manually by the repository
owner ([deployment & teardown runbook](aws-deployment.md)).

## 7. Repository layout

```
building-energy-ops/
├── services/
│   ├── core-api/        # Maven io.github.cgsaxto.energyops:core-api, Spring Boot
│   ├── analytics/       # uv, FastAPI
│   └── iot-bridge/      # uv, MQTT TLS 1.3 mTLS + Ed25519 edge ingestion gateway (M2)
├── tools/simulator/     # synthetic HDF generator + replay
├── contracts/           # JSON Schemas for SQS/extracts (analysis/) and IoT envelopes (iot/)
├── evaluation/          # Phase 6 + M1 AI security evaluation harness and artifacts
├── web/                 # React console (Phase 7)
├── infra/
│   ├── aws/             # Hardened AWS Keycloak realm, RDS eu-west-1 CA bundle, ADOT Collector configs
│   ├── compose/         # Postgres roles, Keycloak realm, Mosquitto mTLS/ACL, ElasticMQ, Prometheus, Grafana, Tempo
│   └── terraform/       # Two-stack eu-west-1 IaC (persistent + disposable demo), tests, and scripts
├── docs/
└── docker-compose.yml
```
