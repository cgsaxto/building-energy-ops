# Roadmap

Effort figures are **your** time: reviewing, running, learning the stack well enough to explain it in an
interview, and doing the hand-offs (repo, push, deploy). Implementation happens in sessions with
Claude Code.

| Phase | Scope | Demo at end of phase | Interview talking points | Your effort |
|---|---|---|---|---|
| **0 · Design** | These documents and ADRs | — | Problem framing, traceability | 3–5 h |
| **1 · Skeleton** ✅ | Monorepo, Maven wrapper, Spring Boot app, FastAPI app, Docker Compose (Postgres, Keycloak, S3Mock, ElasticMQ, Mailpit), Flyway baseline, CI; verify HDF format and weather feed ([requirements §5](requirements.md#5-technical-items-to-verify-in-phase-1)) | `docker compose up` → both services healthy, CI green | Reproducible environments | 6–10 h |
| **2 · Ingestion** (2a ✅ calendar, time, parsers · 2b ✅ import pipeline · 2c-1 ✅ data quality, weather · 2c-2 ✅ simulator · acceptance gate: awaiting a current-format HDF sample, requested 2026-11-11) | Buildings/meters/tariffs config, HDF + generic parsers **validated on a real de-identified sample**, DST rule, import worker with all-or-nothing commits, effective-reading precedence + advisory locks, S3 drop + daily scheduler, weather import, **per-meter data-quality checks**, **simulator** | Simulator drops a week of files → batches, readings, rejection report; arrival-order property test green | Idempotency, reading precedence, DST, data lineage | 14–20 h |
| **3 · Analysis** (3a ✅ contracts, TOWT, detector · 3b-1 ✅ Python worker, strict contract · 3b-2a ✅ jobs, Java extract, cross-language contract · 3b-2b ✅ relay, results, watchdog · 3c ✅ end to end with the real worker, consumption API) | analytics service: TOWT baseline, `NON_WORKING_DAY_HIGH_USAGE`; extracts with quality columns; outbox → SQS → results with reuse-and-always-complete, apply-once and watchdog; **crash-recovery integration tests**; consumption API | Cork's bad weekend shows up as a candidate; killing the worker mid-job still opens exactly one case | Polyglot async jobs, failure-mode testing, reproducibility | 12–18 h |
| **4 · Cases** (4a ✅ staff directory, assignments, building scoping · 4b ✅ case domain and creation · 4c ✅ case API · 4d ✅ SLA job, notifications, audit · 4e ✅ planned activities, training exclusions · 4f ✅ organisation calendar, tariffs, building and meter management) | State machine, dedup into open cases, auto-assignment, building-scoped RBAC, Irish working-day SLAs + reminder job, root-cause taxonomy, dismissals, planned activities, notifications, audit | A case appears for Aoife; she acknowledges and resolves it; SLA emails in Mailpit | State machines, authorisation design, calendar logic | 12–18 h |
| **5 · Verification** (5a ✅ analytics maths, contracts · 5b-1 ✅ scheduling, jobs, results · 5b-2 ✅ pricing, case transitions, notifications · 5c ✅ staleness, data-quality verification · 5d ✅ story checks: `make demo-check`, all three stories green on 2026-11-19) | Reporting-period scheduling; **recovery check and savings estimate reported separately** (ESTIMATED / INDICATIVE / NOT_ESTIMABLE); recovery-driven case transitions; staleness on revisions; **the demo story checked end to end** (`make demo-check`, with the real analytics worker) + the long-fault and not-fixed variants | The full [demo scenario](demo-scenario.md) runs green: Cork `RECOVERED` + `INDICATIVE`, Galway variant `ESTIMATED` | Counterfactuals, data sufficiency, honest uncertainty | 10–16 h |
| **6 · Evaluation & ML** ✅ (6a ✅ benchmark, walk-forward harness, first dev run · 6b-1 ✅ model fixes (false alerts 22 → 1 at the same thresholds) · 6b-2 ✅ tuning on dev: separate non-working temperature terms + rel 0.1 / abs 15 kWh / min hours 0, recall 0.81 → 0.98 with 1 false case · 6b-3 ✅ runs bridge days that couldn't be judged; span vs evidence downstream; benchmark reproduces the clock change's HDF gap · 6c ✅ verification evaluation: separate terms and a 10 kWh recovery floor (0.969 exact, none closed early), split-conformal ESTIMATED interval (held-out coverage 0.67 → 0.93) · 6d ✅ LightGBM challenger: CV(RMSE) 8.2 % vs 8.9 % (+8.7 %, short of 10 %), more false cases and worse verification; TOWT stays provisionally, decided on test in 6f · 6e ✅ baseload-creep detector: a case weighed by one week's impact, verification deferred in the case flow; 15/17 creeps on dev, no false case · 6f-1 ✅ test split once: recall 0.96, 0.08 false cases per building-year, recovery 0.97, interval coverage 0.87, TOWT kept · 6f-2 ✅ [evaluation report](evaluation-report.md) with a failure-case gallery) | Multi-building synthetic benchmark with time-based splits; detector tuning on the dev split only; LightGBM vs TOWT on held-out weeks; baseload-creep detector; report with misses, false alarms, savings error and a failure-case gallery | Published evaluation report, including where TOWT wins | Evaluation discipline, when not to ship ML | 12–20 h |
| **7 · Ship** (7a ✅ overview: overview API, React console with Keycloak sign-in (PKCE), served by nginx in Compose, checked in a browser as the energy manager and a facility manager · 7b ✅ building chart (hour/day, band, shaded non-working days and activities) and cases: list, case page with the verification's before/after chart, recovery and labelled saving; verification days kept (V030); checked in a browser as the energy manager, a facility manager and a viewer · 7c ✅ verification report (VER-07): PDF rendered with PDFBox when a verification completes, kept in S3 with its SHA-256, hourly catch-up, download checked against the hash, from the case page · 7d ✅ observability (NFR-05): metrics on a management port, Prometheus with alert rules, Grafana dashboards, JSON logs, one trace from an import through the worker to the applied result (Tempo); checked in a browser · 7e IaC, CI & runbook ✅: two-stack `eu-west-1` Terraform (`persistent` + disposable `demo`), ADR-0026 zero-NAT networking, RDS PG17 + Option A Secrets + KMS S3/SQS + least-privilege IAM, 4 ARM64 Fargate services without `analytics` HTTP, worker `0 ↔ 1` scaling, ADOT sidecars + CloudWatch OTLP/PromQL + X-Ray Transaction Search, Trivy + TFLint + mock tests + 115 IAM checks + OIDC read-only `terraform-plan.yml`, updated ADR-0011/0025 and [deployment & teardown runbook](aws-deployment.md); **acceptance gate:** awaiting live AWS account for OIDC plan review, 🧪 runtime checks in [aws-deployment.md §7](aws-deployment.md#7-live-aws-verification-run-log-acceptance-gate), and post-test `demo` teardown) | React console (overview, building chart, case before/after), PDF verification report, Terraform for AWS `eu-west-1`, Prometheus + Grafana (NFR-05 metrics: import lag, job duration, stuck jobs, DLQ depth, open cases by SLA status from Phase 4 data), README + demo GIF; *optional:* photo/document attachments on cases (S3) | Live demo (you deploy) | IaC, cost control | 15–25 h |
| | | | **Total** | **84–132 h** |

## Suggested tracks

| Track | Phases | Your effort | At 10 h/week | At 20 h/week |
|---|---|---|---|---|
| **MVP: the full loop** | 0–5 | ~57–87 h | 6–9 weeks | 3–5 weeks |
| **Full** | 0–7 | ~84–132 h | 8–13 weeks | 4–7 weeks |

The MVP already delivers the whole story, *import → detect → case → fix → verify*, as an automated test.
Phase 6 adds data-science depth, and Phase 7 adds polish and a live URL.

Possible shortcut: in the MVP, swap SQS for a direct HTTP call to the analytics service. That saves
~3–5 h but loses the outbox/async story. Not recommended unless time is tight.

## Prerequisites before Phase 1

- [x] JDK 25 (Temurin 25.0.5)
- [x] Docker (29.8.1)
- [x] Python 3.12 (3.12.13) and uv
- [x] Licence: MIT
- [ ] **Needed by end of Phase 2:** a real ESB Networks HDF download (yours or a volunteer's) to de-identify
      and use as a test fixture ([ADR-0009](adr/0009-idempotent-daily-batch-ingestion.md))

## Hand-off points (you perform these)

| When | Action |
|---|---|
| End of Phase 1 | Push; check the first GitHub Actions run (repository already created) |
| End of each later phase | Push; optionally open a PR per phase for a reviewable history |
| Phase 7 | AWS account (IAM Identity Center SSO) + budget alarm, OIDC `plan` review, `terraform apply`, 🧪 checks in [`docs/aws-deployment.md`](aws-deployment.md), and `terraform destroy` immediately when done |
