#!/usr/bin/env bash
# Phase 7f Step 2 (and demo replay): Launches the VPC-internal one-off `demo-runner` ECS Fargate task.
#
# Runs inside the VPC using `demo-runner` SG (`demo-runner -> core-api:8080`, zero inbound) so
# long-running operations like `POST /api/v1/weather/imports/met-eireann` talk directly to
# `http://core-api.energyops.internal:8080` and never hit ALB or nginx 60 s default timeouts.
#
# Security:
# - `INGESTION_CLIENT_SECRET` and `DEMO_CLIENT_SECRET` are injected automatically by ECS from
#   Secrets Manager (`keycloak_clients`).
# - `DEMO_PASSWORD` (for `energy.manager` / staff password grant) is NEVER stored in Terraform state;
#   read from env `DEMO_PASSWORD` or prompted silently when running `import-weather` / `play-story`.
#
# Status: 🧪 Live task execution requires a deployed `infra/terraform/demo` stack.
#         Use `--dry-run` for US$0 validation of the exact task invocation payload.
#
# Usage:
#   ./infra/terraform/scripts/run-demo-task.sh --dry-run import-weather
#   ./infra/terraform/scripts/run-demo-task.sh --dry-run run-story --story brightwater-oct-2026
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/run-demo-task.sh import-weather [--timeout 600]
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/run-demo-task.sh run-story [--story brightwater-oct-2026]
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/run-demo-task.sh verify-acceptance --checks story,rbac,report
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/run-demo-task.sh -- <simulator args...>
set -euo pipefail

DRY_RUN=false
while [[ $# -gt 0 ]]; do
  case "$1" in
    --dry-run)
      DRY_RUN=true
      shift
      ;;
    -h|--help)
      sed -n '2,26p' "$0"
      exit 0
      ;;
    --)
      shift
      break
      ;;
    *)
      break
      ;;
  esac
done

if [[ $# -lt 1 ]]; then
  echo "ERROR: specify a simulator subcommand (e.g. 'import-weather', 'run-story', 'verify-acceptance', or '-- <args...>')" >&2
  exit 1
fi

SIM_ARGS=("$@")
SUBCMD="${SIM_ARGS[0]}"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TF_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
DEMO_DIR="$TF_DIR/demo"
REGION="${AWS_REGION:-eu-west-1}"

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || { echo "ERROR: required command '$1' not found" >&2; exit 1; }
}

NEEDS_USER_PASSWORD=false
if [[ "$SUBCMD" == "import-weather" ]] || [[ "$SUBCMD" == "play-story" ]] || [[ "$SUBCMD" == "run-story" ]] || [[ "$SUBCMD" == "verify-acceptance" ]]; then
  NEEDS_USER_PASSWORD=true
fi

if [[ "$DRY_RUN" == "true" ]]; then
  require_cmd python3
  OVERRIDES_PREVIEW="$(python3 - "$NEEDS_USER_PASSWORD" "${SIM_ARGS[@]}" <<'PY'
import json, os, sys
needs_pw = sys.argv[1] == "true"
cmd = sys.argv[2:]
container = {"name": "demo-runner", "command": cmd}
env = []
if needs_pw:
    env.append({"name": "DEMO_PASSWORD", "value": "<redacted-at-runtime>"})
if os.environ.get("REVOKE_TEST_USER"):
    env.append({"name": "REVOKE_TEST_USER", "value": os.environ["REVOKE_TEST_USER"]})
if os.environ.get("REVOKE_TEST_PASSWORD"):
    env.append({"name": "REVOKE_TEST_PASSWORD", "value": "<redacted-at-runtime>"})
if os.environ.get("CONSOLE_URL"):
    env.append({"name": "CONSOLE_URL", "value": os.environ["CONSOLE_URL"]})
if os.environ.get("AUTH_URL"):
    env.append({"name": "AUTH_URL", "value": os.environ["AUTH_URL"]})
if env:
    container["environment"] = env
print(json.dumps({"containerOverrides": [container]}, indent=2))
PY
)"
  echo "DRY RUN: would launch VPC-internal Fargate task demo-runner in $REGION"
  echo "Container overrides (secrets redacted):"
  echo "$OVERRIDES_PREVIEW"
  exit 0
fi

require_cmd aws
require_cmd terraform
require_cmd python3

if [[ "$NEEDS_USER_PASSWORD" == "true" ]] && [[ -z "${DEMO_PASSWORD:-}" ]]; then
  read -r -s -p "Enter Keycloak password for demo staff users (not echoed): " DEMO_PASSWORD
  echo ""
  export DEMO_PASSWORD
fi

CLUSTER="$(terraform -chdir="$DEMO_DIR" output -raw ecs_cluster_name)"
TASK_DEF="$(terraform -chdir="$DEMO_DIR" output -json ecs_task_definition_arns | python3 -c 'import json,sys; print(json.load(sys.stdin)["demo-runner"])')"
SUBNETS="$(terraform -chdir="$DEMO_DIR" output -json public_subnet_ids | python3 -c 'import json,sys; print(",".join(json.load(sys.stdin)))')"
RUNNER_SG="$(terraform -chdir="$DEMO_DIR" output -json security_group_ids | python3 -c 'import json,sys; print(json.load(sys.stdin)["demo-runner"])')"
LOG_GROUP="$(terraform -chdir="$DEMO_DIR" output -json log_group_names | python3 -c 'import json,sys; print(json.load(sys.stdin)["demo-runner"])')"

OVERRIDES_FILE="$(mktemp)"
chmod 600 "$OVERRIDES_FILE"
trap 'rm -f "$OVERRIDES_FILE"' EXIT

python3 - "$NEEDS_USER_PASSWORD" "${SIM_ARGS[@]}" >"$OVERRIDES_FILE" <<'PY'
import json, os, sys
needs_pw = sys.argv[1] == "true"
cmd = sys.argv[2:]
container = {"name": "demo-runner", "command": cmd}
env = []
if needs_pw:
    pw = os.environ.get("DEMO_PASSWORD", "")
    if not pw:
        raise SystemExit("ERROR: DEMO_PASSWORD must be non-empty")
    env.append({"name": "DEMO_PASSWORD", "value": pw})
for key in ("REVOKE_TEST_USER", "REVOKE_TEST_PASSWORD", "CONSOLE_URL", "AUTH_URL"):
    val = os.environ.get(key)
    if val:
        env.append({"name": key, "value": val})
if env:
    container["environment"] = env
print(json.dumps({"containerOverrides": [container]}))
PY

echo "=== Launching one-off VPC Fargate task: demo-runner (${SIM_ARGS[*]}) ==="
TASK_ARN="$(aws ecs run-task \
  --region "$REGION" \
  --cluster "$CLUSTER" \
  --launch-type FARGATE \
  --task-definition "$TASK_DEF" \
  --network-configuration "awsvpcConfiguration={subnets=[$SUBNETS],securityGroups=[$RUNNER_SG],assignPublicIp=ENABLED}" \
  --overrides "file://${OVERRIDES_FILE}" \
  --query 'tasks[0].taskArn' --output text)"
rm -f "$OVERRIDES_FILE"

TASK_ID="${TASK_ARN##*/}"
echo "Started task: $TASK_ARN (waiting for completion...)"
aws ecs wait tasks-stopped --region "$REGION" --cluster "$CLUSTER" --tasks "$TASK_ARN"

EXIT_CODE="$(aws ecs describe-tasks --region "$REGION" --cluster "$CLUSTER" --tasks "$TASK_ARN" \
  --query 'tasks[0].containers[0].exitCode' --output text)"
STOP_REASON="$(aws ecs describe-tasks --region "$REGION" --cluster "$CLUSTER" --tasks "$TASK_ARN" \
  --query 'tasks[0].stoppedReason' --output text)"

echo "=== CloudWatch Logs ($LOG_GROUP / demo-runner/demo-runner/$TASK_ID) ==="
aws logs get-log-events \
  --region "$REGION" \
  --log-group-name "$LOG_GROUP" \
  --log-stream-name "demo-runner/demo-runner/${TASK_ID}" \
  --query 'events[].message' \
  --output text 2>/dev/null || echo "(log stream not yet available; inspect $LOG_GROUP in CloudWatch Logs)"

echo "=== Task finished: exitCode=$EXIT_CODE (${STOP_REASON}) ==="
if [[ "$EXIT_CODE" != "0" ]]; then
  exit 1
fi
if [[ "$SUBCMD" == "run-story" ]] || [[ "$SUBCMD" == "play-story" ]]; then
  echo "REMINDER (Phase 7f Step 3): disable the demo-runner Keycloak client once demo/acceptance completes:"
  echo "  ./infra/terraform/scripts/keycloak-admin.sh disable-demo-runner"
fi
