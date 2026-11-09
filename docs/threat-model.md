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

## Residual risks (accepted)

- If the upstream meter-data provider is compromised, files arrive validly signed by IAM but contain
  false data. That's out of scope; a real deployment would reconcile against monthly supplier bills.
- Building scoping is application-level, not database-level ([ADR-0008](adr/0008-postgresql-flyway-jpa.md)
  explains why RLS was not chosen).
