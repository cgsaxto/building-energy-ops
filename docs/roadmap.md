# Roadmap

Effort figures are **your** time: reviewing, running, learning the stack well enough to explain it in an
interview, and doing the hand-offs (repo, push, deploy). Implementation happens in sessions with
Claude Code.

| Phase | Scope | Demo at end of phase | Interview talking points | Your effort |
|---|---|---|---|---|
| **0 · Design** | These documents and ADRs | — | Problem framing, traceability | 3–5 h |
| **1 · Skeleton** | Monorepo, Maven wrapper, Spring Boot app, FastAPI app, Docker Compose (Postgres, Keycloak, LocalStack, Mailpit), Flyway baseline, CI; verify HDF format and weather feed ([requirements §5](requirements.md#5-technical-items-to-verify-in-phase-1)) | `docker compose up` → both services healthy, CI green | Reproducible environments | 6–10 h |
| **2 · Ingestion** | Buildings/meters/tariffs config, HDF + generic parsers, DST-safe conversion, idempotent revisioned import, S3 drop + daily scheduler, weather import, data-quality checks, **simulator** (three offices + fault injection) | Simulator drops a week of files → batches, readings, rejection report | Idempotency, DST edge cases, data lineage | 12–18 h |
| **3 · Analysis** | analytics service: TOWT baseline, `NON_WORKING_DAY_HIGH_USAGE` + DQ detectors; outbox → SQS → results flow; extracts in S3; consumption API (actual vs expected) | Cork's bad weekend shows up as a candidate with an expected-vs-actual curve | Polyglot async jobs, outbox, reproducibility | 12–18 h |
| **4 · Cases** | State machine, dedup into open cases, auto-assignment, building-scoped RBAC, Irish working-day SLAs + reminder job, root-cause taxonomy, dismissals, planned activities, notifications, audit | A case appears for Aoife; she acknowledges and resolves it; SLA emails in Mailpit | State machines, authorisation design, calendar logic | 12–18 h |
| **5 · Verification** | Reporting-period scheduling, IPMVP-style verification with bootstrap CI, outcome → case transitions, staleness on revisions, **`DemoScenarioIT`** end-to-end test | The full [demo scenario](demo-scenario.md) runs green, end to end | M&V methodology, counterfactuals, uncertainty | 10–16 h |
| **6 · Evaluation & ML** | Multi-building synthetic benchmark; detector tuning; LightGBM vs TOWT; baseload-creep detector; published evaluation report | Evaluation tables with P/R/F1, detection delay, savings error, CI coverage | Evaluation discipline, when not to ship ML | 12–20 h |
| **7 · Ship** | React console (overview, building chart, case before/after), PDF verification report, Terraform for AWS `eu-west-1`, dashboards, README + demo GIF | Live demo (you deploy) | IaC, cost control | 15–25 h |
| | | | **Total** | **82–130 h** |

## Suggested tracks

| Track | Phases | Your effort | At 10 h/week | At 20 h/week |
|---|---|---|---|---|
| **MVP: the full loop** | 0–5 | ~55–85 h | 6–9 weeks | 3–5 weeks |
| **Full** | 0–7 | ~82–130 h | 8–13 weeks | 4–7 weeks |

The MVP already delivers the whole story, *import → detect → case → fix → verify*, as an automated test.
Phase 6 adds data-science depth, and Phase 7 adds polish and a live URL.

Possible shortcut: in the MVP, swap SQS for a direct HTTP call to the analytics service. That saves
~3–5 h but loses the outbox/async story. Not recommended unless time is tight.

## Prerequisites before Phase 1

- [ ] **Install a JDK 25** (none installed yet): `brew install --cask temurin@25`. No global Maven needed (`./mvnw`).
- [x] Docker (29.x found)
- [ ] Python 3.12 for `analytics` / `simulator` (3.11 found; `uv` installs 3.12 per project)
- [ ] Choose a licence (MIT is typical)
- [ ] *Optional but valuable:* your own (or a friend's) ESB Networks HDF download, to confirm the real format

## Hand-off points (you perform these)

| When | Action |
|---|---|
| End of Phase 1 | Create the GitHub repository, push, enable Actions |
| End of each later phase | Push; optionally open a PR per phase for a reviewable history |
| Phase 7 | AWS account + budget alarm, `terraform apply`, and `terraform destroy` when done |
