# ADR-0006: Revisioned interval data in plain PostgreSQL

**Status:** Accepted · **Date:** 2026-11-08

## Context
- Volume is small: ≈ 100 k readings/year.
- Meter data **changes after the fact**: estimated reads are replaced by actual reads, files are re-issued
  with corrections, and old files get re-sent. A verification computed on superseded data may no longer hold.
- Arrival order isn't trustworthy. An actual read can arrive *before* an older estimated one (for
  instance, someone re-uploads an old file), and two imports can touch the same interval at the same time.
- Every number in a verification must be traceable to the readings and files it used.

## Decision

### Storage
- `meter_reading(meter_id, interval_start, revision, kwh, quality, batch_id, batch_seq, source_as_of)`,
  primary key `(meter_id, interval_start, revision)`. **Rows are never updated or deleted.**
- Each `import_batch` gets:
  - `batch_seq`: a monotonically increasing number from a database sequence, assigned when the batch is created;
  - `source_as_of`: when the *source* produced the data (an extraction timestamp from the file or its
    metadata, if present), otherwise the time the batch was received.

  Both are copied onto reading rows so the effective-reading query can use an index.
- A value or quality that differs from every stored row for that interval is inserted as a new revision.
  An identical one is counted as `unchanged`.

### Which reading is effective
The effective reading for `(meter, interval)` is the row with the highest
**(quality rank, `source_as_of`, `batch_seq`)**, where `ACTUAL` (2) outranks `ESTIMATED` (1):

| Situation | Effective |
|---|---|
| Estimated, then actual arrives | Actual |
| **Actual, then an older estimated arrives** | **Actual stays.** The estimate is stored for lineage and counted as `superseded_on_arrival` in the import report |
| Two actuals with different values | The one with the newer `source_as_of` (a correction), regardless of arrival order |
| Same file sent again | Not re-applied (SHA-256 idempotency, ADR-0009) |

`meter_reading_current` implements this with
`DISTINCT ON (meter_id, interval_start) ORDER BY meter_id, interval_start, quality_rank DESC, source_as_of DESC, batch_seq DESC`.
Revision numbers just record arrival order.

### Concurrency
- A single import worker processes batches in `batch_seq` order. Both the scheduler and the upload endpoint
  only *enqueue* batches.
- As a safety net, for example if two instances run, each import transaction takes
  `pg_advisory_xact_lock` per meter in the file, in ascending meter-ID order (no deadlocks). Revision
  numbers are assigned under that lock, so primary-key conflicts can't happen.
- Because the effective reading depends on data attributes, not on commit order, the result is
  **deterministic for any arrival or commit order**.

### Change propagation
`ReadingsRevised` is emitted only when the **effective** value or quality of an interval changes. Overlapping
verifications are then marked `STALE` and re-run.

### Testing
A property-based test checks that, for any permutation of a set of batches, the effective readings are
identical.

### Out of scope
Manual corrections in the UI. They could be added as a `CORRECTED` quality with the highest rank.

## Consequences
- Full lineage, safe re-imports and deterministic results, all testable.
- Queries must always go through the view, and the ordering rule must be understood. It's documented here
  and enforced by tests.

## Alternatives considered
- **Last write wins / upsert:** loses history and lets an old estimate overwrite an actual read.
- **Highest revision wins:** same flaw; arrival order isn't trustworthy.
- **TimescaleDB:** unnecessary at this volume; noted as a scaling path.
- **Full bitemporal model:** more general than needed.
