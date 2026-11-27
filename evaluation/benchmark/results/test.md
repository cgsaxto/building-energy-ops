## Test split, scored once (12.6 building-years)

| | TOWT (production) | LightGBM (challenger) |
|---|---|---|
| Baseline CV(RMSE) median / P90 | 9.3% / 12.6% | 8.6% / 13.0% |
| Buildings passing ASHRAE out of sample | 100% | 100% |
| Weekend events: detected / missed | 25 / 1 | 25 / 1 |
| Recall (HVAC / lighting) | 0.962 (1.0 / 0.923) | 0.962 (1.0 / 0.923) |
| Misses per building-year | 0.079 | 0.079 |
| False cases (per building-year) | 1 (0.079) | 2 (0.159) |
| Case precision | 0.971 | 0.938 |
| Delay, median / P90 (days) | 2 / 3 | 2 / 3 |
| Alerts bridging a day that couldn't be judged | 18 | 17 |
| Verifications | 33 | 33 |
| Recovery exactly right | 0.97 | 0.939 |
| Closed although the fault is still there | 0 | 0 |
| Recovered but reopened | 0 | 1 |
| ESTIMATED median abs error | 2.8% | 3.2% |
| Calibrated 90% interval: coverage (width) | 23 cases, 0.87 (16.6% wide) | 23 cases, 0.826 (17.6% wide) |
| Raw bootstrap interval: coverage (width) | 23 cases, 0.739 (7.9% wide) | 23 cases, 0.739 (10.5% wide) |

Creep (production): 0/0 detected; cases true / other / false 1 / 0 / 0; median delay None days.

**Ship rule (ADR-0012), held-out weeks:** CV(RMSE) +8.6% (needs ≥ +10 %); detection switches to LightGBM: **False**; verification: **False**.
