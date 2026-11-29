# ADR-0025: Open formats for metrics, logs and traces; Prometheus, Grafana and Tempo locally

**Status:** Accepted (2026-11-29) · **Date:** 2026-11-29 · **Builds on:** ADR-0005 (outbox, SQS, watchdog), ADR-0011 (AWS),
ADR-0017 (SQS relay)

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
- **For the Terraform work (7e):**
  - Where metrics and traces go in AWS is still to be decided. Logs go to CloudWatch Logs.
  - ADR-0011 lets the worker scale to zero. `AnalysisWorkerStalled` and `ScrapeTargetDown` would then fire in
    normal operation, so in AWS they have to depend on messages waiting in the queue.
  - Port 8081 must accept only the health check and whatever collects the metrics.

## Checked
On the Compose stack (2026-11-28 and 29): one uploaded file gave one trace of 8 spans across both services, from
its import batch to the applied result, and its trace id found both services' log lines. `TracingIT`,
`MetricsIT` and the analytics suite cover the same ground in CI.

On 2026-11-29, after a fresh Cork story: the database, core-api, the worker and Tempo agreed on all 149 jobs, and
each job's trace started at its import batch. Then in a browser, both dashboards
([data pipeline](../img/observability/pipeline.png)), the verification job's trace
([8 spans](../img/observability/trace.png)) with no error traces, its six log lines found by trace id, the three
scrape targets up with only `ImportLagHigh` not inactive, and health on port 8081 but not on 8080.
