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
    ANOMALY_CASE ||--o{ ANOMALY_CANDIDATE : "occurrences"
    BUILDING ||--o{ ANOMALY_CASE : has
    ANOMALY_CASE ||--o{ CASE_EVENT : history
    ANOMALY_CASE ||--o{ CASE_COMMENT : discussion
    ANOMALY_CASE ||--o{ VERIFICATION : "verified by"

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
        date valid_from
        date valid_to
        numeric day_rate_eur_kwh
        numeric night_rate_eur_kwh
        numeric emission_factor_kg_kwh
    }
    BUILDING_ASSIGNMENT {
        uuid building_id PK
        text user_subject PK "Keycloak sub"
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
        text source "SCHEDULED|UPLOAD"
        text format "HDF|GENERIC"
        text file_sha256 "unique"
        text s3_key
        text status "RECEIVED|COMPLETED|FAILED"
        int rows_accepted
        int rows_rejected
        int rows_revised
        jsonb rejections "first 100: line, reason"
    }
    METER_READING {
        uuid meter_id PK
        timestamptz interval_start PK
        int revision PK
        numeric kwh
        text quality "ACTUAL|ESTIMATED"
        uuid batch_id FK
    }
    WEATHER_STATION {
        text id PK "e.g. dublin-airport"
        text name
        numeric lat
        numeric lon
    }
    WEATHER_OBSERVATION {
        text station_id PK
        timestamptz observed_at PK
        numeric air_temp_c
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
        jsonb params
    }
    ANOMALY_CANDIDATE {
        uuid id PK
        uuid job_id FK
        uuid building_id FK
        text type
        timestamptz period_start
        timestamptz period_end
        numeric excess_kwh
        numeric est_cost_eur
        real score
        uuid case_id FK
    }
    ANOMALY_CASE {
        uuid id PK
        text reference "EN-2026-0001"
        uuid building_id FK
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
        uuid case_id FK
        text from_state
        text to_state
        text actor_subject
        jsonb details
        timestamptz at
    }
    CASE_COMMENT {
        uuid id PK
        uuid case_id FK
        text author_subject
        text body
        text attachment_s3_key
        timestamptz at
    }
    VERIFICATION {
        uuid id PK
        uuid case_id FK
        uuid job_id FK
        date baseline_from
        date baseline_to
        date reporting_from
        date reporting_to
        text status "SCHEDULED|RUNNING|COMPLETED|STALE"
        text outcome
        numeric avoided_kwh
        numeric ci_low_kwh
        numeric ci_high_kwh
        numeric annual_kwh
        numeric annual_eur
        numeric annual_kg_co2
        numeric cv_rmse
        numeric nmbe
        boolean low_confidence
        int extensions
    }
```

## Notes

- **Current readings** are exposed by a view `meter_reading_current` (highest revision per meter and
  interval). Analysis always reads the view; history is kept for traceability and staleness detection.
- **Volume:** 3 buildings × ~2 meters × 48 intervals × 365 days ≈ 105 k rows/year, which is trivial for
  PostgreSQL. No partitioning or time-series extension needed ([ADR-0006](adr/0006-revisioned-interval-data-in-postgresql.md)).
- `ANOMALY_CASE` has a **partial unique index** on `(building_id, type) WHERE state NOT IN ('CLOSED','DISMISSED')`.
  This enforces "one open case per building and type" (CASE-01) at the database level and closes the race
  between two concurrent analysis results.
- Also present but not shown: `organisation_non_working_day`, `audit_entry` (append-only, enforced by a
  trigger), `event_publication` (Spring Modulith outbox), `processed_message` (consumer idempotency),
  `shedlock`.
- **Personal data** is limited to staff identifiers (Keycloak subject; names resolved from Keycloak) and
  free-text comments. Interval data for a single-occupant room could reveal individual behaviour, which is
  one reason building-level access is restricted ([threat model T5](threat-model.md)).
