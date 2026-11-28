# Observability (NFR-05)

What the platform reports about itself, so that whoever runs it can tell whether data is arriving, analyses are
running and cases are being handled. Phase 7d builds it in segments: metrics (7d-1, this page so far), Prometheus
and Grafana dashboards with alerts (7d-2), JSON logs (7d-3), and traces across core-api and the analytics worker
(7d-4).

## Where to scrape

core-api serves Actuator on its own **management port, 8081** (`management.server.port`), not on the API's 8080:
`/actuator/health` (with `/liveness` and `/readiness`) and `/actuator/prometheus`. Neither needs a token. The
port is meant to be reachable only inside the deployment's network: in Compose it is bound to `127.0.0.1` on the
host, and Prometheus scrapes it on the Compose network. The API's port answers 404 for `/actuator/**`.

Every series carries `application="core-api"`.

## Metrics

The five NFR-05 asks for, plus the queue they come from. Gauges whose values need a query (lag, queued and stuck
jobs, dead letters, open cases) are refreshed every 30 s by the `platform` schedule, not at scrape time, so a
scrape never waits on the database or SQS. Every fixed series exists from start-up at 0, so a dashboard shows 0
rather than "no data". Timers count work whose transaction committed.

| Metric | Type | Labels | What it says |
|---|---|---|---|
| `energyops_import_lag_seconds` | gauge | `building` | Seconds since the end of the newest reading of the building's stalest meter: how old the freshest complete picture of that building is. Daily HDF files make about 24–36 h normal. Buildings with no readings yet are absent. |
| `energyops_import_batch_duration_seconds` | histogram | `outcome` (`COMPLETED`, `COMPLETED_WITH_REJECTIONS`, `FAILED`, `DUPLICATE`) | An import batch from upload to finished, waiting for the worker included. |
| `energyops_analysis_job_duration_seconds` | histogram | `kind` (`DETECTION`, `VERIFICATION`), `outcome` (`COMPLETED`, `FAILED`) | An analysis job from created to its result applied, or to the watchdog giving up on it. |
| `energyops_analysis_jobs_queued` | gauge | — | Jobs waiting for a result. |
| `energyops_analysis_jobs_stuck` | gauge | — | Queued jobs with no result within the watchdog's timeout (`energyops.analysis.pipeline.watchdog-timeout`, 60 min): the ones the watchdog re-requests or fails next ([ADR-0005](adr/0005-transactional-outbox-and-sqs.md)). Should be 0. |
| `energyops_sqs_dlq_messages` | gauge | `queue` (`analysis-requests-dlq`, `analysis-results-dlq`) | Messages in a dead-letter queue, as SQS approximates it. Should be 0; anything else needs a look. |
| `energyops_cases_open` | gauge | `sla_status` (`ON_TRACK`, `DUE_SOON`, `DUE_TODAY`, `BREACHED`, `NONE`) | Open cases by where they stand against their working-day SLA ([case-lifecycle.md](case-lifecycle.md)), counted as the overview counts them: verified cases awaiting their close aren't open; `NONE` is a case fixed and being verified. |

Spring Boot adds its own (`http_server_requests_seconds`, JVM, Hikari pool, process), which the dashboards use
alongside these.

With more than one core-api instance, each reports the gauges it sees; take the maximum across instances.
