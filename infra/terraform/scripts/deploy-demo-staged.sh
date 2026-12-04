#!/usr/bin/env bash
# Phase 7f Step 1: Staged deployment of the disposable `infra/terraform/demo` stack in `eu-west-1`.
#
# Strict startup sequence:
#   1. Plan and apply `demo` with ALL 4 services at desired_count = 0 (avoids circuit-breaker rollbacks).
#   2. Build and push all 6 immutable ARM64 commit-SHA images to ECR (optional --skip-push).
#   3. Populate Option A Secrets Manager containers out-of-band (zero secrets in Terraform state).
#   4. Run the one-off `db-init` Fargate task and assert exitCode == 0.
#   5. Start services strictly in dependency order, waiting for each to become ECS-stable:
#        Keycloak (1) -> [set user passwords via kcadm.sh] -> core-api (1) -> web (1)
#      `analytics-worker` stays at 0 and is managed exclusively by Step 5 Application Auto Scaling.
#
# Status: 🧪 Live deployment requires a real AWS account (incurs AWS charges; destroy afterwards).
#         Use `--dry-run` for US$0 validation of the exact staged command sequence.
#
# Usage:
#   ./infra/terraform/scripts/deploy-demo-staged.sh --dry-run
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/deploy-demo-staged.sh [--skip-push] [--keep-ecs-exec] [--non-interactive]
set -euo pipefail

DRY_RUN=false
SKIP_PUSH=false
KEEP_ECS_EXEC=false
NON_INTERACTIVE=false

for arg in "$@"; do
  case "$arg" in
    --dry-run)         DRY_RUN=true ;;
    --skip-push)       SKIP_PUSH=true ;;
    --keep-ecs-exec)   KEEP_ECS_EXEC=true ;;
    --non-interactive) NON_INTERACTIVE=true ;;
    -h|--help)
      sed -n '2,20p' "$0"
      exit 0
      ;;
    *)
      echo "ERROR: unknown argument '$arg' (supported: --dry-run, --skip-push, --keep-ecs-exec, --non-interactive)" >&2
      exit 1
      ;;
  esac
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TF_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
DEMO_DIR="$TF_DIR/demo"
REGION="${AWS_REGION:-eu-west-1}"

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || { echo "ERROR: required command '$1' not found" >&2; exit 1; }
}

run_step() {
  echo "+ $*"
  if [[ "$DRY_RUN" != "true" ]]; then
    "$@"
  fi
}

tf_apply_counts() {
  local counts="$1"
  local ecs_exec="$2"
  echo "=== Terraform plan & apply: desired_counts=${counts}, enable_execute_command=${ecs_exec} ==="
  if [[ "$DRY_RUN" == "true" ]]; then
    echo "+ terraform -chdir=$DEMO_DIR apply -var=service_desired_counts=${counts} -var=enable_execute_command=${ecs_exec}"
    return 0
  fi
  if [[ "$NON_INTERACTIVE" == "true" ]]; then
    terraform -chdir="$DEMO_DIR" apply -auto-approve \
      -var="service_desired_counts=${counts}" \
      -var="enable_execute_command=${ecs_exec}"
  else
    terraform -chdir="$DEMO_DIR" apply \
      -var="service_desired_counts=${counts}" \
      -var="enable_execute_command=${ecs_exec}"
  fi
}

wait_service_stable() {
  local svc_key="$1"
  if [[ "$DRY_RUN" == "true" ]]; then
    echo "+ aws ecs wait services-stable --region $REGION --cluster <ecs_cluster_name> --services <service:$svc_key>"
    return 0
  fi
  local cluster svc_name
  cluster="$(terraform -chdir="$DEMO_DIR" output -raw ecs_cluster_name)"
  svc_name="$(terraform -chdir="$DEMO_DIR" output -json ecs_service_names | python3 -c 'import json,sys; print(json.load(sys.stdin)[sys.argv[1]])' "$svc_key")"
  echo "=== Waiting for ECS service $svc_name to stabilize ==="
  aws ecs wait services-stable --region "$REGION" --cluster "$cluster" --services "$svc_name"
  echo "READY: $svc_name is stable"
}

if [[ "$DRY_RUN" != "true" ]]; then
  require_cmd aws
  require_cmd terraform
  require_cmd python3
  if [[ ! -f "$DEMO_DIR/terraform.tfvars" ]] || [[ ! -f "$DEMO_DIR/backend.hcl" ]]; then
    echo "ERROR: create $DEMO_DIR/terraform.tfvars and $DEMO_DIR/backend.hcl first (see docs/aws-deployment.md)." >&2
    exit 1
  fi
fi

echo "=== Phase 7f Step 1: Staged Deployment (dry_run=$DRY_RUN, skip_push=$SKIP_PUSH) ==="

# 1. Plan & apply with ALL services scaled to 0
tf_apply_counts '{web=0,core_api=0,keycloak=0,analytics_worker=0}' 'false'

# 2. Build & push all 6 immutable ARM64 SHA images to ECR
if [[ "$SKIP_PUSH" != "true" ]]; then
  run_step "$SCRIPT_DIR/build-push-images.sh"
else
  echo "SKIP: --skip-push set; assuming immutable SHA images are already in ECR"
fi

# 3. Populate Option A Secrets Manager containers out-of-band
run_step "$SCRIPT_DIR/populate-demo-secrets.sh"
if [[ "$DRY_RUN" != "true" ]] && [[ "$NON_INTERACTIVE" != "true" ]]; then
  read -r -p "Confirm ses_smtp secret is populated and sender identity is verified in SES, then press Enter to run db-init... " _
fi

# 4. Run one-off db-init Fargate task and assert exit code 0
echo "=== Running one-off db-init task ==="
if [[ "$DRY_RUN" == "true" ]]; then
  echo "+ aws ecs run-task --region $REGION --cluster <ecs_cluster_name> --launch-type FARGATE --task-definition <db-init> ..."
  echo "+ aws ecs wait tasks-stopped ... (assert exitCode == 0)"
else
  CLUSTER="$(terraform -chdir="$DEMO_DIR" output -raw ecs_cluster_name)"
  DB_INIT_TD="$(terraform -chdir="$DEMO_DIR" output -json ecs_task_definition_arns | python3 -c 'import json,sys; print(json.load(sys.stdin)["db-init"])')"
  SUBNETS="$(terraform -chdir="$DEMO_DIR" output -json public_subnet_ids | python3 -c 'import json,sys; print(",".join(json.load(sys.stdin)))')"
  DB_INIT_SG="$(terraform -chdir="$DEMO_DIR" output -json security_group_ids | python3 -c 'import json,sys; print(json.load(sys.stdin)["db-init"])')"
  TASK_ARN="$(aws ecs run-task --region "$REGION" --cluster "$CLUSTER" --launch-type FARGATE \
    --task-definition "$DB_INIT_TD" \
    --network-configuration "awsvpcConfiguration={subnets=[$SUBNETS],securityGroups=[$DB_INIT_SG],assignPublicIp=ENABLED}" \
    --query 'tasks[0].taskArn' --output text)"
  aws ecs wait tasks-stopped --region "$REGION" --cluster "$CLUSTER" --tasks "$TASK_ARN"
  EXIT_CODE="$(aws ecs describe-tasks --region "$REGION" --cluster "$CLUSTER" --tasks "$TASK_ARN" \
    --query 'tasks[0].containers[0].exitCode' --output text)"
  if [[ "$EXIT_CODE" != "0" ]]; then
    echo "FAIL: db-init exited with code $EXIT_CODE (inspect /energyops/demo/db-init in CloudWatch Logs)" >&2
    exit 1
  fi
  echo "PASS: db-init completed with exit code 0"
fi

# 5a. Start Keycloak first (with ECS Exec temporarily enabled for kcadm.sh password setup)
tf_apply_counts '{web=0,core_api=0,keycloak=1,analytics_worker=0}' 'true'
wait_service_stable "keycloak"

if [[ "$DRY_RUN" != "true" ]] && [[ "$NON_INTERACTIVE" != "true" ]]; then
  echo ""
  echo "ACTION REQUIRED before starting core-api:"
  echo "  Set strong passwords on the 5 Brightwater Keycloak users:"
  echo "    ./infra/terraform/scripts/keycloak-admin.sh set-demo-passwords"
  echo "  (Pass --keep-ecs-exec to deploy-demo-staged.sh if running Phase 7f Steps 3–4 next.)"
  read -r -p "Press Enter once Keycloak users are configured to start core-api... " _
fi

# 5b. Start core-api second (Flyway runs db/migration,db/demo,db/demo-aws and connects to Keycloak JWKS)
tf_apply_counts '{web=0,core_api=1,keycloak=1,analytics_worker=0}' 'true'
wait_service_stable "core-api"

# 5c. Start web third (analytics-worker stays at 0 and scales automatically via Step 5 autoscaling)
FINAL_ECS_EXEC="false"
if [[ "$KEEP_ECS_EXEC" == "true" ]]; then
  FINAL_ECS_EXEC="true"
fi
tf_apply_counts '{web=1,core_api=1,keycloak=1,analytics_worker=0}' "$FINAL_ECS_EXEC"
wait_service_stable "web"

echo ""
echo "STAGED DEPLOYMENT COMPLETE: Keycloak -> core-api -> web are stable (analytics-worker managed by 0<->1 autoscaling)."
echo "Next steps (Phase 7f Steps 2–4 — VPC weather import, Brightwater story, and acceptance):"
echo "  ./infra/terraform/scripts/keycloak-admin.sh enable-demo-runner"
echo "  ./infra/terraform/scripts/run-demo-task.sh run-story --story brightwater-oct-2026"
echo "  ./infra/terraform/scripts/keycloak-admin.sh disable-demo-runner"
echo "  ./infra/terraform/scripts/verify-step7f-acceptance.sh --with-infra-checks"
