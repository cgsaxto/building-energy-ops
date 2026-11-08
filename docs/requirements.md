# Requirements

IDs are referenced from code, tests and ADRs. **MVP** = phases 0–5 of the [roadmap](roadmap.md), i.e. the
complete loop from import to verified fix.

## 1. Actors

| Actor | Auth | Can |
|---|---|---|
| Energy Manager | Keycloak user | Configure buildings, meters, tariffs, thresholds; see all buildings; dismiss/close cases; accept verifications |
| Facility Manager | Keycloak user | See **only assigned buildings**; acknowledge, investigate, resolve, dismiss cases; register planned activities |
| Viewer | Keycloak user | Read-only dashboards and reports (e.g. finance) |
| Admin | Keycloak user | Users and role assignment |
| Ingestion client | Keycloak client credentials | Upload meter files (machine-to-machine) |

## 2. Functional requirements

### 2.1 Buildings & configuration — `BLD`

| ID | Requirement | MVP |
|---|---|---|
| BLD-01 | CRUD for buildings: code, name, address/Eircode, floor area, timezone (`Europe/Dublin`), weather station, operating hours. | ✅ |
| BLD-02 | CRUD for meters: MPRN (11 digits, validated format), meter serial, building, interval length (30 min). | ✅ |
| BLD-03 | Tariff per building with effective dates: day / night / peak rate in €/kWh, plus an emission factor in kgCO₂/kWh (default from SEAI's published factor, editable). | ✅ |
| BLD-04 | Assign facility managers to buildings. | ✅ |
| BLD-05 | Organisation-specific non-working days (e.g. Christmas shutdown) in addition to Irish public holidays. | ✅ |
| BLD-06 | Planned activities (building, time range, note), which are excluded from detection and baseline training. | Phase 4 |

### 2.2 Ingestion — `ING`

| ID | Requirement | MVP |
|---|---|---|
| ING-01 | A daily scheduled job (06:00 Europe/Dublin) imports new files from the S3 drop bucket. | ✅ |
| ING-02 | Manual upload endpoint `POST /api/v1/imports` (multipart CSV) for Energy Manager and ingestion client. | ✅ |
| ING-03 | Supported formats: **ESB Networks HDF** (30-min interval) and a generic CSV (`mprn,interval_start,kwh,quality`). | ✅ |
| ING-04 | Imports are **idempotent**: a file with an already-imported SHA-256 is acknowledged, not re-applied. | ✅ |
| ING-05 | Readings are **revisioned**: a changed value for the same meter and interval creates a new revision (e.g. estimated → actual) instead of overwriting. | ✅ |
| ING-06 | Each import batch reports rows accepted, rejected (with line number and reason), revised and unchanged. The raw file is archived in S3. | ✅ |
| ING-07 | Local times are converted to UTC correctly across DST changes, including the ambiguous hour in October. | ✅ |
| ING-08 | Daily import of hourly air temperature for each configured Met Éireann station. | ✅ |

### 2.3 Data quality — `DQ`

| ID | Requirement | MVP |
|---|---|---|
| DQ-01 | Per meter and day, flag: missing intervals (> 2 h total), flatline (same non-zero value ≥ 6 h), negative values, ≥ 3 consecutive days of estimated reads. | ✅ |
| DQ-02 | Data-quality findings open a `DATA_QUALITY` case assigned to the Energy Manager. | ✅ |

### 2.4 Analysis & detection — `ANA`

| ID | Requirement | MVP |
|---|---|---|
| ANA-01 | After each completed import, core-api requests analysis for the affected buildings and dates. | ✅ |
| ANA-02 | The analytics service fits a **time-of-week-and-temperature (TOWT)** baseline per building on recent normal data and returns expected values with a 95 % prediction interval. See [analytics §2](analytics.md#2-baseline-model). | ✅ |
| ANA-03 | Detector **`NON_WORKING_DAY_HIGH_USAGE`**: flags sustained excess consumption on weekends, public holidays and configured non-working days. See [analytics §3](analytics.md#3-detectors). | ✅ |
| ANA-04 | Detector **`AFTER_HOURS_BASELOAD_CREEP`**: flags night-time baseload rising over ≥ 3 weeks. | Phase 6 |
| ANA-05 | Periods covered by confirmed anomaly cases or planned activities are excluded from baseline training. | ✅ |
| ANA-06 | Each result records the model version and parameters used, so it can be reproduced. | ✅ |

### 2.5 Cases — `CASE`

| ID | Requirement | MVP |
|---|---|---|
| CASE-01 | An anomaly candidate opens a case, **unless an open case already exists for the same building and anomaly type**; in that case it's added to that case as a new occurrence. | ✅ |
| CASE-02 | New cases are auto-assigned to the building's facility manager (`DATA_QUALITY` → Energy Manager). | ✅ |
| CASE-03 | Lifecycle per [case-lifecycle.md](case-lifecycle.md); illegal transitions return `409 Conflict`. | ✅ |
| CASE-04 | Severity is derived from estimated excess cost per week (Low < €20, Medium < €75, High ≥ €75; configurable). | ✅ |
| CASE-05 | Working-day SLAs: acknowledge and resolve due dates by severity, using the Irish working-day calendar. | ✅ |
| CASE-06 | Resolution requires a root-cause category, an action-taken description and a resolution time. | ✅ |
| CASE-07 | Dismissal requires a reason: `FALSE_POSITIVE`, `EXPECTED_ACTIVITY`, `DATA_ISSUE`. Dismissed periods are kept as labels for evaluation. | ✅ |
| CASE-08 | Case detail shows an actual-vs-expected chart, occurrences, history, comments and verification results. | ✅ (API) |

### 2.6 Verification — `VER`

| ID | Requirement | MVP |
|---|---|---|
| VER-01 | When a case is resolved, a reporting period is scheduled: default 14 days, containing at least 4 non-working days. | ✅ |
| VER-02 | When all reporting-period data has arrived, verification runs automatically. It estimates avoided energy using an adjusted baseline, with a 90 % confidence interval. See [analytics §4](analytics.md#4-verification-measurement--verification). | ✅ |
| VER-03 | Outcomes: `IMPROVED`, `PARTIALLY_IMPROVED`, `NO_CHANGE`, `WORSENED`, `INSUFFICIENT_DATA`. These drive the case transitions in [case-lifecycle.md](case-lifecycle.md). | ✅ |
| VER-04 | Results report avoided kWh, annualised kWh, € and kgCO₂, plus baseline model quality (CV(RMSE), NMBE). Below ASHRAE Guideline 14 thresholds, the result is flagged `LOW_CONFIDENCE`. | ✅ |
| VER-05 | If readings inside a completed verification are later revised, the verification becomes `STALE` and is re-run. | ✅ |
| VER-06 | A verification report (PDF) per case, stored in S3 and downloadable. | Phase 7 |

### 2.7 Notifications & audit — `NOT`, `AUD`

| ID | Requirement | MVP |
|---|---|---|
| NOT-01 | Email on case assignment, SLA approaching (1 working day before) or breached, verification result, and import failure. | ✅ |
| AUD-01 | Case history (`case_event`) and configuration changes (`audit_entry`) are append-only and record the actor and timestamp. | ✅ |

### 2.8 Console — `UI` (Phase 7)

| ID | Requirement |
|---|---|
| UI-01 | Portfolio overview: per-building consumption, open cases, verified savings to date. |
| UI-02 | Building view: actual vs expected band, non-working days shaded. |
| UI-03 | Case view: before/after comparison chart and verification summary. |

## 3. Non-functional requirements

| ID | Requirement |
|---|---|
| NFR-01 Security | OIDC for all staff endpoints; role checks plus building scoping on every query; ingestion client limited to the upload scope. |
| NFR-02 Reliability | No lost jobs between DB commit and queue publish (outbox); idempotent consumers; DLQs. |
| NFR-03 Correctness | Time handling and working-day logic covered by table-driven and property-based tests. |
| NFR-04 Reproducibility | Every analysis and verification is reproducible from stored inputs (S3 extract), model version and parameters. |
| NFR-05 Observability | JSON logs, Micrometer/Prometheus metrics (import lag, job duration, open cases by SLA status), OpenTelemetry traces across both services. |
| NFR-06 Quality | ≥ 80 % line coverage on domain code; Modulith boundary verification in CI; Testcontainers integration tests. |
| NFR-07 API | REST, OpenAPI 3.1, RFC 9457 Problem Details, cursor pagination, optimistic locking with ETags on cases. |
| NFR-08 Data residency | Production in AWS `eu-west-1`. |

## 4. Out of scope

- Real-time telemetry or streaming (deliberately batch, daily).
- Controlling building systems or automatic remediation.
- Gas, water and sub-meter analysis (the data model allows adding meter types later).
- Bill reconciliation with suppliers.
- Multiple organisations (single organisation; multi-tenancy noted as a future extension).

## 5. Technical items to verify in Phase 1

These are not open design questions. Each has a default and a fallback.

1. **HDF format details:** exact columns, units (kW vs kWh per interval) and how the duplicated October
   hour is represented. *Default:* treat `Active Import Interval (kW)` as average demand, so kWh = kW × 0.5.
   Validate against a real sample file.
2. **Weather feed:** Met Éireann's historical hourly files and their update cadence. *Fallback:*
   Open-Meteo historical API, behind a `WeatherSource` port.
3. **Illustrative tariffs and emission factor:** use realistic 2026 Irish SME values, labelled as configuration.
