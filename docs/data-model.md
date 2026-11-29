# Data Model

Primary keys are UUIDv7 unless noted. All timestamps are `timestamptz` stored in UTC. Local-date
columns (`*_on`) are in `Europe/Dublin`.

```mermaid
erDiagram
    BUILDING ||--o{ METER : has
    BUILDING ||--o{ TARIFF : "priced by"
    BUILDING }o--|| WEATHER_STATION : "uses"
    BUILDING ||--o{ BUILDING_ASSIGNMENT : "managed by"
    BUILDING ||--o{ PLANNED_ACTIVITY : has
    METER ||--o{ METER_READING : records
    IMPORT_BATCH ||--o{ METER_READING : "loaded"
    WEATHER_STATION ||--o{ WEATHER_OBSERVATION : records
    BUILDING ||--o{ ANALYSIS_JOB : analysed
    ANALYSIS_JOB ||--o{ ANOMALY_CANDIDATE : finds
    ANOMALY_CASE ||--o{ CASE_OCCURRENCE : "occurrences"
    CASE_OCCURRENCE }o--|| ANOMALY_CANDIDATE : "from (or a data-quality finding)"
    BUILDING ||--o{ ANOMALY_CASE : has
    ANOMALY_CASE ||--o{ CASE_EVENT : history
    ANOMALY_CASE ||--o{ CASE_COMMENT : discussion
    ANOMALY_CASE ||--o{ VERIFICATION : "verified by"
    VERIFICATION ||--o{ VERIFICATION_DAY : "judged"
    VERIFICATION ||--o| VERIFICATION_REPORT : "reported in"

    BUILDING {
        uuid id PK
        text code "DUB-01"
        text name
        text eircode
        numeric floor_area_m2
        text station_id FK
        jsonb operating_hours
    }
    METER {
        uuid id PK
        uuid building_id FK
        text mprn "11 digits, unique"
        text serial_number
        int interval_minutes "30"
    }
    TARIFF {
        uuid id PK
        uuid building_id FK
        date valid_from "periods [from, to), no gaps or overlaps"
        date valid_to "NULL: open-ended"
        numeric day_rate_eur_kwh
        numeric night_rate_eur_kwh
        numeric emission_factor_kg_kwh
    }
    BUILDING_ASSIGNMENT {
        uuid building_id PK
        text subject PK "Keycloak sub, FK staff_member"
    }
    PLANNED_ACTIVITY {
        uuid id PK
        uuid building_id FK
        timestamptz starts_at
        timestamptz ends_at
        text note
    }
    IMPORT_BATCH {
        uuid id PK
        bigint batch_seq "sequence, unique"
        text source "SCHEDULED|UPLOAD"
        text format "HDF|GENERIC"
        text file_sha256 "unique with source_as_of among successful"
        boolean source_as_of_explicit
        timestamptz source_as_of
        text s3_key
        text status "RECEIVED|COMPLETED|COMPLETED_WITH_REJECTIONS|FAILED|DUPLICATE"
        int attempts
        timestamptz claimed_until "worker lease"
        uuid duplicate_of FK
        int rows_accepted
        int rows_rejected
        int rows_revised
        int rows_unchanged
        int rows_confirmed
        int rows_superseded_on_arrival
        jsonb rejections "line, reason"
    }
    METER_READING {
        uuid meter_id PK
        timestamptz interval_start PK
        int revision PK
        numeric kwh
        text quality "ACTUAL|ESTIMATED"
        smallint quality_rank "2|1"
        timestamptz source_as_of "copied from batch"
        bigint batch_seq "copied from batch"
        uuid batch_id FK
    }
    WEATHER_STATION {
        text id PK "e.g. dublin-airport (Met Éireann 532)"
        text name
        numeric lat
        numeric lon
    }
    WEATHER_OBSERVATION {
        text station_id PK
        timestamptz observed_at PK
        text source PK "MET_EIREANN|OPEN_METEO"
        numeric air_temp_c
        text product "hly3904.csv | historical-forecast-api"
        text model "e.g. ukmo_seamless"
        text data_version "Last-Modified+SHA-256 | generationtime+params"
        timestamptz retrieved_at
    }
    ANALYSIS_JOB {
        uuid id PK
        text kind "DETECTION|VERIFICATION"
        uuid building_id FK
        date period_from
        date period_to
        text status "QUEUED|RUNNING|COMPLETED|FAILED"
        text extract_s3_key
        text result_s3_key
        text model_version
        text image_digest
        jsonb params
        bigint seed
        text extract_sha256
        date extract_expires_on
        int attempts
    }
    ANOMALY_CANDIDATE {
        uuid id PK
        uuid job_id FK
        uuid building_id FK
        uuid meter_id "DATA_QUALITY only"
        text type
        timestamptz period_start
        timestamptz period_end
        numeric excess_kwh
        numeric est_cost_eur
        real score
        text label "FALSE_POSITIVE|EXPECTED_ACTIVITY|DATA_ISSUE, from a dismissal"
    }
    CASE_OCCURRENCE {
        uuid id PK
        uuid case_id FK
        text source "ANOMALY_CANDIDATE|DATA_QUALITY_FINDING"
        uuid source_id "unique with source"
        date first_day
        date last_day
        numeric excess_kwh
        numeric est_cost_eur
        text finding_type
    }
    ANOMALY_CASE {
        uuid id PK
        text reference "EN-2026-0001"
        uuid building_id FK
        uuid meter_id "required iff DATA_QUALITY"
        text type
        text state
        text severity
        text assignee_subject
        timestamptz opened_at
        date ack_due_on
        date resolve_due_on
        text root_cause
        text action_taken
        timestamptz resolved_at
        text dismiss_reason
        int reopen_count
        bigint version
    }
    CASE_EVENT {
        uuid id PK
        bigint seq "history order"
        uuid case_id FK
        text from_state
        text to_state
        text actor_subject
        jsonb details
        timestamptz at
    }
    CASE_COMMENT {
        uuid id PK
        bigint seq "order"
        uuid case_id FK
        text author_subject FK
        text body "append-only"
        timestamptz at
    }
    VERIFICATION {
        uuid id PK
        uuid case_id FK
        text case_reference
        date first_affected_day
        timestamptz resolved_at
        bigint seed "bootstrap, reproducible"
        uuid job_id FK "analysis_job of kind VERIFICATION"
        date baseline_from
        date baseline_to
        date reporting_from
        date reporting_to
        text status "SCHEDULED|RUNNING|COMPLETED|STALE"
        text recovery_outcome "RECOVERED|PARTIALLY_RECOVERED|NOT_RECOVERED|WORSENED|INSUFFICIENT_DATA"
        numeric fault_excess_kwh_per_day
        numeric reporting_excess_kwh_per_day
        numeric band_share
        text savings_status "ESTIMATED|INDICATIVE|NOT_ESTIMABLE"
        text savings_reason "why NOT_ESTIMABLE, e.g. FAULT_NOT_RECOVERED"
        int fault_days_used
        numeric avoided_kwh
        numeric ci_low_kwh "ESTIMATED only"
        numeric ci_high_kwh "ESTIMATED only"
        numeric avoided_eur "per day at that day's tariff"
        numeric avoided_kg_co2
        int affected_days_per_year
        numeric annual_kwh
        numeric annual_eur
        numeric annual_kg_co2
        numeric estimated_read_share
        numeric cv_rmse
        numeric nmbe
        boolean low_confidence
        int extensions
    }
    VERIFICATION_DAY {
        uuid verification_id PK
        date day PK
        text period "FAULT|REPORTING"
        boolean complete
        numeric actual_kwh
        numeric expected_kwh "the normal baseline the verification used"
        numeric excess_kwh
        numeric avoided_kwh "reporting days with a savings estimate"
    }
    VERIFICATION_REPORT {
        uuid verification_id PK
        uuid case_id FK
        text object_key "S3 reports/{reference}/{verification}/{sha256}.pdf"
        text sha256 "of the stored PDF, checked on download"
        int size_bytes
        timestamptz generated_at
    }
```

## Notes

- **Effective readings** are exposed by the view `meter_reading_current`: per meter and interval, the row
  with the highest `(quality_rank, source_as_of, batch_seq)`, *not* the highest revision
  ([ADR-0006](adr/0006-revisioned-interval-data-in-postgresql.md)). Analysis always reads the view.
- **Volume:** 3 buildings × ~2 meters × 48 intervals × 365 days ≈ 105 k rows/year, which is trivial for
  PostgreSQL. No partitioning or time-series extension needed ([ADR-0006](adr/0006-revisioned-interval-data-in-postgresql.md)).
- `ANOMALY_CASE` has a **partial unique index** on `(building_id, type, meter_id) NULLS NOT DISTINCT WHERE
  state NOT IN ('CLOSED','DISMISSED')` plus `CHECK ((type = 'DATA_QUALITY') = (meter_id IS NOT NULL))`.
  This gives one open case per building for consumption anomalies, and one per **meter** for data quality
  (CASE-01, [ADR-0008](adr/0008-postgresql-flyway-jpa.md)).
- `IMPORT_BATCH (file_sha256, source_as_of)` is unique only where `status IN ('COMPLETED','COMPLETED_WITH_REJECTIONS')`, so a republication as a newer version is possible and
  a failed file can be retried ([ADR-0009](adr/0009-idempotent-daily-batch-ingestion.md)).
- `ANALYSIS_JOB` holds, per detection job, the building, training and evaluation windows, parameters, the S3 keys
  and SHA-256 of its manifest and extract, row count, status and the import batch that triggered it (V008).
- `DATA_QUALITY_FINDING` (not drawn): meter, type (`MISSING_INTERVALS`, `FLATLINE`, `ESTIMATED_STREAK`), local day, JSON detail, first batch; unique per meter, type and day.
- Also present but not shown: `organisation_non_working_day`, `audit_entry` (configuration changes: actor, action,
  building, details; append-only by privilege and trigger), `case_sla_notice` (SLA notices already announced),
  `notification` (outgoing emails and their delivery state), `event_publication` (Spring Modulith outbox), `applied_job_result` (one row per applied
  `job_id`, [ADR-0005](adr/0005-transactional-outbox-and-sqs.md)), `staff_member` (subject, username, name, email, realm roles, and the `iat` of the token it was last
  refreshed from, so older tokens can't overwrite it; [ADR-0022](adr/0022-staff-directory-from-tokens.md)),
  `expected_consumption` (per building-hour:
  expected kWh and 95 % band from the newest applied job, which wins by its time-ordered UUIDv7 id; V010),
  `shedlock`.
- **Personal data** is limited to staff identifiers (Keycloak subject; names resolved from Keycloak) and
  free-text comments. Interval data for a single-occupant room could reveal individual behaviour, which is
  one reason building-level access is restricted ([threat model T5](threat-model.md)).
