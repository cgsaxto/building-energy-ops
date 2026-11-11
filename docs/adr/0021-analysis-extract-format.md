# ADR-0021: Analysis extracts as gzipped CSV with a JSON manifest, checked against shared contracts

**Status:** Accepted (2026-11-11, after the three acceptance conditions were met) · **Date:** 2026-11-11 · **Amends:** ADR-0004 (extract file format)

## Context
ADR-0004 specified Parquet for the extract core-api writes for the analytics service. Before writing it in
Phase 3, the cost was checked:

- The Java writer this project evaluated, `parquet-hadoop`, would add the cost of Hadoop dependencies
  (`hadoop-common` and its transitive libraries) for a single writer. Other Parquet writers weren't
  evaluated; this ADR doesn't claim Parquet can't be written from Java without Hadoop.
- The data is small and read whole. A detection job covers one building, the 8-week training window plus the
  evaluation days: about 1,400 hourly rows, a few tens of kB as CSV. The analytics service always reads the
  entire file, so columnar compression and predicate pushdown bring nothing at this size.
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

### Conditions for acceptance (Phase 3b): met
The ADR stayed *Proposed* until all three held:
1. **Python rejects values that violate the type contract**, not just wrong headers: each column type
   (timestamp, date, integer, decimal, boolean, enum, nullability, bounds) is parsed strictly and violations
   raise a contract error, with a test per type.
2. **The manifest's row count is checked** against the rows actually in the extract.
3. **The cross-language contract is verified with real Java output**: extracts and manifests written by
   core-api's production code are validated by the Python reader in CI, not only test fixtures.

| Condition | Evidence |
|---|---|
| 1. Strict types | `services/analytics/tests/test_extract_contract.py`: one rejection test per type, bound and nullability, each naming column and line; field counts checked per row (pandas silently shifted columns when every row had an extra field) |
| 2. Row count | `extract.read(expected_rows=…)` used by detection and the validator; tested |
| 3. Real Java output | `contracts/analysis/samples/java-detection/` is written by `AnalysisJobService.prepare` + `ExtractBuilder`; `ContractSampleIT` (Java) fails if output drifts from it (verified by tampering one value); `test_contract_samples.py` and `analytics-validate` (Python) read it. Includes the 25 Oct clock change, a flatline and missing temperatures. Java also validates its manifests against the schema with `format` assertions enabled |

## Consequences
- No Hadoop on the Java side; extracts can be opened with any text tool when debugging a result.
- Type safety comes from the column contract instead of the file format, so both sides must actually validate.
- If extracts ever grow (Phase 6 benchmark: 50 buildings × 1 year is still only ~440 k rows, but per job it
  stays small), Parquet can be reconsidered with a schema-version bump.

## Alternatives considered
- **Parquet (ADR-0004):** not chosen because of the evaluated writer's dependency cost and because whole-file
  reads at this size gain nothing from a columnar format; not for any shortcoming of Parquet itself.
- **Arrow IPC:** lighter in Java than Parquet, but still a binary format that needs a library to inspect.
- **JSON Lines:** self-describing but about three times larger and slower to load into pandas; CSV with a
  column contract is enough.
