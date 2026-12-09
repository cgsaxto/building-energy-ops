# Observability (NFR-05)

What the platform reports about itself, so that whoever runs it can tell whether data is arriving, analyses are
running and cases are being handled: metrics with dashboards and alerts, JSON logs, and traces across core-api and
the analytics worker. [ADR-0025](adr/0025-observability.md) has the decisions behind them.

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
| `energyops_sqs_queue_messages` | gauge | `queue` (`analysis-requests`) | Messages in the analysis request queue, as SQS approximates it. Polling it every 30 s alongside the DLQs also keeps the queue active on AWS so CloudWatch metrics don't pause after 6 h of inactivity. |
| `energyops_sqs_dlq_messages` | gauge | `queue` (`analysis-requests-dlq`, `analysis-results-dlq`) | Messages in a dead-letter queue, as SQS approximates it. Should be 0; anything else needs a look. |
| `energyops_cases_open` | gauge | `sla_status` (`ON_TRACK`, `DUE_SOON`, `DUE_TODAY`, `BREACHED`, `NONE`) | Open cases by where they stand against their working-day SLA ([case-lifecycle.md](case-lifecycle.md)), counted as the overview counts them: verified cases awaiting their close aren't open; `NONE` is a case fixed and being verified. |

Spring Boot adds its own (`http_server_requests_seconds`, JVM, Hikari pool, process), which the dashboards use
alongside these.

With more than one core-api instance, each reports the gauges it sees; take the maximum across instances.

The analytics worker serves its own on port 9100 (`prometheus_client`; `ANALYTICS_METRICS_PORT`):

| Metric | Type | Labels | What it says |
|---|---|---|---|
| `analytics_worker_jobs_total` | counter | `kind`, `outcome` (`computed`, `reused`, `failed`) | Requests handled. `reused`: a result already stored was sent again (a redelivery, ADR-0005); `failed`: left on the queue for redelivery. |
| `analytics_worker_job_duration_seconds` | histogram | `kind`, `outcome` | Time to handle one request, fitting the baseline included. |
| `analytics_worker_last_poll_timestamp_seconds` | gauge | — | When the worker last long-polled its queue (every 10 s when idle). |

The IoT edge ingestion bridge (`services/iot-bridge`, [iot-edge-gateway.md](iot-edge-gateway.md)) serves
`/health` (HTTP 200 only while its TLS 1.3 mTLS session to Mosquitto is connected) and Prometheus metrics
on port 9101 (`IOT_BRIDGE_METRICS_PORT`, bound to `127.0.0.1` on the host):

| Metric | Type | Labels | What it says |
|---|---|---|---|
| `iot_bridge_messages_total` | counter | `outcome` (`accepted`, `rejected`), `reason` (`none` or `RejectReason` such as `INVALID_SIGNATURE`, `REPLAY_DETECTED`, `DEVICE_REVOKED`, `IDENTITY_MISMATCH`, `STALE_TIMESTAMP`, `CRL_INVALID`) | Every MQTT frame evaluated by the bridge's verification pipeline; all rejection series initialize at 0 on startup. |
| `iot_bridge_batches_flushed_total` | counter | `outcome` (`accepted`, `duplicate`, `failed`) | Micro-batches flushed from the SQLite WAL spool to `core-api` `/api/v1/imports`. |
| `iot_bridge_pending_readings` | gauge | — | Verified readings currently buffered in SQLite awaiting `core-api` acknowledgement. |
| `iot_bridge_mqtt_connected` | gauge | — | `1` while the bridge holds an active TLS 1.3 mTLS session to Mosquitto, `0` otherwise. |
| `iot_bridge_last_flush_timestamp_seconds` | gauge | — | Unix timestamp of the last successful spool flush to `core-api`. |

## Prometheus and Grafana (local stack)

`make up` starts both (`infra/compose/prometheus`, `infra/compose/grafana`), on localhost only:

- **Prometheus**, http://localhost:9095, scrapes `core-api`'s management port, `analytics-worker`, and
  `iot-bridge` every 15 s and keeps 15 days.
- **Grafana**, http://localhost:3001 (admin / admin, development only), with Prometheus as its data source and two
  dashboards in the *Building Energy Ops* folder, provisioned read-only. Their JSON is generated by
  `infra/compose/grafana/dashboards.py` (`make dashboards`); edit that, not the JSON.
  - **Data pipeline**: import lag by building, import batches by outcome, stuck and queued analysis jobs, job
    duration p50/p95 by kind, jobs finished by outcome, dead letters, and the worker's last poll and requests.
  - **Cases and API**: open cases by SLA status (a tile per status, coloured only when it isn't zero, and a stacked
    history), API requests per second by status, p95 latency by route, server errors, JVM heap and database
    connections.

Colour carries meaning only where it means a state (on track, due soon, due today, overdue; a dead letter; a
stuck job), always next to the state's name.

## Alerts

Prometheus evaluates `infra/compose/prometheus/rules.yml`. There is no Alertmanager locally: firing alerts are on
http://localhost:9095/alerts. In a deployment they would route to the energy manager's on-call channel.

| Alert | When | Severity |
|---|---|---|
| `ScrapeTargetDown` | core-api or the worker hasn't answered a scrape for 2 min | critical |
| `AnalysisJobsStuck` | any stuck job for 10 min | warning |
| `DeadLetters` | any message in a dead-letter queue for 5 min | critical |
| `AnalysisJobsFailing` | any job failed in the last hour | warning |
| `AnalysisWorkerStalled` | the worker hasn't polled for more than 2 min, for 5 min | critical |
| `ImportLagHigh` | a building's newest readings are over 48 h old (a day's file missing), for 1 h | warning |
| `CaseSlaBreached` | any open case past its SLA for 15 min | warning |

On a stack loaded with the demo story, `ImportLagHigh` is pending for its first hour and then fires, once per
building: the story's data stops in October 2026. That is the data's age, not a fault. Right after a story or a
bulk import, the gauges can be up to about 45 s behind (a 30 s refresh, then a 15 s scrape), and Tempo's search
can take a little longer to list every trace.

## Logs

Every service writes one JSON object per line to stdout/stderr in the shape of the
[Elastic Common Schema](https://www.elastic.co/guide/en/ecs/current/index.html), which log stores (CloudWatch Logs
Insights, Loki, Elasticsearch) query by field: `@timestamp`, `log.level`, `log.logger`, `message`,
`service.name` / `.version` / `.environment`, `process.thread.name`, and `error.type` / `.message` /
`.stack_trace` with an exception.

- **core-api**: Spring Boot's structured logging, `LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs` (set in Compose; plain
  text in tests and an IDE). MDC entries become fields: `batch.id` while an import batch is processed, `job.id`
  while an analysis result is applied.
- **analytics and analytics-worker**: `analytics.logs`, `ANALYTICS_LOG_FORMAT=json`, the same shape. The worker's
  lines about a request carry its `job.id`; uvicorn's access log skips the container's `/health` checks.
- **iot-bridge**: `iot_bridge.logs`, `IOT_BRIDGE_LOG_FORMAT=json`, the same ECS shape with an `iot` object
  carrying security audit fields (`device_id`, `mprn`, `seq`, `outcome`, `reason`, or `batch_id` on flush).

So one job can be followed across both services by its id:

```console
$ docker compose logs core-api analytics-worker | grep 01a22270-1043-7001-9f05-1b1db8cd8d3a
analytics-worker  | {"@timestamp": "2026-11-28T13:54:59.496Z", ..., "message": "job 01a22270-... computed", "job": {"id": "01a22270-..."}}
core-api          | {"@timestamp": "2026-11-28T13:54:59.542Z", ..., "message": "Detection result applied: 0 candidate(s) for 2026-11-07 to 2026-11-08", "job": {"id": "01a22270-..."}}
```

Log lines worth knowing: `Import batch N completed: ...` (INFO) for every applied batch; `Detection result
applied` / `Verification result applied` (INFO) for every result; `Result already applied; acknowledged again`
for a redelivery (ADR-0005); WARN for a batch attempt that failed, a job the watchdog gave up on, and a gauge
that couldn't be refreshed.

## Traces

core-api traces with Micrometer Tracing and OpenTelemetry and exports over OTLP to Tempo
(`MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT`, set in Compose; without it nothing is exported, as in
tests). Browse them in Grafana: *Explore*, data source *Tempo*. With a handful of files and jobs a day every
trace is kept; `TRACING_SAMPLING_PROBABILITY` lowers that. The worker traces with OpenTelemetry's Python SDK
(`analytics.tracing`), exports where `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` is set, and follows core-api's decision on
whether a trace is kept.

One uploaded file, from import to applied result (Compose, one day of one meter;
[the job that verified Cork's fix, in Grafana](img/observability/trace.png)):

```
   0 ms  32 ms  core-api: import batch
  70 ms   5 ms    core-api: analysis-requests send
  75 ms  61 ms      analytics-worker: analysis request
  87 ms   2 ms        analytics-worker: read extract
  89 ms  34 ms        analytics-worker: compute
 123 ms   5 ms        analytics-worker: write result
 129 ms   4 ms        analytics-worker: analysis-results send
 137 ms  11 ms          core-api: analysis-results receive
```

**What starts a trace.** An API request, or an import batch (`import batch`). What a batch sets off belongs to its
trace: the module listeners that run after its transaction commits (`spring.task.execution.propagate-context`
carries the trace to their threads), and the analysis request they end in.

**Across SQS.** `AnalysisRequestRelay` sends in a producer span (`analysis-requests send`) and puts its context in
the message's `traceparent` attribute ([W3C Trace Context](https://www.w3.org/TR/trace-context/)). It travels
beside the body, so the message contract doesn't change. The worker handles the request in a span of that trace
(`analysis request`, with its kind, job id and outcome; an error, with the exception, when the job fails) and sends
its completion the same way. core-api's results listener joins the trace its message names
(`spring.cloud.aws.sqs.observation-enabled`).

Tracing never decides whether a job runs: a request without a usable `traceparent` is handled in a trace of its
own, and a worker that exports nothing still passes the context on. A redelivered request whose result is reused
has no `compute` span.

A request the outbox resubmits after a failure, or the watchdog repeats, starts a trace of its own: the original
one isn't stored with the event. `job.id` still ties them together, in the logs and as `energyops.job.id` on the
send.

**What isn't traced**, because it would bury the rest: health checks and Prometheus scrapes
(`TracingConfiguration`), scheduled polls that usually find nothing (`tasks.scheduled.execution`) and Spring
Security's internal steps (`spring.security`), both switched off under `management.observations.enable`.

**From a log line to its trace, and back.** Both services' JSON log lines carry `traceId` and `spanId` whenever a
trace is active. Paste the `traceId` into Tempo, or search the logs for it to find the lines of both services.

## AWS telemetry (Phase 7e)

In AWS `eu-west-1` ([ADR-0025](adr/0025-observability.md#aws-deployment-phase-7e--2026-12)), the services emit the
exact same Prometheus, ECS JSON, and OTLP formats without AWS SDK instrumentation:

- **Non-essential ADOT sidecars:** `core-api` and `analytics-worker` each run a pinned ARM64
  `aws-otel-collector:v0.47.0` sidecar (`essential = false`, `dependsOn: START`, `832 + 192 MiB` memory split,
  loopback-only `127.0.0.1:4318`, zero `portMappings`). Collector YAML configs live in
  [`infra/aws/otel/`](../infra/aws/otel/README.md) and are validated in CI via `validate-otel-configs.sh`.
- **Metrics & scale-to-zero-safe alarms:** Sidecars scrape `127.0.0.1:8081/actuator/prometheus` and
  `127.0.0.1:9100/metrics` every `60 s` with RE2 allowlists and export via SigV4 OTLP to CloudWatch Metrics
  (`awsemf` fallback documented in [`infra/aws/otel/README.md`](../infra/aws/otel/README.md)). Because
  `analytics-worker` scales `0 ↔ 1`, `ScrapeTargetDown` and `AnalysisWorkerStalled` are replaced by SQS
  `ApproximateAgeOfOldestMessage > 1800 s` + DLQ `>= 1` alarms (both queues) alongside native CloudWatch PromQL
  alarms (`AnalysisJobsStuck`, `AnalysisJobsFailing`, `CaseSlaBreached`) notifying a KMS-encrypted SNS topic;
  `ImportLagHigh` stays disabled by default for the October 2026 demo dataset.
- **Traces & logs:** Account-level X-Ray Transaction Search (`persistent/transaction_search.tf`, `aws/spans`, 100 %
  indexing) captures all 8 pipeline spans. Both services write ECS JSON logs to KMS-encrypted CloudWatch Log Groups
  (`/energyops/demo/*`, 7–14 day retention) searchable across services by a single `traceId`.
- **Verification:** Static, container, and mock-provider checks pass at US$0 in CI; live AWS spike and
  fault-isolation verification (`spike-step6-telemetry.sh`, `verify-step6-telemetry.sh --fault-test-collector`) are
  tracked as 🧪 in [AWS deployment & teardown runbook](aws-deployment.md).

