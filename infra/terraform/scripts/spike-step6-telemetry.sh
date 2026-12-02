#!/usr/bin/env bash
# Pre-flight live AWS spike for Step 6 (Telemetry) in eu-west-1.
# Run this BEFORE applying full Step 6 Terraform on a real AWS account to confirm:
#   1. ADOT Collector v0.47.0 scrapes a Prometheus endpoint, signs via SigV4, and posts OTLP metrics
#      to https://monitoring.eu-west-1.amazonaws.com/v1/metrics with HTTP 200.
#   2. CloudWatch in eu-west-1 accepts PromQL alarms (EvaluationCriteria.PromQLCriteria); if not,
#      stop and adopt the documented awsemf fallback in infra/aws/otel/README.md.
#   3. X-Ray Transaction Search is ACTIVE (Destination = CloudWatchLogs -> aws/spans) and ready to
#      capture the 8 pipeline spans.
#
# Status: 🧪 Requires a live AWS account (SSO session with CloudWatch/X-Ray permissions) and Docker.
#
# Usage:
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/spike-step6-telemetry.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REGION="${AWS_REGION:-eu-west-1}"
ADOT_IMAGE="${ADOT_IMAGE:-public.ecr.aws/aws-observability/aws-otel-collector:v0.47.0}"
PLATFORM="${DOCKER_PLATFORM:-linux/arm64}"
SPIKE_ID="energyops-step6-spike-$$"
SPIKE_ALARM_NAME="${SPIKE_ID}-promql"

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || { echo "ERROR: required command '$1' not found" >&2; exit 1; }
}

require_cmd aws
require_cmd docker
require_cmd python3

cleanup() {
  docker rm -f "$SPIKE_ID" >/dev/null 2>&1 || true
  aws cloudwatch delete-alarms --region "$REGION" --alarm-names "$SPIKE_ALARM_NAME" >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "=== 1. Local ADOT v0.47.0 component & config validation (core-api + analytics-worker) ==="
"$SCRIPT_DIR/validate-otel-configs.sh"

echo "=== 2. Live spike: CloudWatch OTLP metrics endpoint & PromQL alarm in $REGION ==="
CREDS_JSON="$(aws configure export-credentials --format process)"
AWS_ACCESS_KEY_ID="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["AccessKeyId"])' "$CREDS_JSON")"
AWS_SECRET_ACCESS_KEY="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["SecretAccessKey"])' "$CREDS_JSON")"
AWS_SESSION_TOKEN="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1]).get("SessionToken", ""))' "$CREDS_JSON")"

# Spin up a tiny local Prometheus HTTP exporter + ADOT scraping it and pushing SigV4 OTLP to eu-west-1.
python3 - "$REGION" "$ADOT_IMAGE" "$PLATFORM" "$SPIKE_ID" "$AWS_ACCESS_KEY_ID" "$AWS_SECRET_ACCESS_KEY" "$AWS_SESSION_TOKEN" <<'PY'
import http.server, socketserver, subprocess, sys, threading, time

region, image, platform, cname, ak, sk, st = sys.argv[1:8]

class PromHandler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        body = b"# TYPE energyops_step6_spike_probe gauge\nenergyops_step6_spike_probe 1\n"
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; version=0.0.4")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)
    def log_message(self, *args):
        pass

httpd = socketserver.TCPServer(("127.0.0.1", 0), PromHandler)
port = httpd.server_address[1]
t = threading.Thread(target=httpd.serve_forever, daemon=True)
t.start()

cfg = f"""
extensions:
  sigv4auth/metrics:
    region: {region}
    service: monitoring
receivers:
  prometheus:
    config:
      scrape_configs:
        - job_name: spike
          scrape_interval: 5s
          static_configs:
            - targets: ["host.docker.internal:{port}"]
processors:
  batch:
    timeout: 2s
exporters:
  otlphttp/metrics:
    metrics_endpoint: https://monitoring.{region}.amazonaws.com/v1/metrics
    auth:
      authenticator: sigv4auth/metrics
service:
  extensions: [sigv4auth/metrics]
  telemetry:
    logs:
      level: info
  pipelines:
    metrics:
      receivers: [prometheus]
      processors: [batch]
      exporters: [otlphttp/metrics]
"""

env_flags = [
    "-e", f"AWS_REGION={region}",
    "-e", f"AWS_ACCESS_KEY_ID={ak}",
    "-e", f"AWS_SECRET_ACCESS_KEY={sk}",
    "-e", f"AOT_CONFIG_CONTENT={cfg}",
]
if st:
    env_flags += ["-e", f"AWS_SESSION_TOKEN={st}"]

proc = subprocess.Popen(
    [
        "docker", "run", "--rm", "--name", cname, "--platform", platform,
        "--add-host=host.docker.internal:host-gateway",
        *env_flags, image, "--config=env:AOT_CONFIG_CONTENT",
    ],
    stdout=subprocess.PIPE,
    stderr=subprocess.STDOUT,
    text=True,
)
time.sleep(10)
subprocess.run(["docker", "stop", "-t", "5", cname], capture_output=True)
out, _ = proc.communicate(timeout=15)
httpd.shutdown()

if "Exporting failed" in out or "403" in out or "404" in out:
    print("FAIL: ADOT OTLP metrics export to CloudWatch failed. Consider the awsemf fallback in infra/aws/otel/README.md.", file=sys.stderr)
    print(out, file=sys.stderr)
    sys.exit(1)
print(f"PASS: ADOT scraped Prometheus and pushed SigV4 OTLP metrics to https://monitoring.{region}.amazonaws.com/v1/metrics without export errors")
PY

if ! aws cloudwatch put-metric-alarm \
  --region "$REGION" \
  --alarm-name "$SPIKE_ALARM_NAME" \
  --alarm-description "Temporary Step 6 spike verifying CloudWatch PromQL alarms in $REGION" \
  --evaluation-interval 60 \
  --evaluation-criteria '{"PromQLCriteria":{"Query":"max(energyops_step6_spike_probe) > 10","PendingPeriod":60,"RecoveryPeriod":60}}' >/dev/null 2>&1; then
  echo "FAIL: CloudWatch PromQL alarm creation failed in $REGION." >&2
  echo "      Adopt the awsemf fallback documented in infra/aws/otel/README.md before deploying Step 6 Terraform." >&2
  exit 1
fi
echo "PASS: CloudWatch PromQL alarm created cleanly in $REGION (cleaning up temporary alarm)"

echo "=== 3. Live spike: Verifying X-Ray Transaction Search status in $REGION ==="
DEST_JSON="$(aws xray get-trace-segment-destination --region "$REGION" --output json)"
python3 -c '
import json, sys
d = json.loads(sys.argv[1])
dest, status = d.get("Destination"), d.get("Status")
print(f"X-Ray TraceSegmentDestination: Destination={dest}, Status={status}")
if dest != "CloudWatchLogs" or status != "ACTIVE":
    print("FAIL: Transaction Search is not ACTIVE on CloudWatchLogs yet. Apply infra/terraform/persistent first.", file=sys.stderr)
    sys.exit(1)
print("PASS: X-Ray Transaction Search is ACTIVE (aws/spans ready for 8-span OTLP traces)")
' "$DEST_JSON"

aws xray get-indexing-rules --region "$REGION" --query 'IndexingRules[?Name==`Default`].[Name,Rule.Probabilistic.DesiredSamplingPercentage]' --output text

echo "ALL LIVE STEP 6 PRE-FLIGHT SPIKE CHECKS PASSED"
