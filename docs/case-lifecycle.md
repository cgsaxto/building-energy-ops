# Case Lifecycle

## State machine

```mermaid
stateDiagram-v2
    [*] --> OPEN: anomaly candidate (no open case for subject+type)
    OPEN --> ASSIGNED: auto-assign / energy manager assigns
    ASSIGNED --> INVESTIGATING: facility manager acknowledges
    INVESTIGATING --> MONITORING: resolve (root cause + action recorded)
    MONITORING --> VERIFIED: recovery RECOVERED
    MONITORING --> INVESTIGATING: recovery NOT_RECOVERED / PARTIALLY_RECOVERED / WORSENED (reopen)
    MONITORING --> MONITORING: recovery INSUFFICIENT_DATA (period extended, max 2×)
    VERIFIED --> CLOSED: energy manager accepts
    VERIFIED --> INVESTIGATING: re-verification after revised readings no longer RECOVERED
    MONITORING --> CLOSED: energy manager closes as UNVERIFIED (after 2 extensions, or at once if verification is deferred)

    OPEN --> DISMISSED
    ASSIGNED --> DISMISSED
    INVESTIGATING --> DISMISSED

    CLOSED --> [*]
    DISMISSED --> [*]
```

### Transition rules

| From → To | Who | Guard / side effects |
|---|---|---|
| OPEN → ASSIGNED | System / Energy Manager | Assignee must be assigned to the building (or be the Energy Manager) |
| ASSIGNED → INVESTIGATING | Assignee | Records `acknowledged_at`; stops the acknowledge SLA |
| INVESTIGATING → MONITORING | Assignee | `root_cause` ∈ taxonomy, `action_taken` non-empty, `resolved_at` ≤ now. Schedules a verification ([VER-01](requirements.md#26-verification--ver)) |
| MONITORING → VERIFIED | System | `recovery_outcome = RECOVERED`. The savings status (`ESTIMATED`, `INDICATIVE`, `NOT_ESTIMABLE`) is recorded but **doesn't gate** the transition ([ADR-0014](adr/0014-verification-recovery-and-savings.md)) |
| MONITORING → INVESTIGATING | System | `recovery_outcome` ∈ {`NOT_RECOVERED`, `PARTIALLY_RECOVERED`, `WORSENED`}; `reopen_count += 1`; assignee notified; resolve SLA restarts |
| MONITORING → MONITORING | System | `recovery_outcome = INSUFFICIENT_DATA`; reporting period extended by 7 days (max 2 times): the verification module schedules the longer period itself, and after the second extension the case waits for the energy manager |
| VERIFIED → CLOSED | Energy Manager | — |
| VERIFIED → INVESTIGATING | System | Revised readings inside the verified periods re-ran the verification (VER-06) and it is no longer `RECOVERED` (`INSUFFICIENT_DATA` leaves it `VERIFIED`); `reopen_count += 1`; resolve SLA restarts. A `CLOSED` case stays closed; the people are told |
| MONITORING → MONITORING | System | **Verification deferred** (Phase 6e): the case's type isn't verified from readings yet (`AFTER_HOURS_BASELOAD_CREEP`). The verification is recorded as `DEFERRED` with its reason, the history gets `VERIFICATION_DEFERRED`, and the assignee and energy managers are emailed to check on site |
| MONITORING → CLOSED | Energy Manager | After 2 extensions, or at once when the verification is deferred; `verification_outcome = UNVERIFIED`, note required |
| OPEN / ASSIGNED / INVESTIGATING → DISMISSED | Assignee or Energy Manager | `dismiss_reason` ∈ {`FALSE_POSITIVE`, `EXPECTED_ACTIVITY`, `DATA_ISSUE`}; note required |

**Actions that don't change state:** reassign, comment, attach a photo or document (S3; optional in Phase 7 — until then, a comment records the evidence, e.g. "weekend HVAC schedule fixed", and verification checks it against the readings), add an
occurrence (a new candidate for the same building and type while the case is open).

**`DATA_QUALITY` cases** use the same machine, with **one case per meter** ([ADR-0008](adr/0008-postgresql-flyway-jpa.md)).
Their "verification" is 7 consecutive complete, clean days for *that* meter, from the day after resolution:
each day has every interval and no data-quality finding. Recovered → `VERIFIED`; problem recurs (a gap, a
flagged day, or a meter that stays silent past the 3-day grace) → reopened. core-api decides it from the
readings and findings, without an analysis job, and there is no savings estimate.

The state machine is a plain domain class (enum + transition table + guards) with no framework,
unit-tested exhaustively ([ADR-0003](adr/0003-modular-monolith-spring-modulith.md)).

## Opening cases

How detections become cases (Phase 4b). Values marked *configurable* live under `energyops.cases.*`.

| Rule | Detail |
|---|---|
| Sources | `AnomalyDetected` (analysis) and `DataQualityIssueFound` (ingestion). Each becomes an **occurrence** of a case, stored in the cases module's own `case_occurrence` table. |
| One open case per subject and type (CASE-01) | If the subject (building, or meter for `DATA_QUALITY`) has an open case of that type, the detection is added to it as an occurrence; otherwise a new case is opened. A closed or dismissed case is never reused. |
| Severity (CASE-04) | The candidate's excess kWh × the building's **day rate** on the candidate's first day, counted as one week's cost: a candidate covers one run of non-working days, at most a long weekend. Without a tariff, the *configurable* fallback rate (€0.25/kWh) is used. Low < €20 ≤ Medium < €75 ≤ High (*configurable*). The demo's 335 kWh weekend is €84 → High. |
| Data-quality severity | Findings carry no cost; their cases are **Medium** (*configurable*). |
| Occurrences | Raise the case's severity if they are more severe, never lower it. SLA due dates stay those set at opening. |
| Auto-assignment (CASE-02) | Consumption anomalies → the building's facility manager, data quality → the energy manager, **if there is exactly one** who still holds the role in the staff directory ([ADR-0022](adr/0022-staff-directory-from-tokens.md)). With none or several, the case stays `OPEN` for the energy manager to assign. |
| Reference | `EN-<year>-<nnnn>`, numbered per Europe/Dublin calendar year of opening. |
| Opening time | The time the case is opened, which drives the SLA dates. In the demo replay this is the real current time, not the simulated delivery date. |
| Idempotency and concurrency | A detection already recorded as an occurrence is skipped, so an event delivered again changes nothing. Detections for one subject are serialised by a transaction-scoped advisory lock; the partial unique index on open cases is the backstop. |
| History (AUD-01) | `OPENED`, then `ASSIGN` if auto-assigned, then `OCCURRENCE_ADDED` per later detection, in `case_event`, which is append-only and ordered by an identity column. |

## Notifications (NOT-01)

| Event | Email to | Grouping |
|---|---|---|
| Case opened and auto-assigned | The assignee | One email per assignee, building and import: every case one import opened for one building |
| Case assigned or reassigned by the energy manager | The new assignee | One email per assignment |
| SLA approaching | The assignee (the energy manager if the case is unassigned) | One per case, SLA and due date |
| SLA breached | The assignee and every energy manager | One per case, SLA and due date |
| Import failed (whole file rejected) | Every energy manager | One per batch |
| Analysis job failed (watchdog gave up) | Every energy manager | One per job |
| Verification result | The assignee who resolved the case and every energy manager | One per verification; recovery and savings stated separately (ADR-0014), an indicative saving with its number of fault days and no CI |

Listeners add one row per item and recipient to `notification`; a redelivered event adds nothing. A sender runs
every 30 s and emails each group once its newest item is a minute old, so a group isn't split while an import is
still being processed. Delivery is at least once; failures are retried on later runs, up to 5 attempts. Someone
without an email address in the staff directory is skipped. Emails are plain text and link to the case.

## Root-cause taxonomy

| Code | Example |
|---|---|
| `HVAC_SCHEDULE` | Weekend or holiday schedule wrong or overwritten |
| `HVAC_FAULT` | Valve stuck open, simultaneous heating and cooling |
| `LIGHTING_SCHEDULE` | Lighting controls not switching off |
| `EQUIPMENT_LEFT_ON` | Heaters, kitchen equipment, server-room overflow |
| `OCCUPANCY_CHANGE` | New weekend shift, which may need a baseline update |
| `METER_OR_DATA` | Meter fault or wrong MPRN mapping |
| `OTHER` | Free-text explanation required |

## Working-day SLAs

| Severity | Acknowledge within | Resolve within |
|---|---|---|
| High | 1 working day | 5 working days |
| Medium | 2 working days | 10 working days |
| Low | 5 working days | 20 working days |

- Counted from `opened_at` in `Europe/Dublin`. Day 0 is the opening day.
- Working days come from the **organisation working calendar**: Saturdays, Sundays, **Irish public
  holidays** and organisation non-working days are excluded. The energy manager manages the organisation's days
  at `/api/v1/organisation/non-working-days` (BLD-05, audited). A change applies from then on: SLA dates already
  set aren't recomputed, so a shutdown is best entered before it starts. Building planned activities (e.g. a Saturday
  event) do **not** change it ([ADR-0010](adr/0010-irish-working-day-calendar.md)).
- The SLA job (daily 08:00, ShedLock) emits `CaseSlaApproaching` one working day before a due date (or on the
  due date itself, so a case opened after the morning run still gets its warning) and `CaseSlaBreached` after it.
  The clock runs against the acknowledge date while a case is `OPEN` or `ASSIGNED`, and against the resolve date
  while `INVESTIGATING`; it stops in `MONITORING`. Each notice is recorded once per case, SLA and due date
  (`case_sla_notice`), so re-runs and several instances don't repeat it, while a reopened case's new resolve date
  gets notices of its own.

Example from the [demo scenario](demo-scenario.md): a High case opened Mon 5 Oct 2026 must be acknowledged
by Tue 6 Oct and resolved by Mon 12 Oct. A Medium case opened the same day would be due by Wed 7 Oct and
Mon 19 Oct; Mon 26 Oct (October bank holiday) would be skipped for later deadlines.
