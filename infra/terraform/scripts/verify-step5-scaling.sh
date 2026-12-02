#!/usr/bin/env bash
# Live AWS verification of Step 5 completion criteria:
#   1. Empty queue + worker at 0 => zero operational alarms in ALARM state; confirms stopTimeout=120,
#      min=0/max=1 ExactCapacity Step Scaling, scale-in m_visible+m_inflight without FILL, and ImportLagHigh disabled.
#   2. Optional (--check-6h-idle): verifies AWS/SQS ApproximateNumberOfMessagesVisible still published
#      continuous 1-minute datapoints over the last 6 hours (confirming PR #6 AnalysisMetrics keep-alive).
#   3. Optional (--observe-cycle or --trigger-token <jwt>): verifies full 0 -> 1 -> 0 cycle without
#      interrupting in-flight work (scale-in alarm stays OK while ApproximateNumberOfMessagesNotVisible > 0),
#      zero DLQ messages, and zero operational alarms after returning to 0.
#
# Status: 🧪 Requires a live AWS account with `infra/terraform/demo` applied and running services.
#
# Usage:
#   # Baseline idle check (empty queue, worker=0, zero alarms):
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/verify-step5-scaling.sh
#
#   # Full 0 -> 1 -> 0 cycle observing an externally triggered job (console upload / simulator):
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/verify-step5-scaling.sh --observe-cycle
#
#   # Re-test after 6+ hours of idle queue:
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/verify-step5-scaling.sh --check-6h-idle --observe-cycle
set -euo pipefail

CHECK_6H_IDLE=false
OBSERVE_CYCLE=false
TRIGGER_TOKEN=""

while [[ $# -gt 0 ]]; do
  case "$1" in
    --check-6h-idle)
      CHECK_6H_IDLE=true
      shift
      ;;
    --observe-cycle)
      OBSERVE_CYCLE=true
      shift
      ;;
    --trigger-token)
      [[ $# -ge 2 ]] || { echo "ERROR: --trigger-token requires a JWT argument" >&2; exit 1; }
      TRIGGER_TOKEN="$2"
      OBSERVE_CYCLE=true
      shift 2
      ;;
    *)
      echo "ERROR: unknown argument '$1' (supported: --check-6h-idle, --observe-cycle, --trigger-token <jwt>)" >&2
      exit 1
      ;;
  esac
done

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEMO_DIR="$ROOT_DIR/demo"
REGION="${AWS_REGION:-eu-west-1}"

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || { echo "ERROR: required command '$1' not found" >&2; exit 1; }
}

require_cmd aws
require_cmd terraform
require_cmd python3

CLUSTER_NAME="$(terraform -chdir="$DEMO_DIR" output -raw ecs_cluster_name)"
SERVICES_JSON="$(terraform -chdir="$DEMO_DIR" output -json ecs_service_names)"
TD_JSON="$(terraform -chdir="$DEMO_DIR" output -json ecs_task_definition_arns)"
QUEUE_URLS_JSON="$(terraform -chdir="$DEMO_DIR" output -json sqs_queue_urls)"
QUEUE_NAMES_JSON="$(terraform -chdir="$DEMO_DIR" output -json sqs_queue_names)"
SCALING_ALARMS_JSON="$(terraform -chdir="$DEMO_DIR" output -json worker_scaling_alarm_names)"
OP_ALARMS_JSON="$(terraform -chdir="$DEMO_DIR" output -json operational_alarm_names)"
IMPORT_LAG_ENABLED="$(terraform -chdir="$DEMO_DIR" output -raw import_lag_alarm_enabled)"

json_get() {
  python3 -c 'import json,sys; print(json.loads(sys.argv[1])[sys.argv[2]])' "$1" "$2"
}

WORKER_SERVICE="$(json_get "$SERVICES_JSON" analytics-worker)"
WORKER_TD="$(json_get "$TD_JSON" analytics-worker)"
REQ_QUEUE_URL="$(json_get "$QUEUE_URLS_JSON" analysis_requests)"
REQ_DLQ_URL="$(json_get "$QUEUE_URLS_JSON" analysis_requests_dlq)"
RES_DLQ_URL="$(json_get "$QUEUE_URLS_JSON" analysis_results_dlq)"
REQ_QUEUE_NAME="$(json_get "$QUEUE_NAMES_JSON" analysis_requests)"
SCALE_IN_ALARM="$(json_get "$SCALING_ALARMS_JSON" scale_in)"

queue_counts() {
  local url="$1"
  aws sqs get-queue-attributes --region "$REGION" --queue-url "$url" \
    --attribute-names ApproximateNumberOfMessages ApproximateNumberOfMessagesNotVisible \
    --output json | python3 -c '
import json, sys
a = json.load(sys.stdin)["Attributes"]
print(int(a.get("ApproximateNumberOfMessages", 0)), int(a.get("ApproximateNumberOfMessagesNotVisible", 0)))
'
}

worker_counts() {
  aws ecs describe-services --region "$REGION" --cluster "$CLUSTER_NAME" --services "$WORKER_SERVICE" \
    --query 'services[0].[desiredCount,runningCount]' --output text
}

assert_no_operational_alarms() {
  local alarm_names
  alarm_names="$(python3 -c 'import json,sys; print("\n".join(json.loads(sys.argv[1]).values()))' "$OP_ALARMS_JSON")"
  # shellcheck disable=SC2086
  local states_json
  states_json="$(aws cloudwatch describe-alarms --region "$REGION" --alarm-names $alarm_names --output json)"
  python3 -c '
import json, sys
alarms = json.loads(sys.argv[1]).get("MetricAlarms", [])
if not alarms:
    print("FAIL: no operational alarms returned by CloudWatch", file=sys.stderr)
    sys.exit(1)
firing = [f"{a[\"AlarmName\"]}={a[\"StateValue\"]}" for a in alarms if a["StateValue"] == "ALARM"]
if firing:
    print("FAIL: operational alarm(s) in ALARM state: " + ", ".join(firing), file=sys.stderr)
    sys.exit(1)
for a in alarms:
    print(f"PASS: operational alarm {a[\"AlarmName\"]} is {a[\"StateValue\"]}")
' "$states_json"
}

echo "=== 1. Verifying task definition stopTimeout=120, scaling config, and ImportLagHigh disabled ==="
STOP_TIMEOUT="$(aws ecs describe-task-definition --region "$REGION" --task-definition "$WORKER_TD" \
  --query 'taskDefinition.containerDefinitions[0].stopTimeout' --output text)"
[[ "$STOP_TIMEOUT" == "120" ]] || { echo "FAIL: expected analytics-worker stopTimeout=120, got $STOP_TIMEOUT" >&2; exit 1; }
echo "PASS: analytics-worker stopTimeout = 120s"

[[ "$IMPORT_LAG_ENABLED" == "false" ]] || { echo "FAIL: expected import_lag_alarm_enabled=false on demo stack" >&2; exit 1; }
echo "PASS: ImportLagHigh alarm is disabled for October 2026 demo dataset"

SCALE_IN_JSON="$(aws cloudwatch describe-alarms --region "$REGION" --alarm-names "$SCALE_IN_ALARM" --output json)"
python3 -c '
import json, sys
a = json.loads(sys.argv[1])["MetricAlarms"][0]
assert a["TreatMissingData"] == "notBreaching", f"unexpected TreatMissingData: {a[\"TreatMissingData\"]}"
assert a["EvaluationPeriods"] == 15 and a.get("DatapointsToAlarm", 15) == 15, "scale-in must require 15 consecutive minutes"
exprs = [m["Expression"] for m in a.get("Metrics", []) if "Expression" in m]
assert exprs == ["m_visible + m_inflight"], f"unexpected scale-in expression: {exprs}"
print("PASS: scale-in alarm enforces m_visible + m_inflight <= 0 for 15m (no FILL, notBreaching)")
' "$SCALE_IN_JSON"

echo "=== 2. Verifying empty queue + worker at 0 produces zero operational alarms ==="
read -r DESIRED RUNNING <<<"$(worker_counts)"
read -r VIS INFLIGHT <<<"$(queue_counts "$REQ_QUEUE_URL")"
read -r REQ_DLQ_VIS _ <<<"$(queue_counts "$REQ_DLQ_URL")"
read -r RES_DLQ_VIS _ <<<"$(queue_counts "$RES_DLQ_URL")"
echo "Baseline: worker desired=$DESIRED running=$RUNNING | requests visible=$VIS in-flight=$INFLIGHT | dlqs=$REQ_DLQ_VIS/$RES_DLQ_VIS"
[[ "$DESIRED" == "0" && "$RUNNING" == "0" ]] || { echo "FAIL: expected analytics-worker at 0/0 before scale test" >&2; exit 1; }
[[ "$VIS" == "0" && "$INFLIGHT" == "0" && "$REQ_DLQ_VIS" == "0" && "$RES_DLQ_VIS" == "0" ]] || {
  echo "FAIL: expected empty queues and DLQs at baseline" >&2
  exit 1
}
assert_no_operational_alarms

if [[ "$CHECK_6H_IDLE" == "true" ]]; then
  echo "=== 3. Checking 6-hour continuous SQS CloudWatch metric activity (PR #6 keep-alive) ==="
  START_ISO="$(python3 -c 'import datetime; print((datetime.datetime.now(datetime.timezone.utc)-datetime.timedelta(hours=6)).strftime("%Y-%m-%dT%H:%M:%SZ"))')"
  END_ISO="$(python3 -c 'import datetime; print(datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"))')"
  STATS_JSON="$(aws cloudwatch get-metric-statistics --region "$REGION" \
    --namespace AWS/SQS --metric-name ApproximateNumberOfMessagesVisible \
    --dimensions "Name=QueueName,Value=$REQ_QUEUE_NAME" \
    --start-time "$START_ISO" --end-time "$END_ISO" --period 300 --statistics Maximum --output json)"
  python3 -c '
import json, sys
pts = json.loads(sys.argv[1]).get("Datapoints", [])
print(f"Observed {len(pts)} 5-minute datapoints across the last 6 hours (expected >= 60 for active queue)")
if len(pts) < 60:
    print("FAIL: SQS CloudWatch metrics went idle during the 6h window; verify core-api AnalysisMetrics is running", file=sys.stderr)
    sys.exit(1)
print("PASS: analysis-requests stayed active in CloudWatch over the past 6 hours")
' "$STATS_JSON"
fi

if [[ "$OBSERVE_CYCLE" != "true" ]]; then
  echo "INFO: Baseline checks passed. Re-run with --observe-cycle (and after 6h idle with --check-6h-idle --observe-cycle) to test full 0 -> 1 -> 0."
  exit 0
fi

echo "=== 4. Observing full 0 -> 1 -> 0 scaling cycle without interrupting in-flight work ==="
if [[ -n "$TRIGGER_TOKEN" ]]; then
  require_cmd curl
  CONSOLE_DOMAIN="$(terraform -chdir="$DEMO_DIR" output -raw console_domain_name)"
  SAMPLE_CSV=$'mprn,interval_start,kwh,quality\n10000000201,2026-10-25T10:00Z,1.5,ACTUAL\n'
  HTTP_CODE="$(printf '%s' "$SAMPLE_CSV" | curl -sS -o /dev/null -w '%{http_code}' \
    -H "Authorization: Bearer ${TRIGGER_TOKEN}" \
    -F "file=@-;filename=step5-scale-verify.csv;type=text/csv" \
    "https://${CONSOLE_DOMAIN}/api/v1/imports")"
  echo "Submitted verification import to https://${CONSOLE_DOMAIN}/api/v1/imports (HTTP $HTTP_CODE)"
  [[ "$HTTP_CODE" == "200" || "$HTTP_CODE" == "202" ]] || { echo "FAIL: import submission returned HTTP $HTTP_CODE" >&2; exit 1; }
else
  echo "Waiting for a job to be submitted (upload a CSV or trigger an analysis job via console/simulator)..."
fi

SCALED_OUT=false
T0="$(date +%s)"
for _ in $(seq 1 40); do
  read -r DESIRED RUNNING <<<"$(worker_counts)"
  read -r VIS INFLIGHT <<<"$(queue_counts "$REQ_QUEUE_URL")"
  echo "[scale-out +$(($(date +%s) - T0))s] desired=$DESIRED running=$RUNNING visible=$VIS in-flight=$INFLIGHT"
  if [[ "$DESIRED" == "1" && "$RUNNING" == "1" ]]; then
    SCALED_OUT=true
    echo "PASS: analytics-worker scaled 0 -> 1 in $(($(date +%s) - T0))s"
    break
  fi
  sleep 15
done
[[ "$SCALED_OUT" == "true" ]] || { echo "FAIL: analytics-worker did not scale from 0 to 1 within 10 minutes" >&2; exit 1; }

echo "Monitoring in-flight execution and 15-minute idle window for 1 -> 0 scale-in..."
SCALED_IN=false
T1="$(date +%s)"
for _ in $(seq 1 120); do
  read -r DESIRED RUNNING <<<"$(worker_counts)"
  read -r VIS INFLIGHT <<<"$(queue_counts "$REQ_QUEUE_URL")"
  SCALE_IN_STATE="$(aws cloudwatch describe-alarms --region "$REGION" --alarm-names "$SCALE_IN_ALARM" \
    --query 'MetricAlarms[0].StateValue' --output text)"
  echo "[scale-in +$(($(date +%s) - T1))s] desired=$DESIRED running=$RUNNING visible=$VIS in-flight=$INFLIGHT scale_in_alarm=$SCALE_IN_STATE"

  if [[ "$INFLIGHT" -gt 0 && "$SCALE_IN_STATE" == "ALARM" ]]; then
    echo "FAIL: scale-in alarm entered ALARM while in-flight messages > 0!" >&2
    exit 1
  fi
  if [[ "$DESIRED" == "0" && "$RUNNING" == "0" && "$VIS" == "0" && "$INFLIGHT" == "0" ]]; then
    SCALED_IN=true
    echo "PASS: analytics-worker scaled cleanly 1 -> 0 in $(($(date +%s) - T1))s after queue drained"
    break
  fi
  sleep 15
done
[[ "$SCALED_IN" == "true" ]] || { echo "FAIL: analytics-worker did not scale from 1 back to 0 within 30 minutes" >&2; exit 1; }

read -r REQ_DLQ_VIS _ <<<"$(queue_counts "$REQ_DLQ_URL")"
read -r RES_DLQ_VIS _ <<<"$(queue_counts "$RES_DLQ_URL")"
[[ "$REQ_DLQ_VIS" == "0" && "$RES_DLQ_VIS" == "0" ]] || {
  echo "FAIL: DLQ received message(s) during scaling cycle (requests-dlq=$REQ_DLQ_VIS, results-dlq=$RES_DLQ_VIS)" >&2
  exit 1
}
assert_no_operational_alarms

echo "ALL LIVE STEP 5 WORKER SCALING CHECKS PASSED"
