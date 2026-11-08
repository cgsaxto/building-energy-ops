# Demo Scenario

This is the "golden path" the whole project is built around. In Phase 5 it becomes an automated
end-to-end test (`DemoScenarioIT`) that replays simulator data and asserts every step below.

## Setting

**Brightwater Consulting Ltd** (fictional), ~60 staff, three leased offices.

| Building | Code | Floor area | Weather station | Facility manager |
|---|---|---|---|---|
| Dublin, Grand Canal Dock | `DUB-01` | 1,200 m² | Dublin Airport | Seán (demo user `fm.dublin`) |
| Cork, Lapps Quay | `CRK-01` | 800 m² | Cork Airport | Aoife (demo user `fm.cork`) |
| Galway, Eyre Square | `GWY-01` | 600 m² | Athenry | Niamh (demo user `fm.galway`) |

The energy manager, Ciarán (`energy.manager`), owns thresholds, tariffs and case closure. The finance
director has read-only access (`viewer`).

Office hours are Mon–Fri 08:00–18:00. Irish public holidays are non-working days, plus a company
Christmas shutdown configured as extra non-working days.

## Timeline

> Energy figures are illustrative. In the real run they come from the simulator, whose injected fault
> defines the ground truth.

| When (2026) | What happens | System state |
|---|---|---|
| **Fri 2 Oct, 17:30** | A BMS firmware update at `CRK-01` overwrites the weekend HVAC schedule with the weekday profile. *(Injected by the simulator; the platform doesn't know.)* | — |
| Sat 3 – Sun 4 Oct | Cork runs heating and ventilation 07:00–19:00 on both days. Normal weekend use ≈ 60 kWh/day; actual ≈ 230 kWh/day. | — |
| **Mon 5 Oct, 06:00** | The daily import picks up Sunday's HDF file from the drop bucket. 48 intervals per meter; data-quality checks pass. | Import batch `COMPLETED` |
| Mon 5 Oct, 06:02 | core-api requests analysis for the imported dates. The analytics service fits each building's baseline and runs the detectors. For `CRK-01`, both weekend days exceed the expected value by > 150 % and sit above the 95 % prediction band for 12 h each. | Analysis job `COMPLETED` |
| Mon 5 Oct, 06:03 | An anomaly candidate `NON_WORKING_DAY_HIGH_USAGE` arrives. No open case exists for `CRK-01` + this type, so a new case is opened and auto-assigned to the building's facility manager. Excess ≈ 340 kWh ≈ €85 per weekend, so severity is *High*. | Case **EN-2026-0001** `ASSIGNED` · acknowledge by **Tue 6 Oct**, resolve by **Mon 12 Oct** |
| Mon 5 Oct, 06:03 | Aoife gets an email with a chart: actual vs expected, Sat–Sun. | — |
| **Tue 6 Oct** | Aoife acknowledges the case. | `INVESTIGATING` |
| **Thu 8 Oct, 14:10** | On site she finds the BMS weekend schedule set to the weekday profile, restores the weekend setback and records: root cause **`HVAC_SCHEDULE` — "Weekend schedule overwritten by BMS firmware update"**, action "Restored weekend setback schedule; asked vendor to preserve schedules on future updates". | `MONITORING` · reporting period **Fri 9 – Thu 22 Oct** (14 days, 4 non-working days) |
| Sat 10 – Sun 18 Oct | Weekends back to ≈ 60 kWh/day. | — |
| **Fri 23 Oct, 06:05** | Thursday's data arrives, completing the reporting period. Verification runs (see [analytics §4](analytics.md#4-verification-measurement--verification)). | Verification `COMPLETED` |
| Fri 23 Oct, 06:05 | Result: **IMPROVED**. Non-working-day avoided energy ≈ 680 kWh over the period (90 % CI 610–750); consumption is back inside the normal-operation band. Annualised over ~113 non-working days/year ≈ 19,200 kWh, ≈ €4,800, ≈ 4.8 t CO₂ (at the demo's €0.25/kWh and 0.25 kgCO₂/kWh). Baseline model quality: CV(RMSE) 14 %, NMBE 0.8 % (passes the ASHRAE Guideline 14 hourly criteria). | Case `VERIFIED` |
| **Fri 23 Oct** | Ciarán reviews the before/after chart and closes the case. | `CLOSED` |

## Secondary scenarios (also covered by tests)

1. **Data gap.** `DUB-01`'s meter misses 10 hours on Tue 13 Oct (simulated comms failure). The
   data-quality detector opens a `DATA_QUALITY` case for the energy manager rather than the facility
   manager. It's verified once 7 consecutive days arrive complete.
2. **Expected activity, so no false alarm.** Galway hosts a Saturday client workshop on 17 Oct. Niamh
   registers it beforehand as a *planned activity*; that day is excluded from detection and from
   baseline training.
3. **Fix didn't work.** In a variant run, the simulator keeps the fault active after "resolution".
   Verification returns `NO_CHANGE`, and the case is reopened to `INVESTIGATING` with `reopen_count = 1`.
4. **Late data revision.** ESB re-issues an estimated reading as an actual reading for a day inside a
   completed verification. The reading gets a new revision, the verification is marked `STALE`, and it
   is re-run automatically.
5. **Clock change.** Sun 25 Oct 2026 (Irish Summer Time ends) has 50 half-hour intervals. Import,
   baseline and daily totals handle it correctly.
