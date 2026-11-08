# Architecture

## 1. Context

```mermaid
flowchart TB
    STAFF([Energy manager · Facility managers · Viewer]) -- console --> P
    P[Building Energy Ops]
    AMR[Meter data provider<br/><i>simulated: daily HDF files</i>] -- drops files --> P
    MET[Met Éireann open data] -- hourly temperature --> P
    P -- emails --> MAIL[Email<br/><i>Mailpit locally · SES in AWS</i>]
    P -- authenticates --> KC[Keycloak]
```

## 2. Containers

| Container | Tech | Responsibility |
|---|---|---|
| `core-api` | Java 25, Spring Boot 4, Spring Modulith | Configuration, ingestion, job orchestration, case workflow, SLAs, verification scheduling, REST API |
| `analytics` | Python 3.12, FastAPI, pandas, statsmodels | Baseline fitting, detectors, verification maths. Stateless: reads extracts from S3 and writes results back |
| `web` | React, TypeScript, Vite, a chart library | Console (Phase 7) |
| `simulator` | Python CLI (`tools/simulator`) | Generates three Irish offices' HDF files with injected faults; *replay* mode drops one day per tick for demos |
| PostgreSQL 17 | — | System of record (readings, cases, results, outbox) |
| Keycloak | — | OIDC for staff; client-credentials client for ingestion |
| SQS (LocalStack locally) | — | `analysis-requests`, `analysis-results`, each with a DLQ |
| S3 (LocalStack locally) | — | `meter-drop/` incoming files · `raw-archive/` imported files · `jobs/` extracts and results · `reports/` |

## 3. core-api modules

```mermaid
flowchart LR
    ingestion -. ReadingsImported .-> analysis
    ingestion -. ReadingsRevised .-> verification
    analysis -. AnomalyDetected .-> cases
    analysis -. DataQualityIssueFound .-> cases
    cases -. CaseResolved .-> verification
    verification -. VerificationCompleted .-> cases
    cases --> notification
    ingestion & analysis & verification --> buildings
    subgraph shared
        calendar
        time
    end
```

| Module | Owns | Publishes |
|---|---|---|
| `buildings` | Buildings, meters (MPRN), tariffs, assignments, non-working days, planned activities | `BuildingConfigChanged` |
| `ingestion` | Import batches, revisioned readings, weather observations, file parsing (HDF / generic) | `ReadingsImported`, `ReadingsRevised`, `ImportFailed` |
| `analysis` | Analysis jobs, S3 extracts, result handling, anomaly candidates | `AnomalyDetected`, `DataQualityIssueFound` |
| `cases` | Case aggregate, state machine, occurrences, SLAs, root causes, comments | `CaseOpened`, `CaseAssigned`, `CaseStateChanged`, `CaseResolved`, `CaseSlaApproaching`, `CaseSlaBreached` |
| `verification` | Reporting-period scheduling, verification jobs and results, staleness | `VerificationCompleted` |
| `notification` | Email templates and delivery | — |
| `audit` | Append-only configuration audit | — |
| `shared.calendar` | Irish public holidays, working-day arithmetic ([ADR-0010](adr/0010-irish-working-day-calendar.md)) | — |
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
    SCH->>ING: run daily import
    ING->>S3: list meter-drop/
    ING->>ING: parse HDF, validate, DST-convert
    ING->>DB: batch + readings (new revisions) + event_publication(ReadingsImported)
    ING->>S3: move file → raw-archive/
    DB-->>ANA: ReadingsImported (after commit)
    ANA->>S3: write extract (readings, weather, calendar, exclusions) as Parquet
    ANA->>Q: AnalysisRequested (via outbox)
    Q->>PY: consume
    PY->>S3: read extract → fit TOWT → run detectors → write results.json
    PY->>Q: AnalysisCompleted {job_id, s3 key, model_version}
    Q->>ANA: consume (idempotent on job_id)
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
    C-->>V: CaseResolved
    V->>V: schedule reporting period (14 d, ≥ 4 non-working days)
    Note over V: each ReadingsImported → is the period complete?
    V->>Q: VerificationRequested (extract in S3)
    Q->>PY: fit baseline-period model, predict reporting period, bootstrap CI
    PY->>Q: VerificationCompleted {outcome, avoided_kwh, ci, metrics}
    Q->>V: store result
    V-->>C: VerificationCompleted → VERIFIED or reopen
```

### 4.3 Late data revision

`ReadingsRevised` lists affected meters and dates. `verification` marks any completed verification that
overlaps those dates as `STALE` and re-queues it. If the outcome changes, the case is notified, and a
case that was `VERIFIED` but not yet `CLOSED` can be reopened.

## 5. API conventions

- `/api/v1/...`, OpenAPI 3.1 via springdoc; the analytics job schemas live as JSON Schema in `contracts/`
  and are validated by both services in CI.
- RFC 9457 Problem Details; cursor pagination; `ETag` / `If-Match` on case updates.
- `GET /api/v1/buildings/{code}/consumption?from&to&granularity=hour|day` returns actual, expected and
  band, ready for charting.

## 6. Deployment

**Local:** `docker compose up` starts core-api, analytics, postgres, keycloak (realm with demo users),
localstack (S3, SQS), mailpit, prometheus, grafana. `make demo` runs the simulator in replay mode, so
the demo scenario unfolds in a few minutes.

**AWS (`eu-west-1`, Phase 7):** ALB → ECS Fargate (core-api, analytics, keycloak) · RDS PostgreSQL ·
S3 · SQS · SES · CloudWatch. Terraform-managed; `apply` is run by the repository owner
([ADR-0011](adr/0011-aws-eu-west-1-terraform.md)).

## 7. Repository layout

```
building-energy-ops/
├── services/
│   ├── core-api/        # Maven, Spring Boot
│   └── analytics/       # uv, FastAPI
├── tools/simulator/     # synthetic HDF generator + replay
├── contracts/           # JSON Schemas for SQS messages and extracts
├── evaluation/          # Phase 6 notebooks and benchmark scripts
├── web/                 # React console (Phase 7)
├── infra/
│   ├── compose/         # Keycloak realm, LocalStack init
│   └── terraform/
├── docs/
└── docker-compose.yml
```
