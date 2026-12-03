# Building Energy Ops

An electricity monitoring and anomaly-handling platform for a small Irish business with several
office buildings. It closes the loop from **"meter data arrived"** to **"someone fixed the problem, and
we can prove it worked."**

```mermaid
flowchart LR
    A[Daily meter import<br/>ESB Networks HDF files] --> B[Expected-vs-actual<br/>baseline analysis]
    B --> C[Anomaly case<br/>created & assigned]
    C --> D[Facility manager<br/>investigates & fixes]
    D --> E[Monitoring period]
    E --> F{Recovered vs<br/>normal baseline?}
    F -- yes --> G[Case closed<br/>+ savings estimate<br/>estimated or indicative]
    F -- no --> C
```

> **Status:** Phases 0–6 done: import, detection, cases, verification, and an evaluation on 50 simulated
> buildings scored once on held-out weeks ([evaluation report](docs/evaluation-report.md)). Phase 7a–7d are done
> (staff console, PDF verification reports, local observability), and Phase 7e AWS `eu-west-1` Terraform IaC,
> zero-spend CI (Trivy, TFLint, mock tests, 115 IAM checks, OIDC read-only `plan`) and the
> [deployment & teardown runbook](docs/aws-deployment.md) are ready (US$0 spent so far; awaiting a live AWS
> account for the 🧪 acceptance gate and teardown). See [`docs/roadmap.md`](docs/roadmap.md).

## The scenario

*Brightwater Consulting Ltd* (fictional) runs three offices: Dublin, Cork and Galway. Every morning the
platform imports the previous day's half-hourly smart-meter readings. On Monday 5 October 2026 it notices
that the **Cork office used three to four times its expected energy all weekend**. It opens a case and
assigns it to the Cork facility manager. She finds the HVAC weekend schedule was overwritten during a
building-management-system update, restores it, and records the root cause. Two weekends later the
platform compares consumption with the building's normal, weather-adjusted baseline and **confirms it has
recovered**. It also estimates the energy, cost and carbon avoided, and **labels that estimate as
indicative**, because the fault was only observed for one weekend.

Full walkthrough: [`docs/demo-scenario.md`](docs/demo-scenario.md).

## The console

Staff sign in with Keycloak and land on the portfolio overview: one sentence for what needs attention and what
verified fixes save, then a row per building. After the story above, the energy manager sees Cork's fix
counted as an **indicative** saving, kept apart from estimated ones, and Dublin's open data-quality case
on track. A facility manager sees only their own buildings.

![The console's portfolio overview after the Cork story, signed in as the energy manager](docs/img/console/overview.png)

Each building has its actual against expected consumption, by hour or by day, with non-working days shaded and
the 95 % band around the expectation. Cork's bad weekend stands out against the hours around it:

![Cork's hourly consumption around the fault weekend: two weekend days far above the expected line and band](docs/img/console/building.png)

Each case answers "did the fix work?": the recovery result, the saving with its label, and a before/after chart
of the days the verification judged, each against the normal baseline it used
([full page](docs/img/console/case.png)). Each verification also produces a PDF report, made when it completes
and kept with its SHA-256, which every download is checked against:

![Page 1 of Cork's verification report: recovered, an indicative saving of 683 kWh, the case and the before/after chart](docs/img/console/report.png)

## Seeing it run

One trace follows a file from its import, through the queue and the Python worker, to the result core-api applies.
This is the job that verified Cork's fix:

![One trace of 8 spans across core-api and analytics-worker, from the import batch to the applied result](docs/img/observability/trace.png)

Grafana also shows how old each building's data is, the analysis jobs and their queues
([dashboard](docs/img/observability/pipeline.png)), and the open cases by SLA status. Both services log JSON with the
same trace and job ids. More in [observability](docs/observability.md).

## What makes it different from a threshold alerter

| Typical sensor alerting | This platform |
|---|---|
| Real-time readings, fixed thresholds ("> 50 kW") | **Daily batch files**, judged against a **weather- and calendar-aware baseline** ("3.5× what this building normally uses on a Saturday at 12 °C") |
| Alert fires, then nothing | **Case workflow** with assignment, working-day SLAs, root-cause taxonomy |
| No feedback | **Verification**, reported as two separate answers: *is it back to normal?* and *how much did it save?*, the second labelled by how much data supports it |
| Thresholds set by feel | **Measured on a benchmark** with known faults, tuned on one split and scored once on held-out weeks: 25 of 26 faults found, one false case in 12.6 building-years, savings within 3 % with a calibrated 90 % interval ([report](docs/evaluation-report.md)) |

## Irish context

- Parses the **ESB Networks Harmonised Downloadable File (HDF)** format for 30-minute smart-meter data;
  meters are identified by **MPRN**.
- **Met Éireann** hourly station temperatures (Dublin Airport, Cork Airport, Athenry) drive the weather
  adjustment; Open-Meteo fills the most recent days until Met Éireann's monthly release.
- The **Irish public holiday** calendar (including St Brigid's Day) decides which days count as
  non-working, both for detection and for SLA deadlines.
- Times are handled in `Europe/Dublin`, including the 46- and 50-interval days when clocks change.

## Architecture at a glance

```mermaid
flowchart LR
    UI[React console] -- OIDC --> KC[Keycloak]
    UI --> CORE
    DROP[(S3 drop bucket<br/>daily HDF files)] --> CORE
    MET[Met Éireann<br/>open data] --> CORE
    subgraph CORE [core-api · Java 25 / Spring Boot 4 · modular monolith]
        BLD[buildings] --- ING[ingestion] --- ANA[analysis] --- CASE[cases] --- VER[verification]
    end
    CORE --> PG[(PostgreSQL 17)]
    CORE -- jobs via outbox --> SQS[[SQS]]
    SQS --> PY[analytics<br/>Python / FastAPI<br/>baselines · detection · M&V]
    PY -- results --> SQS
    PY <--> S3[(S3<br/>extracts · results · reports)]
```

Details: [`docs/architecture.md`](docs/architecture.md).

## Getting started

Requirements: Docker, JDK 25, Python 3.12 with [uv](https://docs.astral.sh/uv/), Node.js 24 (console development only).

```bash
make up       # build and start the stack, wait until everything is healthy
make smoke    # end-to-end checks: health, tokens, queues, bucket, console
make test     # core-api (Testcontainers), analytics, simulator, evaluation and console tests
make lint     # static checks across Python, Java, console, and Terraform (fmt, validate, TFLint, Trivy)
make test-terraform  # US$0 Terraform lint, mock tests, 115 IAM checks, and ADOT container config validation
make demo     # generate the demo scenario and replay its 493 meter files into the stack
make demo-check   # on a fresh stack: play the demo story end to end and check every outcome
make help     # all targets
```

| Service | URL | Notes |
|---|---|---|
| Console | http://localhost:3000 | sign in as a demo user below; `make web-dev` serves it with hot reload on :5173 |
| core-api | http://localhost:8080 | `/swagger-ui.html`; actuator on http://localhost:8081 (localhost only): `/actuator/health`, `/actuator/prometheus` |
| analytics | http://localhost:8001 | `/health`, `/docs` |
| Keycloak | http://localhost:8180 | admin / admin · demo users `energy.manager`, `fm.dublin`, `fm.cork`, `fm.galway`, `viewer` (password `demo`) |
| Mailpit | http://localhost:8025 | catches all outgoing email |
| Grafana | http://localhost:3001 | admin / admin · dashboards *Data pipeline* and *Cases and API* ([observability](docs/observability.md)) |
| Prometheus | http://localhost:9095 | targets, alert rules (`/alerts`) |
| Tempo | http://localhost:3200 | traces; browse them in Grafana (*Explore*, data source *Tempo*) |
| PostgreSQL | localhost:5433 | db `energyops` |

All credentials are for local development only.

## Documentation

- [Demo scenario](docs/demo-scenario.md) — the end-to-end story, with dates and expected outputs
- [Requirements](docs/requirements.md)
- [Architecture](docs/architecture.md)
- [Case lifecycle](docs/case-lifecycle.md) — state machine and working-day SLAs
- [Analytics methods](docs/analytics.md) — baseline model, detectors, verification maths
- [Evaluation report](docs/evaluation-report.md) — results on held-out weeks, TOWT vs LightGBM, failure-case gallery
- [Data model](docs/data-model.md)
- [Threat model](docs/threat-model.md)
- [Observability](docs/observability.md) — metrics, Grafana dashboards, alerts, JSON logs and traces across both services
- [AWS deployment & teardown runbook](docs/aws-deployment.md) — step-by-step `eu-west-1` bootstrap, OIDC CI setup, 🧪 verification log, and zero-leak teardown checklist
- [AWS & Terraform infrastructure](infra/terraform/README.md) — `eu-west-1` persistent vs disposable demo state isolation, US$0 verification matrix, cost estimates, and IAM architecture
- [Roadmap](docs/roadmap.md)
- [Architecture Decision Records](docs/adr/README.md)

## Tech stack

**Core API:** Java 25 · Spring Boot 4 · Spring Modulith · Spring Security · Spring Data JPA · Flyway · PostgreSQL 17 · Apache PDFBox (reports)
**Analytics:** Python 3.12 · FastAPI · pandas · NumPy (TOWT by least squares) · LightGBM (challenger, evaluated only) · matplotlib (report)
**Console:** React 19 · TypeScript · Vite · TanStack Query · React Router · oidc-client-ts (code + PKCE) · d3-scale/d3-shape (SVG charts) · nginx
**Infra:** Docker Compose · Keycloak · S3Mock · ElasticMQ · Terraform · AWS (eu-west-1) · GitHub Actions
**Testing:** JUnit 5 · Testcontainers · jqwik · REST Assured · Spring Modulith verification · pytest · Vitest · Testing Library

## Data

Meter data is **synthetic**, generated by [`tools/simulator`](docs/architecture.md#7-repository-layout)
with known injected faults, so detection and savings estimates can be checked against ground truth.
Weather data: Met Éireann (CC BY 4.0, source: Met Éireann) and Open-Meteo.com (CC BY 4.0).
