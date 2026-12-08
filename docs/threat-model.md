# Threat Model (STRIDE)

The system's value lies in **trustworthy numbers**: which buildings waste energy, and how much a fix
saved. The headline risks are therefore manipulated data producing false "verified savings", and leaked
consumption patterns revealing when buildings are empty.

## Assets

1. Meter readings and their revision history
2. Verification results (used to justify spending and report savings)
3. Case records (who did what, when)
4. Building occupancy patterns implied by consumption
5. Staff credentials; the ingestion client secret

## Trust boundaries

`File drop → ingestion` · `Internet → console (OIDC)` · `Machine client → upload API` ·
`core-api ↔ analytics (queue + S3)` · `core-api → Met Éireann / Open-Meteo` · `application → database / object storage`

## Threats and mitigations

| # | STRIDE | Threat | Mitigation | Ref |
|---|---|---|---|---|
| T1 | **S**poofing | Someone uploads a forged meter file to hide or fake consumption | Upload restricted to the ingestion client (client-credentials scope) and the Energy Manager; S3 drop bucket write access via IAM only; MPRN must match a configured meter | ING-02 |
| T2 | **T**ampering | An insider edits readings so a fix looks "verified" | No update path for readings, only new revisions from imports; verification is computed server-side and can't be edited; revisions inside a verified period mark it `STALE` and trigger a re-run | ING-05, VER-05 |
| T3 | Tampering | Forged or replayed analysis result message | IAM-scoped queues; results must reference an existing `QUEUED/RUNNING` job; idempotent on `job_id`; the result object's S3 key must sit under that job's prefix | ADR-0005 |
| T4 | **R**epudiation | "I never closed that case" / "I never changed the threshold" | `case_event` and `audit_entry` are append-only (trigger), with actor = authenticated subject | AUD-01 |
| T5 | **I**nformation disclosure | Consumption data shows when offices are empty, which is a physical security risk | No public dashboards; building-scoped access for facility managers; the viewer role only sees daily aggregates | NFR-01 |
| T6 | Information disclosure | Exported CSV opened in Excel executes a formula (CSV injection) | Exports escape cells starting with `=`, `+`, `-`, `@`, tab or CR | — |
| T7 | Information disclosure | S3 bucket misconfigured as public | Block Public Access at the account level, SSE-KMS, bucket policies deny non-TLS | ADR-0011 |
| T8 | **D**enial of service | Huge or malformed file exhausts memory | Streaming CSV parser; 20 MB size cap; row cap; per-batch timeout; failed batches don't block the next day's import | ING-06 |
| T9 | DoS | Weather source unavailable, so analysis stalls | Retry with backoff; after 24 h, analysis runs with a `weather_missing` flag (temperature terms dropped) and lower confidence; alert to Energy Manager | ING-08 |
| T10 | **E**levation of privilege | A facility manager reads another building's data or changes thresholds | Building scoping enforced in the application layer (repository filters + method security); role × endpoint × building test matrix | ADR-0007 |
| T11 | **T**ampering | Compromised upstream meter data poisons the 8-week training window (slow ramp, unexcluded Saturday-only boosts, or high-leverage extreme-temperature hours) to drift baselines and hide future faults | Opt-in Layer-1 per-regime bounded-leverage MM-IRLS (`analytics.robust_towt`) resists high-leverage temperature poisoning (P90 NW CV(RMSE) 23.4 % → 6.6 %); Layer-2 early-anchored CUSUM training quarantine (`analytics.integrity.audit_training`) cuts Saturday-only poisoning evasion by >50 % and flags 96–100 % of attacked buildings | [AI Security §5](ai-security-evaluation.md#5-training-time-poisoning-a1-and-a2) |
| T12 | **T**ampering | Stealthy detection-time evasion: suppressing a single night hour (`00:00`) to flatten `AFTER_HOURS_BASELOAD_CREEP`'s `p10` level, or running single-day weekend faults to evade `min_consecutive_days = 2` | Opt-in `p25` night level (`analytics.creep`) plus `audit_creep_nights` (`NIGHT_HOUR_SUPPRESSION`) halves `dev` creep evasion (94.1 % → 47.1 %) with 100 % attacked-building flagging; intermittent single-day weekend evasion remains a structural rule blind spot requiring edge authenticity (M2) | [AI Security §6](ai-security-evaluation.md#6-detection-time-stealthy-evasion-b1) |
| T13 | **T**ampering | Verification-time **Fraudulent Verified Savings**: shaving reporting weekends, scaling the reporting meter, replaying synthetic averages, or spiking fault days to forge `RECOVERED` / inflated `ESTIMATED` savings and collapse split-conformal 90 % coverage | Robust fault excess profiles (`verification._profile(..., robust=True)`) cut fault-spike bias ~10× (42.6 % → 4.6 %); Conformal-Physics Verification Guard (`analytics.integrity.audit_verification`: `OVER_SHAVING`, `WORKING_OCCUPIED_SHIFT`, `UNOCCUPIED_CROSS_DAY_MISMATCH`, `CONFORMAL_SHIFT`, `VARIANCE_ANOMALY`, `FAULT_INFLATION_SPIKE`) cuts `test` effective FVR to 0 % on proportional/oracle shaving and global scaling, and blocks 83–96 % of bilateral shifts once $\delta \ge 0.15$ | [AI Security §7](ai-security-evaluation.md#7-verification-spoofing-and-conformal-coverage-collapse-c1-and-c2) |

## Residual risks (accepted)

- **Upstream FDIA below the observational noise floor and adaptive spoofing:** M1's statistical and
  physics-consistent defenses (`analytics.robust_towt`, `analytics.integrity`, currently opt-in and benchmarked
  in [ai-security-evaluation.md](ai-security-evaluation.md)) substantially raise the cost of upstream data
  manipulation, but cannot prevent coherent sub-noise perturbations ($\le 5\%$ per side, C2b $\delta=0.10$),
  weather-matched synthetic replay on HVAC-only weekend faults (`2/6` residual cases on `test`), or single-day
  intermittent rule evasion (`B1a`). Full mitigation requires cryptographic meter/edge identity, payload
  signing, and anti-replay (planned in M2) together with periodic reconciliation against monthly supplier
  bills ([AI Security §8](ai-security-evaluation.md#8-failure-and-adaptive-attacker-analysis)).
- Building scoping is application-level, not database-level ([ADR-0008](adr/0008-postgresql-flyway-jpa.md)
  explains why RLS was not chosen).
