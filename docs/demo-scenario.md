# Demo Scenario

This is the "golden path" the project is built around. In Phase 5 it becomes an automated end-to-end test
(`DemoScenarioIT`) that replays simulator data and asserts each step below.

## Setting

**Brightwater Consulting Ltd** (fictional), ~60 staff, three leased offices.

| Building | Code | Meters | Weather station | Facility manager |
|---|---|---|---|---|
| Dublin, Grand Canal Dock | `DUB-01` | 2 | Dublin Airport | Seán (`fm.dublin`) |
| Cork, Lapps Quay | `CRK-01` | 1 | Cork Airport | Aoife (`fm.cork`) |
| Galway, Eyre Square | `GWY-01` | 1 | Athenry | Niamh (`fm.galway`) |

Energy manager: Ciarán (`energy.manager`). Read-only: `viewer`. Office hours Mon–Fri 08:00–18:00; Irish
public holidays and a Christmas shutdown (24 Dec – 1 Jan) are non-working.

## Main timeline: Cork HVAC weekend fault

> Energy figures are illustrative. In the real run they come from the simulator (`make demo`), whose injected
> fault is the ground truth. With the committed weather extract, Cork uses 253 and 207 kWh on 3–4 Oct
> (normal ≈ 60), and the fault adds 340 kWh over the weekend.

| When (2026) | What happens | System state |
|---|---|---|
| **Fri 2 Oct, 17:30** | A BMS firmware update at `CRK-01` overwrites the weekend HVAC schedule with the weekday profile. *(Injected by the simulator.)* | — |
| Sat 3 – Sun 4 Oct | HVAC runs 07:00–19:00 on both days. Normal weekend ≈ 60 kWh/day; actual ≈ 230 kWh/day. | — |
| **Mon 5 Oct, 06:00** | Daily import picks up Sunday's HDF file. 48 intervals; data-quality checks pass. | Batch `COMPLETED` |
| Mon 5 Oct, 06:02 | Analysis: both weekend days exceed expected by > 150 %, above the 95 % band for 12 h each. | Job `COMPLETED` |
| Mon 5 Oct, 06:03 | `NON_WORKING_DAY_HIGH_USAGE` candidate; no open case for `CRK-01` + this type → new case, auto-assigned. Excess ≈ 340 kWh ≈ €85 per weekend → *High*. | **EN-2026-0001** `ASSIGNED` · ack by **Tue 6 Oct**, resolve by **Mon 12 Oct** |
| **Tue 6 Oct** | Aoife acknowledges. | `INVESTIGATING` |
| **Thu 8 Oct, 14:10** | Aoife restores the weekend setback and records root cause **`HVAC_SCHEDULE`**: "Weekend schedule overwritten by BMS firmware update". Action: "Restored setback; asked vendor to preserve schedules on updates". | `MONITORING` · reporting period **Fri 9 – Thu 22 Oct** (4 non-working days) |
| Sat 10 – Sun 18 Oct | Weekends back to ≈ 60 kWh/day. | — |
| **Fri 23 Oct, 06:05** | Thursday's data completes the period, and verification runs ([analytics §4](analytics.md#4-verification)). | Verification `COMPLETED` |
| Fri 23 Oct, 06:05 | **Recovery: `RECOVERED`.** Reporting excess ≈ 3 kWh/day (90 % CI −8 to 12) vs fault excess ≈ 170 kWh/day; 92 % of weekend hours inside the normal band. Normal baseline CV(RMSE) 14 %, NMBE 0.8 % (passes ASHRAE G14). | Case `VERIFIED` |
| | **Savings: `INDICATIVE`**, because the fault was observed on only **2** non-working days (≥ 4 across 2 weeks are needed for `ESTIMATED`). Indicative avoided ≈ 680 kWh over the reporting period; indicative annualised ≈ 19,200 kWh ≈ €4,800 ≈ 4.8 t CO₂ (at the demo's €0.25/kWh and 0.25 kgCO₂/kWh). No confidence interval is claimed. | |
| **Fri 23 Oct** | Ciarán reviews the before/after chart and closes the case. | `CLOSED` |

The headline message for this case is honest: "**confirmed fixed**; the saving is roughly 19 MWh/year,
**indicative**, based on one faulty weekend."

## Checking the story

`make demo-check` plays this story against a fresh stack (`make clean && make up` first) and checks every outcome
it states, with the real analytics worker doing the maths. It replays the files up to each checkpoint, acts as
the people in the story through the public API, and waits for the platform before going on:

1. up to Mon 5 Oct: case `EN-2026-0001`, `NON_WORKING_DAY_HIGH_USAGE`, High, assigned to Aoife, who acknowledges;
2. up to Thu 8 Oct 14:10: Aoife records the fix in a comment and resolves it (`HVAC_SCHEDULE`);
3. up to Fri 23 Oct: the verification is `RECOVERED` with an `INDICATIVE` saving within 15 % of the simulator's
   true 680 kWh, the case `VERIFIED`; Ciarán closes it;
4. the rest: Galway's registered workshop raised no case, and Dublin's meter 2 has one `DATA_QUALITY` case.

Afterwards the console at http://localhost:3000 shows the result: as `energy.manager`, one case needing attention
(Dublin's data-quality case) and Cork's fix as an indicative ≈ 19,300 kWh a year; as `fm.cork`, Cork only
([screenshot](img/console/overview.png)). `/cases/EN-2026-0001` shows the case's verification: `RECOVERED`, the
indicative saving with its fault days, and the before/after chart of the six days it judged
([screenshot](img/console/case.png)); `/buildings/CRK-01?from=2026-09-28&to=2026-10-11` shows the fault weekend
hour by hour ([screenshot](img/console/building.png)). The case page also downloads the verification report as a PDF
([page 1](img/console/report.png)).

`STORY=brightwater-oct-2026-not-fixed` checks secondary scenario 3 (`NOT_RECOVERED`, reopened once, savings
`NOT_ESTIMABLE` because the fault isn't recovered) and `STORY=gwy-sep-2026` secondary scenario 4 (`RECOVERED`,
`ESTIMATED` with a 90 % CI containing the true saving); each needs its own fresh stack. Times the platform takes from its own clock (case opening, SLA dates, emails)
are the day you run it, not the story's.

Last run (2026-11-19), all three green: Cork `RECOVERED` + `INDICATIVE` 707 kWh (truth 681; ≈ 19,970 kWh, €4,990
and 5.0 t CO₂ a year); the not-fixed variant `NOT_RECOVERED`, reopened (then still reported an `INDICATIVE`
−2,935 kWh a year, since reported as `NOT_ESTIMABLE`, analytics §4.3); Galway `RECOVERED` + `ESTIMATED`, 90 % CI
461–496 kWh around a true 469 kWh, its three faulty weekends one case with three occurrences.
Re-run of the not-fixed variant after savings became `NOT_ESTIMABLE` (2026-11-22): `NOT_RECOVERED` +
`NOT_ESTIMABLE` (`FAULT_NOT_RECOVERED`), no kWh, € or CO₂ figures in the API; `EN-2026-0001` back in
`INVESTIGATING`, reopened once; Aoife and Ciarán emailed "Fault still present: no saving confirmed yet."

After the 6b detection defaults (separate non-working temperature terms, `rel_threshold` 0.1, `min_hours_above` 0),
2026-11-23, all three green on fresh stacks and **no extra cases**: Cork 2 cases as before (`RECOVERED` +
`INDICATIVE` 711 kWh, truth 681); not fixed 2 cases (`NOT_RECOVERED`, `NOT_ESTIMABLE`); Galway 1 case
(`ESTIMATED`, 90 % CI 462–495 kWh around a true 469).

After the 6c verification defaults (separate temperature terms, 10 kWh recovery floor, calibrated interval),
2026-11-24, all three green: Cork `RECOVERED` + `INDICATIVE` 683 kWh (truth 681); not fixed `NOT_RECOVERED`,
`NOT_ESTIMABLE`, and the 24–26 Oct occurrence with 25 Oct not judged; Galway `ESTIMATED` 470 kWh, calibrated 90 %
interval 433–513 kWh (raw bootstrap 452–490, `ci_scale` 2.099) around a true 469.

**What the story runner doesn't check.** People in the story act as soon as the platform lets them, so the run
doesn't depend on the day it's started. In scenario 4, Niamh's leave is the story's background only: the runner
acknowledges her case at once, and no SLA is breached. SLA timing and its emails are integration tests, run
against a fixed clock:

| Part of the story | Checked by |
|---|---|
| An SLA is announced approaching, then breached, each exactly once; organisation non-working days count | `CaseSlaIT` |
| A breached SLA is emailed to the assignee and the energy manager | `NotificationIT` (`aBreachedSlaGoesToTheAssigneeAndTheEnergyManager`) |
| Three faulty weekends give `RECOVERED` + `ESTIMATED`, the 90 % CI containing the simulator's truth | `make demo-check STORY=gwy-sep-2026`, and `test_verification.py` |

This replaces the `DemoScenarioIT` first planned in Java: the story's point is the real analytics worker computing
real results, which a Java integration test would have to fake.

### Baseload creep (`STORY=crk-creep-2026`, Phase 6e)

Cork's night-time base load creeps up 5 % a week from Mon 3 Aug 2026: a controls change loses a little of the BMS
night setback every week. `make demo-check STORY=crk-creep-2026` checks:

1. up to Mon 17 Aug: case `EN-2026-0001`, `AFTER_HOURS_BASELOAD_CREEP`, **Low** (one week at the first alert's
   rise: about 46 kWh, €11), assigned to Aoife, who acknowledges;
2. up to Thu 3 Sep: Aoife records the fix and resolves it; the case collects the later weeks' alerts as
   occurrences;
3. up to Mon 7 Sep: the verification is `DEFERRED`, the history shows `VERIFICATION_DEFERRED`, and Ciarán closes the
   case as unverified after checking on site;
4. the rest: no other case is opened.

## Secondary scenarios (also covered by tests)

1. **Data gap on one of two meters.** `DUB-01` meter 2 misses 10 hours on Tue 13 Oct. The ingestion
   data-quality check opens a `DATA_QUALITY` case **for that meter** (Energy Manager). The hours are marked
   incomplete in the extract, so the building isn't falsely seen as "using less". The case is verified
   after 7 clean days for that meter. If both meters had failed, two cases would be opened and listed in one
   email.
2. **Planned activity.** Galway registers a client workshop on Sat 17 Oct 09:00–17:00. Expected
   consumption for those hours uses the working-day profile, so there's no false alarm. HVAC left on until
   23:00 would still be detected against the weekend profile. SLA working days are unchanged.
3. **Fix didn't work.** In a variant run the fault persists after "resolution". The result is
   `NOT_RECOVERED`; the case is reopened to `INVESTIGATING` with `reopen_count = 1`. Savings are
   `NOT_ESTIMABLE` (`FAULT_NOT_RECOVERED`): no kWh, € or CO₂ figures; the email says "Fault still present: no
   saving confirmed yet."
4. **Long-running fault → estimated savings.** Variant preset `gwy-sep-2026`: a Galway weekend fault
   starts Sat 5 Sep. It's detected Mon 7 Sep, but Niamh is on leave, so the SLA is breached and reminders
   go out (`CaseSlaIT`, `NotificationIT`; the story runner acknowledges at once, see above). It's resolved Tue 22 Sep after three faulty weekends (6 fault days across 3 weeks). The result is
   `RECOVERED` with savings **`ESTIMATED`** and a 90 % CI, checked against the simulator's truth.
5. **Late data revision.** An estimated read inside a completed verification is replaced by an actual
   read. The effective value changes, so the verification becomes `STALE` and re-runs. An *older* estimate
   re-sent later is stored but **doesn't** change anything.
6. **Analytics crash.** A fault-injection hook kills the analytics worker after it writes `results.json`
   and before it sends completion. On redelivery the result is reused and completion is sent; the case is
   opened exactly once.
7. **Clock change.** Sun 25 Oct 2026 has 50 half-hour intervals. If the sample shows the ambiguous hour
   can't be resolved, those rows are rejected and shown as a gap, not guessed. The day then can't be judged
   (22 of 25 hours complete), but it doesn't hide a fault around it: in the not-fixed variant, 24–26 Oct is one
   occurrence with evidence on 24 and 26 Oct and 25 Oct listed as not judged (`make demo-check
   STORY=brightwater-oct-2026-not-fixed` checks it).
