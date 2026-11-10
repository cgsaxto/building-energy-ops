# Open-Meteo model choice: 2026-08-01 to 2026-10-31 (UTC)

Generated 2026-11-10T06:30:20+00:00 by `evaluation/weather/model_choice.py`. Error = Open-Meteo − Met Éireann, hourly 2 m temperature.

| Station | Model | Hours compared | MAE °C | Bias °C | RMSE °C | 95th pct abs °C |
|---|---|---:|---:|---:|---:|---:|
| dublin-airport | `ukmo_seamless` | 2208 | 0.77 | +0.52 | 1.20 | 2.40 |
| dublin-airport | `icon_seamless` | 2208 | 0.70 | +0.01 | 1.00 | 2.10 |
| dublin-airport | `ecmwf_ifs025` | 2208 | 0.77 | -0.21 | 1.04 | 2.00 |
| cork-airport | `ukmo_seamless` | 2208 | 0.62 | -0.17 | 0.88 | 1.80 |
| cork-airport | `icon_seamless` | 2208 | 0.73 | -0.40 | 1.06 | 2.40 |
| cork-airport | `ecmwf_ifs025` | 2208 | 0.65 | +0.05 | 0.84 | 1.80 |
| athenry | `ukmo_seamless` | 2208 | 0.65 | -0.24 | 0.90 | 2.00 |
| athenry | `icon_seamless` | 2208 | 0.69 | +0.04 | 0.93 | 1.90 |
| athenry | `ecmwf_ifs025` | 2208 | 0.70 | +0.01 | 0.96 | 2.00 |

**Mean over the three stations** (each station weighted equally):

| Model | MAE °C | Bias °C | RMSE °C |
|---|---:|---:|---:|
| `ukmo_seamless` | 0.68 | +0.04 | 0.99 |
| `ecmwf_ifs025` | 0.70 | -0.05 | 0.95 |
| `icon_seamless` | 0.71 | -0.12 | 1.00 |

Lowest mean MAE: **`ukmo_seamless`**. Met Éireann hours available per station: {'dublin-airport': '2208/2208', 'cork-airport': '2208/2208', 'athenry': '2208/2208'}.
