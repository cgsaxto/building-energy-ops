# ADR-0004: Separate Python service for analytics

**Status:** Proposed · **Date:** 2026-11-08

## Context
Baseline regression, prediction intervals, bootstrap confidence intervals and, later, gradient-boosted
models are far more natural in Python (pandas, statsmodels, scikit-learn, LightGBM) than in Java. The
analysis must also be **reproducible**: given the same inputs and model version, it must give the same
answer, months later, for audit and debugging.

## Decision
- A stateless **`analytics`** service: Python 3.12, FastAPI (health, metrics, a dev-only
  `/v1/analyse` endpoint), dependencies managed with `uv`.
- **Clear split of responsibility:**
  - *core-api* decides **what** to analyse (building, period, exclusions, parameters) and **what to do**
    with results (open a case, transition state);
  - *analytics* only **computes**: fit, predict, detect, verify. It has no database access and no
    knowledge of cases or users.
- **Job interface:** core-api writes an **extract** (Parquet: hourly kWh, temperatures, day types,
  exclusion mask) plus a job manifest to `s3://…/jobs/{job_id}/`, then sends `AnalysisRequested` /
  `VerificationRequested` on SQS (ADR-0005). The service writes `results.json` next to the extract and
  replies on the results queue.
- Message and manifest schemas live as JSON Schema in `contracts/`; both sides validate in CI.
- Each result carries `model_version` (package version + git SHA) and the parameters used. Extracts are kept
  for 90 days, so any result can be recomputed.

## Consequences
- Each language does what it's good at; the analytics code can be tested on fixed extracts with no
  infrastructure.
- Reproducibility comes for free: input, code version and parameters are all recorded.
- Two runtimes to build and deploy.

## Alternatives considered
- **Analytics in Java** (Smile, Tribuo): possible, but fights the data-science ecosystem.
- **Python service reads PostgreSQL directly:** simpler, but couples the schema to two codebases and loses
  the immutable-input reproducibility.
- **Synchronous HTTP with readings in the body:** viable at this volume (see the roadmap shortcut), but
  no back-pressure, retries or DLQ.
