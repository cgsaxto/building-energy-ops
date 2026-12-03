# ADR-0025: Open formats for metrics, logs and traces; Prometheus, Grafana and Tempo locally

**Status:** Accepted (2026-11-29; AWS telemetry section added in Phase 7e on 2026-12-03) · **Date:** 2026-11-29 · **Builds on:** ADR-0005 (outbox, SQS, watchdog), ADR-0011 (AWS),
ADR-0017 (SQS relay), [ADR-0026](0026-aws-network-without-nat.md) (AWS networking)

## Context
NFR-05 asks for JSON logs, five operational metrics, and traces across both services. The work worth following
crosses a transaction commit, an asynchronous listener, two queues and two languages, and most of it has no
user waiting for it: a file that never arrived, or a job that never came back, shows up nowhere unless
something measures it. The local stack needs something to look at, while the AWS deployment plans CloudWatch
(ADR-0011), so the services shouldn't depend on where their telemetry ends up.

## Decision
- **The services speak open formats, and where they go is configuration:** metrics in Prometheus's text
  format, logs as JSON lines in the Elastic Common Schema's shape, traces over OTLP with W3C Trace Context.
  Without an OTLP endpoint no spans are exported; without the JSON setting, logs are plain text.
- **Actuator has its own port** (8081): health and metrics need no token there, and the API's port answers 404
  for them. Keeping that port private is the network's job: localhost only in Compose, and no load balancer
  route to it in AWS.
- **Gauges that need a query are refreshed every 30 s**, not when scraped, so a slow database can't hold up a
  scrape. Timers record only after commit. Fixed series exist from start-up, so 0 and "no data" differ.
  Buildings are labelled by code, never by MPRN.
- **One trace per piece of work.** An import batch starts one, and it continues through the asynchronous
  listeners, into the analysis request, through the worker and back. The context travels in the message's
  `traceparent` attribute, outside the body, so the shared contracts (ADR-0021) don't change. Tracing never
  decides whether a job runs.
- **Only traces of real work.** Health checks, scrapes, idle polls and Spring Security's internal steps are
  left out. Every other trace is kept, since there are only a few files and jobs a day. The sampling rate is
  configurable, and the worker follows core-api's decision.
- **Ids tie the three together:** `job.id` and `batch.id` in logs, the job id on spans, and `traceId` on both
  services' log lines. The job id also covers what a trace can't (see Consequences).
- **Locally:** Prometheus with alert rules, Grafana with dashboards generated from code, and Tempo, all in
  Compose on localhost. CI's smoke test checks that both targets are scraped, the rules and dashboards are
  loaded, and core-api's traces arrive.

## Alternatives considered
- **CloudWatch from the code** (its metrics registry, its agent's formats). Fewer parts in AWS, but nothing to
  see locally, and the services would be tied to one destination.
- **Spring Boot's OpenTelemetry starter.** It also exports metrics over OTLP, a second copy of what Prometheus
  scrapes. Its tracing modules are used on their own.
- **Automatic instrumentation agents** for both services. Less code, but they don't know what a batch or a job
  is, and they add another moving part to each container. The spans that matter here are few.
- **The trace context in the event and the message body.** Resubmitted requests would keep their trace, but a
  shared contract and stored events would change for the sake of telemetry.
- **Jaeger.** A good trace viewer, but Grafana is already there for the metrics, and Tempo needs only itself
  and a volume.
- **Loki for the logs.** `docker compose logs` with a job or trace id is enough locally, and CloudWatch Logs
  queries the same JSON fields in AWS.

## Consequences
- A request that the outbox resubmits or the watchdog repeats starts a new trace. Its job id connects it to the
  first one.
- Spans are exported in batches: a process that is killed loses the last few seconds of them. Telemetry is for
  diagnosis. The audit trail is the case history and the audit log.
- With several core-api instances each reports its own gauges, so queries take the maximum.
- There is no Alertmanager locally: alerts show in Prometheus and notify nobody.
- `ImportLagHigh` fires after an hour on a stack loaded with the demo story, whose data ends in October 2026.
- **For the Terraform work (7e):** resolved in [AWS deployment (Phase 7e — 2026-12)](#aws-deployment-phase-7e--2026-12) below.

## AWS deployment (Phase 7e — 2026-12)
Because the services already speak open formats (Prometheus text, ECS JSON, OTLP/W3C Trace Context), AWS telemetry
is wired purely through ECS task definitions, IAM task roles, and CloudWatch — zero application telemetry libraries
were swapped for AWS SDKs:

- **Non-essential ADOT Collector sidecars (`v0.47.0`, ARM64):** `core-api` and `analytics-worker` each run a pinned
  `public.ecr.aws/aws-observability/aws-otel-collector:v0.47.0` sidecar (`essential = false`, `memory = 192 MiB`,
  `memoryReservation = 128 MiB`, `stopTimeout = 30`, built-in `["CMD", "/healthcheck"]`, zero `portMappings`).
  Application containers (`memory = 832 MiB`, summing cleanly to `1024 MiB` with the sidecar) declare `dependsOn: START`
  only, so a collector crash never takes down the service and shutdown drains the app before the collector flushes its
  final batch. Collector YAML configs live in `infra/aws/otel/` and are injected via `AOT_CONFIG_CONTENT`.
- **Loopback-only collection and strict port isolation:** Both sidecars listen strictly on `127.0.0.1:4318` (OTLP/HTTP
  traces) and `127.0.0.1:13133` (health check), and scrape `127.0.0.1:8081/actuator/prometheus` (`core-api`) and
  `127.0.0.1:9100/metrics` (`analytics-worker`). Ports `8081`, `9100`, and `4318` have zero Security Group ingress
  rules, zero ALB target groups or health checks, and zero container `portMappings`, reinforced by
  `MANAGEMENT_SERVER_ADDRESS=127.0.0.1` on `core-api`.
- **Cost-controlled metrics via SigV4 OTLP (with `awsemf` fallback):** Sidecars scrape every `60 s` (matching
  CloudWatch's 1-minute resolution) and apply Go RE2 `metric_relabel_configs` allowlists so only NFR-05 and essential
  runtime series (`http_server_requests_seconds` on `/api/*`, JVM heap, HikariCP) are sent to
  `https://monitoring.eu-west-1.amazonaws.com/v1/metrics` using `sigv4auth/metrics` (`cloudwatch:PutMetricData` on the
  task roles). Before applying `demo` to a real AWS account, [`spike-step6-telemetry.sh`](../../infra/terraform/scripts/spike-step6-telemetry.sh)
  verifies OTLP metric ingestion and PromQL alarms in `eu-west-1`; if unavailable on a target account,
  [`infra/aws/otel/README.md`](../../infra/aws/otel/README.md) documents switching `exporters.otlphttp/metrics` to
  `awsemf` without touching application code.
- **Scale-to-zero-safe CloudWatch alarms:** Because `analytics-worker` scales `0 ↔ 1` (ADR-0011), Prometheus's
  `ScrapeTargetDown` and `AnalysisWorkerStalled` alerts would false-fire whenever the worker is idle at `0` and are
  omitted in AWS. They are replaced by queue-centric alarms (`demo/modules/observability`):
  - `ApproximateAgeOfOldestMessage > 1800 s` (`notBreaching`) on both `analysis-requests` and `analysis-results`.
  - `ApproximateNumberOfMessagesVisible >= 1` (`notBreaching`) on both `analysis-requests-dlq` and
    `analysis-results-dlq` — both alarm families are required because SQS messages received more than three times
    without deletion can fall out of oldest-message age tracking (`maxReceiveCount = 5`).
  - Native CloudWatch PromQL alarms (`evaluation_criteria.promql_criteria`) for `AnalysisJobsStuck`,
    `AnalysisJobsFailing`, and `CaseSlaBreached`; `ImportLagHigh` stays opt-in (`enable_import_lag_alarm = false`)
    because the Brightwater demo dataset ends in October 2026.
  - All alarms notify a KMS-encrypted SNS topic (`energyops-demo-alerts`) with TLS-only transport and
    account/alarm-scoped KMS key access.
- **Traces via CloudWatch / X-Ray Transaction Search (`aws/spans`):** Account-level Transaction Search is provisioned
  once in `infra/terraform/persistent/transaction_search.tf` (`aws_xray_trace_segment_destination = CloudWatchLogs`,
  scoped `aws/spans` CloudWatch Logs resource policy, `100.0 %` default indexing for low-volume demos). Services export
  traces to `http://127.0.0.1:4318/v1/traces` (`MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT_OTLP_ENDPOINT` and
  `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT`), forwarded via `sigv4auth/traces` (`xray:PutTraceSegments`,
  `xray:PutTelemetryRecords`) to `https://xray.eu-west-1.amazonaws.com/v1/traces`, preserving all 8 cross-service spans.
- **Logs and cross-service correlation:** Both services log ECS JSON (`LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs`,
  `ANALYTICS_LOG_FORMAT=json`) to KMS-encrypted CloudWatch Log Groups (`/energyops/demo/*`) with 7–14 day retention
  (default 14 days). One CloudWatch Logs Insights query filtering on `traceId` returns correlated lines from both
  `core-api` and `analytics-worker`.
- **Verification posture:** Pinned ADOT `v0.47.0` container config checks (`validate-otel-configs.sh`), Terraform
  assertions (`services.tftest.hcl`, `observability.tftest.hcl`, `persistent.tftest.hcl`), and IAM OTLP boundary tests
  run on every PR at US$0. Live AWS spike, fault-isolation (`--fault-test-collector`), 8-span trace, and `traceId` log
  correlation checks (`verify-step6-telemetry.sh`) remain marked 🧪 in [docs/aws-deployment.md](../aws-deployment.md).

## Checked
On the Compose stack (2026-11-28 and 29): one uploaded file gave one trace of 8 spans across both services, from
its import batch to the applied result, and its trace id found both services' log lines. `TracingIT`,
`MetricsIT` and the analytics suite cover the same ground in CI.

On 2026-11-29, after a fresh Cork story: the database, core-api, the worker and Tempo agreed on all 149 jobs, and
each job's trace started at its import batch. Then in a browser, both dashboards
([data pipeline](../img/observability/pipeline.png)), the verification job's trace
([8 spans](../img/observability/trace.png)) with no error traces, its six log lines found by trace id, the three
scrape targets up with only `ImportLagHigh` not inactive, and health on port 8081 but not on 8080.
