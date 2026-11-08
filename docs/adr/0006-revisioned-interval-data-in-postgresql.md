# ADR-0006: Revisioned interval data in plain PostgreSQL

**Status:** Proposed · **Date:** 2026-11-08

## Context
- Volume is small: 3 buildings, a few meters, 48 intervals/day, ≈ 100 k rows/year.
- Meter data **changes after the fact**. Network operators publish *estimated* reads and later replace
  them with *actual* reads, and files can be re-issued. A verification computed on estimates may no
  longer hold.
- The verified savings must be traceable to the exact readings used.

## Decision
- One table `meter_reading(meter_id, interval_start, revision, kwh, quality, batch_id)` with primary key
  `(meter_id, interval_start, revision)`. **Readings are never updated or deleted.**
- An import that brings a *different* value or quality for an existing interval inserts `revision + 1`.
  An identical value is counted as `unchanged` and not inserted.
- A view `meter_reading_current` (`DISTINCT ON` the highest revision) is the only read path for analysis.
- `ReadingsRevised` events (meter, date range) let `verification` mark overlapping results `STALE`.
- `interval_start` is stored in UTC; the local day is derived with `shared.time` (ADR-0010).
- **No partitioning and no TimescaleDB.** A B-tree on the primary key is enough at this volume. Revisit at
  > 50 M rows.

## Consequences
- Full lineage: every number in a verification can be traced to a batch and a file in `raw-archive/`.
- The "late correction" scenario becomes testable.
- Slightly more complex queries (always go through the view).

## Alternatives considered
- **Upsert / overwrite:** simpler, but loses history and makes stale verifications invisible.
- **TimescaleDB hypertables:** great at scale, but an extra extension for no gain here. Mentioned as a
  scaling path.
- **Bitemporal tables (valid time + transaction time):** more general, but more than this domain needs.
