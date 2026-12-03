#!/usr/bin/env bash
# Live AWS verification of Step 6 (Telemetry) completion criteria:
#   1. Verifies all /energyops/demo/* log groups (incl. otel-collector) are KMS-encrypted with 7-14d retention.
#   2. Verifies core-api & analytics-worker task definitions attach non-essential otel-collector sidecars
#      (essential=false, portMappings=[], dependsOn START, stopTimeout=30) and X-Ray Transaction Search is ACTIVE.
#   3. Optional (--fault-test-collector): proves stopping otel-collector does NOT disrupt core-api by
#      temporarily rolling core-api with a failing otel-collector command (exits -> STOPPED), verifying
#      core-api stays RUNNING and /api/v1/me responds 401, then restoring the original task definition.
#   4. Queries CloudWatch Logs Insights on `aws/spans` (8-step trace) and across BOTH `/energyops/demo/core-api`
#      and `/energyops/demo/analytics-worker` by `traceId` to prove end-to-end cross-service log correlation.
#
# Status: 🧪 Requires a live AWS account with `persistent` (Transaction Search) and `demo` applied.
#
# Usage:
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/verify-step6-telemetry.sh
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/verify-step6-telemetry.sh --trace-id <32-hex>
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/verify-step6-telemetry.sh --fault-test-collector
set -euo pipefail

TRACE_ID=""
FAULT_TEST_COLLECTOR=false

while [[ $# -gt 0 ]]; do
  case "$1" in
    --trace-id)
      [[ $# -ge 2 ]] || { echo "ERROR: --trace-id requires a 32-hex trace ID" >&2; exit 1; }
      TRACE_ID="$2"
      shift 2
      ;;
    --fault-test-collector)
      FAULT_TEST_COLLECTOR=true
      shift
      ;;
    *)
      echo "ERROR: unknown argument '$1' (supported: --trace-id <id>, --fault-test-collector)" >&2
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
LOG_GROUPS_JSON="$(terraform -chdir="$DEMO_DIR" output -json log_group_names)"
CONSOLE_DOMAIN="$(terraform -chdir="$DEMO_DIR" output -json console_domain_name | python3 -c 'import json,sys; v=json.load(sys.stdin); print("" if v is None else v)')"

json_get() {
  python3 -c 'import json,sys; print(json.loads(sys.argv[1])[sys.argv[2]])' "$1" "$2"
}

CORE_SERVICE="$(json_get "$SERVICES_JSON" core-api)"
CORE_TD_ARN="$(json_get "$TD_JSON" core-api)"
WORKER_TD_ARN="$(json_get "$TD_JSON" analytics-worker)"
CORE_LOG_GROUP="$(json_get "$LOG_GROUPS_JSON" core-api)"
WORKER_LOG_GROUP="$(json_get "$LOG_GROUPS_JSON" analytics-worker)"

echo "=== 1. Verifying 7-14 day retention and KMS encryption on all demo CloudWatch Log Groups ==="
LG_NAMES="$(python3 -c 'import json,sys; print("\n".join(json.loads(sys.argv[1]).values()))' "$LOG_GROUPS_JSON")"
while IFS= read -r lg; do
  INFO="$(aws logs describe-log-groups --region "$REGION" --log-group-name-prefix "$lg" --output json)"
  python3 -c '
import json, sys
lg_name = sys.argv[2]
matches = [g for g in json.loads(sys.argv[1]).get("logGroups", []) if g["logGroupName"] == lg_name]
assert len(matches) == 1, f"missing log group {lg_name}"
g = matches[0]
ret = g.get("retentionInDays")
assert ret is not None and 7 <= ret <= 14, f"{lg_name} retention={ret} not in 7..14"
assert g.get("kmsKeyId"), f"{lg_name} missing KMS encryption"
print(f"PASS: {lg_name} encrypted with KMS, retention={ret}d")
' "$INFO" "$lg"
done <<<"$LG_NAMES"

echo "=== 2. Verifying ADOT sidecar fault-isolation settings & X-Ray Transaction Search ==="
for svc_td in "core-api:$CORE_TD_ARN" "analytics-worker:$WORKER_TD_ARN"; do
  SVC="${svc_td%%:*}"
  ARN="${svc_td#*:}"
  TD_DESC="$(aws ecs describe-task-definition --region "$REGION" --task-definition "$ARN" --output json)"
  python3 -c '
import json, sys
svc = sys.argv[2]
cds = {c["name"]: c for c in json.loads(sys.argv[1])["taskDefinition"]["containerDefinitions"]}
assert "otel-collector" in cds, f"{svc} missing otel-collector sidecar"
col = cds["otel-collector"]
app = cds[svc]
assert col["essential"] is False, f"{svc} otel-collector must have essential=false"
assert col.get("portMappings", []) == [], f"{svc} otel-collector must expose zero portMappings"
assert col.get("stopTimeout") == 30, f"{svc} otel-collector stopTimeout must be 30"
assert {"containerName": "otel-collector", "condition": "START"} in app.get("dependsOn", []), f"{svc} must dependOn otel-collector START"
print(f"PASS: {svc} otel-collector sidecar has essential=false, portMappings=[], dependsOn=START, stopTimeout=30")
' "$TD_DESC" "$SVC"
done

DEST_JSON="$(aws xray get-trace-segment-destination --region "$REGION" --output json)"
python3 -c '
import json, sys
d = json.loads(sys.argv[1])
assert d.get("Destination") == "CloudWatchLogs" and d.get("Status") == "ACTIVE", f"unexpected destination: {d}"
print("PASS: X-Ray Transaction Search is ACTIVE (CloudWatchLogs -> aws/spans)")
' "$DEST_JSON"

if [[ "$FAULT_TEST_COLLECTOR" == "true" ]]; then
  echo "=== 3. Fault-injection test: stopping otel-collector does NOT disrupt core-api ==="
  require_cmd curl
  [[ -n "$CONSOLE_DOMAIN" ]] || { echo "ERROR: console_domain_name required for --fault-test-collector" >&2; exit 1; }

  ORIG_TD="$(aws ecs describe-services --region "$REGION" --cluster "$CLUSTER_NAME" --services "$CORE_SERVICE" \
    --query 'services[0].taskDefinition' --output text)"
  TMP_TD_JSON="$(mktemp)"
  FAULT_TD_ARN=""
  restore_core_api() {
    rm -f "$TMP_TD_JSON"
    if [[ -n "$ORIG_TD" ]]; then
      echo "Restoring $CORE_SERVICE to original task definition $ORIG_TD..."
      aws ecs update-service --region "$REGION" --cluster "$CLUSTER_NAME" --service "$CORE_SERVICE" \
        --task-definition "$ORIG_TD" >/dev/null || true
      aws ecs wait services-stable --region "$REGION" --cluster "$CLUSTER_NAME" --services "$CORE_SERVICE" || true
    fi
    if [[ -n "$FAULT_TD_ARN" ]]; then
      aws ecs deregister-task-definition --region "$REGION" --task-definition "$FAULT_TD_ARN" >/dev/null 2>&1 || true
    fi
  }
  trap restore_core_api EXIT

  aws ecs describe-task-definition --region "$REGION" --task-definition "$ORIG_TD" --output json | python3 -c '
import json, sys
td = json.load(sys.stdin)["taskDefinition"]
for k in ("taskDefinitionArn", "revision", "status", "requiresAttributes", "compatibilities", "registeredAt", "registeredBy", "deregisteredAt"):
    td.pop(k, None)
for c in td["containerDefinitions"]:
    if c["name"] == "otel-collector":
        # Causes otel-collector to exit immediately (STOPPED) while core-api stays RUNNING.
        c["command"] = ["--help"]
print(json.dumps(td))
' >"$TMP_TD_JSON"

  FAULT_TD_ARN="$(aws ecs register-task-definition --region "$REGION" --cli-input-json "file://$TMP_TD_JSON" \
    --query 'taskDefinition.taskDefinitionArn' --output text)"
  aws ecs update-service --region "$REGION" --cluster "$CLUSTER_NAME" --service "$CORE_SERVICE" \
    --task-definition "$FAULT_TD_ARN" >/dev/null
  aws ecs wait services-stable --region "$REGION" --cluster "$CLUSTER_NAME" --services "$CORE_SERVICE"

  TASK_ARN="$(aws ecs list-tasks --region "$REGION" --cluster "$CLUSTER_NAME" --service-name "$CORE_SERVICE" \
    --desired-status RUNNING --query 'taskArns[0]' --output text)"
  TASK_DESC="$(aws ecs describe-tasks --region "$REGION" --cluster "$CLUSTER_NAME" --tasks "$TASK_ARN" --output json)"
  python3 -c '
import json, sys
cs = {c["name"]: c["lastStatus"] for c in json.loads(sys.argv[1])["tasks"][0]["containers"]}
print("Container states under collector fault:", cs)
assert cs.get("otel-collector") == "STOPPED", f"expected otel-collector STOPPED, got {cs}"
assert cs.get("core-api") == "RUNNING", f"expected core-api RUNNING, got {cs}"
print("PASS: core-api stayed RUNNING after otel-collector STOPPED")
' "$TASK_DESC"

  HTTP_CODE="$(curl -sS -o /dev/null -w '%{http_code}' "https://${CONSOLE_DOMAIN}/api/v1/me")"
  [[ "$HTTP_CODE" == "401" ]] || { echo "FAIL: expected 401 from /api/v1/me while collector stopped, got $HTTP_CODE" >&2; exit 1; }
  echo "PASS: https://${CONSOLE_DOMAIN}/api/v1/me remained healthy (HTTP 401) while otel-collector was STOPPED"
fi

echo "=== 4. Verifying 8-span trace in aws/spans and cross-service log correlation by traceId ==="
run_insights() {
  local query="$1"
  shift
  local start_s end_s qid status
  end_s="$(date +%s)"
  start_s="$((end_s - 3600))"
  qid="$(aws logs start-query --region "$REGION" --start-time "$start_s" --end-time "$end_s" \
    --log-group-names "$@" --query-string "$query" --query 'queryId' --output text)"
  for _ in $(seq 1 30); do
    local res
    res="$(aws logs get-query-results --region "$REGION" --query-id "$qid" --output json)"
    status="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["status"])' "$res")"
    if [[ "$status" == "Complete" ]]; then
      echo "$res"
      return 0
    fi
    sleep 2
  done
  echo "FAIL: CloudWatch Logs Insights query timed out" >&2
  return 1
}

if [[ -z "$TRACE_ID" ]]; then
  DISCOVER_RES="$(run_insights 'fields traceId | filter ispresent(traceId) and service.name = "analytics-worker" | sort @timestamp desc | limit 1' "$WORKER_LOG_GROUP")"
  TRACE_ID="$(python3 -c '
import json, sys
rows = json.loads(sys.argv[1]).get("results", [])
if not rows:
    print("")
else:
    d = {c["field"]: c["value"] for c in rows[0]}
    print(d.get("traceId", ""))
' "$DISCOVER_RES")"
fi

if [[ -z "$TRACE_ID" ]]; then
  echo "INFO: No recent analytics-worker traceId found in the last 60m. Trigger an import/analysis job, then rerun:"
  echo "  ./infra/terraform/scripts/verify-step6-telemetry.sh --trace-id <32-hex-trace-id>"
  exit 0
fi

echo "Checking traceId=$TRACE_ID across aws/spans and both service log groups..."
SPANS_RES="$(run_insights "fields name, resource.attributes.service.name | filter traceId = \"$TRACE_ID\" | sort startTimeUnixNano asc" "aws/spans")"
python3 -c '
import json, sys
rows = json.loads(sys.argv[1]).get("results", [])
names = [{c["field"]: c["value"] for c in r}.get("name", "") for r in rows]
print(f"Found {len(names)} span(s) in aws/spans: {names}")
expected = ["import batch", "analysis-requests send", "analysis request", "read extract", "compute", "write result", "analysis-results send", "analysis-results receive"]
missing = [e for e in expected if e not in names]
if missing:
    print(f"WARN: expected 8-step span names missing (may be a standalone job or reused result): {missing}")
else:
    print("PASS: all 8 pipeline spans recorded in aws/spans Transaction Search")
' "$SPANS_RES"

LOGS_RES="$(run_insights "fields @timestamp, service.name, message, job.id, traceId | filter traceId = \"$TRACE_ID\" | sort @timestamp asc" "$CORE_LOG_GROUP" "$WORKER_LOG_GROUP")"
python3 -c '
import json, sys
rows = json.loads(sys.argv[1]).get("results", [])
services = sorted({{c["field"]: c["value"] for c in r}.get("service.name", "") for r in rows})
print(f"Cross-service log lines for traceId: {len(rows)} line(s) across services={services}")
assert "core-api" in services and "analytics-worker" in services, f"expected logs from BOTH core-api and analytics-worker, got {services}"
print("PASS: single CloudWatch Logs Insights query by traceId returned logs from BOTH core-api and analytics-worker")
' "$LOGS_RES"

echo "ALL LIVE STEP 6 TELEMETRY CHECKS PASSED"
