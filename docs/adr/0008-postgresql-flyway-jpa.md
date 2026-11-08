# ADR-0008: PostgreSQL, Flyway and JPA

**Status:** Proposed · **Date:** 2026-11-08

## Context
The author's other project uses raw SQL via asyncpg. This one deliberately shows the other mainstream
approach used in Java shops: an ORM for aggregates plus versioned migrations, while still dropping to SQL
where it's clearer.

## Decision
- **PostgreSQL 17**; schema managed by **Flyway** (`V001__…sql`, plain SQL); the app runs with a
  least-privilege role and Flyway with the owner role.
- **Spring Data JPA / Hibernate** for aggregates with behaviour (`AnomalyCase`, `Building`, `ImportBatch`).
- **`JdbcClient` + SQL** for bulk paths and read models: batch inserts of readings, the
  `meter_reading_current` view, consumption aggregation for charts and extracts.
- Database-level guarantees where they matter:
  - partial unique index for "one open case per building and type" (CASE-01);
  - triggers that make `case_event` and `audit_entry` append-only;
  - `CHECK` constraints on enums and non-negative kWh.
- UUIDv7 keys; `version` column for optimistic locking.
- **Testcontainers** with the real PostgreSQL 17 image for every repository and migration test.

## Consequences
- The project shows both ORM and SQL fluency, and when to use which.
- Hibernate pitfalls (N+1, lazy loading) need care. Read models avoid them by using SQL.

## Alternatives considered
- **Row-level security for building scoping:** considered. With a single organisation and a few
  buildings, RLS adds per-transaction session setup and policy maintenance for little gain over a
  required `BuildingScope` parameter. It would be the right choice for multi-organisation SaaS
  (noted as a future extension).
- **jOOQ:** excellent, but JPA appears in far more job ads.
- **Liquibase:** equivalent; Flyway's plain-SQL migrations are easier to review.
