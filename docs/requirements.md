# Requirements

IDs are referenced from code, tests and ADRs. **MVP** = phases 0–5 of the [roadmap](roadmap.md), i.e. the
complete loop from import to verified fix.

## 1. Actors

| Actor | Auth | Can |
|---|---|---|
| Energy Manager | Keycloak user | Configure buildings, meters, tariffs, thresholds; see all buildings; dismiss/close cases; owns `DATA_QUALITY` cases |
| Facility Manager | Keycloak user | See **only assigned buildings**; acknowledge, investigate, resolve, dismiss cases; register planned activities |
| Viewer | Keycloak user | Read-only dashboards and reports (e.g. finance) |
| Admin | Keycloak user | Users and role assignment |
| Ingestion client | Keycloak client credentials | Upload meter files (machine-to-machine) |

## 2. Functional requirements

### 2.1 Buildings & configuration — `BLD`

| ID | Requirement | MVP |
|---|---|---|
| BLD-01 | CRUD for buildings: code, name, Eircode, floor area, lat/lon, weather station, operating hours. | ✅ |
| BLD-02 | CRUD for meters: MPRN (11 digits, format-validated), serial, building, interval length (30 min). | ✅ |
| BLD-03 | Tariff per building with effective dates: day/night rates in €/kWh, emission factor in kgCO₂/kWh (configurable default). | ✅ |
| BLD-04 | Assign facility managers to buildings. | ✅ |
| BLD-05 | Organisation non-working days (e.g. Christmas shutdown). They apply to SLAs **and** to every building's expected consumption ([ADR-0010](adr/0010-irish-working-day-calendar.md)). | ✅ |
| BLD-06 | Building planned activities (time range, note). They raise the expected consumption for those hours (occupied profile) and are excluded from training, but **don't change SLA working days**. | ✅ |

### 2.2 Ingestion — `ING`

| ID | Requirement | MVP |
|---|---|---|
| ING-01 | Daily scheduled scan (06:00 Europe/Dublin) of the S3 drop bucket; found files are enqueued as batches. | ✅ |
| ING-02 | Upload endpoint `POST /api/v1/imports` for Energy Manager and ingestion client; enqueues a batch. | ✅ |
| ING-03 | Formats: **ESB Networks HDF** (validated against a real de-identified sample before Phase 2 ends) and generic CSV (`mprn,interval_start,kwh,quality`). | ✅ |
| ING-04 | **Idempotent:** a resend of content already imported successfully returns the latest such batch (`200`) and applies nothing; only identical bytes with an *explicitly newer* `sourceAsOf` are a new import (republication). A `FAILED` file may be retried ([ADR-0020](adr/0020-reading-revision-semantics.md)). | ✅ |
| ING-05 | **Revisioned readings** with a deterministic effective-reading rule: `ACTUAL` beats `ESTIMATED`, then newer `source_as_of`, then higher `batch_seq`. An older estimate arriving after an actual never replaces it ([ADR-0006](adr/0006-revisioned-interval-data-in-postgresql.md)). | ✅ |
| ING-06 | All valid rows of a file commit in one transaction. Ignored rows (e.g. HDF export reads, [ADR-0019](adr/0019-hdf-parsing-rules.md)) don't count as rejected. ≤ 5 % rejected → `COMPLETED_WITH_REJECTIONS`; > 5 % → `FAILED`, nothing committed, file moved to `failed/`, alert. | ✅ |
| ING-07 | Each batch reports rows accepted, rejected (line + reason), revised, unchanged and `superseded_on_arrival`; the raw file is archived in S3. | ✅ |
| ING-08 | DST: the interval **end** is resolved to a unique UTC instant first, then 30 elapsed minutes are subtracted; ambiguous October wall times are rejected as `AMBIGUOUS_LOCAL_TIME` and don't count toward the 5 % threshold; the local day is taken from the start instant ([ADR-0019](adr/0019-hdf-parsing-rules.md)). | ✅ |
| ING-09 | Imports are processed one at a time per meter (single worker + per-meter advisory lock); the result is identical for any arrival order. | ✅ |
| ING-10 | A crashed import is re-processed automatically: worker leases expire after 10 minutes; failed attempts release the lease at once; after 3 failed attempts the batch is `FAILED` ([ADR-0020](adr/0020-reading-revision-semantics.md)). | ✅ |
| ING-11 | Hourly air temperature per station: Open-Meteo Historical Forecast API with a pinned model daily, replaced by Met Éireann station data when published (monthly); provenance (product, model, data version) stored per value; verifications re-run when weather in any window they used changes ([ADR-0018](adr/0018-weather-sources.md)). | ✅ |

### 2.3 Data quality — `DQ`

Data-quality checks run **in core-api's ingestion module**, per meter at 30-minute resolution, right after
each import ([ADR-0004](adr/0004-python-analytics-service.md)).

| ID | Requirement | MVP |
|---|---|---|
| DQ-01 | Per meter and day, flag: missing intervals (> 2 h total; not on the meter's first day or on days not yet over when the data was produced), flatline (same non-zero value ≥ 6 h), ≥ 3 consecutive days where most reads are estimated. Each finding is recorded once per meter, type and day. *Negative values* never reach storage: they're rejected per line in the import report and count toward the 5 % threshold. | ✅ |
| DQ-02 | Findings open **one `DATA_QUALITY` case per meter**, assigned to the Energy Manager. Several meters failing together give several cases, notified in one grouped email per building. | ✅ |
| DQ-03 | Per-hour quality columns (`intervals_expected`, `intervals_present`, `intervals_estimated`, `dq_flagged`) are included in every analytics extract. | ✅ |

### 2.4 Analysis & detection — `ANA`

| ID | Requirement | MVP |
|---|---|---|
| ANA-01 | After each completed import, core-api requests analysis for the affected buildings and dates. | ✅ |
| ANA-02 | TOWT baseline per building on complete, non-excluded hours, with a 95 % prediction interval ([analytics §2](analytics.md#2-baseline-model)). | ✅ |
| ANA-03 | Detector **`NON_WORKING_DAY_HIGH_USAGE`** ([analytics §3](analytics.md#3-detectors)). | ✅ |
| ANA-04 | Detector **`AFTER_HOURS_BASELOAD_CREEP`**: a case weighed by one week's impact; its verification is deferred, the case closed as unverified after an on-site check ([analytics §3](analytics.md#after_hours_baseload_creep-phase-6)). | ✅ |
| ANA-05 | Confirmed anomaly periods and planned activities are excluded from baseline training. | ✅ |
| ANA-06 | Results record model version, image digest, parameters, seed and extract SHA-256. | ✅ |
| ANA-07 | A lost or crashed job never leaves a case waiting: results are reused, completion is always sent, results are applied once per `job_id`, and a watchdog re-requests stuck jobs ([ADR-0005](adr/0005-transactional-outbox-and-sqs.md)). | ✅ |
| ANA-08 | Extract retention: detection 90 days; verification until case closure + 2 years. Within retention, recomputation is exact. | ✅ |

### 2.5 Cases — `CASE`

| ID | Requirement | MVP |
|---|---|---|
| CASE-01 | One open case per **subject and type**: the subject is the building for consumption anomalies and the **meter** for `DATA_QUALITY`. A new candidate for an existing open case is added as an occurrence. Enforced by a unique index ([ADR-0008](adr/0008-postgresql-flyway-jpa.md)). | ✅ |
| CASE-02 | Auto-assignment: consumption anomalies → the building's facility manager; `DATA_QUALITY` → Energy Manager. | ✅ |
| CASE-03 | Lifecycle per [case-lifecycle.md](case-lifecycle.md); illegal transitions return `409 Conflict`. | ✅ |
| CASE-04 | Severity from estimated excess cost per week (Low < €20, Medium < €75, High ≥ €75; configurable). | ✅ |
| CASE-05 | Working-day SLAs from the **organisation** working calendar. | ✅ |
| CASE-06 | Resolution requires a root-cause category, an action-taken description and a resolution time. | ✅ |
| CASE-07 | Dismissal requires a reason (`FALSE_POSITIVE`, `EXPECTED_ACTIVITY`, `DATA_ISSUE`). Dismissals are kept as evaluation labels. | ✅ |
| CASE-08 | Case detail API: actual vs expected series, occurrences, history, comments, verification results. | ✅ |

### 2.6 Verification — `VER`

| ID | Requirement | MVP |
|---|---|---|
| VER-01 | On resolution, schedule a reporting period: 14 days with ≥ 4 affected days. It runs when all its data has arrived. | ✅ |
| VER-02 | **Recovery check** against the normal-operation baseline → `RECOVERED`, `PARTIALLY_RECOVERED`, `NOT_RECOVERED`, `WORSENED` or `INSUFFICIENT_DATA` ([analytics §4.2](analytics.md#42-recovery-check)). | ✅ |
| VER-03 | **Savings estimate**, reported **separately** → `ESTIMATED` (with 90 % CI), `INDICATIVE` (point estimate, labelled with the number of fault days) or `NOT_ESTIMABLE` with its reason, including whenever the fault isn't recovered ([analytics §4.3](analytics.md#43-savings-estimate)). | ✅ |
| VER-04 | Case transitions depend on the recovery outcome only. | ✅ |
| VER-05 | Results include baseline quality (CV(RMSE), NMBE), `LOW_CONFIDENCE` if it fails ASHRAE G14, the estimated-read share, and a naive before/after comparison. | ✅ |
| VER-06 | If effective readings inside a completed verification change, it becomes `STALE` and is re-run. | ✅ |
| VER-07 | Verification report (PDF) per case. One per analysed, completed verification, made when it completes and kept in S3 with its SHA-256 ([ADR-0024](adr/0024-verification-reports.md)); downloadable from the case page. | ✅ |

### 2.7 Notifications & audit — `NOT`, `AUD`

| ID | Requirement | MVP |
|---|---|---|
| NOT-01 | Email on case assignment (grouped per building per import), SLA approaching or breached, verification result, import failure, job failure. | ✅ |
| AUD-01 | `case_event` and `audit_entry` are append-only (trigger), with the actor and timestamp. | ✅ |

### 2.8 Console — `UI` (Phase 7)

| ID | Requirement | Status |
|---|---|---|
| UI-01 | Portfolio overview: per-building consumption, open cases, recovered cases, savings (estimated vs indicative shown separately). Actual vs expected covers non-working days, the days detection judges. | ✅ |
| UI-02 | Building view: actual vs expected band, non-working days and planned activities shaded. By hour (managers) or by day (everyone, viewers only). | ✅ |
| UI-03 | Case view: before/after chart, recovery result, savings with its status label. The chart draws the verification's own days and baseline (`verification_day`). Read-only; the workflow's actions are in the API. | ✅ |

## 3. Non-functional requirements

| ID | Requirement |
|---|---|
| NFR-01 Security | OIDC for staff; role checks + building scoping on every query; ingestion client limited to upload. |
| NFR-02 Reliability | Outbox, idempotent consumers, DLQs, watchdog; the failure scenarios in ADR-0005 are covered by integration tests. |
| NFR-03 Correctness | Time, calendar and reading-precedence logic covered by table-driven and property-based tests. |
| NFR-04 Reproducibility | Exact recomputation within extract retention (ANA-08); best-effort afterwards, verified by extract hash. |
| NFR-05 Observability | JSON logs; metrics (import lag, job duration, stuck jobs, DLQ depth, open cases by SLA status); OpenTelemetry traces across both services. ✅ Phase 7d: [observability.md](observability.md), [ADR-0025](adr/0025-observability.md). |
| NFR-06 Quality | ≥ 80 % line coverage on domain code; Modulith verification in CI; Testcontainers integration tests. |
| NFR-07 API | REST, OpenAPI 3.1, RFC 9457 Problem Details, cursor pagination, optimistic locking with ETags. |
| NFR-08 Data residency | Production in AWS `eu-west-1`. |

## 4. Out of scope

- Real-time telemetry or streaming (deliberately batch, daily).
- Controlling building systems or automatic remediation.
- Gas, water and sub-meter analysis.
- Bill reconciliation; manual reading corrections in the UI.
- Multiple organisations.

## 5. Technical items to verify in Phase 1

Checked on 8–9 Nov 2026. Each item says what was found, what was decided, and what is still open.

| # | Item | Finding | Decision | Still open |
|---|---|---|---|---|
| 1 | **HDF format** | ESB Networks confirms 30-min files in **kW and kWh** variants, but documents no columns. A community sample shows `MPRN, Meter Serial Number, Read Value, Read Type, Read Date and End Time`; the timestamp is the interval **end** (`DD-MM-YYYY HH:MM`, no offset); rows aren't chronological; import and export rows are mixed. | [ADR-0019](adr/0019-hdf-parsing-rules.md): parse by header; start = end − 30 min; kW × 0.5; export rows ignored (not rejected); ambiguous October rows rejected. Historical kW samples confirmed (see [sample check](hdf-sample-check.md)). **Still needed:** a current-format de-identified HDF (ideally kW and kWh, covering 25 Oct 2026) before Phase 2 ends. |
| 2 | **Weather feed** | Met Éireann hourly CSVs for Dublin Airport (532), Cork Airport (3904) and Athenry (1875) are UTC and CC BY 4.0, but end at 1 Nov 2026 when checked on 9 Nov, so they're refreshed about monthly. Open-Meteo products differ: ERA5 lags ≈ 6 days; the Historical Forecast API is current; models disagree by up to 1.6 °C at the same hour. | [ADR-0018](adr/0018-weather-sources.md): Historical Forecast API with a pinned model, Met Éireann authoritative when published; re-run verifications when weather in any of their windows changes. | Pick the model by MAE against Met Éireann (Phase 2). |
| 3 | **Version set** | Spring Boot 4.1.2, Spring Modulith 2.1.2, Spring Cloud AWS 4.2.1, springdoc 3.2.0, Testcontainers 2.0.5, Keycloak 26.8.2 work together (17 tests). Modulith 2.x has **no SQS module**; LocalStack now **requires an auth token**. | Confirmed set in `services/core-api/README.md`; [ADR-0016](adr/0016-local-aws-emulation.md) (S3Mock + ElasticMQ), [ADR-0017](adr/0017-sqs-relay-with-spring-cloud-aws.md) (relay). | — |
| 4 | **Tariff and emission factor** | Eurostat: Irish non-household electricity ≈ €0.2552/kWh in H2 2025 (≈ €0.27 in H1 2026). EPA: generation intensity 226 gCO₂/kWh in 2024; SEAI's *consumption* factor (incl. losses) is higher, but its page blocks automated access. | Demo defaults stay **€0.25/kWh** and **0.25 kgCO₂/kWh**, labelled illustrative configuration. | Confirm SEAI's current electricity consumption factor manually (browser download). |
