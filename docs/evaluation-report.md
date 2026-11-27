# Evaluation report (Phase 6)

How well the analytics service finds faults, judges fixes and estimates savings, measured on simulated buildings
whose faults are known ([analytics §5](analytics.md#5-evaluation-phase-6), [ADR-0012](adr/0012-statistical-baseline-before-ml.md)).
Everything was chosen on the **development split** (January–September 2025) and scored **once** on the **test
split** (October–December 2025). The working notes, every grid and the code are in
[evaluation/benchmark](../evaluation/benchmark/README.md); this is the summary.

> **Read these numbers as an upper bound.** The simulator's buildings are cleaner than real ones: 2–6 % meter
> noise, regular occupancy, faults of three clean kinds. Real buildings will miss more and alarm more. The value
> here is the method, and the failure cases it found and fixed.

## Results on the test split

| | Result | What it means |
|---|---|---|
| Baseline error, out of sample | CV(RMSE) median **9.3 %**, all 50 buildings within ASHRAE Guideline 14 | The normal-operation model predicts unseen weeks well |
| Weekend faults detected | **25 of 26** (HVAC 100 %, lights left on 92 %) | The one miss adds 12 kWh a day, under the 15 kWh floor |
| False cases | **1** in 12.6 building-years (0.08; budget 0.25) | About one false case per building every 12 years |
| Detection delay | median **2 days** | A Saturday fault is a case on Monday morning |
| Recovery judged right | **97 %** of 33 verifications; **none closed with the fault still there** | The costly error didn't happen |
| Savings error, `ESTIMATED` | median **2.8 %**, P90 10.7 % | Estimates are accurate |
| 90 % interval coverage | **0.87** of 23 cases (raw bootstrap: 0.74) | Within one standard error (0.06) of 90 % |
| LightGBM instead of TOWT? | **No**: 8.6 % lower CV(RMSE), short of the 10 % rule | The simpler model stays |

## 1. Benchmark and method

50 simulated offices (300–3,000 m², three Irish weather stations, 2024-11 to 2025-12), each with up to four
non-overlapping faults and a claimed fix: HVAC running on weekends, lights left on, base load creeping up. After
the fix the fault really ended, went on, got worse, or partly ended. Planned activities, meter gaps, the clock
change's rejected HDF rows and a Christmas shutdown are in the data too. The truth includes the counterfactual
"fault persisted" after every fix, so savings can be scored.

Detection runs as the platform runs it: one job per non-working day through the worker's own `detection.run`,
trained on the 8 weeks before (reaching back up to 16 when faults have eaten the weekends), earlier candidates
excluded from training. Verification runs on every fault that became a case, with core-api's periods and
extensions.

## 2. Baseline error

![Out-of-sample CV(RMSE) per building, TOWT against LightGBM](img/evaluation/baseline-error.png)

| Out of sample | Development | Test |
|---|---|---|
| TOWT CV(RMSE) median / P90 | 8.9 % / 12.3 % | 9.3 % / 12.6 % |
| LightGBM CV(RMSE) median / P90 | 8.2 % / 10.5 % | 8.6 % / 13.0 % |
| Buildings passing ASHRAE G14 (both models) | 100 % | 100 % |

LightGBM fits normal hours better on 42 of 50 buildings, but by 8.6 % on the median, not the 10 % ADR-0012 asks.

## 3. Detection

![Recall by fault size, development and test](img/evaluation/recall-by-size.png)

| Weekend detector (`NON_WORKING_DAY_HIGH_USAGE`) | Development | Test |
|---|---|---|
| Faults detected (recall) | 114 of 116 (0.983) | 25 of 26 (0.962) |
| HVAC on weekends / lights left on | 1.00 / 0.957 | 1.00 / 0.923 |
| Cases: true / other fault / false | 117 / 4 / 1 | 33 / 2 / 1 |
| False cases per building-year | 0.03 | 0.08 |
| Delay, median / P90 | 2 / 2 days | 2 / 3 days |

On the development split everything 25 % or more above a normal day is found; on the test split one 30 % fault
was missed. Every miss is small in absolute terms: on a building that uses 20–80 kWh on a weekend day, a fault
adding 4–13 kWh stays under the 15 kWh floor (gallery 7.1, 7.4).

**Baseload creep** (`AFTER_HOURS_BASELOAD_CREEP`): 15 of 17 found on the development split, no false case, one
light left on reported again as creep, median 32 days from the creep's start. No creep starts in the test split;
its one creep case is a true one begun earlier. The two misses rose 2.4–2.8 % a week, too slowly to clear 7.5 %
in 8 weeks before the fix (gallery 7.6).

## 4. Verification

| True outcome after the fix → judged | Recovered | Partly | Not recovered | Worsened |
|---|---|---|---|---|
| Recovered (dev 75, test 27) | **75 / 27** | 0 / 0 | 0 / 0 | 0 / 0 |
| Partly recovered (dev 4, test 2) | 0 / 0 | **4 / 1** | 0 / 1 | 0 / 0 |
| Not recovered (dev 14, test 4) | 0 / 0 | 0 / 0 | **14 / 4** | 0 / 0 |
| Worsened (dev 5, test 0) | 0 / – | 0 / – | 3 / – | **2** / – |

No case was ever closed while its fault was still there, and none was reopened while really fixed. Worsened faults
with fewer than 8 fault days are judged "not recovered" by design: without a temperature term a worse fault can't
be told from colder weather ([analytics §4.2](analytics.md#42-recovery-check)); the case is reopened either way.
No saving is claimed while a fault persists.

![Estimated savings against the truth](img/evaluation/savings-vs-truth.png)

`ESTIMATED` savings: median error 2.5 % (development) and 2.8 % (test). The interval needed calibrating: the
bootstrap resamples days, so it misses systematic error, mostly the fault period's weather differing from the
reporting period's.

![Interval coverage, raw and calibrated](img/evaluation/interval-coverage.png)

| `ESTIMATED` interval | Development, held out (60) | Test (23) |
|---|---|---|
| Raw bootstrap: coverage (median width) | 0.67 (6.8 %) | 0.74 (7.9 %) |
| Calibrated, `ci_scale` 2.099: coverage (median width) | 0.93 (18.0 %) | 0.87 (16.6 %) |

**What the 90 % means:** over many `ESTIMATED` savings like these, about 90 % of true savings fall inside. It is
not a probability for one case, isn't guaranteed per subgroup, and is unknown for real buildings
([analytics §4.3](analytics.md#43-savings-estimate)).

## 5. TOWT against LightGBM (ADR-0012)

| Held-out weeks | TOWT | LightGBM | Better |
|---|---|---|---|
| CV(RMSE) median | 9.3 % | 8.6 % | LightGBM, by 8.6 % (rule: ≥ 10 %) |
| Weekend recall | 0.962 | 0.962 | tie |
| False cases | 1 | 2 | **TOWT** |
| Recovery judged right | 0.970 | 0.939 | **TOWT** |
| `ESTIMATED` median error | 2.8 % | 3.2 % | **TOWT** |
| Calibrated interval coverage (width) | 0.87 (16.6 %) | 0.83 (17.6 %) | **TOWT** |

**TOWT stays for detection and verification.** LightGBM fits normal hours better, but detection and
verification judge non-working days and the excess over them, and there the simpler model raised fewer false
cases, judged recovery better and estimated savings more closely. Settings and development results: 5 leaves, 150
trees; its hour-of-week slot needed LightGBM's category grouping lowered from 100 rows to 5, or it couldn't be
learnt from 8 weeks (CV(RMSE) 36 % before, 8 % after).

## 6. What the benchmark changed

The first development run had 22 false alerts. All of them, and several misses, were mechanisms the benchmark made
visible; each was fixed, then re-measured with the thresholds held fixed.

| Found | Fix | Effect (development) |
|---|---|---|
| A temperature segment with 2 training hours gave −24.8 kWh/°C | Merge segments under 20 hours (CalTRACK) | False alerts 22 → 1, with the next two |
| No non-working day left in training after a long fault | Skip such days; reach back up to 16 weeks for 4 usable days | A missed HVAC fault found again |
| Weekday shoulder hours and weekends shared one temperature slope | Separate terms for non-working days, tuned with the thresholds | Recall 0.81 → 0.98 at 1 false case |
| A skipped clock-change day split a run, hiding a fault | Bridge `INCOMPLETE_DATA` days; keep span and evidence apart | 18 test alerts span such a day |
| A 15 kWh recovery floor closed a third-fixed light | Verification floor 10 kWh | Recovery 0.94 → 0.97, none closed early |
| The 90 % interval covered 67 % | Split-conformal `ci_scale` | 0.93 held out, 0.87 on test |
| Lights left on read as creep | Step condition on the creep line | 53 duplicate cases → 1 |

## 7. Failure-case gallery

Each chart shows a building's non-working days as the production detector judged them: the metered day, the
detector's expectation, the band up to its flag threshold (expected + max(10 %, 15 kWh)), and the true normal day.

### 7.1 Test miss: lights left on in a small building (BEN-50)

![BEN-50: faulty weekends just under the threshold](img/evaluation/gallery-test-miss-BEN-50-F4.png)

Lights left on from 4 October add about 12 kWh to a 50 kWh weekend day: 30 % more, but under the 15 kWh floor on
every day, so never flagged. The floor exists for noise; on a building this small it hides a real €3-a-day fault.
A floor relative to the building's own weekend variance would catch it.

### 7.2 Test false case: an expectation below normal (BEN-34)

![BEN-34: a normal weekend flagged](img/evaluation/gallery-test-false-BEN-34.png)

A real fault on 8–16 November is found correctly. On 29–30 November the expectation drops to 147–154 kWh against
a normal 171, the normal day clears the 10 % threshold, and a false case opens. Ten percent is a tight margin when
the expectation itself can be 14 % low; the tuned threshold traded this for the small lighting faults it catches.

### 7.3 Development false case: one unexcluded faulty Saturday (BEN-44)

![BEN-44: expectation drifting after a contaminated training window](img/evaluation/gallery-dev-false-BEN-44.png)

The worst failure, and a cascade. HVAC ran every weekend from 29 March. On 13 April a 6-hour meter gap made the
Sunday incomplete, so the flagged Saturday formed no two-day run, became no candidate, and was **not excluded from
training**: a 955 kWh day entered the baseline as normal. The expectation climbed (233 → 447 kWh) while the fault
went on, and after the fix the non-working temperature terms, fitted partly on that day, extrapolated on the warm
late-May weekends to −226 kWh: seven normal days flagged. **Follow-up:** exclude every flagged day from training,
candidate or not.

### 7.4 Development misses: a small building, and a short small fault (BEN-20, BEN-23)

![BEN-20: lights adding 4–5 kWh to a 20 kWh weekend day](img/evaluation/gallery-dev-miss-BEN-20-F3.png)

![BEN-23: a 13 % fault over two weekends](img/evaluation/gallery-dev-miss-BEN-23-F3.png)

Both are the floor again: 4–5 kWh on a 20 kWh weekend day, and 8–13 kWh over two weekends. In BEN-20 the unflagged
fault also enters training week by week, so the expectation creeps up towards it.

### 7.5 The largest savings errors

| Fault | Split | Kind, fault days | Estimate | Truth | Error | Calibrated interval |
|---|---|---|---|---|---|---|
| BEN-22-F1 | Development | HVAC, 6 | 1,768 kWh | 1,463 kWh | +21 % | 1,324–2,198 (covers) |
| BEN-31-F4 | Test | Lights, 4 | 508 kWh | 635 kWh | −20 % | 4–796 (covers) |
| BEN-03-F2 | Development | Lights, 4 | 504 kWh | 626 kWh | −19 % | 210–789 (covers) |

All three are faults seen on only 4–6 days, without a temperature term; their intervals are wide and cover the
truth, which is what calibration is for.

### 7.6 Creep missed: too slow for 8 weeks (BEN-14)

![BEN-14: night-time level rising 2.4 % a week](img/evaluation/gallery-creep-BEN-14-F3.png)

The night-time level rises about 2.4 % a week, mostly in the last two weeks before the fix; the 8-week line rises
less than 7.5 %. The detector is built for creeps it can see over two months, and says so.

## 8. Limits and next steps

- **Synthetic data flatters every number.** Next: run the same harness on real smart-meter data, the Building Data
  Genome Project 2 or the CER Smart Metering Trial (ISSDA; SME participants, not redistributable), with faults
  injected into real baselines so the truth stays known.
- **Exclude every flagged day from training**, not only candidates' (7.3).
- **A per-building absolute floor** from the building's own weekend variance, in place of 15 kWh for every
  building (7.1, 7.4).
- **Creep verification and its post-fix lag:** creep cases are closed as unverified after an on-site check, and the
  8-week window can still flag the week after a fix ([analytics §3](analytics.md#after_hours_baseload_creep-phase-6)).
- **LightGBM** isn't shipped; its narrower calibrated interval is the one result worth revisiting with real data.

Reproduce: `make benchmark-data`, then `make evaluate`, `make tune`, `make evaluate-verification`, `make calibrate`,
`make challenger`, `make tune-creep` (development); `make evaluate-test` once; figures with `evaluation report`.
