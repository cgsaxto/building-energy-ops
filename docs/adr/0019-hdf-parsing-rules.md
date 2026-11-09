# ADR-0019: HDF parsing rules from Phase 1 findings

**Status:** Proposed · **Date:** 2026-11-09 · **Amends:** ADR-0009 (adds detail; the real-sample gate stays)

## Context
ESB Networks' own help pages confirm that the 30-minute HDF exists in **two variants, kW and kWh**, but
they don't document columns, timestamp semantics or DST handling. The only concrete sample found is a
community post (Home Assistant forum, unofficial):

```
MPRN,Meter Serial Number,Read Value,Read Type,Read Date and End Time
100012XYZ,33831590,0.006000,Active Import Interval (kW),07-06-2024 01:00
100012XYZ,33831590,0.008000,Active Export Interval (kW),07-06-2024 01:00
100012XYZ,33831590,0.009000,Active Export Interval (kW),07-06-2024 00:30
100012XYZ,33831590,0.006000,Active Import Interval (kW),07-06-2024 00:30
```

What this shows, and how it affects ADR-0009:
1. The timestamp is the **end** of the interval, in `DD-MM-YYYY HH:MM`, with no offset.
2. Rows are **not in chronological order** (01:00 comes before 00:30).
3. **Import and export rows are mixed** in one file (export = microgeneration fed back to the grid).
4. Users in the same thread report multi-day gaps in HDF data.

## Decision
- **Columns** are matched by header name, not position; unknown extra columns are ignored.
- **Interval:** `interval_start = parse(Read Date and End Time) − 30 min`, resolved in `Europe/Dublin`.
- **Read types** are handled by unit in the label:
  - `Active Import Interval (kW)` → kWh = value × 0.5;
  - `Active Import Interval (kWh)` → kWh = value;
  - `Active Export Interval (…)` → **ignored**: counted as `ignored_export`, **not** as rejected. A building
    with solar panels would otherwise exceed the 5 % rejection threshold of ADR-0009 and fail every file;
  - any other read type → rejected, `UNSUPPORTED_READ_TYPE`.
- **DST:** row order can't be trusted (finding 2) and there's no offset (finding 1). So, by ADR-0009 rule 3,
  both rows for the repeated October hour are **rejected as `AMBIGUOUS_LOCAL_TIME`**, unless the real
  sample proves otherwise. The March gap needs no special handling: those local times simply don't occur.
- **MPRN:** 11 digits; masked or invalid values are rejected (`INVALID_MPRN`).
- **Gate unchanged:** before Phase 2 ends, a real de-identified HDF (both kW and kWh variants if possible,
  covering 25 Oct 2026) must confirm or correct these rules. Then this ADR is updated.

## Consequences
- The parser is written against observed reality, and every assumption it makes is listed here.
- Solar-equipped buildings import cleanly.
- If the real October data does contain a usable order or offset, rule 3 can be relaxed, which would
  recover 4 intervals per meter per year.

## Alternatives considered
- **Store export readings now:** valuable later (net consumption, self-consumption analysis), but out of
  scope; ignoring is explicit and counted, so adding it later is straightforward.
- **Assume chronological order for DST:** contradicted by the only sample available.
