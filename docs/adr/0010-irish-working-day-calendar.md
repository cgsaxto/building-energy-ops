# ADR-0010: Irish working-day calendar for detection and SLAs

**Status:** Proposed · **Date:** 2026-11-08

## Context
"Is today a working day?" drives three things:
1. **Detection:** the core detector looks for high usage on *non-working* days. If a public holiday is
   treated as a normal Monday, the building looks fine when it's wasting energy, or vice versa.
2. **Baseline features:** holidays should be modelled like Sundays.
3. **SLAs:** "resolve within 5 working days" must skip weekends and holidays.

Ireland has ten public holidays, including rules that are easy to get wrong (St Brigid's Day, introduced
in 2023, and the "first Monday" / "last Monday" bank holidays). The clock changes add 23- and 25-hour days.

## Decision
- A pure, dependency-free `shared.calendar` package:
  - `IrishPublicHolidays.forYear(int)`: New Year's Day; St Brigid's Day (first Monday in February, or
    1 February if that is a Friday); St Patrick's Day; Easter Monday (computus); first Mondays in May, June
    and August; last Monday in October; Christmas Day; St Stephen's Day;
  - `WorkingDayCalendar`: weekends + public holidays + organisation non-working days (from the DB);
  - `addWorkingDays(LocalDate, int)`, `isWorkingDay(LocalDate)`, `dayType(LocalDate)`.
- `shared.time`: local day ↔ UTC instant range, intervals-per-day (46/48/50).
- **The same calendar is sent to the analytics service** as a `day_type` column in each extract, so Java and
  Python can never disagree about what a holiday is.
- A `Clock` is injected everywhere; no direct `now()`.
- **Tests:** table-driven examples (e.g. 2026: St Brigid's Day Mon 2 Feb; October bank holiday Mon 26 Oct)
  plus **jqwik** property tests: `addWorkingDays(d, n)` is always a working day, is monotonic in `n`, and is
  never fewer than `n` calendar days after `d`.

## Consequences
- One source of truth for day types across both services.
- New public holidays need a code change; organisation non-working days cover one-offs in the meantime.

## Alternatives considered
- **Holiday library (e.g. jollyday) or `holidays` in Python:** viable, but two libraries could disagree.
  Owning ~60 well-tested lines in one place, with the result shipped in the extract, is simpler.
- **External holiday API:** a network dependency for a pure function.
