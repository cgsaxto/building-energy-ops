# ADR-0019: HDF parsing rules from Phase 1 findings

**Status:** Accepted · **Date:** 2026-11-09 · **Amends:** ADR-0009 (adds detail; the real-sample gate stays)

## Context
ESB Networks' own help pages confirm that the 30-minute HDF exists in **two variants, kW and kWh**, but
they don't document columns, timestamp semantics or DST handling. The initial Phase 1 sample came from a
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

A [historical sample check](../hdf-sample-check.md) of two pseudonymised household kW exports (May 2024 –
May 2026) adds:

5. The header can be `MPRN,Read Value,Read Type,Read Date and End Time`, **without** the meter serial column.
6. On autumn clock-change days, the end times **01:00 and 01:30 each appear twice** (50 rows). On spring
   days they're **absent** (46 rows).
7. Import rows are in reverse-chronological order. The only "ascending" steps are exactly at the repeated
   hour: `02:00, 01:30, 01:00, 01:30, 01:00, 00:30`, i.e. the GMT pair is listed before the IST pair.
   There's no documented guarantee of this.
8. Each file has about 725 rows ending at `00:00`, which belong to the previous day.
9. Outside the autumn days, real gaps are rare: 0 days in one file; 2 days (5 intervals) in the other.

## Decision

### Columns and values
- Columns are matched **by header name**. Required: `MPRN`, `Read Value`, `Read Type`,
  `Read Date and End Time`. `Meter Serial Number` is optional; unknown extra columns are ignored.
- Read types, by the unit in the label:
  - `Active Import Interval (kW)` → kWh = value × 0.5;
  - `Active Import Interval (kWh)` → kWh = value;
  - `Active Export Interval (…)` → **ignored**: counted as `ignored_export`, **not** as rejected. A building
    with solar panels would otherwise exceed the 5 % rejection threshold of ADR-0009 and fail every file;
  - any other read type → rejected, `UNSUPPORTED_READ_TYPE`.
- MPRN: 11 digits; masked or invalid values are rejected (`INVALID_MPRN`).

### Time: resolve the end instant first, then subtract
1. Parse `Read Date and End Time` as a local wall time (`%d-%m-%Y %H:%M`).
2. **Keep all rows with that wall time** (per MPRN and read type) until ambiguity has been checked. Don't
   de-duplicate first.
3. Resolve the wall time to a **unique instant** in `Europe/Dublin`:
   - exactly one valid offset → that instant;
   - two valid offsets (autumn repeated hour) and no offset column → **reject every row with that wall
     time** as `AMBIGUOUS_LOCAL_TIME` (ADR-0009 rule 3);
   - no valid offset (spring gap, e.g. 01:00/01:30 on the last Sunday in March) → reject as
     `NONEXISTENT_LOCAL_TIME`. Real files don't contain these; a file that does is suspect.
4. `interval_start_utc = end_instant − 30 elapsed minutes`. Never subtract in local time: it would step into
   the spring gap or the repeated hour.
5. The **local day** of a reading is the `Europe/Dublin` date of its **start** instant. So an interval
   ending `28-10-2025 00:00` belongs to 27 Oct, and days have 46, 48 or 50 intervals.
6. Duplicate rows with a non-ambiguous wall time: same value → counted as `duplicate_identical` and applied
   once; different values → all rejected as `CONFLICTING_DUPLICATE`.

### Rejection threshold
- `AMBIGUOUS_LOCAL_TIME` rejections are **structural and predictable**: at most 4 rows per meter per
  autumn change (2 wall times × 2 rows). They're reported separately as `rejected_ambiguous` and **don't
  count toward ADR-0009's 5 % threshold**, up to that limit per meter and change day. Anything beyond it
  counts normally.
- Without this, a one-day, import-only autumn file (4 / 50 = 8 % rejected) would fail every year.
- The resulting 2-hour gap per meter is below the `DQ-01` missing-data threshold (> 2 h/day), so it doesn't
  open a `DATA_QUALITY` case. It still makes those hours incomplete for analytics ([analytics §1](../analytics.md#1-input-and-data-preparation)).

### Required tests (Phase 2)
All fixtures are **synthetic** and shaped like the inspected files (reverse-chronological, export rows
interleaved). The real samples aren't committed.

| Test | Expectation |
|---|---|
| Autumn day, import only (50 rows) | 46 accepted, 4 `rejected_ambiguous`; threshold ratio 0 %; `COMPLETED_WITH_REJECTIONS` |
| Autumn day + 3 malformed rows | 3 / 50 = 6 % counted → `FAILED`, nothing committed |
| Spring day (46 rows) | All accepted; if 01:00/01:30 rows are injected → `NONEXISTENT_LOCAL_TIME` |
| Midnight attribution | End `28-10-2025 00:00` → start `2025-10-27T23:30Z` → local day 27 Oct |
| Interval arithmetic across DST | End `30-03-2025 02:00` → start `2025-03-30T00:30Z`; end `26-10-2025 02:00` → start `2025-10-26T01:30Z` |
| Per-day completeness | Expected intervals per local day from the calendar (46/48/50); ambiguity rejections reported as missing; a 4-interval gap is reported with its date |
| Row-order independence | Shuffled rows give identical readings and statistics |
| Mixed import/export, kW and kWh variants | Export ignored and counted; units converted correctly |

### Gate
Before Phase 2 ends, a current-format, de-identified HDF (both kW and kWh variants if possible, covering
25 Oct 2026) must confirm or correct these rules. Then this ADR is updated.

## Consequences
- The parser is written against observed data, and every assumption is listed and tested.
- Solar-equipped buildings and clock-change days import cleanly.
- Ambiguity costs 2 hours per meter per year, which is visible and bounded.

## Alternatives considered
- **Store export readings now:** valuable later (net consumption, self-consumption analysis), but out of
  scope; ignoring is explicit and counted, so adding it later is straightforward.
- **Assume chronological order for DST:** the inspected files provide no documented rule to distinguish
  equal local timestamps by row position.
- **Self-validating order inference:** finding 7 suggests the files are strictly reverse-chronological. A
  parser could accept order-based disambiguation **only if** every import row of that meter in the file is
  strictly descending once resolved that way. That would recover the 2 hours. It isn't adopted until the
  current-format sample or ESB documentation confirms the ordering.
- **Count ambiguity toward the 5 % threshold:** makes every single-day autumn file fail.
