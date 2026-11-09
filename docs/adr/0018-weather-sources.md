# ADR-0018: Weather from Open-Meteo daily, replaced by Met Éireann station data monthly

**Status:** Proposed · **Date:** 2026-11-09

## Context
Detection runs every morning and needs yesterday's hourly temperature. Phase 1 checked Met Éireann's
open hourly data for the three stations:

| Station | File | Last row (checked 9 Nov 2026) | File last modified |
|---|---|---|---|
| Dublin Airport | `hly532.csv` | 01-nov-2026 00:00 | 7 Nov 2026 |
| Cork Airport | `hly3904.csv` | 01-nov-2026 00:00 | 7 Nov 2026 |
| Athenry | `hly1875.csv` | 01-nov-2026 00:00 | 7 Nov 2026 |

The files are station measurements in **UTC** (no DST ambiguity), licensed **CC BY 4.0**. But they're
refreshed only about **monthly**. On a given day, the last few weeks are missing, so this source can't
drive *daily* detection.

Open-Meteo (CC BY 4.0, free for non-commercial use, < 10,000 calls/day) returned hourly temperatures up
to the previous day's 23:00 UTC for the same coordinates. It's **model data for a grid point**, not a
station measurement. Spot check: Cork, 31 Oct 2026 22:00 UTC, Met Éireann 10.9 °C vs Open-Meteo 12.2 °C.

## Decision
- **Two sources behind one `WeatherSource` port, with precedence:**
  1. `MET_EIREANN`: station observations, authoritative, imported monthly as they're published;
  2. `OPEN_METEO`: model values at the station's coordinates, imported daily for days Met Éireann hasn't
     published yet.
- `weather_observation(station_id, observed_at, source, air_temp_c)`. Both sources are kept; the
  **effective** value per station-hour is Met Éireann if present, otherwise Open-Meteo, mirroring the
  reading-precedence idea of ADR-0006.
- Extracts carry a `weather_source` column per hour, and results report the share of Open-Meteo hours.
- **Re-run rule:** when Met Éireann data arrives for a period covered by a completed verification, the
  verification is marked `STALE` (reason `WEATHER_REVISED`) and re-run **only if** the mean absolute
  difference between the two sources over its reporting period exceeds **0.5 °C**. Detection results
  aren't re-run; they're early warnings, not claims.
- Stations: Dublin Airport (532), Cork Airport (3904), Athenry (1875). Coordinates are taken from the
  file headers.
- Attribution to Met Éireann and Open-Meteo is shown in the README and console footer, as both licences
  require.

## Consequences
- Daily detection works today, while verification still ends up on measured station data.
- The bias between model and station data is visible: the evaluation (Phase 6) reports how often the
  0.5 °C rule triggers and whether outcomes change.
- Weather is now effectively versioned by source, which strengthens the reproducibility statement in
  ADR-0004.

## Alternatives considered
- **Met Éireann only:** detection would lag by up to a month.
- **Open-Meteo only:** fine for detection, but savings claims would rest on model data when measurements exist.
- **Met Éireann's website observation feeds:** not published as a documented open-data API; not relied on.
