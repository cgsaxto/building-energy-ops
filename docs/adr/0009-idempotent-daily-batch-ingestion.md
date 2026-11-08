# ADR-0009: Idempotent daily batch ingestion of HDF files

**Status:** Accepted · **Date:** 2026-11-08

## Context
Irish smart-meter interval data is typically obtained as files, such as the ESB Networks **Harmonised
Downloadable File (HDF)** with 30-minute reads per MPRN. Files get re-sent, overlap, arrive late, contain
bad rows, and use local timestamps that are ambiguous during the October clock change. The exact columns,
units and DST representation must not be guessed.

## Decision

### Format validation gate
- Before the HDF parser is considered final (end of Phase 2), it must be validated against a **real,
  de-identified HDF sample**: MPRN and meter serial replaced, values and timestamps kept. The source is the
  author's own ESB Networks download or a volunteer's.
- Confirm: column names, read-type codes, units (kW demand vs kWh per interval), and how the repeated
  October hour appears (offset? row order?).
- Only the de-identified file is committed, as a test fixture. Until then, the assumptions are listed in
  [requirements §5](../requirements.md#5-technical-items-to-verify-in-phase-1) and marked in code.

### Pipeline
Two entry points (06:00 scheduled scan of `meter-drop/`, and `POST /api/v1/imports`) both create a batch
and enqueue it. A single worker then processes batches in order (ADR-0006):

store raw file in S3 → SHA-256 → stream-parse → validate rows → convert to UTC → apply readings (ADR-0006) →
data-quality checks (ADR-0004) → publish `ReadingsImported` / `ReadingsRevised` / `DataQualityIssueFound`.

### DST ambiguity rule
For the repeated local hour on the last Sunday of October:
1. If the row carries a UTC offset or UTC time, use it.
2. Else, if the validated sample or source documentation **guarantees chronological row order**, the first
   occurrence is IST (UTC+1) and the second is GMT (UTC+0).
3. **Otherwise, both ambiguous rows are rejected** with reason `AMBIGUOUS_LOCAL_TIME`. The resulting gap is
   then flagged by the data-quality checks: visible, not guessed.

### Commit semantics
- All valid rows of a file are committed **in one transaction**, so a crash never leaves a half-imported file.
- **≤ 5 % rows rejected:** valid rows are committed; status `COMPLETED_WITH_REJECTIONS`; every rejected row
  is listed (line number, reason).
- **> 5 % rows rejected:** **no readings are committed**. The batch is marked `FAILED` with its rejection
  report (written in a separate transaction), the file is moved to `meter-drop/failed/`, and the energy
  manager is alerted.
- **Crash mid-import:** the batch stays `RECEIVED`. A recovery job re-processes `RECEIVED` batches older
  than 10 minutes. This is safe because processing is idempotent.

### Idempotency and safe recovery
- SHA-256 is unique **among successful batches only** (`COMPLETED`, `COMPLETED_WITH_REJECTIONS`):
  - the same successful file sent again → returns the existing batch, nothing re-applied;
  - a `FAILED` file can be retried as-is, for example after the energy manager adds a missing meter's MPRN.
- A **corrected file** (new SHA) imports normally. Rows identical to committed ones count as `unchanged`,
  and previously rejected rows are now accepted. The revision rules (ADR-0006) make this safe in any order.

### Other rules
- Row validation: known MPRN, interval aligned to 30 min, 0 ≤ kWh ≤ sanity cap, recognised quality code.
- Units: if the read type is demand in kW, kWh = kW × interval hours (confirmed by the sample).
- File limits: 20 MB, streaming parser, per-batch timeout.
- Weather import runs in the same job, behind a `WeatherSource` port (Met Éireann; Open-Meteo fallback).

## Consequences
- Re-sending, re-running and recovering are all safe, and every rejected row is explained.
- Ambiguous data is surfaced as a gap instead of being silently mis-assigned. The cost is that up to
  4 intervals per meter per October could be missing if the source doesn't settle it.

## Alternatives considered
- **Always guess the DST order:** silently wrong if the source reorders rows.
- **Commit valid rows even above 5 % bad rows:** a mostly broken file usually means a systematic problem
  (wrong file, wrong meter mapping). Committing part of it would hide that.
- **Spring Batch:** heavy for one small file per day.
- **Real-time ingestion:** not how this data is delivered, and it would duplicate the author's other
  (real-time sensor) project.
