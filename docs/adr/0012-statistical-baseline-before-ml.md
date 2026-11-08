# ADR-0012: Statistical baseline (TOWT) first; ML must beat it

**Status:** Proposed · **Date:** 2026-11-08

## Context
Anomaly detection and verification both depend on a baseline: "what would this building normally use
now?" Facility managers must be able to trust and understand it, because they're asked to act on it. ML
models may fit better, but they're harder to explain and easier to leak information into.

## Decision
1. **MVP baseline:** a **time-of-week-and-temperature (TOWT)** regression, a well-established M&V
   baseline. Details in [analytics §2](../analytics.md#2-baseline-model). Fitted per building with OLS
   (statsmodels), so prediction intervals come directly from the model.
2. **Quality gate:** CV(RMSE) and NMBE against the ASHRAE Guideline 14 hourly criteria. Results from
   failing models are flagged `LOW_CONFIDENCE`, not hidden.
3. **Phase 6 challenger:** LightGBM with the same features (hour-of-week, day type, temperature,
   daylight hours). **No lagged-consumption features**, because in verification the counterfactual must
   not see post-fix behaviour.
4. **Ship rule:** the challenger replaces TOWT for *detection* only if, on the synthetic benchmark (ADR-0015),
   it improves out-of-time CV(RMSE) by ≥ 10 % (relative) **and** doesn't lower event-level detection F1.
   **Verification stays on TOWT** unless the challenger also gives better savings-estimate error *and*
   CI coverage close to the nominal 90 %.
5. Results are published with failure examples.

## Consequences
- An explainable, working baseline from day one; ML is an improvement, not a dependency.
- Shows evaluation discipline: "I measured, and here's when I chose not to use ML."

## Alternatives considered
- **Fixed thresholds** ("> X kWh on Saturdays"): ignore weather and building size, and are what the author's
  other project already demonstrates.
- **Prophet / SARIMA:** good at seasonality, but awkward for occupancy-driven hour-of-week patterns and
  holiday handling at half-hour resolution.
- **Deep learning (LSTM, etc.):** unjustified at this data size.
