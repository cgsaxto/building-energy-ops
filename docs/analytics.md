# Analytics Methods

All analytics run in the Python `analytics` service. core-api decides *what* to analyse and *what to
do* with results; the analytics service only computes ([ADR-0004](adr/0004-python-analytics-service.md)).

## 1. Data preparation

- Input: half-hourly kWh per meter (current revision), summed per building and aggregated to
  **hourly** for modelling. Hourly temperature per building's weather station.
- Local time features are computed in `Europe/Dublin`. DST days keep their true 23 or 25 hours.
- **Day type:** `WORKING` or `NON_WORKING`. Non-working = Saturday, Sunday, Irish public holiday, or an
  organisation non-working day. Public holidays are therefore modelled like Sundays.
- **Training exclusions:** intervals inside confirmed anomaly cases (any state except `DISMISSED` with
  `FALSE_POSITIVE`), planned activities and data-quality gaps.

## 2. Baseline model

**Time-of-week-and-temperature (TOWT)** regression, a standard M&V baseline (Mathieu et al., LBNL):

- 168 hour-of-week indicators, with non-working days mapped to the Sunday profile.
- Temperature enters as a **piecewise-linear** term with fixed knots (e.g. 5, 10, 15, 20, 25 °C),
  fitted separately for occupied and unoccupied hours.
- Fit by ordinary least squares (statsmodels) on a rolling **8-week** training window (minimum 4 weeks
  of usable data).
- Output per hour: expected kWh and a 95 % prediction interval.
- Quality metrics on the training period: **CV(RMSE)** and **NMBE**. ASHRAE Guideline 14 hourly criteria
  (CV(RMSE) ≤ 30 %, |NMBE| ≤ 10 %) are used as the confidence gate.

Phase 6 compares LightGBM on the same features. Lagged consumption features are **deliberately excluded**:
in verification they would leak post-fix behaviour into the counterfactual
([ADR-0012](adr/0012-statistical-baseline-before-ml.md)).

## 3. Detectors

### `NON_WORKING_DAY_HIGH_USAGE` (MVP)

For each non-working day *d* in the analysed range:

```
excess(d) = actual_kWh(d) − expected_kWh(d)
flag(d)   = excess(d) ≥ max(rel_threshold × expected(d), abs_threshold)
            AND hours above the 95 % upper bound ≥ min_hours
```

A **candidate** is emitted when flagged days form a run of ≥ `min_consecutive` non-working days
(Sat + Sun, or a holiday weekend).

| Parameter | Default | Tuned in |
|---|---|---|
| `rel_threshold` | 0.5 (50 % above expected) | Phase 6 evaluation |
| `abs_threshold` | 15 kWh | Phase 6 |
| `min_hours` | 4 | Phase 6 |
| `min_consecutive` | 2 | — |

Candidate payload: building, type, period, excess kWh, estimated € (tariff), score, model version.

### Data-quality detectors (MVP)

Rule-based, per meter-day: missing > 2 h, flatline ≥ 6 h at the same non-zero value, negative values,
≥ 3 consecutive days of estimated reads.

### `AFTER_HOURS_BASELOAD_CREEP` (Phase 6)

Weekly 10th percentile of night-time (00:00–05:00) demand, with a Theil–Sen slope over ≥ 3 weeks. Flag
when the slope is positive and the cumulative rise is > 20 %.

## 4. Verification (measurement & verification)

The approach follows the whole-facility method of **IPMVP Option C**:

- **Baseline period:** from the anomaly's first occurrence to `resolved_at`, i.e. the building *with*
  the fault. If shorter than 14 days, it's padded with the days just before the anomaly started, at most
  8 weeks in total. For a fault that only affects non-working days, the metric is restricted to those days.
- **Reporting period:** 14 days from `resolved_at`, containing ≥ 4 non-working days ([VER-01](requirements.md#26-verification--ver)).

**Steps**

1. Fit TOWT on the baseline period, then predict the reporting period using the *actual* reporting-period
   weather. This gives the **adjusted baseline**: what the building would have used if nobody had fixed it.
2. **Avoided energy** = Σ (adjusted baseline − actual) over the affected hours of the reporting period.
3. **Uncertainty:** a moving-block bootstrap with 1-day blocks over residuals gives a 90 % CI.
4. **Return-to-normal check:** compare reporting-period actuals with the *normal-operation* baseline
   (model trained on the 8 weeks before the anomaly). Normal if ≥ 80 % of affected hours fall within its
   95 % band.
5. **Annualise:** avoided kWh per affected day × affected days per year (from the working-day calendar) →
   kWh/yr, €/yr (tariff), kgCO₂/yr (emission factor).

**Outcome rules**

| Outcome | Rule |
|---|---|
| `INSUFFICIENT_DATA` | > 10 % of reporting-period intervals missing, or < 4 non-working days |
| `IMPROVED` | CI lower bound > 0 **and** return-to-normal check passes |
| `PARTIALLY_IMPROVED` | CI lower bound > 0, return-to-normal fails |
| `WORSENED` | CI upper bound < 0 |
| `NO_CHANGE` | otherwise (CI contains 0) |

Any outcome gets `LOW_CONFIDENCE = true` if the baseline model fails the ASHRAE G14 gate.

Also reported, for explainability: a **naive comparison** of mean non-working-day kWh in the 2 weeks
before vs after, not weather-adjusted. It's shown next to the main result so non-experts can sanity-check it.

## 5. Evaluation (Phase 6)

The simulator generates ~50 synthetic buildings × 1 year with random, labelled faults (type, start, end,
magnitude). Because the truth is known:

| Question | Metric |
|---|---|
| Does the baseline predict well? | CV(RMSE), NMBE on out-of-time weeks |
| Does detection find faults? | Event-level precision, recall, F1; **detection delay** in days |
| Are savings estimates right? | Error of estimated avoided kWh vs injected truth; CI coverage (should be ≈ 90 %) |

Results are published in `analytics/README.md` with failure examples. Synthetic results overstate
real-world performance; this is stated explicitly. If access is granted, real-data validation can use the
public **Building Data Genome Project 2** or the **CER Smart Metering Trial** data via ISSDA (SME
participants; the data can't be redistributed).
