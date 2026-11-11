# ADR-0021: Analysis extracts as gzipped CSV with a JSON manifest, checked against shared contracts

**Status:** Proposed · **Date:** 2026-11-11 · **Amends:** ADR-0004 (extract file format)

## Context
ADR-0004 specified Parquet for the extract core-api writes for the analytics service. Before writing it in
Phase 3, the cost was checked:

- Writing Parquet from Java means `parquet-hadoop`, which still needs `hadoop-common` and its transitive
  dependencies, even when writing to a local file. That's tens of megabytes of code, and a steady source of
  dependency-scanner noise, added for a single writer.
- The data is tiny. A detection job covers one building, the 8-week training window plus the evaluation days:
  about 1,400 hourly rows, a few tens of kB as CSV. Columnar compression and predicate pushdown don't
  matter at this size.
- The properties ADR-0004 actually relies on are a fixed schema, immutability, a content hash for
  reproducibility, and language-neutral reading. CSV with a schema checked on both sides provides all of them.

## Decision
- A job's input is two objects under `s3://…/jobs/{job_id}/`:
  - `extract.csv.gz`: UTF-8 CSV with header, gzip-compressed, one row per building-hour, with the columns
    and types listed in [`contracts/analysis/extract-columns.json`](../../contracts/analysis/extract-columns.json);
  - `manifest.json`: job ID, kind, building, periods, parameters, schema version and the extract's
    SHA-256, validated by [`contracts/analysis/manifest.schema.json`](../../contracts/analysis/manifest.schema.json).
- The analytics service writes `results.json` next to them, validated by
  [`contracts/analysis/result.schema.json`](../../contracts/analysis/result.schema.json).
- **Both sides validate** against the same files in `contracts/`: Python in its tests and at runtime; Java in
  its tests (Phase 3b). A CI change to `contracts/` runs both test suites.
- Timestamps are ISO-8601 UTC (`Z`), local dates are ISO dates, booleans are `true`/`false`, numbers use `.`.
- `schema_version` starts at 1. An incompatible change bumps it, and the analytics service rejects versions
  it doesn't know.

## Consequences
- No Hadoop on the Java side; extracts can be opened with any text tool when debugging a result.
- Type safety comes from the column contract instead of the file format, so both sides must actually validate.
- If extracts ever grow (Phase 6 benchmark: 50 buildings × 1 year is still only ~440 k rows, but per job it
  stays small), Parquet can be reconsidered with a schema-version bump.

## Alternatives considered
- **Parquet (ADR-0004):** rejected for the dependency cost above, not for any technical shortcoming.
- **Arrow IPC:** lighter in Java than Parquet, but still a binary format that needs a library to inspect.
- **JSON Lines:** self-describing but about three times larger and slower to load into pandas; CSV with a
  column contract is enough.
