# ADR-0014: Verification reports recovery and savings separately

**Status:** Accepted · **Date:** 2026-11-08

## Context
After a fix, two different questions get asked:

1. **Has the building recovered?** Is consumption back to its normal pattern?
2. **How much did the fix save?** How much energy would have been used if the fault had continued?

A first draft answered both with one IPMVP-style model fitted on the "baseline period" (the building *with*
the fault), padded with normal days if that period was short. That doesn't work for the main demo case:
the Cork fault was seen on **only one weekend** (2 affected days) before it was fixed. Padding with
pre-fault normal days mixes two operating states into one model. The model would then predict something
between "normal" and "faulty", which reliably estimates neither the fault's cost nor recovery.

The two questions need different data:

| Question | Needs | Usually available? |
|---|---|---|
| Recovered? | A model of **normal** operation + reporting-period data | Yes: weeks of normal history |
| Savings? | A reliable estimate of the **fault-state** excess | Only if the fault lasted long enough |

## Decision
- Verification produces **two independent results**:
  - **`recovery_outcome`**: `RECOVERED`, `PARTIALLY_RECOVERED`, `NOT_RECOVERED`, `WORSENED`,
    `INSUFFICIENT_DATA`;
  - **`savings_status`**: `ESTIMATED` (point estimate + 90 % CI), `INDICATIVE` (point estimate only,
    clearly labelled), `NOT_ESTIMABLE`.
- **Never mix states in one fit.** Only one model is trained: the **normal-operation baseline**
  (TOWT on up to 8 weeks before the anomaly started, excluding anomaly periods and planned activities).
  Both questions are answered as **excess over that normal baseline**:
  - *fault excess* = actual − normal expected, on fault-state affected days only;
  - *reporting excess* = actual − normal expected, on reporting-period affected days.
- **Recovery** compares reporting excess with zero and with the fault excess
  ([analytics §4.2](../analytics.md#42-recovery-check)).
- **Savings** use an adjusted baseline = normal expected + fault excess profile, i.e. "what would have
  happened if the observed excess had persisted". Avoided energy = adjusted baseline − actual over the
  reporting period ([analytics §4.3](../analytics.md#43-savings-estimate)). This borrows IPMVP's
  adjusted-baseline idea but **does not claim IPMVP compliance**.
- **Data sufficiency gates savings, not recovery:** `ESTIMATED` needs ≥ 4 fault-state affected days
  spanning ≥ 2 distinct weeks, plus a normal baseline that passes the ASHRAE G14 gate. With fewer fault
  days it's `INDICATIVE`, with the number of fault days shown next to it.
- **Case transitions depend on recovery only** ([case-lifecycle](../case-lifecycle.md)). A case can be
  verified as recovered while its savings remain indicative.
- Cork demo result: `RECOVERED` + `INDICATIVE` (2 fault days). A second scenario, where the fault runs for
  three weekends, shows `ESTIMATED` with a CI ([demo scenario](../demo-scenario.md)).
- A naive before/after mean is always shown alongside for transparency.

## Consequences
- No result claims more than the data supports: reporting "confirmed recovered, with an indicative saving of X based on one observed fault weekend" keeps statistical uncertainty explicit.
- Savings depend on a stated **persistence assumption** (the excess would have continued at the observed
  level, weather-adjusted only when ≥ 8 fault days allow a temperature term). The report states it.
- The simulator (ADR-0015) can check both outputs against ground truth, including how often `INDICATIVE`
  estimates are far off.
- **Amended in Phase 6c (2026-11-24):** the benchmark showed the bootstrap interval covering 66.7 % of true
  savings, not 90 %, because it misses systematic error. The `ESTIMATED` interval is now the bootstrap one with its
  half-widths times a split-conformal `ci_scale` (2.099), calibrated on independent benchmark cases; the raw interval
  is kept beside it. Its 90 % holds over cases like the calibration set, not per case or for real buildings
  ([analytics §4.3](../analytics.md#43-savings-estimate)).

## Alternatives considered
- **Single IPMVP Option C fit on padded baseline period:** rejected, for the reason above.
- **Fit a TOWT model on fault-state days only:** needs several weeks of fault data to fill 168
  hour-of-week bins; almost never available, because the platform exists to shorten faults.
- **Difference-in-differences against the other buildings:** three buildings with different climates and
  uses make weak controls. A possible extension.
- **Option B (sub-metered retrofit isolation):** needs HVAC sub-meters this scenario doesn't have.
