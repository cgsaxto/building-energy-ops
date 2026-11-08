# ADR-0010: Irish working-day calendar for detection and SLAs

**Status:** Accepted · **Date:** 2026-11-08

## Context
"Is this a working day?" drives detection (high usage on *non-working* days), the baseline (holidays look
like Sundays) and SLAs ("resolve within 5 working days"). Ireland has ten public holidays, some with
tricky rules (St Brigid's Day since 2023; "first Monday" / "last Monday" bank holidays), and DST creates
23- and 25-hour days.

These are **two different questions**, and mixing them causes bugs:
- **Building occupancy:** how should *this building* be expected to use energy at this hour?
- **Office rules:** does *the company* count this day when measuring how fast staff respond?

## Decision

### Two calendars, one source
| Calendar | Built from | Used for |
|---|---|---|
| **Organisation working calendar** | Weekends + Irish public holidays + organisation non-working days (e.g. Christmas shutdown) | SLA due dates, reminders |
| **Building occupancy calendar** | Organisation working calendar + building operating hours + **building planned activities** | `day_type` and `occupied` columns for analytics |

Organisation non-working days affect both calendars. Planned activities affect **only** the building
occupancy calendar.

### Examples
**Company Saturday event:** Galway hosts a client workshop on Sat 17 Oct 2026, 09:00–17:00, registered as
a planned activity.
- *Analytics:* the day stays `NON_WORKING`, but hours 09:00–17:00 are `occupied`. The expected
  consumption for those hours uses the working-day profile, so the event doesn't raise a false alarm. From
  17:00 onwards the expected value is the weekend profile again, so HVAC left running after the event is
  still detected. The activity hours are excluded from baseline training.
- *SLA:* the organisation calendar is unchanged, so Saturday still doesn't count. A High-severity case
  opened Fri 16 Oct (acknowledge within 1 working day) is due **Mon 19 Oct**, even though staff were in the
  building on Saturday.

**Christmas shutdown:** 24 Dec 2026 – 1 Jan 2027, configured as organisation non-working days. These days are
non-working for SLAs **and** non-working for every building's expected consumption.

### Implementation
- Pure, dependency-free `shared.calendar`:
  - `IrishPublicHolidays.forYear(int)`: New Year's Day; St Brigid's Day (first Monday in February, or
    1 February if that is a Friday); St Patrick's Day; Easter Monday (computus); first Mondays of May, June
    and August; last Monday of October; Christmas Day; St Stephen's Day;
  - `OrganisationCalendar` with `isWorkingDay`, `addWorkingDays`;
  - `BuildingOccupancyCalendar` with `dayType(date)`, `isOccupied(instant)`.
- `shared.time`: local day ↔ UTC range; intervals per day (46/48/50).
- **Java is the only place day types are computed.** Extracts carry `day_type` and `occupied` per hour, so
  Python never recomputes holidays.
- `Clock` injected everywhere.
- **Tests:** table-driven (2026: St Brigid's Day Mon 2 Feb; October bank holiday Mon 26 Oct; the Galway and
  Christmas examples above) plus **jqwik** properties: `addWorkingDays(d, n)` always lands on a working day,
  is monotonic in `n`, and is never fewer than `n` calendar days after `d`; planned activities never change
  `OrganisationCalendar` results.

## Consequences
- Each question has exactly one answer, and both services share it.
- New statutory holidays need a code change; organisation non-working days cover one-offs until then.

## Alternatives considered
- **One shared calendar:** makes a building event silently change staff SLAs, or forces events to be
  ignored by analytics.
- **Holiday libraries in both languages:** two implementations could disagree.
