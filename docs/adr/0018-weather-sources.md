# ADR-0018: Weather from Open-Meteo daily, replaced by Met Éireann station data monthly

**Status:** Accepted · **Date:** 2026-11-09

## Context
Detection runs every morning and needs yesterday's hourly temperature. Phase 1 checked Met Éireann's
open hourly data for the three stations:

| Station | File | Last row (checked 9 Nov 2026) | File last modified |
|---|---|---|---|
| Dublin Airport | `hly532.csv` | 01-nov-2026 00:00 | 7 Nov 2026 |
| Cork Airport | `hly3904.csv` | 01-nov-2026 00:00 | 7 Nov 2026 |
| Athenry | `hly1875.csv` | 01-nov-2026 00:00 | 7 Nov 2026 |

The files are station measurements in **UTC** (no DST ambiguity), licensed **CC BY 4.0**. But they're
refreshed only about **monthly**, so they can't drive *daily* detection.

Open-Meteo (CC BY 4.0; free tier for non-commercial use, < 10,000 calls/day) offers several products with
**different latencies**. Measured on 9 Nov 2026 for Cork Airport's coordinates:

| Product / model | Latest hour available | 31 Oct 22:00 UTC (station: 10.9 °C) |
|---|---|---|
| Archive API, `era5` | 3 Nov 23:00 (≈ 6 days behind) | 11.9 °C |
| Archive API, `ecmwf_ifs` | current | 12.2 °C |
| Historical Forecast API, `ecmwf_ifs025` | current | 11.5 °C |
| Historical Forecast API, `icon_seamless` | current | 11.0 °C |
| Historical Forecast API, `ukmo_seamless` | current | 10.6 °C |

So "Open-Meteo" isn't one data source: the product and model matter, and the unpinned default model
(`best_match`) may change without notice.

## Decision

### Sources and provenance
- Two sources behind one `WeatherSource` port, with precedence:
  1. **`MET_EIREANN`**: station observations, authoritative, imported as each monthly file is published;
  2. **`OPEN_METEO`**: the **Historical Forecast API with an explicitly pinned model**, imported daily for
     days Met Éireann hasn't published yet. ERA5 is rejected for daily use because of its ≈ 6-day lag.
- **The model is chosen by measurement, not by the spot check above.** In Phase 2, the candidates
  (`ukmo_seamless`, `icon_seamless`, `ecmwf_ifs025`) are compared with Met Éireann observations for all
  three stations over at least 8 weeks, and the one with the lowest mean absolute error is pinned. The
  comparison table is added to this ADR as an addendum.
- Every observation records its provenance:

  | Column | `MET_EIREANN` | `OPEN_METEO` |
  |---|---|---|
  | `source` | `MET_EIREANN` | `OPEN_METEO` |
  | `product` | `hly3904.csv` (file per station) | `historical-forecast-api/v1/forecast` |
  | `model` | — | e.g. `ukmo_seamless` |
  | `data_version` | file `Last-Modified` + SHA-256 | API `generationtime` + request parameters |
  | `retrieved_at` | import time | import time |

- The **effective** value per station-hour is Met Éireann if present, otherwise Open-Meteo (same idea as
  ADR-0006). Both are kept.
- Extracts carry `weather_source` per hour. Results store a weather-provenance summary: the share of hours
  per source and model.

### When weather changes under a completed verification
- A verification depends on weather in **every window it used**: the normal-baseline **training window**,
  the **fault period** and the **reporting period** (ADR-0014). A replacement anywhere in those windows can
  change the model and therefore the result.
- **Rule:** if any effective weather value inside any of those windows changes, the verification is marked
  `STALE` (reason `WEATHER_REVISED`) and re-run. Verifications are few (a handful per month) and each takes
  seconds, so re-running is cheaper than reasoning about whether a change matters.
- Whether a re-run changed `recovery_outcome`, `savings_status` or avoided kWh is recorded. A tolerance such
  as "skip if the mean absolute difference is < 0.5 °C" is **not** used in the MVP. It stays a candidate
  optimisation to evaluate in Phase 6 against that record, and no threshold is assumed to guarantee
  unchanged results.
- Detection results aren't re-run; they're early warnings, not claims.

### Other
- Stations: Dublin Airport (532), Cork Airport (3904), Athenry (1875); coordinates from the file headers.
- Attribution to Met Éireann and Open-Meteo is shown in the README and console footer, as both licences
  require.

## Consequences
- Daily detection works with current data, and verification ends up on measured station data.
- Every temperature can be traced to the product, model and data version that produced it.
- Monthly Met Éireann releases trigger re-runs of recent verifications. The cost is small and the effect
  is visible in the record.

## Alternatives considered
- **Met Éireann only:** detection would lag by up to a month.
- **Open-Meteo only:** savings claims would rest on model data when measurements exist.
- **Open-Meteo `best_match` (unpinned):** convenient, but the model behind a value could change silently.
- **Re-run only when the reporting-period difference exceeds 0.5 °C:** misses changes in the training
  window, and no fixed threshold can promise an unchanged result.
- **Met Éireann's website observation feeds:** not a documented open-data API; not relied on.

## Addendum: model choice (10 Nov 2026)

Run of [`evaluation/weather/model_choice.py`](../../evaluation/weather/RESULTS.md) for **1 Aug – 31 Oct 2026**
(13 weeks, 2,208 hours per station, no gaps), Open-Meteo Historical Forecast vs Met Éireann hourly 2 m
temperature:

| Model | Mean MAE °C | Mean bias °C | Mean RMSE °C | Best MAE at |
|---|---:|---:|---:|---|
| `ukmo_seamless` | **0.68** | +0.04 | 0.99 | Cork Airport, Athenry |
| `ecmwf_ifs025` | 0.70 | −0.05 | **0.95** | — |
| `icon_seamless` | 0.71 | −0.12 | 1.00 | Dublin Airport |

**Pinned: `ukmo_seamless`**, by the rule above (lowest mean MAE).

Read honestly, the three models are practically equivalent for this purpose: they differ by 0.03 °C in
MAE, ECMWF has the lowest RMSE, and the best model differs per station. The choice matters less than
**pinning one**, so values don't silently change source. The comparison is re-run if a model is
retired, or each spring, with the results appended here.
