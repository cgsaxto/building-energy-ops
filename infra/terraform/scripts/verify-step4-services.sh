#!/usr/bin/env bash
# Live AWS verification of Step 4 completion criteria:
#   1. Auth domain exposes ONLY /realms/energyops/* and /resources/*; /admin and /realms/master return 404.
#   2. Public /actuator/* on the app domain exposes no Actuator JSON or Prometheus metrics
#      (HTTP 200 serving the nginx SPA index.html fallback is normal and accepted).
#   3. Force-redeploying core-api alone (without restarting web) results in /api/ self-healing
#      via Cloud Map DNS re-resolution inside nginx.
#   4. Cross-task access to core-api:8081 from another task (web via ECS Exec) fails.
#   5. Optional authenticated /api/v1/buildings query (when VERIFY_TOKEN is supplied) + login checklist.
#
# Status: 🧪 Requires a live AWS account with `infra/terraform/demo` applied (including HTTPS domain)
#         and `enable_execute_command = true` temporarily set for check #4.
#
# Usage:
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/verify-step4-services.sh
#   AWS_PROFILE=energyops-admin VERIFY_TOKEN="<jwt>" ./infra/terraform/scripts/verify-step4-services.sh
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEMO_DIR="$ROOT_DIR/demo"
REGION="${AWS_REGION:-eu-west-1}"

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || { echo "ERROR: required command '$1' not found" >&2; exit 1; }
}

require_cmd aws
require_cmd curl
require_cmd terraform
require_cmd python3

CONSOLE_DOMAIN="$(terraform -chdir="$DEMO_DIR" output -json console_domain_name | python3 -c 'import json,sys; v=json.load(sys.stdin); print("" if v is None else v)')"
AUTH_DOMAIN="$(terraform -chdir="$DEMO_DIR" output -json auth_domain_name | python3 -c 'import json,sys; v=json.load(sys.stdin); print("" if v is None else v)')"
CLUSTER_NAME="$(terraform -chdir="$DEMO_DIR" output -raw ecs_cluster_name)"
SERVICES_JSON="$(terraform -chdir="$DEMO_DIR" output -json ecs_service_names)"

service_name() {
  python3 -c 'import json,sys; print(json.loads(sys.argv[1])[sys.argv[2]])' "$SERVICES_JSON" "$1"
}

WEB_SERVICE="$(service_name web)"
CORE_SERVICE="$(service_name core-api)"

if [[ -z "$CONSOLE_DOMAIN" || -z "$AUTH_DOMAIN" ]]; then
  echo "ERROR: Both console_domain_name and auth_domain_name must be configured for live Step 4 verification." >&2
  exit 1
fi

CONSOLE_URL="https://${CONSOLE_DOMAIN}"
AUTH_URL="https://${AUTH_DOMAIN}"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

echo "=== 1. Verifying ALB path allowlist on ${AUTH_URL} ==="
OIDC_STATUS="$(curl -sS -o "$TMP_DIR/oidc.json" -w '%{http_code}' "${AUTH_URL}/realms/energyops/.well-known/openid-configuration")"
[[ "$OIDC_STATUS" == "200" ]] || { echo "FAIL: expected 200 from energyops OIDC discovery, got $OIDC_STATUS" >&2; exit 1; }
ISSUER="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["issuer"])' "$TMP_DIR/oidc.json")"
[[ "$ISSUER" == "${AUTH_URL}/realms/energyops" ]] || { echo "FAIL: unexpected OIDC issuer '$ISSUER'" >&2; exit 1; }
echo "PASS: /realms/energyops/.well-known/openid-configuration returned 200 with issuer $ISSUER"

for blocked_path in "/admin/" "/admin/master/console/" "/realms/master/.well-known/openid-configuration" "/health/ready"; do
  STATUS="$(curl -sS -o /dev/null -w '%{http_code}' "${AUTH_URL}${blocked_path}")"
  [[ "$STATUS" == "404" ]] || { echo "FAIL: expected 404 from ${AUTH_URL}${blocked_path}, got $STATUS" >&2; exit 1; }
  echo "PASS: ${AUTH_URL}${blocked_path} blocked with 404"
done

echo "=== 2. Verifying public /actuator/* exposes no health or Prometheus metrics on ${CONSOLE_URL} ==="
for act_path in "/actuator/health" "/actuator/health/readiness" "/actuator/prometheus" "/actuator/info"; do
  BODY_FILE="$TMP_DIR/act.body"
  STATUS="$(curl -sS -o "$BODY_FILE" -w '%{http_code}' "${CONSOLE_URL}${act_path}")"
  if grep -Eq '"status"[[:space:]]*:[[:space:]]*"(UP|DOWN|OUT_OF_SERVICE)"|"components"[[:space:]]*:|^# (HELP|TYPE) |jvm_memory_used_bytes' "$BODY_FILE"; then
    echo "FAIL: ${CONSOLE_URL}${act_path} leaked Spring Actuator / Prometheus content (HTTP $STATUS)" >&2
    exit 1
  fi
  echo "PASS: ${CONSOLE_URL}${act_path} returned HTTP $STATUS with no Actuator JSON or Prometheus metrics"
done

echo "=== 3. Verifying core-api rolling replacement self-heals /api/ without restarting web ==="
list_running_tasks() {
  local svc="$1"
  aws ecs list-tasks --region "$REGION" --cluster "$CLUSTER_NAME" --service-name "$svc" \
    --desired-status RUNNING --query 'taskArns' --output json
}

WEB_TASKS_BEFORE="$(list_running_tasks "$WEB_SERVICE")"
CORE_TASKS_BEFORE="$(list_running_tasks "$CORE_SERVICE")"
echo "Running web tasks before:      $WEB_TASKS_BEFORE"
echo "Running core-api tasks before: $CORE_TASKS_BEFORE"

API_BEFORE="$(curl -sS -o /dev/null -w '%{http_code}' "${CONSOLE_URL}/api/v1/me")"
[[ "$API_BEFORE" == "401" ]] || { echo "FAIL: expected 401 from unauthenticated ${CONSOLE_URL}/api/v1/me before redeploy, got $API_BEFORE" >&2; exit 1; }
echo "PASS: ${CONSOLE_URL}/api/v1/me proxied to core-api (HTTP 401 before redeploy)"

aws ecs update-service --region "$REGION" --cluster "$CLUSTER_NAME" --service "$CORE_SERVICE" --force-new-deployment >/dev/null
echo "Triggered force-new-deployment on $CORE_SERVICE (web untouched); waiting for service stability..."
aws ecs wait services-stable --region "$REGION" --cluster "$CLUSTER_NAME" --services "$CORE_SERVICE"

WEB_TASKS_AFTER="$(list_running_tasks "$WEB_SERVICE")"
CORE_TASKS_AFTER="$(list_running_tasks "$CORE_SERVICE")"
[[ "$WEB_TASKS_BEFORE" == "$WEB_TASKS_AFTER" ]] || { echo "FAIL: web task changed during core-api replacement ($WEB_TASKS_BEFORE -> $WEB_TASKS_AFTER)" >&2; exit 1; }
[[ "$CORE_TASKS_BEFORE" != "$CORE_TASKS_AFTER" ]] || { echo "FAIL: core-api task ARN did not rotate after force-new-deployment" >&2; exit 1; }
echo "PASS: core-api replaced cleanly while web task remained identical"

RECOVERED=false
for attempt in $(seq 1 15); do
  API_AFTER="$(curl -sS -o /dev/null -w '%{http_code}' "${CONSOLE_URL}/api/v1/me")"
  if [[ "$API_AFTER" == "401" ]]; then
    RECOVERED=true
    echo "PASS: ${CONSOLE_URL}/api/v1/me recovered automatically (HTTP 401 on attempt $attempt)"
    break
  fi
  sleep 2
done
[[ "$RECOVERED" == "true" ]] || { echo "FAIL: ${CONSOLE_URL}/api/v1/me did not recover after core-api replacement (last status: ${API_AFTER:-none})" >&2; exit 1; }

echo "=== 4. Verifying cross-task access to core-api:8081 is blocked from web task ==="
WEB_TASK_ARN="$(python3 -c 'import json,sys; t=json.loads(sys.argv[1]); print(t[0] if t else "")' "$WEB_TASKS_AFTER")"
CORE_TASK_ARN="$(python3 -c 'import json,sys; t=json.loads(sys.argv[1]); print(t[0] if t else "")' "$CORE_TASKS_AFTER")"
[[ -n "$WEB_TASK_ARN" && -n "$CORE_TASK_ARN" ]] || { echo "FAIL: missing running web or core-api task ARN" >&2; exit 1; }

CORE_IP="$(aws ecs describe-tasks --region "$REGION" --cluster "$CLUSTER_NAME" --tasks "$CORE_TASK_ARN" \
  --query 'tasks[0].attachments[0].details[?name==`privateIPv4Address`].value | [0]' --output text)"
[[ -n "$CORE_IP" && "$CORE_IP" != "None" ]] || { echo "FAIL: could not determine core-api task private IP" >&2; exit 1; }

EXEC_ENABLED="$(aws ecs describe-services --region "$REGION" --cluster "$CLUSTER_NAME" --services "$WEB_SERVICE" \
  --query 'services[0].enableExecuteCommand' --output text)"
if [[ "$EXEC_ENABLED" != "True" && "$EXEC_ENABLED" != "true" ]]; then
  echo "ERROR: ECS Exec is disabled on $WEB_SERVICE. Temporarily apply with enable_execute_command = true, rerun this script, then set it back to false." >&2
  exit 1
fi

PROBE_OUT="$(aws ecs execute-command --region "$REGION" --cluster "$CLUSTER_NAME" --task "$WEB_TASK_ARN" \
  --container web --interactive \
  --command "sh -c 'if wget -q -T 3 -O - http://${CORE_IP}:8081/actuator/health >/dev/null 2>&1; then echo PORT_8081_REACHABLE; else echo PORT_8081_BLOCKED; fi'" 2>&1 || true)"

if echo "$PROBE_OUT" | grep -q "PORT_8081_REACHABLE"; then
  echo "FAIL: web task reached core-api ${CORE_IP}:8081!" >&2
  exit 1
fi
if ! echo "$PROBE_OUT" | grep -q "PORT_8081_BLOCKED"; then
  echo "FAIL: ECS Exec probe did not complete cleanly (ensure session-manager-plugin is installed). Output:" >&2
  echo "$PROBE_OUT" >&2
  exit 1
fi
echo "PASS: web task could not reach core-api ${CORE_IP}:8081 (blocked by SG and loopback binding)"

echo "=== 5. Authenticated API query & interactive console checklist ==="
if [[ -n "${VERIFY_TOKEN:-}" ]]; then
  AUTH_API_STATUS="$(curl -sS -o "$TMP_DIR/buildings.json" -w '%{http_code}' \
    -H "Authorization: Bearer ${VERIFY_TOKEN}" "${CONSOLE_URL}/api/v1/buildings")"
  [[ "$AUTH_API_STATUS" == "200" ]] || { echo "FAIL: authenticated /api/v1/buildings returned $AUTH_API_STATUS" >&2; exit 1; }
  COUNT="$(python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); items=d if isinstance(d,list) else d.get("items", d.get("content", [])); print(len(items))' "$TMP_DIR/buildings.json")"
  [[ "$COUNT" -gt 0 ]] || { echo "FAIL: authenticated /api/v1/buildings returned 0 buildings" >&2; exit 1; }
  echo "PASS: authenticated /api/v1/buildings returned $COUNT Brightwater demo buildings"
else
  echo "INFO: VERIFY_TOKEN not set; complete interactive browser sign-in manually:"
  echo "  1. Open ${CONSOLE_URL} -> confirm redirect to ${AUTH_URL}/realms/energyops/..."
  echo "  2. Sign in as fm.cork (password set via kcadm.sh) -> confirm redirect back to ${CONSOLE_URL}"
  echo "  3. Verify demo buildings/cases load via /api/v1/buildings and /api/v1/cases"
fi

echo "ALL AUTOMATED LIVE STEP 4 CHECKS PASSED"
