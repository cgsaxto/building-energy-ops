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
    MONITORING --> CLOSED: energy manager closes as UNVERIFIED (after 2 extensions)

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
| MONITORING → MONITORING | System | `recovery_outcome = INSUFFICIENT_DATA`; reporting period extended by 7 days (max 2 times) |
| VERIFIED → CLOSED | Energy Manager | — |
| MONITORING → CLOSED | Energy Manager | Only after 2 extensions; `verification_outcome = UNVERIFIED`, note required |
| OPEN / ASSIGNED / INVESTIGATING → DISMISSED | Assignee or Energy Manager | `dismiss_reason` ∈ {`FALSE_POSITIVE`, `EXPECTED_ACTIVITY`, `DATA_ISSUE`}; note required |

**Actions that don't change state:** reassign, comment, attach a photo or document (S3), add an
occurrence (a new candidate for the same building and type while the case is open).

**`DATA_QUALITY` cases** use the same machine, with **one case per meter** ([ADR-0008](adr/0008-postgresql-flyway-jpa.md)).
Their "verification" is 7 consecutive complete, clean days for *that* meter: recovered → `VERIFIED`,
problem recurs → reopened. They have no savings estimate.

The state machine is a plain domain class (enum + transition table + guards) with no framework,
unit-tested exhaustively ([ADR-0003](adr/0003-modular-monolith-spring-modulith.md)).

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
  holidays** and organisation non-working days are excluded. Building planned activities (e.g. a Saturday
  event) do **not** change it ([ADR-0010](adr/0010-irish-working-day-calendar.md)).
- The SLA job (daily 08:00, ShedLock) emits `CaseSlaApproaching` one working day before a due date and
  `CaseSlaBreached` after it.

Example from the [demo scenario](demo-scenario.md): a High case opened Mon 5 Oct 2026 must be acknowledged
by Tue 6 Oct and resolved by Mon 12 Oct. A Medium case opened the same day would be due by Wed 7 Oct and
Mon 19 Oct; Mon 26 Oct (October bank holiday) would be skipped for later deadlines.
