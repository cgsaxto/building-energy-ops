# ADR-0015: Synthetic data simulator with fault injection

**Status:** Accepted · **Date:** 2026-11-08

## Context
Real commercial interval data is private. Public sets either lack Irish context or can't be redistributed
(e.g. the CER smart-metering trial via ISSDA). More importantly, real data has **no ground truth**: nobody
knows exactly when a fault started or how much it cost. Without ground truth, detection and verification
can't be evaluated.

## Decision
- A Python CLI in `tools/simulator`:
  - **Building model:** base load + occupancy-driven load (office hours, Irish working-day calendar) +
    heating/cooling load as a function of **real Met Éireann temperatures** for each building's station +
    noise (autocorrelated, AR(1)).
  - **Fault injectors:** `hvac_weekend_schedule`, `lighting_left_on`, `baseload_creep`,
    `meter_gap`, `flatline`, `estimated_then_corrected`. Each writes a **ground-truth label**
    (type, start, end, kWh effect) to `labels.json`.
  - **Output:** HDF-format files per day, written to the S3 drop bucket.
  - **Replay mode:** `simulator replay --speed 1day/30s` drops one day per tick. `make demo` uses it to run
    the [demo scenario](../demo-scenario.md) in minutes.
  - **Seeded and deterministic:** the same seed gives byte-identical files.
- The demo scenario is a named preset (`--preset brightwater-oct-2026`). The Phase 6 benchmark is
  `simulator benchmark` (`make benchmark-data`): 50 buildings over 2025 with random labelled faults, written
  straight as analysis extracts ([evaluation/benchmark](../../evaluation/benchmark/README.md)).

## Consequences
- Every claim about detection and savings accuracy can be checked against the truth.
- Results on synthetic data overstate real-world performance. This is stated in the evaluation report,
  and optional real-data validation is described in [analytics §5](../analytics.md#5-evaluation-phase-6).
- The simulator is itself a well-tested piece of code (property tests: injected fault energy shows up in
  the totals; no fault means no label).

## Alternatives considered
- **Public datasets only (e.g. Building Data Genome 2):** realistic shapes, but no labelled faults, and
  locations aren't Irish. Useful as a secondary realism check.
- **Hand-made CSVs:** not scalable for evaluation.
