# simulator

Synthetic meter data for three fictional Irish offices, with **known injected faults**, so detection and
verification can be checked against ground truth ([ADR-0015](../../docs/adr/0015-synthetic-data-simulator.md)).
Standard library only; real Met Éireann temperatures from a committed extract.

```bash
uv run simulator generate --preset brightwater-oct-2026 --out ../../.demo/brightwater
uv run simulator replay --from ../../.demo/brightwater --until 2026-10-23T05:00:00Z   # needs the running stack
uv run pytest
```

From the repo root, `make demo` does both (`UNTIL=…` stops early, `INTERVAL=1` adds a pause between uploads).
Against a remote deployment (e.g. AWS, where `energyops-console` disables password grants and `demo-runner` is
enabled only for the demo), set `API_URL`, `KEYCLOAK_URL` (or `TOKEN_URL`), `INGESTION_CLIENT_ID`,
`INGESTION_CLIENT_SECRET`, `DEMO_CLIENT_ID=demo-runner`, `DEMO_CLIENT_SECRET`, and `DEMO_PASSWORD` (or the matching
CLI flags).

## Presets

| Preset | What happens |
|---|---|
| `brightwater-oct-2026` | [Demo scenario](../../docs/demo-scenario.md): Cork HVAC weekend fault 2–8 Oct; Dublin meter 2 loses 10 h on 13 Oct; Galway Saturday workshop 17 Oct; Cork 14 Oct delivered as an estimate, corrected 3 days later. 1 Jul – 31 Oct 2026 (includes the 25 Oct clock change). |
| `brightwater-oct-2026-not-fixed` | Same, but Cork's fault never ends (secondary scenario 3). |
| `gwy-sep-2026` | Galway weekend fault 4–22 Sep, three weekends (secondary scenario 4). |

## Output

| File | Content |
|---|---|
| `files/HDF_kW_<MPRN>_<YYYYMMDD>.csv` | One per meter and local day, shaped like real ESB exports: no serial column, interval *end* as Irish wall time, newest first, repeated wall times on the autumn clock change |
| `files/EST_<MPRN>_<YYYYMMDD>.csv` | Generic-CSV estimate (`estimated_then_corrected`) |
| `manifest.json` | Every file with SHA-256 and delivery time (05:00 Europe/Dublin the next day), in delivery order |
| `labels.json` | Ground truth per event: type, window, kWh effect, affected days |
| `daily_totals.csv` | kWh per building and day, as delivered and without injected events |

The same seed gives byte-identical output (tested). Effects are exact: each meter is simulated with and
without the events using the same noise sequence, and labels are the difference.

## Model

Per half hour: base load + plug load while occupied (Irish working days 08:00–18:00, or a planned activity)
+ HVAC while it runs (fan + heating below 15.5 °C + cooling above 22 °C), times (1 + AR(1) noise). Cork is
calibrated to ≈ 60 kWh on a normal weekend day; its fault adds ≈ 340 kWh over 3–4 Oct (≈ €85, High).
Parameters are illustrative.

## Weather extract

`data/met-eireann-hourly-2026-07-01_2026-10-31.csv`: hourly air temperature for Dublin Airport, Cork Airport
and Athenry. Source: Met Éireann, licensed CC BY 4.0. Re-create it with
`uv run simulator fetch-weather --start 2026-07-01 --end 2026-10-31 --out data/…`.
