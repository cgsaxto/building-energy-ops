# ADR-0004: Separate Python service for analytics

**Status:** Accepted · **Date:** 2026-11-08

## Context
Baseline regression, prediction intervals, bootstrapped confidence intervals and gradient-boosted models
are much more natural in Python (pandas, statsmodels, LightGBM) than in Java. Two further constraints:

- **Resolution:** data-quality problems (a missing half-hour, a flatlined meter, estimated reads) are
  visible per meter at 30-minute resolution. The models work on hourly building totals. Once readings are
  summed, a building with one dead meter just looks like a building using less, and the information is gone.
- **Reproducibility:** results back savings claims, so it must be clear how long, and how exactly, they
  can be recomputed.

## Decision

### Responsibility split
- *core-api* decides **what** to analyse and **what to do** with the results. It also performs **all
  data-quality checks** in the ingestion module, at native resolution (meter × 30 min), right after import,
  and opens `DATA_QUALITY` cases from them.
- *analytics* only **computes** (fit, predict, detect, verify). It has no database access and knows nothing
  about cases or users.

### Interface
- core-api writes an **extract** (Parquet, one row per building-hour) and a manifest to
  `s3://…/jobs/{job_id}/`. Besides `kwh`, temperatures and calendar columns, the extract carries
  **per-hour quality columns**: `intervals_expected`, `intervals_present`, `intervals_estimated`,
  `dq_flagged`. Python uses them to drop incomplete hours and report coverage. The schema is in
  [analytics §1](../analytics.md#1-input-and-data-preparation).
- Job and result messages go through SQS (ADR-0005). Message, manifest and extract schemas live in
  `contracts/` and are validated by both sides in CI.
- Every result records `model_version` (package version + git SHA + container image digest), parameters,
  bootstrap seed and the extract's SHA-256.

### Reproducibility and retention

| Extract type | Retention | Guarantee |
|---|---|---|
| Detection jobs | 90 days | **Exact** recomputation within 90 days: same extract + image + seed gives the same result |
| Verification jobs | Until the case is closed + 2 years | Exact recomputation for the period in which savings may be quoted |

After an extract is deleted, the result record (metrics, parameters, versions, extract hash) remains.
Recomputation becomes **best-effort**: meter readings can be rebuilt as they stood at job time from the
revision history (ADR-0006), but weather observations are not versioned, so an identical result isn't
guaranteed. The stored extract hash shows whether a rebuild matched.

## Consequences
- Data-quality logic is written once, at the right resolution, and not duplicated in Python.
- Analytics can be tested on fixed extract files with no infrastructure.
- The reproducibility promise is explicit and bounded, not open-ended.
- Two runtimes to build and deploy.

## Alternatives considered
- **Data-quality checks in Python on half-hourly per-meter extracts:** possible, but means bigger extracts
  and DQ logic far away from the import that produced the problem.
- **Python reads PostgreSQL directly:** couples the schema to two codebases and loses immutable inputs.
- **Keep all extracts forever:** cheap in bytes, but an unbounded promise. Retention can be raised later
  through configuration.
