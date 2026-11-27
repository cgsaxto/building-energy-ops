# Analytics Methods

Analytics run in the Python `analytics` service. core-api decides *what* to analyse and *what to do* with
results; the analytics service only computes ([ADR-0004](adr/0004-python-analytics-service.md)).
**Data-quality checks are not done here.** They run in core-api's ingestion module at native meter ×
30-minute resolution, before aggregation ([§1](#1-input-and-data-preparation)).

## 1. Input and data preparation

core-api sends an **extract** per job: one row per building-hour, as gzipped CSV with a JSON manifest
([ADR-0021](adr/0021-analysis-extract-format.md)). The authoritative column list is
[`contracts/analysis/extract-columns.json`](../contracts/analysis/extract-columns.json).

| Column | Meaning |
|---|---|
| `hour_start_utc`, `local_date`, `local_hour_of_week` | Time keys (local = `Europe/Dublin`; DST days keep 23/25 hours) |
| `kwh` | Sum of current-revision readings of all meters in the building for that hour |
| `intervals_expected`, `intervals_present` | Meter-intervals expected and received (e.g. 2 meters × 2 = 4) |
| `intervals_estimated` | Of those present, how many are estimated reads |
| `dq_flagged` | `true` if a flatline finding covers this hour for any of the building's meters: values are present but untrustworthy. Missing data shows in `intervals_present`, estimates in `intervals_estimated` |
| `day_type` | `WORKING` / `NON_WORKING` from the building occupancy calendar ([ADR-0010](adr/0010-irish-working-day-calendar.md)): weekends, Irish public holidays and organisation non-working days (BLD-05). The same calendar decides which imported days get a detection job, so a shutdown weekday is checked like a weekend |
| `occupied` | `true` during operating hours on working days, or during a planned activity |
| `planned_activity` | `true` inside a registered planned activity |
| `air_temp_c`, `weather_source` | Hourly temperature for the building's station, and whether it's a Met Éireann measurement or an Open-Meteo model value ([ADR-0018](adr/0018-weather-sources.md)) |
| `excluded` | `true` inside confirmed anomaly periods or planned activities (training only) |

`excluded` covers planned activities (BLD-06) and the days of every anomaly candidate, whether or not its case has
been confirmed yet, so a fault never becomes part of the "normal" it is judged against: if Aoife hasn't acknowledged
a faulty weekend before the next one, the next one's baseline still doesn't learn it. Only a dismissal as
`FALSE_POSITIVE` (the consumption was normal after all) labels the candidate so that its days return to training;
`EXPECTED_ACTIVITY` and `DATA_ISSUE` keep them out (ANA-05, CASE-07). Labels apply to extracts built from then on;
past jobs aren't recomputed.

**Usage rules**
- An hour is **complete** if `intervals_present = intervals_expected` and `dq_flagged = false`. Incomplete
  hours are never used for training, and don't count towards detection or verification coverage.
- Estimated intervals are usable, but their share is reported. Savings can be `ESTIMATED` only if ≤ 25 %
  of reporting-period intervals are estimated.
- The day type and occupancy come from Java. Python never recomputes holidays.

## 2. Baseline model

### Feature set (single source of truth)

Both models use features built by one module (`analytics.features`), so they can't drift apart.
The challenger (`analytics.gbm`) is evaluated on the benchmark only, not produced by the worker; its settings and
the comparison are in [evaluation/benchmark](../evaluation/benchmark/README.md#6d-the-lightgbm-challenger-development-split-2026-11-24).
[ADR-0012](adr/0012-statistical-baseline-before-ml.md) refers to this table.

| Feature | TOWT (MVP) | LightGBM challenger (Phase 6) |
|---|---|---|
| Hour-of-week (168 bins; non-working days mapped to the Sunday profile; planned-activity hours mapped to the Mon–Fri mean for that hour) | ✅ indicators | ✅ categorical |
| `occupied` flag and day type | ✅ split the temperature terms: occupied, unoccupied on working days, unoccupied on non-working days (detection; verification uses occupied/unoccupied until 6c) | ✅ |
| Hourly air temperature | ✅ piecewise-linear, knots at 5/10/15/20/25 °C | ✅ |
| 24-hour rolling mean temperature | — | ✅ |
| Daylight flag (sun above horizon, computed from building lat/lon and time) | — | ✅ |
| Lagged consumption | ❌ never | ❌ never (leaks post-fix behaviour into counterfactuals) |

### TOWT

**Time-of-week-and-temperature** regression (Mathieu et al., LBNL), a standard M&V baseline:
- Fit by OLS per building on a rolling **8-week** window of complete, non-excluded hours (minimum 4 weeks).
  For detection the window reaches back a week at a time, to at most 16 weeks, until it holds 4 non-working
  days that aren't excluded (`max_training_weeks`, `min_non_working_training_days` in core-api): after a fault
  over many weekends, every weekend of the plain window is an excluded candidate day.
- **Non-working days have their own unoccupied temperature terms** (detection, chosen in Phase 6b-2):
  "unoccupied" otherwise mixes working days' HVAC shoulder hours (pre-heat before opening, run-on after
  closing), whose load follows the temperature, with non-working days, whose load hardly does. With shared
  terms, the shoulder hours' slope moved weekend predictions with the weather: at the tuned thresholds, 75 false
  cases on the development split instead of 1. Verification keeps the shared terms until Phase 6c evaluates the
  variant there.
- **Sparse temperature segments are merged** (CalTRACK's hourly rule): per occupancy group, a segment with
  fewer than 20 training hours is merged into its sparser neighbour, so no slope is fitted to a handful of hours.
  Found on the Phase 6 benchmark: 2 unoccupied hours above 15 °C gave −24.8 kWh/°C and a prediction of −60 kWh
  on a warm Saturday afternoon.
- Output per hour: expected kWh and a 95 % prediction interval.
- Quality gate: **CV(RMSE)** and **NMBE** against ASHRAE Guideline 14 hourly criteria (CV(RMSE) ≤ 30 %,
  |NMBE| ≤ 10 %). If it fails, results are flagged `LOW_CONFIDENCE`.

## 3. Detectors

### `NON_WORKING_DAY_HIGH_USAGE` (MVP)

If the training window holds fewer than **2 complete non-working days**, the model has nothing to learn
non-working hours from: those days are skipped (`NO_NON_WORKING_TRAINING_DAYS`) and no expected values are
published for them, rather than judged against a guess. The training-window extension above makes this a last
resort.

For each non-working day *d* with ≥ 90 % complete hours:

```
excess(d) = actual_kWh(d) − expected_kWh(d)
flag(d)   = excess(d) ≥ max(rel_threshold × expected(d), abs_threshold)
            AND hours above the 95 % upper bound ≥ min_hours
```

A **candidate** is emitted when flagged days form a run of ≥ `min_consecutive` non-working days. Planned
activity hours raise `expected` (occupied profile); the day still counts as non-working, so waste *after* an
event is still caught.

**Days that couldn't be judged (6b-3).** Within one run of consecutive non-working dates, a day skipped for
`INCOMPLETE_DATA` between two flagged days doesn't break the run: the clock change's rejected HDF rows
(ADR-0019) or a meter gap say nothing either way. Only `INCOMPLETE_DATA` bridges; any evaluated day that isn't
flagged, or a gap in the dates, ends the run, and a run starts and ends on flagged days. The candidate keeps the
two apart:

- **span** `first_day..last_day`, used for the case occurrence and for training exclusions;
- **evidence** `days`: the flagged days, the only source of kWh, € and severity, and the only days counted
  towards `min_consecutive`;
- `unassessed_days`: inside the span, not judged. core-api stores them on the candidate and the occurrence and
  shows each occurrence's `evidenceDays` and `unassessedDays`; a result whose unassessed day lies outside the
  span or is also evidence is rejected.

Found on the live not-fixed story: 24 and 26 Oct 2026 (bank holiday Monday) were flagged, 25 Oct was skipped
for the clock change, and the fault still there went unreported.

| Parameter | Default | Tuned in |
|---|---|---|
| `rel_threshold` | 0.1 (was 0.5) | Phase 6b-2, development split; 0.1 is the floor of the tuning |
| `abs_threshold` | 15 kWh | Phase 6b-2 (unchanged) |
| `min_hours` | 0 (was 4): the hours check is off | Phase 6b-2 |
| `min_consecutive` | 2 | — |

The thresholds and the separate non-working temperature terms were chosen **together**, by the rule in
[evaluation/benchmark](../evaluation/benchmark/README.md#6b-2-tuning-on-the-development-split-2026-11-23):
highest event recall within 0.25 false cases per building-year. On the development split: recall 0.983
(lighting 0.957, HVAC 1.0), 1 false case in 37.4 building-years. `min_hours` is off because the 95 % band uses one
σ for all hours, dominated by occupied working hours: on a quiet weekend night it is wider than a lighting fault's
hourly excess. The rule stays in the code for buildings or models where it helps. The simulator's noise is
cleaner than real meters, so 0.1 is a floor, not a target; the test split (6f) and real data may move it up.

Each candidate carries its first and last day, actual/expected/excess kWh, a score (excess ÷ expected) and
per-day figures. The result also lists **every evaluated non-working day** with its figures, so the absence
of an alarm can be explained. € and severity are computed by core-api from the tariff. Contract:
[`contracts/analysis/result.schema.json`](../contracts/analysis/result.schema.json).

### `AFTER_HOURS_BASELOAD_CREEP` (Phase 6)

Once a week (the detection job whose evaluation ends on a Sunday), over the last `creep_weeks` weeks:

1. Each week's **night-time level**: the 10th percentile of the hourly kWh (average kW) from 00:00 to 05:00 local,
   on complete hours outside planned activities; a week needs 80 % of its night hours.
2. A **Theil–Sen line** through the weekly levels (robust to one odd week), with at least 3 weeks known and the last.
3. A candidate when the line rises by more than `creep_min_rise` of its first-week level, and no single week-to-week
   jump is more than `creep_max_step_share` of that rise: one jump is a step (lights left on, which the weekend
   detector reports), not a creep.

| Parameter | Default | Tuned in |
|---|---|---|
| `creep_weeks` | 8 | Phase 6e-1, development split |
| `creep_min_rise` | 0.075 | Phase 6e-1 |
| `creep_max_step_share` | 0.5 | Phase 6e-1 |

**Severity by one week's impact:** the candidate's `excess_kwh` is the rise in kW × 168 h, the energy the higher
base load adds in a week at its current level; core-api prices it at the tariff for the case's severity, on the
same € per week scale as a weekend's excess. No baseline model is needed: the level is measured, not predicted.
Creep candidates are never excluded from training: they span weeks, and excluding them would empty the weekend
detector's training window.

On the development split ([evaluation/benchmark](../evaluation/benchmark/README.md)): 15 of 17 creeps found, no
false case, one light left on reported again as creep, median 32 days from the creep's start. Choosing the
thresholds, a case about another fault counted against the false-alarm budget: without the step condition every
creep was found, but 53 lights-left-on faults became a second, wrongly typed case.

**Verification is deferred.** Whether a creep is fixed means the night-time level is back down, which needs rules
of its own; until then a resolved creep case gets a `DEFERRED` verification and the energy manager closes it as
unverified after an on-site check ([case lifecycle](case-lifecycle.md)). The 8-week window also lags a fix: the
first week after it can still flag, which becomes an occurrence of the resolved case while it is in `MONITORING`.

### Data quality (in core-api, not here)

Per meter, at 30-minute resolution: missing > 2 h/day, flatline ≥ 6 h at the same non-zero value, negative
values, ≥ 3 consecutive days of estimated reads ([requirements DQ](requirements.md#23-data-quality--dq)).

## 4. Verification

[ADR-0014](adr/0014-verification-recovery-and-savings.md) explains why recovery and savings are separate.

### 4.1 Periods and the single model

- **Normal baseline:** TOWT fitted on up to 8 weeks of complete, non-excluded hours **before the anomaly
  started** (min 4 weeks). This is the only model fitted.
- **Fault period:** first occurrence → `resolved_at`. The **fault-state affected days** are the days in it
  that the anomaly type affects (non-working days for `NON_WORKING_DAY_HIGH_USAGE`) with ≥ 90 % complete
  hours.
- **Reporting period:** 14 days from `resolved_at`, with ≥ 4 affected days.
- The **day of `resolved_at` belongs to neither period**: the fault may have been fixed half-way through it.
- **Affected days come from the extract's `day_type`**, which core-api derives from the organisation calendar
  (BLD-05), so a shutdown weekday counts like a weekend. Python never recomputes the calendar.
- Per affected day *d*: `excess(d) = actual(d) − normal_expected(d)`, over the day's complete hours. A day is
  used when ≥ 90 % of its hours are complete.
- Contracts: `verification-manifest.schema.json` and `verification-result.schema.json` (the request's `kind`
  is `VERIFICATION`). Results are energy only; core-api prices them with the tariff valid on each day (BLD-03),
  at the day rate, as for case severity.

### 4.2 Recovery check

- `E_f` = mean excess per fault-state affected day.
- `E_r` = mean excess per reporting affected day, with a 90 % CI from a day-block bootstrap.
- `band_share` = share of reporting affected hours inside the normal 95 % band.
- `F`, the **fault reference**: what the fault would add per reporting affected day had it persisted. A fault's
  excess depends on the weather (an HVAC fault heats more on colder days), so `E_f` from warmer fault days isn't
  a fair yardstick for colder reporting days:
  1. **Enough fault days for a temperature term** (≥ 8, as for savings): `F` = the fault excess profile (hour of
     day + temperature, §4.3) predicted at the reporting period's own complete hours, i.e. the same times of
     day and temperatures, averaged per day. Only then can `WORSENED` be claimed.
  2. **Too few fault days** to correct for weather reliably: `F` = `E_f`, `RECOVERED` and `PARTIALLY_RECOVERED`
     keep their rules, and `WORSENED` isn't claimed: a reporting excess above `E_f` can't be told apart from
     colder weather, so it is `NOT_RECOVERED`.

| `recovery_outcome` | Rule (evaluated top to bottom) |
|---|---|
| `INSUFFICIENT_DATA` | Reporting period < 90 % complete hours, or < 4 complete affected days |
| `RECOVERED` | `band_share ≥ 0.8` **and** upper CI of `E_r` ≤ max(0.1 × `F`, `abs_threshold`), `abs_threshold` 10 kWh (detection's stays 15) |
| `WORSENED` | only with a weather-adjusted `F` (case 1): lower CI of `E_r` > `F` |
| `PARTIALLY_RECOVERED` | `E_r` ≤ 0.5 × `F` |
| `NOT_RECOVERED` | otherwise |

The result reports `F` (`reporting.fault_reference_kwh`) and whether it is weather-adjusted
(`reporting.weather_adjusted`). Tests check both cases against the simulator: Cork's fix that didn't work (2 fault
days; colder mid-October weather really raised the fault's daily effect from 170 to 203 kWh) stays
`NOT_RECOVERED`; with 8 fault days, the same fault continuing in colder weather is `NOT_RECOVERED`, while lights
also left on after the "fix" make the adjusted excess clearly larger: `WORSENED`.

### 4.3 Savings estimate

- **Fault excess profile** `x(h)`: mean excess per hour of day across fault-state affected days. With ≥ 8
  fault days, a linear temperature term is added (HVAC excess depends on weather).
- **Adjusted baseline** (fault persisted) = `normal_expected(h) + x(h)` over reporting affected hours.
- **Avoided energy** = Σ (adjusted baseline − actual).
- **Uncertainty:** joint bootstrap, resampling fault days (for `x`) and reporting days (for residuals): the
  **raw interval**, kept as `bootstrap_ci_low_kwh`/`bootstrap_ci_high_kwh`. It only sees day-to-day variation,
  not systematic error: on the Phase 6 benchmark it covered 66.7 % of true savings, the fault period's weather
  differing from the reporting period's. Seeded, so results are reproducible.
- **Calibrated 90 % interval** (`ci_low_kwh`/`ci_high_kwh`, the one shown): the raw half-widths times
  `ci_scale` = 2.099, from split-conformal calibration on the benchmark's development split
  ([evaluation/benchmark](../evaluation/benchmark/README.md#6c-2-calibrating-the-estimated-interval-2026-11-24)).
  **What the 90 % means:** of `ESTIMATED` savings like the ones it was calibrated on (simulated offices, HVAC
  weekend schedules and lights left on, 4+ fault days over 2+ weeks, a 14-day reporting period), about 90 % of
  true savings fall inside. It is a frequency over many cases, not a probability for one case; it isn't
  guaranteed within subgroups (held out on the development split: 0.96 with a temperature term, 0.92 without),
  and it isn't known for real buildings, whose noise and faults may differ from the simulator's.

| `savings_status` | Rule (evaluated top to bottom) | What's reported |
|---|---|---|
| `NOT_ESTIMABLE` | No valid normal baseline (too little history, or it fails the ASHRAE gate): `reason = NO_VALID_BASELINE` | The reason only |
| `NOT_ESTIMABLE` | 0 complete fault days: `reason = NO_FAULT_DAYS` | The reason only |
| `NOT_ESTIMABLE` | Recovery is `INSUFFICIENT_DATA`: `reason = INSUFFICIENT_DATA` | The reason only |
| `NOT_ESTIMABLE` | Recovery is `NOT_RECOVERED` or `WORSENED`: `reason = FAULT_NOT_RECOVERED` ("fault not recovered") | The reason only |
| `ESTIMATED` | ≥ 4 fault-state affected days spanning ≥ 2 distinct weeks, and ≤ 25 % estimated reads | Avoided kWh + calibrated 90 % interval (and the raw bootstrap one); annualised kWh, €, kgCO₂ |
| `INDICATIVE` | otherwise | Point estimate and annualised figures labelled "indicative, based on *N* fault days"; no CI claimed |

**Why no saving while the fault persists:** "baseline (fault persisted) − actual" is then only how much the fault
changed, e.g. −2,935 kWh a year for Cork's fix that didn't work, when colder weather made the same fault use more.
That says something about the fault, and recovery already reports it (`E_r` against `F`, §4.2); shown under
"savings" it reads as a loss caused by the fix. So no avoided kWh (total, per day or annualised), money or CO₂
is reported, and the email says "Fault still present: no saving confirmed yet." `PARTIALLY_RECOVERED` keeps
its estimate: part of the excess is really gone. core-api adds `NOT_APPLICABLE` for data-quality cases, which
are verified on their meter and save no energy.

**Annualising:** avoided kWh per affected day × affected days per year (from the occupancy calendar) →
kWh/yr, then × tariff → €/yr and × emission factor → kgCO₂/yr.

**Pricing (core-api, BLD-03):** analytics reports energy only. core-api prices each reporting day's avoided kWh
at the day rate and emission factor valid on that day, as case severity prices excess; the annual figures use the
affected days of the organisation calendar in the year after the reporting period and the tariff valid on its
last day. Without a tariff, money and CO₂ stay empty rather than being guessed. Cork: 170 kWh per affected day ×
113 affected days ≈ 19,200 kWh/yr ≈ €4,800 ≈ 4.8 t CO₂ at the demo's €0.25 and 0.25 kgCO₂/kWh.

**Naive comparison**, always shown: mean affected-day kWh in the 2 weeks before vs after the fix, without
weather adjustment.

## 5. Evaluation (Phase 6)

### Data and splits
- The simulator ([ADR-0015](adr/0015-synthetic-data-simulator.md)) generates 50 buildings for calendar
  year 2025 (from Nov 2024 for training history) with random labelled faults: type, start, claimed fix, what
  happened after it, and the true effect per day, including the counterfactual "fault persisted" after each fix.
  Details, scoring rules and results: [evaluation/benchmark](../evaluation/benchmark/README.md).
- **Time-based splits only, never random:**
  - Jan–Sep: development (thresholds and hyperparameters tuned here only);
  - **Oct–Dec: held-out test weeks**, evaluated once at the end. Each model is still trained on the 8 weeks
    before each evaluation point, just as in production.
- Detection is run as the platform runs it: one job per non-working day through the worker's own
  `detection.run`, with every earlier candidate's days excluded from training.

### What gets published

| Area | Metrics |
|---|---|
| Baseline error | CV(RMSE), NMBE per building on held-out weeks; share passing the ASHRAE gate |
| Detection | **Misses** (false negatives) and **false alarms** per building-year; event-level precision/recall/F1; detection delay in days |
| Recovery | Confusion matrix: predicted `recovery_outcome` vs simulator truth |
| Savings | Error of avoided kWh vs truth, separately for `ESTIMATED` and `INDICATIVE`; CI coverage for `ESTIMATED` (target ≈ 90 %) |
| Failure cases | A gallery of the worst misses, false alarms and savings errors, with charts and a short explanation each |

- **Results: [the evaluation report](evaluation-report.md)**, test split scored once (2026-11-27).
- **TOWT vs LightGBM is reported per metric, including where the simpler model wins.** The ship rule is in
  ADR-0012.
- Synthetic results overstate real-world performance; the report says so. If access is granted, real-data
  checks can use Building Data Genome Project 2 or the CER Smart Metering Trial via ISSDA (SME participants;
  not redistributable).
