# ADR-0014: IPMVP-style weather-normalised verification

**Status:** Proposed · **Date:** 2026-11-08

## Context
"Did the fix work?" is the question that makes this platform more than an alerter. A naive before/after
comparison is misleading: if the weekend after the fix is 6 °C warmer, heating demand drops anyway, and the
fix gets credit for the weather. Savings can't be measured directly; they're the difference between what
happened and what *would have happened*.

## Decision
- Follow the whole-facility approach of **IPMVP Option C** (the International Performance Measurement and
  Verification Protocol): fit a baseline on the **baseline period** (the building *with* the fault),
  predict the **reporting period** using actual reporting-period weather, and compute **avoided energy =
  adjusted baseline − actual**.
- Restrict the metric to the hours the anomaly affects (e.g. non-working days for
  `NON_WORKING_DAY_HIGH_USAGE`). A whole-building total is reported alongside.
- **Uncertainty:** a moving-block bootstrap (1-day blocks) gives a 90 % CI, so day-to-day autocorrelation
  isn't treated as independent noise.
- **Return-to-normal check** against the pre-anomaly normal-operation model, so `IMPROVED` means "fixed",
  not just "less bad".
- Outcome rules, defaults and annualisation are in [analytics §4](../analytics.md#4-verification-measurement--verification).
- A **naive before/after** number is always shown next to the main result for transparency.
- Verification is triggered by data completeness (all reporting-period intervals imported), not by a timer.

## Consequences
- Savings claims are defensible, quantified and come with uncertainty. This is the strongest
  data-science talking point in the project.
- Requires enough data: short baseline periods are padded; anything still inadequate yields
  `INSUFFICIENT_DATA` rather than a confident wrong answer.
- The simulator (ADR-0015) makes the method testable: estimated savings can be compared with the injected truth.

## Alternatives considered
- **Naive before/after mean:** kept only as a secondary, explanatory number.
- **Difference-in-differences against the other buildings:** attractive, but three buildings in different
  climates and with different uses are weak controls. A possible extension.
- **Option B (retrofit isolation, sub-metering):** needs HVAC sub-meters, which this scenario doesn't have.
