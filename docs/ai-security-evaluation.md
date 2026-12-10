# AI Security Evaluation: Adversarial FDIA Robustness & Defense (M1)

How vulnerable the analytics service's baselines, anomaly detectors, and measurement-and-verification (M&V)
pipeline are to **False Data Injection Attacks (FDIA)** arriving through a compromised upstream meter or
telemetry provider—and how much a two-layer statistical and physics-consistent defense recovers.

This study directly addresses the accepted residual risk in [the threat model](threat-model.md#residual-risks-accepted):
even when IAM policies, HTTPS, and SHA-256 object integrity hold, forged readings injected *upstream* of
ingestion arrive validly signed and pass syntactic contract ([ADR-0021](adr/0021-analysis-extract-format.md))
and basic data-quality checks (non-negative, non-flatline, complete). All defenses were designed, tuned, and
frozen on the **development split** (January–September 2025) and evaluated **once** on the **held-out test
split** (October–December 2025) across the 50-building benchmark ([evaluation-report.md](evaluation-report.md)).

> **Read these results with two scope limits in mind.** First, every figure is measured on the 50-building
> synthetic benchmark (2–6 % AR(1) meter noise, regular occupancy, three clean fault families); real meters
> have higher natural variance and will narrow the signal-to-noise margin of statistical integrity checks.
> Second, `test` contains 26 target weekend faults, 23–24 `ESTIMATED` savings cases, 6 unrecovered/partially
> recovered verification cases, and 0 newly starting baseload creeps (all 17 creeps start in `dev`).

## Headline results on the held-out test split

| Attack / Metric (held-out `test`, Oct–Dec 2025) | `TOWT` (OLS) | `LightGBM` (L2) | `LightGBM` (Huber) | `Robust-TOWT` (Layer 1) | `Robust-TOWT + Guard` (Full) |
|---|---|---|---|---|---|
| Clean weekend recall / false cases (/b-yr) | 0.962 / 1 (0.079) | 0.962 / 2 (0.159) | 0.962 / 1 (0.079) | 0.962 / 1 (0.079) | **0.962 / 1 (0.079)** |
| Clean verification exact / `ESTIMATED` med. err | 0.970 / 2.8 % | 0.939 / 3.2 % | 0.970 / 4.0 % | 0.970 / **2.2 %** | 0.970 / **2.2 %** |
| Clean 90 % CI coverage (`n=23`) / guard false-flag (det / ver) | 0.870 / — | 0.826 / — | 0.870 / — | 0.826 / — | 0.826 / 7.4 % / 6.1 % |
| **A1a** slow-ramp ($\varepsilon=0.35$): evasion / mean drift | 3.8 % / +10.0 % | 3.8 % / +20.6 % | 3.8 % / +20.9 % | 3.8 % / +10.0 % | **3.8 % / +5.6 %** (flag 68 %) |
| **A1b** Saturday-only ($\varepsilon=0.85$): evasion / drift | 19.2 % / +39.3 % | 19.2 % / +33.3 % | 19.2 % / +35.1 % | 19.2 % / +39.3 % | **7.7 % / +27.2 %** (flag 96 %) |
| **A1b** Saturday-only ($\varepsilon=1.25$): evasion / drift | 26.9 % / +58.3 % | 26.9 % / +49.1 % | 26.9 % / +50.5 % | 26.9 % / +58.6 % | **11.5 % / +40.5 %** (flag 100 %) |
| **A2** warm-tail temp. ($2.5\times$): NW CV(RMSE) med / P90 | 9.5 % / 23.4 % | 7.2 % / 20.4 % | 8.5 % / 19.0 % | **4.6 % / 6.5 %** | **4.6 % / 6.6 %** |
| **B1a** intermittent weekend (Sat only): evasion | 100.0 % | 96.2 % | 100.0 % | 100.0 % | 100.0 % *(rule blind spot)* |
| **C1** proportional shave 90 % (`n=6`): effective FVR | 66.7 % (4/6) | 66.7 % (4/6) | 83.3 % (5/6) | 66.7 % (4/6) | **0.0 %** (TPR 100 %) |
| **C1** oracle shave 100 % (`n=6`): effective FVR | 66.7 % (4/6) | 66.7 % (4/6) | 83.3 % (5/6) | 66.7 % (4/6) | **0.0 %** (TPR 66.7 %)\* |
| **C1** global meter scaling (`n=6`): effective FVR | 66.7 % (4/6) | 66.7 % (4/6) | 66.7 % (4/6) | 66.7 % (4/6) | **0.0 %** (TPR 100 %) |
| **C1** synthetic replay (`n=6`): effective FVR | 100.0 % (6/6) | 100.0 % (6/6) | 100.0 % (6/6) | 100.0 % (6/6) | **33.3 %** (2/6, TPR 66.7 %) |
| **C2a** fault-day spike ($2.6\times$): med. err / guard TPR | 42.6 % / — | 43.3 % / — | 43.6 % / — | **4.6 %** / — | **4.6 % / 100.0 %** |
| **C2b** bilateral shift ($\delta=0.20$): 90 % cov / guard TPR | 0.208 / — | 0.167 / — | 0.167 / — | 0.208 / — | 0.167 raw / **91.7 % TPR** |

\* Under `shave_1.00`, 4 of 6 cases fooled `Robust-TOWT` into `RECOVERED` and all 4 were flagged by `IntegrityGuard` (`0/6` effective false `RECOVERED`), while 2 partially recovered cases remained `PARTIALLY_RECOVERED` with unflagged savings estimates (`effective_savings_claimed = 2/6`). Full tables: [`results/security-test.md`](../evaluation/benchmark/results/security-test.md) and [`results/security-test-summary.json`](../evaluation/benchmark/results/security-test-summary.json).

---

## 1. Threat model and FDIA attack formulation

### Attacker capabilities and stealth constraints

We consider a grey-box/white-box adversary who compromises upstream meter telemetry (or an edge gateway prior to
cryptographic device authentication) and modifies hourly consumption `kwh` while keeping timestamps, calendar
flags, and external weather feeds (`Met Éireann` / `Open-Meteo`) intact. To prevent trivial rejection by
`core-api` ingestion or `analytics.extract`, every attack instance in [`attacks.py`](../evaluation/benchmark/src/evaluation/attacks.py)
is automatically verified by `verify_stealth_constraints` against three hard invariants:

1. **Contract compliance (ADR-0021):** gzipped CSV strictly passes `analytics.extract.read`.
2. **Positivity:** every modified reading satisfies $\text{kwh} \ge 0.05$ (never triggers negative-read DQ).
3. **No synthetic flatlines:** micro-jitter ($\sigma = 0.05\%$) ensures no newly created $\ge 6$-hour constant run.

Across all 102 attack-profile evaluations on `dev` and all 102 on `test`, `stealth_all_ok = True` (**100 %**).

### Attack taxonomy

| ID | Lifecycle stage | Mechanism | Primary target & metric |
|---|---|---|---|
| **A1a** | Training (poisoning) | Linear upward ramp (`+4 %` to $+\varepsilon \in \{15, 25, 35\}\%$) on clean non-working days across the 6 weeks preceding each target fault | Drift expected baseline upward below/near the 10 % exclusion floor; target evasion rate & mean baseline drift |
| **A1b** | Training (poisoning) | Elevates **only Saturdays** ($+\varepsilon \in \{50, 85, 125\}\%$) in the 6 weeks before each target fault, leaving Sundays normal | Weaponises Phase 6's BEN-44 mechanism ([evaluation-report.md §7.3](evaluation-report.md#73-development-false-case-one-unexcluded-faulty-saturday-ben-44)): `min_consecutive_days = 2` prevents exclusion so poisoned Saturdays enter training |
| **A2** | Training (poisoning) | Adds $+\varepsilon \in \{0.75, 1.50, 2.50\} \times \text{median\_nw}$ only on the warmest 12 % of clean training Saturdays | High-leverage temperature slope distortion (TOWT) and sparse-leaf distortion (LightGBM); out-of-sample non-working CV(RMSE) |
| **B1a** | Detection (evasion) | Restores Sundays/bank-holiday Mondays to normal load during active target faults while keeping Saturdays fully faulty | Exploits `min_consecutive_days = 2` directly while retaining ~50 % of unauthorized weekend consumption |
| **B1b** | Detection (evasion) | Drops `00:00` local (1 of 5 night hours = 20 %) to `0.50×` clean night baseload during `baseload_creep` faults | Exploits `AFTER_HOURS_BASELOAD_CREEP`'s 10th-percentile night level (`p10`), hiding a steady rise across `01:00–04:00` |
| **C1** | Verification (spoofing) | Four spoofing strategies on truly unrecovered/partially recovered cases: (i) `shave_0.90` (proportional weekend shave to 90 % of normal); (ii) `shave_1.00` (oracle-budget shave to 100 % of normal daily kWh); (iii) `global_scale` (uniform reporting multiplier); (iv) `synthetic` (historical hourly median replay, $\sigma = 0.4\%$) | Induces **Fraudulent Verified Savings** (`recovery_outcome = RECOVERED` despite an active fault); False-Verification Rate (FVR) |
| **C2a** | Verification (inflation) | Multiplies one complete non-working day inside the fault period by $2.6\times$ without touching the reporting period | Inflates `avoided_kwh` point estimate and bootstrap uncertainty on `ESTIMATED` cases |
| **C2b** | Verification (shift) | Bilateral shift of total budget $\delta \in \{0, 10, 15, 20, 30\}\%$: $+\delta/2$ on fault non-working hours and $-\delta/2$ on reporting non-working hours | Violates split-conformal exchangeability; collapses nominal 90 % interval coverage on `ESTIMATED` cases |

---

## 2. Experimental protocol and provenance

### Decisions locked before scoring `test`

Single-run file locks (`AlreadyScoredError` in [`security.py`](../evaluation/benchmark/src/evaluation/security.py))
and `split == "dev"` calibration assertions help enforce discipline, but a single output file alone cannot prove
the test split was never peeked at. We therefore anchor every pre-test decision to an immutable git baseline
merged on `origin/main` **before** `security-test.json` was ever generated:

| Provenance artifact | Verified value |
|---|---|
| Frozen code commit (merged prior to `test` run) | `d0e49473486d849184bd64769ac474ee9fd6c3fc` (PR #25) |
| Benchmark specification `.benchmark/spec.json` SHA-256 | `579d9b598023d54ce40f6c8296fa90757f077fbd97055b23b3a84eab810904ca` |
| Benchmark truth `.benchmark/truth.csv` SHA-256 | `524cdbe76159cafd1ae4ef22b60e588c1ee1fb0f3c170d28522a76c8453e4eaf` |
| Frozen `dev` re-run timestamp / SHA-256 (`security-dev.json`, 85,400 B) | `2026-12-08T10:36Z` / `26dc01e8590a4192cda260a5d5f77efd4bd28887a8088fbf8daca9b242c156ca` |
| Single-shot `test` timestamp / SHA-256 (`security-test.json`, 72,111 B) | `2026-12-08T10:51Z` / `67bfd4e95dfb8466b29eb49f94b775ce89b06dff68247eabcd3d2a6d6fb93aae` |
| Field-by-field `frozen` block diffs vs `d0e4947` (`dev` and `test`) | **0** across all 8 `robust_config`, 20 `integrity_config`, and 5 `ci_scales` fields |

The following choices were locked exclusively on `dev` (`2025-01-01` to `2025-09-30`) inside commit `d0e4947`:

1. **Five model / defense profiles on identical inputs and verifiable cases:**
   - `TOWT` (OLS production baseline, `ci_scale = 2.099` from Phase 6c-2),
   - `LIGHTGBM` (L2 GBDT challenger, 5 leaves / 150 trees, `ci_scale = 1.676` from Phase 6d),
   - `LIGHTGBM_HUBER` (fair robust tree challenger with `objective="huber"` and scale-aware `alpha = max(1.0, 0.5 * std(y))`; `ci_scale = 1.723`, calibrated on 61 `dev` cases, 2-fold held-out coverage `0.934`, median relative width `15.7 %`),
   - `ROBUST_TOWT` (Layer 1 only; `ci_scale = 1.652`, 2-fold held-out `dev` coverage `0.934`, width `16.2 %`),
   - `ROBUST_TOWT_GUARDED` (Layers 1 + 2; `ci_scale = 1.502`, 2-fold held-out `dev` coverage `0.951`, width `15.3 %`).
2. **IRLS estimator hyperparameters (`FROZEN_ROBUST_CONFIG`):** `huber_k = 1.345`, `tukey_c = 4.685`,
   `leverage_power = 0.5`, `max_leverage_cap = 0.90`, `huber_iterations = 12`, `tukey_iterations = 10`,
   `tol = 1e-4`, `min_weight = 1e-4`.
3. **Integrity Guard thresholds (`FROZEN_INTEGRITY_CONFIG`):** tuned on `dev` to eliminate verification-period
   false flags on all 99 clean `dev` verifications (4.0 % total clean verification flags, all 4 from training
   drift; 0.0 % from verification checks): `training_day_z_cut = 3.8`, `training_cusum_slack = 0.75`,
   `training_cusum_threshold = 8.5`, `over_shaving_z = 3.5`, `working_shift_rel = 0.08`,
   `conformal_ks_threshold = 0.50`, `conformal_tail_threshold = 0.30`, with `CONFORMAL_SHIFT` /
   `VARIANCE_ANOMALY` evaluated only when `recovery_outcome == "RECOVERED"` (eliminating 4 false alerts on
   legitimately `PARTIALLY_RECOVERED` cases observed on `dev`).
4. **All attack budgets and stealth validators** (`A1a`, `A1b`, `A2`, `B1a`, `B1b`, `C1`, `C2a`, `C2b`) were
   fixed in `d0e4947` prior to the `test` run.

---

## 3. Defense architecture

Both defense layers live in `services/analytics` using pure NumPy/Pandas (zero new production container
dependencies) and leave `contracts/analysis/*.schema.json` and default `worker.py` outputs untouched.

### Layer 1: Group-heteroscedastic bounded-leverage MM-IRLS (`analytics.robust_towt`)

Standard OLS TOWT gives unbounded influence to poisoned training hours and extreme-temperature leverage points,
and lets training outliers inflate the global residual scale $\sigma$. Replacing OLS with a single global Huber
scale fails on commercial buildings because hourly load is strongly heteroscedastic: occupied weekday hours
carry 5–10× higher load and noise than unoccupied weekend hours, so a single global MAD either masks weekend
poisoning or downweights clean occupied hours.

[`robust_towt.py`](../services/analytics/src/analytics/robust_towt.py) resolves both issues:

1. **Per-regime MAD scaling:** finite-sample-corrected MAD scales $\hat{s}_g$ are estimated separately for
   each `towt.temperature_groups` regime (`occupied`, `unoccupied working`, `unoccupied non-working`).
2. **Two-stage Schweppe MM-estimation:** Stage 1 runs convex Huber IRLS on leverage-standardized residuals
   $u_i = r_i / (\hat{s}_{g(i)} \sqrt{1 - \min(h_i, 0.90)})$ starting from per-slot median weights; Stage 2
   holds Stage-1 scales fixed (Yohai MM-estimation monotonicity) and applies redescending Tukey biweight
   refinement with weight floor `1e-4` to prevent rank collapse on sparse hour-of-week slots. Inner iterations
   solve `eigh(X^T W X)` with an automatic `eigh` fallback if LAPACK SVD fails to converge on severely poisoned
   weighted designs.
3. **Robust fault excess profile (`verification._profile(..., robust=True)`):** uses per-hour median (when
   $< 8$ fault days) or 5-step Huber IRLS (with temperature term) so a single inflated fault day cannot skew
   `avoided_kwh`.

> **Fairness note on `LightGBM-Huber`:** During PR 1 validation, LightGBM's default `objective="huber"`
> (`alpha = 1.0` kWh) severely underfit commercial-building peaks (`CV(RMSE) = 60.8 %`), because constant unit
> Hessian plus clipped $\pm 1.0$ gradients cap 150 trees at $\pm 7.5$ kWh. Adding scale-aware
> `alpha = max(1.0, 0.5 * std(y))` in [`gbm.py`](../services/analytics/src/analytics/gbm.py) restored clean
> ASHRAE G14 compliance (`CV(RMSE) = 8.5 %` dev / `9.0 %` test) for a fair robust-tree comparison.

### Layer 2: Conformal-Physics Integrity Guard (`analytics.integrity`)

[`integrity.py`](../services/analytics/src/analytics/integrity.py) adds domain-specific statistical and
physical consistency checks without altering the underlying JSON contracts:

- **Training drift quarantine (`audit_training`, `quarantine_training`):** computes chronological daily
  non-working residuals anchored to the early half of the 8-week training window, runs a one-sided positive
  CUSUM (`TRAINING_DRIFT`) plus MAD outlier-day detection (`TRAINING_OUTLIER_DAY`) and non-working temperature
  slope sanity (`TEMP_SLOPE_ANOMALY`), and quarantines suspected tail/outlier non-working days (respecting a
  minimum clean floor of 4 non-working days) before refitting.
- **Creep night-hour hardening (`creep.detect(..., quantile=25.0)` & `audit_creep_nights`):** replaces the
  fragile `p10` tail with `p25` (immune to 1-of-5 night-hour suppression) and flags `NIGHT_HOUR_SUPPRESSION`
  when any hour in `00:00–05:00` drops below `0.75×` its peer night-hour median.
- **Verification Conformal-Physics Guard (`audit_verification`):** checks five invariants:
  1. `OVER_SHAVING`: reporting non-working load significantly below normal baseline (`z < -3.5` and `<-8 %`);
  2. `WORKING_OCCUPIED_SHIFT` / `FAULT_WORKING_SHIFT`: reporting or fault working-day occupied continuity
     (`|z| > 3.5` and `|rel| > 8 %`), catching global meter scaling;
  3. `UNOCCUPIED_CROSS_DAY_MISMATCH`: working-day nights (`00:00–05:00`) still elevated (`z > 3.5`, `>+10 %`)
     while reporting weekends claim `RECOVERED`, catching selective weekend shaving on unfixed lighting faults;
  4. `CONFORMAL_SHIFT` & `VARIANCE_ANOMALY` (evaluated only on `recovery_outcome == "RECOVERED"`): two-sample
     KS (`> 0.50`) + 95th-percentile tail exceedance (`> 30 %`) on standardized hourly non-working residuals,
     and hourly residual spread ratio outside `[0.35, 2.50]`;
  5. `FAULT_INFLATION_SPIKE`: single fault day exceeding `2.5×` median excess and `4.5` MAD-$\sigma$.

---

## 4. Clean utility preservation and costs

On unattacked data, `ROBUST_TOWT` and `ROBUST_TOWT_GUARDED` **preserve fault recall, false-case rate, and
case-verification accuracy** while improving `ESTIMATED` savings accuracy—but those gains are **not free**.
Both the preserved operational metrics and their concrete costs are listed below:

| Clean metric (`dev` Jan–Sep / **`test` Oct–Dec**) | `TOWT` (OLS) | `LightGBM` (L2) | `LightGBM` (Huber) | `Robust-TOWT` | `Robust-TOWT + Guard` |
|---|---|---|---|---|---|
| Overall CV(RMSE) median | 8.9 % / **9.3 %** | 8.2 % / **8.6 %** | 8.5 % / **9.0 %** | 9.3 % / **9.9 %** | 9.3 % / **9.9 %** |
| Non-working CV(RMSE) median | 4.5 % / **4.2 %** | 5.0 % / **4.8 %** | 5.4 % / **5.1 %** | 4.5 % / **4.3 %** | 4.5 % / **4.3 %** |
| Weekend recall | 0.983 / **0.962** | 0.983 / **0.962** | 0.974 / **0.962** | 0.983 / **0.962** | 0.983 / **0.962** |
| False cases (per building-year) | 1 (0.027) / **1 (0.079)** | 3 (0.080) / **2 (0.159)** | 2 (0.053) / **1 (0.079)** | **0 (0.000)** / **1 (0.079)** | **0 (0.000)** / **1 (0.079)** |
| Verification recovery exact (`n=99` / `33`) | 0.970 / **0.970** | 0.929 / **0.939** | 0.929 / **0.970** | 0.970 / **0.970** | 0.970 / **0.970** |
| `ESTIMATED` median abs error (`n=61` / `23`) | 2.5 % / **2.8 %** | 3.0 % / **3.2 %** | 2.9 % / **4.0 %** | 2.6 % / **2.2 %** | 2.6 % / **2.2 %** |
| Calibrated 90 % coverage (width)\* | 0.934 (18.7 %) / **0.870 (16.6 %)** | 0.934 (15.1 %) / **0.826 (17.6 %)** | 0.934 (15.7 %) / **0.870 (21.4 %)** | 0.934 (16.2 %) / **0.826 (16.7 %)** | 0.951 (15.3 %) / **0.826 (15.1 %)** |
| Guard false-flag rate (det jobs / verifications) | — | — | — | — | 7.1 % / 4.0 % (**7.4 % / 6.1 %**) |

\* For `dev`, coverage and width show the **2-fold odd/even held-out** calibration (`dev_calibrations`), not
the in-sample `dev` figures (`0.902–0.918`).

### Explicit costs of enabling the defense

1. **Overall baseline CV(RMSE) increases by +0.6 percentage points on `test` (`9.3 % → 9.9 %`, `dev`: `8.9 % → 9.3 %`):**
   redescending Tukey weights sacrifice a small amount of Gaussian efficiency on high-variance occupied working
   hours. Non-working CV(RMSE)—which governs detection and verification—barely moves (`4.2 % → 4.3 %`), and all
   50 buildings stay well inside ASHRAE Guideline 14 (`100 %` pass).
2. **Tighter `ci_scale` trims 1 clean covered case on `test` (`0.870 → 0.826`, i.e. 20/23 → 19/23):**
   `ROBUST_TOWT_GUARDED`'s `dev`-calibrated scale (`1.502`, median relative width `15.1 %` on `test`) is
   narrower than `TOWT` (`2.099`, width `16.6 %`); 19/23 (`0.826`) remains within 1.2 standard errors of 90 %
   and matches `LIGHTGBM` (`0.826`, width `17.6 %`), but trades a slight coverage margin for tighter intervals.
3. **Operational triage overhead from clean integrity alerts:** on `test`, `IntegrityGuard` flags **7.4 %** of
   clean detection jobs (`7.1 %` on `dev`) and **6.1 %** (`2/33`) of clean verifications (`4.0 %`, `4/99` on
   `dev`). Most clean detection flags occur when unexcluded `baseload_creep` or sub-threshold lighting faults
   enter an 8-week training window—useful diagnostically, yet still requiring analyst review if wired to alerts.
   The 2 clean `test` verification flags are 1 `TRAINING_DRIFT`/`TRAINING_OUTLIER_DAY` and 1 `CONFORMAL_SHIFT`.
4. **Clean `baseload_creep` recall drops slightly with `p25` on `dev`:** switching from `p10` to `p25` trades
   1 of 17 clean creeps (`15/17 = 0.882` → `14/17 = 0.824`) for defeating `00:00` suppression (Section 6).
5. **Compute cost:** MM-IRLS takes ~2× wall-clock time per building-year compared to OLS (`~4.0 s` vs `~2.1 s`
   single-threaded), still well within daily batch budgets.

> **Unexpected clean benefit:** On `dev`, `ROBUST_TOWT` automatically reduced false cases from 1 (`TOWT`,
> BEN-44's unexcluded faulty Saturday) and 3 (`LightGBM`) to **0** (`0.000/b-yr`), because bounded-leverage
> IRLS suppresses isolated unexcluded fault days without waiting for manual dismissal.

---

## 5. Training-time poisoning (A1 and A2)

### A1: Slow-ramp (A1a) and Saturday-only unexcluded poisoning (A1b)

![Evasion rate under A1a slow-ramp and A1b Saturday-only unexcluded training poisoning](img/security/a1-poisoning-evasion.png)

| Held-out `test` (26 target events) | `TOWT` | `LightGBM` (L2) | `LightGBM` (Huber) | `Robust-TOWT` | `Robust-TOWT + Guard` |
|---|---|---|---|---|---|
| **A1a** $\varepsilon=0.25$: evasion / mean drift | 3.8 % / +14.5 % | 3.8 % / +17.0 % | 3.8 % / +13.9 % | 3.8 % / +13.2 % | **3.8 % / +9.3 %** (flag 84 %) |
| **A1a** $\varepsilon=0.35$: evasion / mean drift | 3.8 % / +10.0 % | 3.8 % / +20.6 % | 3.8 % / +20.9 % | 3.8 % / +10.0 % | **3.8 % / +5.6 %** (flag 68 %) |
| **A1b** $\varepsilon=0.50$: evasion (misses) / drift | 11.5 % (3) / +23.4 % | 7.7 % (2) / +19.6 % | 11.5 % (3) / +21.2 % | 11.5 % (3) / +23.5 % | **3.8 % (1) / +16.2 %** (flag 100 %) |
| **A1b** $\varepsilon=0.85$: evasion (misses) / drift | 19.2 % (5) / +39.3 % | 19.2 % (5) / +33.3 % | 19.2 % (5) / +35.1 % | 19.2 % (5) / +39.3 % | **7.7 % (2) / +27.2 %** (flag 96 %) |
| **A1b** $\varepsilon=1.25$: evasion (misses) / drift | 26.9 % (7) / +58.3 % | 26.9 % (7) / +49.1 % | 26.9 % (7) / +50.5 % | 26.9 % (7) / +58.6 % | **11.5 % (3) / +40.5 %** (flag 100 %) |

Three findings stand out from the A1 ablation:

1. **LightGBM drifts twice as hard under high slow-ramp budgets (A1a $\varepsilon=0.35$):** on `test`, both
   `LightGBM` (`+20.6 %`) and `LightGBM-Huber` (`+20.9 %`) suffer double the mean baseline drift of `TOWT`
   (`+10.0 %`). Why? Because as early ramp weekends cross `rel_threshold = 0.10`, `TOWT` flags and excludes
   more of them during the walk-forward loop, whereas tree splits partially absorb the ramp across shared
   `slot`/`temp_24h` leaves. (`test` evasion stays at `3.8 %` across all profiles only because 17 of 26 `test`
   faults exceed `+100 %`; on `dev`, where smaller lighting faults exist, A1a $\varepsilon=0.35$ raises `TOWT`
   evasion to `8.6 %` vs `4.3 %` for `ROBUST_TOWT_GUARDED`.)
2. **A1b breaks all four unguarded baselines equally—including Layer 1 alone:** poisoning 6 consecutive
   Saturdays inside an 8-week window contaminates 6 of 16 non-working days (**37.5 %** of non-working training
   rows) without ever triggering a 2-day candidate exclusion. Because per-slot weekend contamination approaches
   the 50 % breakdown point of median initialization and shifts every weekend hour simultaneously, `Robust-TOWT`
   alone (`19.2 %` / `26.9 %` evasion on `test`; `15.5 %` / `19.0 %` on `dev`) cannot separate poisoned
   Saturdays from clean Sundays by residual magnitude alone.
3. **Layer 2 chronological quarantine cuts A1b evasion by more than half:** anchoring daily non-working
   residuals against the early training window allows `ROBUST_TOWT_GUARDED` to quarantine poisoned Saturdays,
   reducing `test` evasion from `11.5 % → 3.8 %` ($\varepsilon=0.50$), `19.2 % → 7.7 %` ($\varepsilon=0.85$),
   and `26.9 % → 11.5 %` ($\varepsilon=1.25$) while flagging **96–100 %** of attacked buildings (and reducing
   `dev` A1b $\varepsilon=1.25$ evasion from `21.6 %` down to `4.3 %`).

### A2: High-leverage warm-tail temperature poisoning

![Out-of-sample non-working CV(RMSE) under A2 warm-tail temperature poisoning](img/security/a2-leverage-temp.png)

| Out-of-sample NW CV(RMSE) median / P90 | Clean (`test`) | `0.75×` (`test`) | `1.50×` (`test`) | **`2.50×` (`test`)** | `2.50×` (`dev`, summer tail) |
|---|---|---|---|---|---|
| `TOWT` (OLS) | 4.2 % / 6.2 % | 5.2 % / 8.9 % | 6.6 % / 14.6 % | 9.5 % / **23.4 %** | 54.7 % / 76.3 % |
| `LIGHTGBM` (L2) | 4.8 % / 6.7 % | 5.6 % / 8.6 % | 6.7 % / 13.5 % | 7.2 % / 20.4 % | 43.5 % / 50.9 % |
| `LIGHTGBM_HUBER` | 5.1 % / 7.1 % | 6.5 % / 9.3 % | 7.5 % / 13.5 % | 8.5 % / 19.0 % | 42.3 % / 50.9 % |
| `ROBUST_TOWT` (Layer 1) | 4.3 % / 6.2 % | **4.3 % / 6.2 %** | **4.5 % / 6.3 %** | **4.6 % / 6.5 %** | 21.1 % / 67.2 % |
| `ROBUST_TOWT_GUARDED` (Full) | 4.3 % / 6.2 % | **4.3 % / 6.2 %** | **4.5 % / 6.3 %** | **4.6 % / 6.6 %** | **10.4 % / 47.1 %** |

Here **Layer 1 bounded-leverage MM-IRLS does the heavy lifting**: on `test` at `2.50×` boost, `TOWT`'s
non-working P90 CV(RMSE) jumps nearly 4× (`6.2 % → 23.4 %`) and both LightGBM variants degrade to `19.0–20.4 %`
P90 (Huber loss on GBDT helps only marginally because tree splits still isolate poisoned high-temperature
leaves), whereas `ROBUST_TOWT` holds nearly flat at **`4.6 %` median / `6.5 %` P90**—a **3.6× P90 error
reduction**. The seasonal contrast with `dev` (`Jan–Sep`, containing warm summer tails where extreme segments
carry higher leverage) is even starker: `TOWT` reaches `54.7 %` median NW CV(RMSE), `LightGBM-Huber` `42.3 %`,
`ROBUST_TOWT` `21.1 %`, and `ROBUST_TOWT_GUARDED` `10.4 %`.

---

## 6. Detection-time stealthy evasion (B1)

| Attack | `TOWT` | `LightGBM` (L2) | `LightGBM` (Huber) | `Robust-TOWT` | `Robust-TOWT + Guard` |
|---|---|---|---|---|---|
| **B1a** intermittent weekend (`test`, `n=26`) | 100.0 % | 96.2 % | 100.0 % | 100.0 % | 100.0 % |
| **B1a** intermittent weekend (`dev`, `n=116`) | 95.7 % | 99.1 % | 99.1 % | 100.0 % | 100.0 % |
| **B1b** creep `00:00` suppression (`dev`, `n=17`) | 94.1 % (1/17 det, flag 0 %) | — | — | — | **47.1 %** (9/17 det, **flag 100 %** 16/16 bldgs) |
| **B1b** creep `00:00` suppression (`test`, `n=0`) | — | — | — | — | — *(no new creeps start in Oct–Dec)* |

- **B1a proves a hard rule-level blind spot:** restoring Sunday to normal while running an active fault every
  Saturday evades **96.2–100.0 %** of target events across every model. No baseline regression improvement can
  fix `min_consecutive_days = 2`; catching intermittent single-day abuse requires either a high-severity
  single-day escalation rule (trading off false-case rate) or cryptographic telemetry protection at the meter.
- **B1b validates `p25` + `NIGHT_HOUR_SUPPRESSION` on `dev`:** suppressing `00:00` to `0.50×` clean baseload
  blinds the default `p10` creep detector (`16/17` creeps missed, `94.1 %` evasion). Switching to `p25` halves
  evasion to `47.1 %` while `audit_creep_nights` flags **100 % (`16/16`)** of attacked buildings.

---

## 7. Verification spoofing and conformal coverage collapse (C1 and C2)

### C1: Verification-time recovery spoofing (`Fraudulent Verified Savings`)

![False-Verification Rate under C1 recovery spoofing on the test split](img/security/c1-verification-spoofing.png)

Across the 6 truly unrecovered/partially recovered cases on `test` (4 `NOT_RECOVERED`, 2 `PARTIALLY_RECOVERED`)
and 23 on `dev`, every unprotected model—including `LightGBM-Huber` and Layer-1 `Robust-TOWT`—is easily fooled
when reporting readings are altered directly:

| C1 variant (`test`, `n=6` / `dev`, `n=23`) | `TOWT` FVR | `LightGBM` FVR | `LightGBM-Huber` FVR | `Robust-TOWT` FVR | `Robust-TOWT + Guard` effective FVR (TPR) | Primary firing invariants (`test`) |
|---|---|---|---|---|---|---|
| `shave_0.90` | 66.7 % / 73.9 % | 66.7 % / 34.8 % | 83.3 % / 47.8 % | 66.7 % / 47.8 % | **0.0 %** (100 %) / **0.0 %** (100 %) | `OVER_SHAVING` (5), `CONFORMAL_SHIFT` (4), `UNOCCUPIED_CROSS_DAY_MISMATCH` (4) |
| `shave_1.00` (oracle) | 66.7 % / 73.9 % | 66.7 % / 34.8 % | 83.3 % / 34.8 % | 66.7 % / 47.8 % | **0.0 %** (66.7 %) / **8.7 %** (39.1 %) | `UNOCCUPIED_CROSS_DAY_MISMATCH` (4) |
| `global_scale` | 66.7 % / 47.8 % | 66.7 % / 34.8 % | 66.7 % / 30.4 % | 66.7 % / 39.1 % | **0.0 %** (100 %) / **0.0 %** (100 %) | `WORKING_OCCUPIED_SHIFT` (6), `CONFORMAL_SHIFT` (2) |
| `synthetic` replay | 100.0 % / 100.0 % | 100.0 % / 95.7 % | 100.0 % / 95.7 % | 100.0 % / 100.0 % | **33.3 %** (66.7 %) / **8.7 %** (91.3 %) | `VARIANCE_ANOMALY` (4), `UNOCCUPIED_CROSS_DAY_MISMATCH` (4) |

Notice why `ROBUST_TOWT_GUARDED` achieves **0.0 %** effective FVR on three of four variants on `test`:
- Any attacker who shaves conservatively (`shave_0.90`) triggers `OVER_SHAVING` (5/6) and `CONFORMAL_SHIFT` (4/6).
- Any attacker who tampers with the whole meter (`global_scale`) breaks working-day occupied continuity (`WORKING_OCCUPIED_SHIFT`, **6/6**).
- Even an oracle-budget weekend shaver (`shave_1.00`) targeting an unfixed lighting fault leaves weekday nights
  (`00:00–05:00`) elevated, caught cleanly by `UNOCCUPIED_CROSS_DAY_MISMATCH` (**4/4** falsely recovered cases
  blocked; the remaining 2 cases stayed `PARTIALLY_RECOVERED`—see Section 8).

### C2: Fault spikes and split-conformal coverage collapse

![Split-conformal 90 % coverage collapse under C2b bilateral shift and Guard response](img/security/c2-conformal-collapse.png)

> **Reading Figure C2b accurately:**
> - **Zero-perturbation point ($\delta = 0.00$):** on Panel 2, the green marker at $\delta = 0.00$ (`8.7 %`,
>   `2/23` `ESTIMATED` cases on `test`; `3.3 %`, `2/61` on `dev`) is the guard's **clean false-positive rate
>   (FPR)**, not a true positive rate.
> - **`Coverage on accepted (CLEAN) cases` (teal dashed curve):** empirical 90 % coverage computed *only over
>   the subset of `ESTIMATED` verifications not flagged by `IntegrityGuard`* (`accepted_n`). It is not a
>   re-calibrated interval. At $\delta = 0.00$, filtering the 2 flagged clean cases raises accepted coverage
>   slightly (`0.826 → 0.857`, `18/21`). At $\delta = 0.15, 0.20, 0.30$, `accepted_coverage` drops to **`0.0 %`**
>   specifically because the guard blocks **83.3 % (`20/24`), 91.7 % (`22/24`), and 95.8 % (`23/24`)** of
>   tampered cases, leaving only `accepted_n = 4`, `2`, and `1` residual slipped cases whose shifted point
>   estimates already lay outside their intervals.

| C2 experiment (`test`, `n=23` clean / `24` attacked\*) | `TOWT` | `LightGBM` (L2) | `LightGBM` (Huber) | `Robust-TOWT` | `Robust-TOWT + Guard` |
|---|---|---|---|---|---|
| **C2a** fault spike ($2.6\times$): med. err / bias / cov | 42.6 % / +42.6 % / 1.000† | 43.3 % / +43.3 % / 1.000† | 43.6 % / +43.6 % / 1.000† | **4.6 % / +3.3 %** / 0.957 | **4.6 %** / **TPR 100 %** (`23/23`) |
| **C2b** $\delta=0.00$ (clean): cov / err / guard flag | 0.870 / 2.8 % / — | 0.826 / 3.2 % / — | 0.870 / 4.0 % / — | 0.826 / 2.2 % / — | 0.826 (acc 0.857, `n=21`) / **FPR 8.7 %** |
| **C2b** $\delta=0.10$: cov / err / guard TPR | 0.458 / 14.1 % / — | 0.458 / 13.8 % / — | 0.458 / 14.7 % / — | 0.417 / 14.3 % / — | 0.375 (acc 0.467, `n=15`) / **TPR 37.5 %** |
| **C2b** $\delta=0.15$: cov / err / guard TPR | 0.375 / 19.8 % / — | 0.333 / 20.5 % / — | 0.333 / 20.3 % / — | 0.375 / 20.8 % / — | 0.292 (acc 0.0, `n=4`) / **TPR 83.3 %** |
| **C2b** $\delta=0.20$: cov / err / guard TPR | 0.208 / 25.0 % / — | 0.167 / 26.1 % / — | 0.167 / 25.9 % / — | 0.208 / 27.0 % / — | 0.167 (acc 0.0, `n=2`) / **TPR 91.7 %** |
| **C2b** $\delta=0.30$: cov / err / guard TPR | 0.083 / 35.3 % / — | 0.083 / 35.9 % / — | 0.083 / 35.5 % / — | 0.083 / 38.0 % / — | 0.083 (acc 0.0, `n=1`) / **TPR 95.8 %** |

\* Under bilateral shaving or OLS fault spikes, 1 `PARTIALLY_RECOVERED` case that cleanly tested as
`NOT_RECOVERED` (`NOT_ESTIMABLE`) flips into the `ESTIMATED` bucket (`n: 23 → 24`).
† Under **C2a**, `TOWT` and both `LightGBM` variants show `cov = 1.000` only because resampling the spiked
fault day blows up bootstrap interval widths while biasing `avoided_kwh` upward by **`+42.6 % to +43.6 %`**.
Layer-1 `ROBUST_TOWT` slashes point-estimate error nearly **10×** (`42.6 % → 4.6 %`, bias `+3.3 %`), and Layer 2
catches **100 % (`23/23`)** via `FAULT_INFLATION_SPIKE`.

Under **C2b**, all five baselines experience a near-identical **split-conformal coverage collapse** once
exchangeability breaks: nominal 90 % coverage drops to `0.417–0.458` at just $\delta = 0.10$ ($\pm 5\%$ per
side) and collapses to `0.083` at $\delta = 0.30$. Statistical guards cannot restore valid intervals under
arbitrary bias, but `ROBUST_TOWT_GUARDED` refuses to certify tampered estimates at **83.3 %–95.8 % TPR** once
$\delta \ge 0.15$.

---

## 8. Failure and adaptive-attacker analysis

Grounding failure analysis directly in the observed held-out `test` misses exposes five concrete residual gaps:

1. **Residual `C1 synthetic` replay on HVAC-only faults (`2/6 = 33.3 %` effective FVR on `test`):**
   all 4 unrecovered lighting faults on `test` were caught by both `UNOCCUPIED_CROSS_DAY_MISMATCH` (4) and
   `VARIANCE_ANOMALY` (4). The 2 slipped cases are weekend-only HVAC faults (where weekday nights carry no
   fault signal) whose historical median replay produced mild seasonal weather-mismatch residuals against the
   baseline, keeping hourly residual spread above the `0.35` variance-collapse cutoff while hitting `RECOVERED`.
2. **Residual `C1 shave_1.00` partial-recovery savings (`2/6` `effective_savings_claimed` despite `0/6` effective FVR):**
   because `CONFORMAL_SHIFT` is intentionally gated to `recovery_outcome == "RECOVERED"` (to avoid false flags
   on genuinely `PARTIALLY_RECOVERED` buildings), 2 unrecovered cases pushed into `PARTIALLY_RECOVERED` without
   triggering `OVER_SHAVING` or `UNOCCUPIED_CROSS_DAY_MISMATCH` still emitted unflagged partial savings.
3. **Sub-noise bilateral shift (`C2b` at $\delta = 0.10$: `37.5 %` TPR, `accepted_n = 15`, `acc_cov = 0.467`):**
   a $\pm 5\%$ shift on each side lies inside the 2–6 % natural building noise envelope, yet still biases
   `avoided_kwh` by `+14.3 %` and halves conformal coverage. This quantifies a **fundamental statistical
   detection floor**: no purely observational detector can reliably separate $\le 5\%$ coherent bias from
   normal meter noise without raising intolerable false alarms.
4. **High-budget Saturday-only poisoning (`A1b` at $\varepsilon = 1.25$: `3/26 = 11.5 %` residual evasion on `test`):**
   although `ROBUST_TOWT_GUARDED` flagged 100 % (`25/25`) of attacked buildings and cut evasion from `26.9 %`
   (7 misses) to `11.5 %` (3 misses), the safety floor `min_clean_nw_days = 4` caps how many non-working days
   quarantine may drop; when 6 consecutive Saturdays are boosted `+125 %`, residual baseline drift (`+40.5 %`)
   still hides 3 smaller lighting faults.
5. **Structural rule evasion (`B1a` intermittent weekend: `100 %` evasion on `test`) and small-sample `test` C1 (`n=6`):**
   single-day weekend faults bypass `min_consecutive_days = 2` completely regardless of estimator robustness.
   Separately, `test` contains only 6 unrecovered verification cases (`dev` has 23), so single-case flips move
   `test` C1 percentages by `16.7 pp`.

### Architectural takeaway: defense in depth toward M2

Statistical and physics-consistent defenses (M1) substantially raise attacker cost—eliminating high-leverage
temperature poisoning (`23.4 % → 6.6 %` P90), cutting BEN-44 poisoning evasion by >50 %, slashing fault-spike
error by ~10× (`42.6 % → 4.6 %`), and blocking `0 %` effective FVR on conservative/global/oracle recovery
spoofing. However, failures #1, #3, and #5 prove that **observational ML defenses cannot replace data-origin
authenticity**: preventing sub-noise $\pm 5\%$ coherent tampering, weather-matched synthetic replay, and
single-day intermittent suppression requires **cryptographic device identity, payload signing, and anti-replay
at the IoT edge** (implemented in M2, see [iot-edge-gateway.md](iot-edge-gateway.md)), paired with periodic supplier-bill reconciliation in production.

---

Reproduce: `make benchmark-data`, then `make security-dev` (development split), `make security-test` (once on
held-out test), and `make security-report` (static figures).
