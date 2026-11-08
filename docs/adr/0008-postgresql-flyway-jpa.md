# ADR-0008: PostgreSQL, Flyway and JPA

**Status:** Accepted · **Date:** 2026-11-08

## Context
The author's other project uses raw SQL via asyncpg. This one shows the other mainstream approach in Java
codebases: an ORM for aggregates plus versioned migrations, with SQL where it's clearer. Some invariants are
too important to leave to application code alone, notably "don't open duplicate cases".

## Decision

### Tooling
- **PostgreSQL 17**; **Flyway** migrations in plain SQL; the app uses a least-privilege role, and Flyway
  uses the owner role.
- **Spring Data JPA / Hibernate** for behaviour-rich aggregates (`AnomalyCase`, `Building`, `ImportBatch`).
- **`JdbcClient` + SQL** for bulk inserts of readings, the effective-reading view, chart aggregations and
  extracts.
- UUIDv7 keys; `version` column for optimistic locking; Testcontainers with the real PostgreSQL 17 image.

### Case subject and the uniqueness rule
Cases have different *subjects*:

| Case type | Subject | Verified per |
|---|---|---|
| `NON_WORKING_DAY_HIGH_USAGE`, `AFTER_HOURS_BASELOAD_CREEP` | Building | Building |
| `DATA_QUALITY` | **Meter** | Meter |

- **Decision: one `DATA_QUALITY` case per meter.** If two meters in a building fail at once, there are
  **two cases**. Each has its own verification (7 clean days for *that* meter), and they can be closed
  independently.
- `anomaly_case.meter_id` is `NULL` for building-level types and required for `DATA_QUALITY`:
  `CHECK ((type = 'DATA_QUALITY') = (meter_id IS NOT NULL))`.
- One open case per subject and type, enforced by the database:

  ```sql
  CREATE UNIQUE INDEX one_open_case_per_subject
    ON anomaly_case (building_id, type, meter_id) NULLS NOT DISTINCT
    WHERE state NOT IN ('CLOSED', 'DISMISSED');
  ```

  `NULLS NOT DISTINCT` (PostgreSQL 15+) makes building-level cases, where `meter_id` is NULL, collide as
  intended. Concurrent analysis results can't create duplicates; the loser adds an occurrence instead.
- To limit noise, notifications are **grouped per building per import**: one email can list both meters'
  cases, and the case list groups by building.

### Other database-level guarantees
- Triggers make `case_event` and `audit_entry` append-only.
- `CHECK` constraints on enums and `kwh >= 0`.
- A partial unique index on successful import SHA-256 values (ADR-0009).

## Consequences
- The ORM and SQL are each used where they fit.
- One subject per case keeps one state machine with no per-meter sub-states.
- More cases during a building-wide outage, mitigated by grouped notifications.

## Alternatives considered
- **One `DATA_QUALITY` case listing several meters:** needs per-meter progress *inside* a case (a second
  state machine) and makes "verified" ambiguous when one meter recovers and the other doesn't.
- **Row-level security for building scoping:** with one organisation and three buildings, a required
  `BuildingScope` parameter (ADR-0007) is simpler. RLS would be the choice for multi-organisation SaaS.
- **jOOQ:** excellent type-safe SQL. JPA chosen to show the more common ORM approach.
- **Liquibase:** equivalent; plain-SQL Flyway migrations are easier to review.
