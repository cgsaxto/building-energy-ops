# ADR-0009: Idempotent daily batch ingestion of HDF files

**Status:** Proposed · **Date:** 2026-11-08

## Context
Irish smart-meter interval data is typically obtained as files, such as the ESB Networks **Harmonised
Downloadable File (HDF)** with 30-minute reads per MPRN, not as a real-time stream. Files get re-sent,
overlap, arrive late, and contain estimated reads that are corrected later. Local timestamps are ambiguous
during the October clock change.

## Decision
- **Two entry points, one pipeline:**
  1. scheduled job at 06:00 `Europe/Dublin` (ShedLock) lists `s3://…/meter-drop/`;
  2. `POST /api/v1/imports` for manual or machine upload (ADR-0007).
- **Pipeline:** store raw file in S3 → compute SHA-256 → if already imported, return the existing batch
  (**idempotent**) → stream-parse → validate per row → convert to UTC → write readings as revisions
  (ADR-0006) → record batch statistics → publish `ReadingsImported` (and `ReadingsRevised` if any) →
  move the file to `raw-archive/`.
- **Parsers** behind a `MeterFileParser` port: `HdfParser`, `GenericCsvParser`. Format is detected from
  the header row.
- **Row validation:** known MPRN, interval aligned to 30 min, kWh ≥ 0 and below a sanity cap, quality code
  recognised. Bad rows are rejected with line number and reason; the batch still succeeds unless > 5 % of
  rows are rejected.
- **DST:** local times are resolved with `ZoneId.of("Europe/Dublin")`. For the ambiguous hour, the parser
  uses whatever the file provides (an offset, or row order) to pick the earlier or later offset. A
  50-interval October day and a 46-interval March day are fixture tests.
- **Units:** if the HDF read type is demand in kW per interval, kWh = kW × interval hours. Exact semantics
  are confirmed against a real sample in Phase 1 ([requirements §5](../requirements.md#5-technical-items-to-verify-in-phase-1)).
- Weather import runs in the same job, behind a `WeatherSource` port (Met Éireann; Open-Meteo fallback).

## Consequences
- Re-running the import, or dropping the same file twice, is safe, which makes demos and recovery easy.
- Rejections are visible and explainable, not silently dropped.
- Files are kept in S3 as the source of truth for re-processing.

## Alternatives considered
- **Streaming/real-time ingestion:** not how this data is delivered, and it would duplicate the author's
  other (real-time sensor) project.
- **Spring Batch:** solid for large jobs, but heavy for one small file per day. Revisit if volume grows.
- **Overwrite on re-import:** loses lineage (see ADR-0006).
