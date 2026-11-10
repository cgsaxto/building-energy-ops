# Weather model choice

`model_choice.py` compares Open-Meteo Historical Forecast models with Met Éireann station observations
for the three demo stations, to pick the model pinned in [ADR-0018](../../docs/adr/0018-weather-sources.md).
Standard library only; needs network access.

```bash
python3 -I evaluation/weather/model_choice.py --start 2026-08-01 --end 2026-10-31 > evaluation/weather/RESULTS.md
```

[`RESULTS.md`](RESULTS.md) holds the run used for the decision. Raw data isn't committed: both sources
are public and the script re-downloads them. Data: Met Éireann (CC BY 4.0) and Open-Meteo.com (CC BY 4.0).
