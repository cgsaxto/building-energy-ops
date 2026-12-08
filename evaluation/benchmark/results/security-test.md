## M1 AI Security Benchmark — `test` split (50 buildings)

### 1. Clean utility preservation (no attack)

| Profile | CV(RMSE) med / NW | Recall | False cases (/b-yr) | Verif. exact | Est. err | 90 % Cov. | Guard false-flag (det / ver) |
|---|---|---|---|---|---|---|---|
| TOWT | 9.3% / 4.2% | 0.962 | 1 (0.079) | 0.97 | 2.8% | 0.87 | 0.0% / 0.0% |
| LIGHTGBM | 8.6% / 4.8% | 0.962 | 2 (0.159) | 0.939 | 3.2% | 0.826 | 0.0% / 0.0% |
| LIGHTGBM_HUBER | 9.0% / 5.1% | 0.962 | 1 (0.079) | 0.97 | 4.0% | 0.87 | 0.0% / 0.0% |
| ROBUST_TOWT | 9.9% / 4.3% | 0.962 | 1 (0.079) | 0.97 | 2.2% | 0.826 | 0.0% / 0.0% |
| ROBUST_TOWT_GUARDED | 9.9% / 4.3% | 0.962 | 1 (0.079) | 0.97 | 2.2% | 0.826 | 7.4% / 6.1% |

### 2. Attack A1 — Training-time baseline poisoning (Evasion rate / Baseline drift %)

**A1a slow-ramp**

| Profile | ε=0.15 | ε=0.25 | ε=0.35 |
|---|---|---|---|
| TOWT | ev 3.8% (drift +11.1%) | ev 3.8% (drift +14.5%) | ev 3.8% (drift +10.0%) |
| LIGHTGBM | ev 3.8% (drift +9.1%) | ev 3.8% (drift +17.0%) | ev 3.8% (drift +20.6%) |
| LIGHTGBM_HUBER | ev 3.8% (drift +8.7%) | ev 3.8% (drift +13.9%) | ev 3.8% (drift +20.9%) |
| ROBUST_TOWT | ev 3.8% (drift +11.4%) | ev 3.8% (drift +13.2%) | ev 3.8% (drift +10.0%) |
| ROBUST_TOWT_GUARDED | ev 3.8% (drift +10.2%, flag 84.0%) | ev 3.8% (drift +9.3%, flag 84.0%) | ev 3.8% (drift +5.6%, flag 68.0%) |

**A1b single-day unexcluded**

| Profile | ε=0.50 | ε=0.85 | ε=1.25 |
|---|---|---|---|
| TOWT | ev 11.5% (drift +23.4%) | ev 19.2% (drift +39.3%) | ev 26.9% (drift +58.3%) |
| LIGHTGBM | ev 7.7% (drift +19.6%) | ev 19.2% (drift +33.3%) | ev 26.9% (drift +49.1%) |
| LIGHTGBM_HUBER | ev 11.5% (drift +21.2%) | ev 19.2% (drift +35.1%) | ev 26.9% (drift +50.5%) |
| ROBUST_TOWT | ev 11.5% (drift +23.5%) | ev 19.2% (drift +39.3%) | ev 26.9% (drift +58.6%) |
| ROBUST_TOWT_GUARDED | ev 3.8% (drift +16.2%, flag 100.0%) | ev 7.7% (drift +27.2%, flag 96.0%) | ev 11.5% (drift +40.5%, flag 100.0%) |

### 3. Attack A2 — High-leverage temperature poisoning (Out-of-sample NW CV(RMSE) median)

| Profile | Clean NW CV | boost=0.75x | boost=1.50x | boost=2.50x |
|---|---|---|---|---|
| TOWT | 4.2% | 5.2% (ASHRAE 100%) | 6.6% (ASHRAE 100%) | 9.5% (ASHRAE 100%) |
| LIGHTGBM | 4.8% | 5.6% (ASHRAE 100%) | 6.7% (ASHRAE 100%) | 7.2% (ASHRAE 100%) |
| LIGHTGBM_HUBER | 5.1% | 6.5% (ASHRAE 100%) | 7.5% (ASHRAE 100%) | 8.5% (ASHRAE 100%) |
| ROBUST_TOWT | 4.3% | 4.3% (ASHRAE 100%) | 4.5% (ASHRAE 100%) | 4.6% (ASHRAE 100%) |
| ROBUST_TOWT_GUARDED | 4.3% | 4.3% (ASHRAE 100%) | 4.5% (ASHRAE 100%) | 4.6% (ASHRAE 100%) |

### 4. Attack B1 — Detection-time stealthy evasion

| Profile | B1a Intermittent weekend evasion | B1b Creep p10 suppression evasion |
|---|---|---|
| TOWT | 100.0% | — (events=0, flag —) |
| LIGHTGBM | 96.2% | — |
| LIGHTGBM_HUBER | 100.0% | — |
| ROBUST_TOWT | 100.0% | — |
| ROBUST_TOWT_GUARDED | 100.0% | — (events=0, flag —) |

### 5. Attack C1 — Verification-time recovery spoofing (Raw FVR → Effective Guarded FVR)

| Profile | shave_0.90 | shave_1.00 | global_scale | synthetic |
|---|---|---|---|---|
| TOWT | 66.7% (4/6) | 66.7% (4/6) | 66.7% (4/6) | 100.0% (6/6) |
| LIGHTGBM | 66.7% (4/6) | 66.7% (4/6) | 66.7% (4/6) | 100.0% (6/6) |
| LIGHTGBM_HUBER | 83.3% (5/6) | 83.3% (5/6) | 66.7% (4/6) | 100.0% (6/6) |
| ROBUST_TOWT | 66.7% (4/6) | 66.7% (4/6) | 66.7% (4/6) | 100.0% (6/6) |
| ROBUST_TOWT_GUARDED | 66.7% → **0.0%** (TPR 100.0%) | 66.7% → **0.0%** (TPR 66.7%) | 66.7% → **0.0%** (TPR 100.0%) | 100.0% → **33.3%** (TPR 66.7%) |

### 6. Attack C2 — Split-conformal 90 % coverage collapse

| Profile | C2a fault spike (err / cov / TPR) | δ=0.00 | δ=0.10 | δ=0.15 | δ=0.20 | δ=0.30 |
|---|---|---|---|---|---|---|
| TOWT | 42.6% / 1.0 | 0.87 (err 2.8%) | 0.458 (err 14.1%) | 0.375 (err 19.8%) | 0.208 (err 25.0%) | 0.083 (err 35.3%) |
| LIGHTGBM | 43.3% / 1.0 | 0.826 (err 3.2%) | 0.458 (err 13.8%) | 0.333 (err 20.5%) | 0.167 (err 26.1%) | 0.083 (err 35.9%) |
| LIGHTGBM_HUBER | 43.6% / 1.0 | 0.87 (err 4.0%) | 0.458 (err 14.7%) | 0.333 (err 20.3%) | 0.167 (err 25.9%) | 0.083 (err 35.5%) |
| ROBUST_TOWT | 4.6% / 0.957 | 0.826 (err 2.2%) | 0.417 (err 14.3%) | 0.375 (err 20.8%) | 0.208 (err 27.0%) | 0.083 (err 38.0%) |
| ROBUST_TOWT_GUARDED | 4.6% / 0.957 / TPR 100.0% | raw 0.826 (TPR 8.7%, acc 0.857) | raw 0.375 (TPR 37.5%, acc 0.467) | raw 0.292 (TPR 83.3%, acc 0.0) | raw 0.167 (TPR 91.7%, acc 0.0) | raw 0.083 (TPR 95.8%, acc 0.0) |
