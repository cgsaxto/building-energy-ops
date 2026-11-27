# Phase 6 benchmark evaluation

The analytics service judged on simulated buildings whose faults are known ([analytics §5](../../docs/analytics.md#5-evaluation-phase-6),
[ADR-0012](../../docs/adr/0012-statistical-baseline-before-ml.md)).

```bash
make evaluate              # benchmark-data, then the development split (January-September 2025)
make evaluate SPLIT=test   # October-December: once, at the end of Phase 6
```

Results go to `evaluation/artifacts/<split>.json` and `.md` (not committed: they are re-created from the seed).

## The benchmark

`simulator benchmark` ([`benchmark.py`](../../tools/simulator/src/simulator/benchmark.py)) writes 50 office
buildings, 1 Nov 2024 to 31 Dec 2025, from one seed:

- **Buildings:** 300–3,000 m², one of the three weather stations, base, plug, HVAC and heating loads varied
  around the demo's, opening hours 7–9 to 17–19, one or two meters, 2–6 % AR(1) noise.
- **Faults:** up to four per building, never overlapping, each with a claimed fix and what really happened after
  it. HVAC weekend schedules (1–5 weekends), lights left on (from 10 % to 150 % of the base load) and baseload
  creep (1.5–5 % a week). After the fix: `RECOVERED`, `NOT_RECOVERED`, `WORSENED` (lights now also left on)
  or, for lighting, `PARTIALLY_RECOVERED`.
- **Not faults:** registered planned activities on Saturdays, meter gaps of 2–20 hours, and a Christmas
  shutdown of organisation non-working days.
- **Truth** per building and day: kWh as metered, without any event, and, for the 35 days after each claimed
  fix, if the fault had persisted (the counterfactual that savings estimate).

Weather is Met Éireann's hourly data for the three stations, committed in
`tools/simulator/data/met-eireann-hourly-2024-11-01_2025-12-31.csv` (CC BY 4.0).

## How detection is run

As the platform runs it: one job per non-working day as its file arrives, evaluating the run of non-working days up
to it, trained on the 8 weeks before, with every earlier candidate's days excluded from training. Each job is a
manifest and extract shaped like core-api's, through the worker's own `detection.run`. Nobody dismisses false
positives, the conservative case for training exclusions.

## How it is scored

[`score.py`](src/evaluation/score.py) has the exact definitions. In short:

- **Events** are the non-working days a fault changed. HVAC schedules and lights left on are this detector's
  targets; baseload creep belongs to `AFTER_HOURS_BASELOAD_CREEP`, so an alert on it is neither a hit nor a
  false alarm.
- **Alerts** are one per run of non-working days; consecutive alerts about the same thing are one **case**, as
  the platform adds occurrences to an open case.
- **Delay:** from a fault's first affected non-working day to the morning its first alert is raised.
- **Baseline error** is out of sample: each week predicted by a model trained on the 8 weeks before it, both on
  days without any event, so it measures the model rather than the detector.

## Development split: first run (2026-11-22, documented defaults)

| Baseline, out of sample | Median | P90 |
|---|---|---|
| CV(RMSE) | 10.5 % | 15.5 % |
| abs(NMBE) | 0.2 % | 0.7 % |

All 50 buildings pass ASHRAE Guideline 14 out of sample.

| Detection, 37.4 building-years | |
|---|---|
| Target events: detected / missed | 94 / 22 (0.59 misses per building-year) |
| Cases: true / false | 98 / 8 (precision 0.93) |
| False alerts | 22 (0.59 per building-year) |
| Recall: HVAC schedule / lights left on | 1.00 / 0.53 |
| Recall by size: < 25 % / 25–50 % / 50–100 % / ≥ 100 % | 0.00 / 0.00 / 0.87 / 1.00 |
| Delay, median / P90 | 2 / 2 days (Saturday to Monday morning) |

Misses are the small lighting faults, as `rel_threshold = 0.5` intends. **Every false alarm is a model
failure, not noise**, in one of two ways:

1. **No non-working days left to learn from.** After a fault over many weekends, every non-working day in the
   8-week training window is an excluded candidate day. The model has no data for its 24 non-working
   indicators and predicts below zero, and each weekend it then flags is excluded in turn (BEN-05: 11 false
   alarms in a row).
2. **A temperature segment with almost no data.** In BEN-46's training, the unoccupied 15–20 °C segment had
   2 hours, giving a slope of −24.8 kWh/°C; on a 17 °C Saturday afternoon the prediction fell to −60 kWh.
   CalTRACK's hourly method merges temperature bins with fewer than 20 hours into their neighbour for this
   reason.

Both are fixed in segment 6b, then tuned on this split only.

## 6b-1: model fixes, same thresholds (2026-11-22)

What the fixes alone change, before any tuning:

1. **Sparse temperature segments merged** (CalTRACK's hourly rule, [analytics §2](../../docs/analytics.md#towt)).
2. **Fewer than 2 complete non-working training days:** those days are skipped, not judged.
3. **The training window reaches back** up to 16 weeks for 4 usable non-working days (core-api,
   `DetectionWindows.training`). Fix 2 alone wasn't enough: skipped days aren't candidates, so they aren't
   excluded, and BEN-39's still-faulty July weekends then trained the next windows as "normal". Its next HVAC
   fault in August was flagged on one day of two and missed. With the window reaching back, those weekends
   are judged and excluded as before.

| Development split | 6a | Fixes 1+2 | Fixes 1+2+3 |
|---|---|---|---|
| CV(RMSE), median / P90 | 10.5 % / 15.5 % | 9.0 % / 12.4 % | 9.0 % / 12.4 % |
| False alerts (per building-year) | 22 (0.59) | 1 (0.03) | 1 (0.03) |
| False cases | 8 | 1 | 1 |
| Case precision | 0.93 | 0.99 | 0.99 |
| Recall: HVAC / lighting | 1.00 / 0.53 | 0.99 / 0.53 | 1.00 / 0.53 |
| Event recall / F1 | 0.81 / 0.87 | 0.80 / 0.89 | 0.81 / 0.89 |

**21 of 22 false alerts were the model, not the thresholds.** The one left (BEN-05, 17–18 May) is a third
mechanism: "unoccupied" mixes working days' HVAC shoulder hours (pre-heat before opening, run-on after closing),
whose load depends on temperature, with non-working days, whose load hardly does; the shared slope above 15 °C,
learnt from the shoulder hours, pulled a 23 °C Saturday's prediction below zero. An experiment giving
non-working days' unoccupied hours their own temperature terms removed it (0 false alerts) but missed one more
lighting fault (recall 0.80, F1 0.89): a trade, not a clear gain, so it isn't adopted.

## 6b-2: tuning on the development split (2026-11-23)

`make tune`, i.e. `evaluation tune`: both TOWT variants over the whole threshold grid, each combination re-run
chronologically from scratch (exclusions depend on what earlier thresholds flagged). Selection rule
([`tune.py`](src/evaluation/tune.py)): within 0.25 false cases per building-year, highest event recall; then
fewer false cases; then the simpler shared model; then the more conservative thresholds.

The first grid (rel 0.2–0.5, min hours 2–6) put its best combination on its lower edge, and recall barely moved
with `rel_threshold`. The missed lighting faults exceeded their day's expectation by 25–68 % with **no hour above
the 95 % band**: the band's single σ is dominated by occupied working hours, so it is wide on a quiet weekend
night, and `min_hours_above` was the real limit. The grid was extended to rel 0.1–0.5 and min hours 0–6
(180 combinations).

| Best within the budget | Shared temperature terms | Separate non-working terms |
|---|---|---|
| Thresholds (rel / abs kWh / min hours) | 0.2 / 15 / 1 (0.1–0.2 tie) | **0.1 / 15 / 0** |
| Event recall (lighting) | 0.853 (0.638) | **0.983 (0.957)** |
| False cases (per building-year) | 3 (0.08) | **1 (0.03)** |
| Same thresholds as the right-hand column | recall 0.974, **75 false cases (2.0)** | |
| CV(RMSE) median / P90 | 9.0 % / 12.4 % | 8.9 % / 12.3 % |

With shared terms, low thresholds flood: on non-working days the slope learnt from weekday shoulder hours moves
the prediction with the weather. Separate terms hold one false case down to rel 0.1 with the hour criterion off.
Of the two events still missed, BEN-20-F3 adds about 5 kWh a day to a 24 kWh weekend (under `abs_threshold`) and
BEN-23-F3 is a 13 % fault over 4 days. The false case (BEN-44, late May) is a prediction falling to zero on warm
weekends: extrapolation is still the residual failure.

**Adopted as the detection defaults** (2026-11-23), the model and the thresholds together: `separate_non_working`
in `detection.run`, and `rel_threshold` 0.1, `abs_threshold_kwh` 15, `min_hours_above` 0 in core-api's
`AnalysisProperties`. 0.1 is the floor of the tuning, not extended further: of the two events still missed, one
adds about 5 kWh a day and stays under `abs_threshold` at any `rel_threshold`, and the simulator's 2–6 % noise
flatters thresholds this low. The test split is scored once, in 6f.

## 6b-3: runs across days that couldn't be judged (2026-11-24)

The rule ([analytics §3](../../docs/analytics.md#non_working_day_high_usage-mvp)): inside one run of non-working
dates, a day skipped for `INCOMPLETE_DATA` between two flagged days no longer breaks the run. It is part of the
candidate's span, listed in `unassessed_days`, and adds no evidence.

The benchmark now reproduces the HDF gap it was found on: the four half-hour intervals per meter whose end wall
time repeats at the autumn clock change are dropped, as the platform rejects them (ADR-0019). That leaves 22 of
25 hours complete on 26 Oct 2025, so the day is skipped, as on the live stack.

**Effect on the development split, thresholds fixed at 6b-2's: none.** Recall 0.983, 1 false case, delay 2
days, before and after; no alert bridges an unjudged day. Of the split's 28 incomplete non-working days, one has
fault days on both sides, and neither neighbour was flagged (a 10 % creep). The case the rule exists for, the
clock change, is on 26 Oct 2025, in the test split: it shows there in 6f, and on the live not-fixed story now.

## 6c-1: verification against the truth (2026-11-24)

`make evaluate-verification`, i.e. `evaluation verify` ([`verify.py`](src/evaluation/verify.py)): every fault
that became a case (an alert before its claimed fix, production detection defaults) is verified as core-api would:
baseline the 8 weeks before the case's first affected day, reporting from the day after the fix with up to two
extensions, the extract excluding every alert's days. Recovery is compared with what really happened after the
fix; savings with the counterfactual "fault persisted" minus metered, over the reporting days actually used. A
verification counts only if its reporting period ends inside the split. Development split: 98 verifications.

| Development split | Shared terms | Separate non-working terms | Separate, `abs_threshold_kwh` 10 |
|---|---|---|---|
| Recovery exactly right | 0.857 | 0.939 | **0.969** |
| Closed although the fault is still there | 1 | 3 | **0** |
| Recovered but reopened | 9 | 0 | **0** |
| Savings claimed while the fault persists | 0 | 0 | 0 |
| ESTIMATED: median abs error / bias | 3.6 % / −0.7 % | 2.5 % / +0.6 % | |
| ESTIMATED: 90 % CI coverage | 0.64 | 0.67 | |
| INDICATIVE: median abs error | 5.7 % | 3.9 % | |

- **Shared terms reopen recovered cases:** 9 of 75 judged `PARTIALLY_RECOVERED`, the weekday shoulder-hour slope
  moving weekend predictions with the weather, as in detection.
- **The three cases closed too early** are lights left partly on, 10–12 kWh a day still (32–39 % of the fault).
  The `RECOVERED` limit is max(0.1 × F, `abs_threshold_kwh`); with 15 kWh the floor decides for small faults.
  At 10 or 5 kWh all three stay open and no recovered case is reopened (identical results).
- **WORSENED → NOT_RECOVERED (3 of 5)** is by design: with fewer than 8 fault days, WORSENED isn't claimed
  (analytics §4.2); the case is reopened either way.
- **The ESTIMATED interval is too narrow**, not the estimate wrong: errors are small, but systematic, while the
  bootstrap only resamples days. Without a temperature term (4–7 fault days), coverage is 0.59 at 4.6 % median
  error, the fault period's weather differing from the reporting period's; with it (≥ 8), 0.78 at 1.2 %. A
  half-width about 1.8 times wider would cover 90 %.

**Adopted (6c-2):** verification fits TOWT with the separate non-working terms and `abs_threshold_kwh` 10
(core-api `VerificationProperties`); detection's stays 15. Recovery on the development split: 0.969 exact, none
closed early, none reopened wrongly.

## 6c-2: calibrating the ESTIMATED interval (2026-11-24)

Baseline, recomputed at 10 kWh with the separate terms: 60 `ESTIMATED` savings, median absolute error 2.5 %, the
nominal 90 % bootstrap interval covering **66.7 %** of true savings at a median width of 6.8 % of the estimate.

`make calibrate`, i.e. `evaluation calibrate` ([`calibrate.py`](src/evaluation/calibrate.py)): split-conformal
calibration of the bootstrap half-widths, which stay the raw interval. A case's score is its error in raw
half-widths, on the side the truth lies; the scale is the ⌈0.9 (n + 1)⌉-th smallest score of the calibration set.

**Independent data.** Coverage is reported only where the scale wasn't fitted: buildings in two folds (odd and even
numbers), each fold checked with the other's scale.

| Calibrated on | Checked on | `ci_scale` | Cases | Raw coverage | Raw width | Calibrated coverage | Calibrated width |
|---|---|---|---|---|---|---|---|
| odd buildings (36) | even | 2.847 | 24 | 0.625 | 6.6 % | 1.000 | 18.7 % |
| even buildings (24) | odd | 2.099 | 36 | 0.694 | 7.8 % | 0.889 | 16.3 % |

Held out, each case with the other fold's scale:

| Group | Cases | Raw coverage | Raw width | Calibrated coverage | Calibrated width |
|---|---|---|---|---|---|
| All | 60 | 0.667 | 6.8 % | **0.933** | 18.0 % |
| Temperature term (≥ 8 fault days) | 23 | 0.783 | 5.4 % | 0.957 | 13.1 % |
| No temperature term (4–7 fault days) | 37 | 0.595 | 7.3 % | 0.919 | 19.9 % |
| HVAC weekend schedule | 30 | 0.633 | 7.2 % | 0.933 | 19.6 % |
| Lights left on | 30 | 0.700 | 6.2 % | 0.933 | 15.5 % |

**Production `ci_scale` = 2.099**, fitted on all 60 development cases (median width 14.2 %). The development
split's 0.90 with it is in-sample, so not a result; the test split checks it once, in 6f. The two folds' scales
(2.85 and 2.10) differ because each fold is small: the scale itself is uncertain at this number of cases.

**What the 90 % applies to.** `ESTIMATED` savings of cases like these: simulated offices; HVAC weekend schedules
and lights left on; 4+ fault days over 2+ weeks; a 14-day reporting period, extended at most twice. Over many such
cases, about 90 % of true savings fall inside: a frequency, not a probability for one case. It isn't guaranteed
within a subgroup (the held-out figures above are estimates from 23–37 cases), and it isn't known for real
buildings. `INDICATIVE` savings have no interval.

## 6d: the LightGBM challenger, development split (2026-11-24)

`make challenger` ([`challenger.py`](src/evaluation/challenger.py)). Same feature table for both models
([`analytics.features`](../../services/analytics/src/analytics/features.py), ADR-0012); the challenger adds the 24-hour
rolling temperature and a daylight flag, never lagged consumption. The ship rule is decided on held-out weeks, once,
in 6f; here the challenger is only tuned and compared provisionally.

**Hyperparameters** by out-of-sample baseline error (25 settings, extended downwards when the first grid's best was
its smallest corner): 5 leaves, 150 trees, learning rate 0.05, median CV(RMSE) 8.2 %; neighbouring settings
8.2–8.4 %. One finding first: with LightGBM's default categorical handling (100 rows per category group), the
hour-of-week slot, about 8 rows per slot in 8 training weeks, couldn't be split on at all, and CV(RMSE) was 36 %;
allowing groups of 5 gives 8 %.

| Development split | TOWT (production) | LightGBM | Better |
|---|---|---|---|
| Baseline CV(RMSE), median / P90 | 8.9 % / 12.3 % | 8.2 % / 10.5 % | LightGBM, on 44 of 50 buildings |
| Relative CV(RMSE) improvement | | +8.7 % | short of the ship rule's 10 % |
| Detection thresholds (rel / abs / min hours) | 0.1 / 15 / 0 | 0.1 / 15 / 0, own grid | |
| Event recall (lighting) | 0.983 (0.957) | 0.983 (0.957) | tie |
| False cases (per building-year) | 1 (0.03) | 3 (0.08) | TOWT |
| Verification: recovery exactly right | 0.969 | 0.929 | TOWT (LightGBM reopened 3 recovered cases) |
| ESTIMATED median abs error | 2.5 % | 3.0 % | TOWT |
| ESTIMATED raw interval coverage (width) | 0.667 (6.8 %) | 0.683 (8.0 %) | |
| Own `ci_scale`; held-out coverage (width) | 2.099; 0.933 (18.0 %) | 1.676; 0.933 (14.7 %) | LightGBM: narrower at equal coverage |

**Provisional verdict: TOWT stays**, for detection and for verification. LightGBM fits normal hours better, but not by
the 10 % the ship rule asks, and the better fit doesn't carry over: on non-working days, which is what detection
and verification judge, it raises more false cases and reopens recovered ones. Its one clear advantage is a
narrower calibrated savings interval. Both go into 6f, where the test split decides once.

## 6e-1: `AFTER_HOURS_BASELOAD_CREEP`, development split (2026-11-24)

`make tune-creep`, i.e. `evaluation tune-creep` ([`creep_tune.py`](src/evaluation/creep_tune.py)); the detector is
[`analytics.creep`](../../services/analytics/src/analytics/creep.py) (docs/analytics.md §3): the weekly 10th
percentile of night-time kW, a Theil–Sen line through the weeks, a candidate when its rise exceeds `creep_min_rise`.
It runs once a week (the job ending on a Sunday), needs no baseline model, and its candidates aren't excluded from
training. One week's impact, the rise in kW times 168 h, is its `excess_kwh`. The weekend detector's results are the
same in every combination (recall 0.983, 1 false case). 17 baseload creeps on the development split.

The first grid (3–6 weeks, rise 0.1–0.3) put its best on its edge (6 weeks, 0.1: recall 0.82, 0 false), and showed a
second problem: **48 cases were lights left on**, a step in the night load, which a Theil–Sen line also rises
through. Those faults mostly have a weekend case already. Extended grid, with an optional step condition (no
candidate when one week-to-week jump is more than half the rise):

| Weeks | Min rise | Max step | Recall | Cases: true / other fault / false | Median delay (max) |
|---|---|---|---|---|---|
| 6 | 0.075 | — | **1.000** | 16 / **53** / 2 | 25 (41) days |
| 8 | 0.075 | — | 0.941 | 16 / 43 / 0 | 27 (41) |
| 8 | 0.075 | 0.5 | 0.882 | 15 / **1** / 0 | 32 (41) |
| 8 | 0.05 | 0.5 | 0.882 | 15 / 2 / 0 | 32 (41) |
| 6 | 0.1 | 0.5 | 0.765 | 13 / 1 / 0 | 29 (55) |

The selection rule counts only false cases against the budget, so it picks 6 weeks / 0.075 without the step
condition: every creep found, but 53 lighting faults reported a second time as creep (1.4 per building-year). With
the step condition, 1 such case and recall 0.88. Which one becomes the default is decided with the case flow (6e-2).

Also: at the weekend detector's tuned `rel_threshold` 0.1, a base load 10 % higher already flags weekends, so a
creep can open a weekend case before the creep detector raises its own (benchmark: weekend alerts on creep days
are "other anomaly" for that detector).

## 6e-2: baseload creep through the case flow (2026-11-26)

**Defaults chosen (B):** a case about another fault counts against the false-alarm budget like a false one, so the
creep detector runs with **8 weeks, a 7.5 % rise, the step condition at 0.5**: 15 of 17 creeps found, no false case,
one light left on reported again as creep, median delay 32 days. `make tune-creep` applies the same rule (shown
above, the rule picks it). Option A, the rule counting false cases only (6 weeks / 7.5 %, no step condition), found
every creep but reported 53 lights-left-on faults a second time. The weekend detector is the same either way.

core-api now sends the creep parameters, so the detector runs in production; candidates of this type open
`AFTER_HOURS_BASELOAD_CREEP` cases, priced by one week's impact, never excluded from training. Verification is
deferred in the case flow: `DEFERRED` verification, `VERIFICATION_DEFERRED` in the history, an email to the assignee
and energy managers, close-unverified at once.

## 6f-1: the test split, scored once (2026-11-27)

`make evaluate-test`, i.e. `evaluation final` ([`final.py`](src/evaluation/final.py)): October–December 2025, 12.6
building-years, everything frozen on the development split; the command refuses to run again into the same folder.
Full table: [`results/test.md`](results/test.md); summary data: [`results/test-summary.json`](results/test-summary.json).

| | Development | **Test** |
|---|---|---|
| Baseline CV(RMSE) median, TOWT | 8.9 % | **9.3 %** |
| Weekend recall (HVAC / lighting) | 0.983 (1.00 / 0.957) | **0.962** (1.00 / 0.923): 25 of 26 |
| False cases per building-year (budget 0.25) | 0.03 | **0.08** (1 case) |
| Detection delay, median | 2 days | **2 days** |
| Recovery exactly right; closed with the fault still there | 0.969; 0 | **0.970; 0** (33 verifications) |
| ESTIMATED median abs error | 2.5 % | **2.8 %** |
| Calibrated 90 % interval coverage (width) | 0.933 held out (18 %) | **0.870** (16.6 %), 23 cases |
| Raw bootstrap interval coverage | 0.667 | **0.739** |
| LightGBM CV(RMSE) gain over TOWT | +8.7 % | **+8.6 %**: ship rule not met |

- **The ship rule keeps TOWT** for detection and verification: LightGBM fits normal hours 8.6 % better, short of 10 %,
  with one more false case, one recovered case reopened and a larger savings error.
- **Coverage 0.87 on 23 cases** is within one standard error (about 0.06) of 90 %; the raw interval's 0.74 is not.
  The scale holds on unseen weeks, to the precision this many cases allow.
- **The clock change** (26 Oct 2025) is in this split: 18 alerts span a day that couldn't be judged.
- **Creep:** no baseload creep starts in the test split, so its recall is only measured on the development split
  (15 of 17); the one creep case here is a true one, begun earlier.
