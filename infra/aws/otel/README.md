# AWS Distro for OpenTelemetry (ADOT) Collector Configurations (`eu-west-1`)

Version-controlled sidecar configurations for the pinned ARM64 ADOT Collector image
(`public.ecr.aws/aws-observability/aws-otel-collector:v0.47.0`), injected via `AOT_CONFIG_CONTENT`
into the `core-api` and `analytics-worker` ECS Fargate tasks.

## Design & Security Invariants

- **Loopback-only listeners, zero `portMappings`:** Both `otlp` (`127.0.0.1:4318`) and
  `health_check` (`127.0.0.1:13133`) bind exclusively to loopback inside the task's `awsvpc`
  network namespace, preserving Step 2's zero-ingress guarantee on ports `8081`, `9100`, and `4318`.
- **Cost-controlled allowlist scraping:** Prometheus `metric_relabel_configs` drops non-NFR-05
  series at scrape time (`60s` interval matching CloudWatch's 1-minute resolution) before
  converting to OTLP.
- **SigV4 via ECS Task Role:** `sigv4auth/metrics` (`service: monitoring`) and `sigv4auth/traces`
  (`service: xray`) sign requests dynamically using short-lived Task Role credentials
  (`cloudwatch:PutMetricData`, `xray:PutTraceSegments`, `xray:PutTelemetryRecords`).
- **Fault isolation & graceful flush:** ECS runs the collector with `essential = false` and
  `stopTimeout = 30`, while `core-api` and `analytics-worker` declare `dependsOn: START`. A
  collector failure cannot take down the service, and on task shutdown the app stops first before
  the collector flushes its final batch.

## Local US$0 Validation

Validate both configs against the pinned ARM64 ADOT Collector binary locally (no AWS credentials
needed — expects collector startup, `Everything is ready`, and clean `SIGTERM` exit):

```bash
for cfg in core-api analytics-worker; do
  docker run --rm --platform linux/arm64 \
    -e AWS_ACCESS_KEY_ID=test -e AWS_SECRET_ACCESS_KEY=test -e AWS_REGION=eu-west-1 \
    -e AOT_CONFIG_CONTENT="$(cat infra/aws/otel/${cfg}.yaml)" \
    public.ecr.aws/aws-observability/aws-otel-collector:v0.47.0 \
    --config=env:AOT_CONFIG_CONTENT
done
```

## Live AWS Spike & `awsemf` Fallback (🧪)

Before deploying full Step 6 Terraform to a live AWS account, run
[`infra/terraform/scripts/spike-step6-telemetry.sh`](../../terraform/scripts/spike-step6-telemetry.sh)
to verify:
1. ADOT scrapes Prometheus metrics and signs requests via SigV4.
2. `https://monitoring.eu-west-1.amazonaws.com/v1/metrics` accepts OTLP metrics and CloudWatch
   PromQL alarms evaluate cleanly in `eu-west-1`.
3. X-Ray Transaction Search (`aws/spans`) records all 8 pipeline spans.

**Fallback plan if OTLP metrics / PromQL alarms are unavailable on a target account:**
Replace `exporters.otlphttp/metrics` with `awsemf` (`namespace: EnergyOps/Metrics`,
`log_group_name: /energyops/demo/metrics-emf`, `region: eu-west-1`, `dimension_rollup_option: NoDimensionRollup`),
grant `logs:PutLogEvents` / `logs:CreateLogStream` on `/energyops/demo/metrics-emf:*` to the task
roles, and switch NFR-05 app alarms from `promql_criteria` back to classic namespace/dimension
`aws_cloudwatch_metric_alarm` definitions.
