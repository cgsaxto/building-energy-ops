# Irish smart-meter interval export sample check

On 9 November 2026 we inspected two kW CSVs from the DCU SmartDisagg project at upstream commit `21a499765694379552ac88ab494b08e363c08ccf`. The authors describe these as household exports published with consent. They replaced the MPRN with a pseudonym and removed the meter serial column. The findings below describe the published files. The [upstream data inventory](https://github.com/achalnm/SmartDisagg-Smart-Electricity-Tariff-Analysis/blob/21a499765694379552ac88ab494b08e363c08ccf/src/Achal/NEW_DATASET/DATA_AVAILABILITY.txt) records their provenance.

| Published kW CSV | SHA-256 | Import rows | Export rows |
|---|---|---:|---:|
| [Validation A](https://github.com/achalnm/SmartDisagg-Smart-Electricity-Tariff-Analysis/blob/21a499765694379552ac88ab494b08e363c08ccf/src/Achal/NEW_DATASET/USER_2_VALIDATION_A/HDF_kW_VALIDATION_A.csv) | `111d7c1ba3376910a6d9d76541193698386ed227f6978b8a7118bc66a56e3f80` | 34,901 | 34,901 |
| [Validation B](https://github.com/achalnm/SmartDisagg-Smart-Electricity-Tariff-Analysis/blob/21a499765694379552ac88ab494b08e363c08ccf/src/Achal/NEW_DATASET/USER_7_VALIDATION_B/HDF_kW_VALIDATION_B.csv) | `59c801ffd8cc4c9cab9f7498d137bfb60efd45384c539d12af39fa90e2ed3b80` | 34,752 | 34,171 |

Both headers read `MPRN,Read Value,Read Type,Read Date and End Time`. Both files contain `Active Import Interval (kW)` and `Active Export Interval (kW)`. Every import timestamp parsed with `%d-%m-%Y %H:%M`. The import rows are predominantly in descending local timestamp order. The source supplies no offset column or guarantee about the order of equal timestamps.

To reproduce the counts, filter on the import read type, retain duplicates and group by the date printed in the **interval end** field before doing any timezone conversion. Each entry below is the count for one household. A and B agreed on every date shown.

| Printed end date | Rows | Distinct end times | Observation |
|---|---:|---:|---|
| 2024-10-27 and 2025-10-26, each | 50 | 48 | 01:00 and 01:30 each occur twice |
| 2025-03-30 and 2026-03-29, each | 46 | 46 | 01:00 and 01:30 are absent |
| 2025-10-25 and 2025-10-27, each | 48 | 48 | Each end time occurs once |

For the parser, resolve the **end** to a unique instant first, then subtract 30 elapsed minutes. Record an ambiguous end without an offset as a rejection under ADR-0009. Four ambiguous import rows in a one-day, import-only autumn file would mean 4/50 = 8% rejected, triggering the current all-or-nothing rule. This deserves an explicit Phase 2 test. Keep duplicate wall times until ambiguity has been checked.

These observations validate historical kW time labels and channel names. The files end in May 2026. The current full export header, the kWh variant, October 2026 behaviour and any official ordering guarantee remain open. Retain the [ADR-0009 validation gate](adr/0009-idempotent-daily-batch-ingestion.md) while checking those claims. Use synthetic readings for redistributable parser fixtures.

## Reproduction and additional checks (9 November 2026)

The SHA-256 values and the per-date counts above were reproduced independently from the same upstream
commit. Three further observations informed [ADR-0019](adr/0019-hdf-parsing-rules.md):

| Check | Validation A | Validation B |
|---|---:|---:|
| Import rows in strictly descending order (steps) | 34,898 of 34,900 | 34,749 of 34,751 |
| Ascending steps, all at the repeated autumn hour | 2 | 2 |
| Rows whose end is `00:00` (belong to the previous local day) | 727 | 724 |
| Full days with fewer intervals than the calendar expects, after rejecting ambiguous rows | 2 (both autumn days, 46 of 50) | 4 (two autumn days, plus 24 May 2026: 44 of 48, and 9 Jul 2024: 47 of 48) |

Around each autumn change the import rows read `02:00, 01:30, 01:00, 01:30, 01:00, 00:30`: strictly
reverse-chronological, with the GMT pair before the IST pair. This is consistent with an ordering that
*could* disambiguate the repeated hour, but it isn't documented, so ADR-0019 keeps rejecting ambiguous rows.
It lists a self-validating order inference as a possible later relaxation.

## Re-running the check against the parser

`RealHdfSampleTests` (core-api) parses every CSV in a local folder with the production parser and asserts
that the only rejections are the bounded autumn ambiguities. It runs only when `HDF_SAMPLE_DIR` is set, so
real files never enter the repository or CI:

```bash
cd services/core-api
HDF_SAMPLE_DIR=/path/outside/repo ./mvnw test -Dtest=RealHdfSampleTests
```

Result on 9 November 2026 for both files: rejections `{AMBIGUOUS_LOCAL_TIME=8}`, all 8 exempt, counted
rejected share 0 %; incomplete full days exactly as in the table above.

## Official ESB Networks kWh confirmation — October 2026 (7–9 December 2026)

On 7 December 2026, ESB Networks Customer Service replied to our 11 November 2026 format inquiry (`#1516902`)
with an official 30-minute kWh workbook (`HDF 30 mins KWH.xlsx`, 13,078 bytes, SHA-256
`0c2a1c1f8749ec79ec830e1b8284cd523d6354b95f639d0ff5d6c5d487b4222d`) covering **24–26 October 2026**
(spanning Ireland's autumn DST transition on 25 October 2026). Honouring both ESB Networks' confidentiality
notice and our request commitment, the file was verified strictly outside the repository and is never
committed to Git; only aggregate structural observations and parser test counts are recorded here.

| Check | Official ESB Networks Oct 2026 kWh sample | Matches ADR-0019? |
|---|---|---|
| Header columns | `MPRN,Meter Serial Number,Read Value,Read Type,Read Date and End Time` | Yes (5-column layout) |
| Read type label | `Active Import Interval (kWh)` (146 import rows, 0 export rows) | Yes (`kWh` parsed 1:1) |
| Small-value formatting | Scientific notation observed (e.g. `1E-3`) | Yes (`BigDecimal` parses natively) |
| 25 Oct 2026 row count & sequence | 50 rows; `02:00, 01:30, 01:00, 01:30, 01:00, 00:30` | Yes (4 repeated wall-clock rows) |
| Explicit UTC offset / timezone column | Absent (repeated `01:30` / `01:00` strings are identical) | Yes |
| Physical row order | Reverse-chronological (`26-10-2026 23:30` down to `24-10-2026 00:00`) | Yes |

**Vindication of ADR-0019's conservative ambiguity rule:** ESB's reply text informally describes the export as
being *"in chronological order... identified by their associated timestamp information"*, yet the attached
workbook itself is ordered **reverse-chronologically** with **no UTC offset column**. Because even official
support prose diverges from the file's actual row ordering, relying on positional order to disambiguate the
repeated autumn hour remains unsafe; ADR-0019's decision to reject offset-less repeated wall times as
`AMBIGUOUS_LOCAL_TIME` with a bounded 4-row-per-meter-day threshold exemption is empirically confirmed.

**Production parser check (9 December 2026):** Running `RealHdfSampleTests` locally against the exported
scratch CSV passed (**1/1**):

- `rows=146`, `accepted=142`, `ignoredExport=0`, `rejections={AMBIGUOUS_LOCAL_TIME=4}`, `exemptAmbiguous=4`,
  counted rejected share `0.0000`, incomplete full days `2026-10-25 46/50`.
- A redistributable synthetic test mirroring this exact 146-row `Active Import Interval (kWh)` + `1E-3`
  structure now runs in CI (`MeterFileParserTests.syntheticOct2026KwhExportStructureMatchesEsbNetworksDecember2026Confirmation`).
- **Gate status:** The Phase 2 HDF current-format acceptance gate ([ADR-0009](adr/0009-idempotent-daily-batch-ingestion.md),
  [ADR-0019](adr/0019-hdf-parsing-rules.md)) is **closed**.
