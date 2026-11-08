# ADR-0012: Statistical baseline (TOWT) first; ML must beat it

**Status:** Accepted · **Date:** 2026-11-08

## Context
Detection and verification both depend on a baseline ("what would this building normally use now?").
Facility managers act on it, so it must be explainable. ML may fit better, but it's harder to explain and
easier to leak information into. And a comparison is only meaningful if both models get the same inputs
and are judged on data they haven't seen.

## Decision
1. **MVP baseline:** time-of-week-and-temperature (TOWT) regression, OLS, per building
   ([analytics §2](../analytics.md#2-baseline-model)).
2. **One feature set for both models:** the feature table in
   [analytics §2](../analytics.md#feature-set-single-source-of-truth) is the single source of truth, built
   by one module (`analytics.features`). This ADR doesn't repeat it. In short: TOWT uses hour-of-week,
   occupancy and temperature. The LightGBM challenger also gets 24-hour rolling temperature and a daylight
   flag. Neither model ever uses lagged consumption.
3. **Quality gate:** ASHRAE Guideline 14 hourly criteria. Failing results are flagged `LOW_CONFIDENCE`, not
   hidden.
4. **Evaluation rules** ([analytics §5](../analytics.md#5-evaluation-phase-6)):
   - time-based splits only: tune on Jan–Sep, test once on **later, held-out weeks** (Oct–Dec);
   - both models trained the way production trains (rolling 8 weeks before each evaluation point);
   - publish baseline errors, **misses**, **false alarms**, savings errors and a **failure-case gallery**,
     including every metric where TOWT beats LightGBM.
5. **Ship rule:** LightGBM replaces TOWT for *detection* only if, on the held-out weeks, it improves CV(RMSE)
   by ≥ 10 % (relative) **and** has no more misses or false alarms per building-year. **Verification stays
   on TOWT** unless the challenger also improves savings error and keeps CI coverage near 90 %.

## Consequences
- An explainable baseline from day one; ML is an improvement, not a dependency.
- A credible result either way. "The simple model was better for verification" is a publishable finding.

## Alternatives considered
- **Fixed thresholds:** ignore weather and building size, and duplicate the author's other project.
- **Prophet / SARIMA:** awkward for occupancy-driven hour-of-week patterns and holiday handling.
- **Random train/test split:** leaks future weeks into training; rejected.
- **Deep learning:** unjustified at this data size.
