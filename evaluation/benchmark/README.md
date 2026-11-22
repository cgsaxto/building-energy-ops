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
