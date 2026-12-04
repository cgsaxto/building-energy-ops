#!/usr/bin/env bash
# Executes repeatable Keycloak 26 `kcadm.sh` administration commands inside the running Keycloak
# ECS Fargate task via ECS Exec (requires `enable_execute_command = true` temporarily).
#
# Uses the container's own Secrets Manager `KC_BOOTSTRAP_ADMIN_USERNAME` / `KC_BOOTSTRAP_ADMIN_PASSWORD`
# (never passes admin credentials on the local CLI) and refuses the local dev password `demo`.
#
# Subcommands:
#   set-demo-passwords       Set a strong non-dev password on all 5 Brightwater demo users
#   enable-demo-runner       Temporarily enable the `demo-runner` confidential client
#   disable-demo-runner      Disable the `demo-runner` client immediately after story/acceptance
#   create-revoke-test-user  Create disposable `revoke.test` user (FACILITY_MANAGER + STAFF)
#   revoke-test-user-role    Remove FACILITY_MANAGER from `revoke.test` (keeps STAFF per ADR-0022)
#   delete-revoke-test-user  Delete disposable `revoke.test` user cleanly
#
# Status: 🧪 Live execution requires a deployed `infra/terraform/demo` stack with ECS Exec enabled.
#         Use `--dry-run` for US$0 validation of the exact `kcadm.sh` operation.
#
# Usage:
#   ./infra/terraform/scripts/keycloak-admin.sh --dry-run disable-demo-runner
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/keycloak-admin.sh set-demo-passwords
set -euo pipefail

DRY_RUN=false
if [[ "${1:-}" == "--dry-run" ]]; then
  DRY_RUN=true
  shift
fi

if [[ "${1:-}" == "-h" || "${1:-}" == "--help" || $# -lt 1 ]]; then
  sed -n '2,23p' "$0"
  [[ $# -ge 1 ]] && exit 0 || exit 1
fi

ACTION="$1"
shift

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEMO_DIR="$(cd "$SCRIPT_DIR/../demo" && pwd)"
REGION="${AWS_REGION:-eu-west-1}"
REALM="${KEYCLOAK_REALM:-energyops}"
REVOKE_USER="${REVOKE_TEST_USER:-revoke.test}"

if [[ ! "$REALM" =~ ^[a-zA-Z0-9._-]+$ ]]; then
  echo "ERROR: KEYCLOAK_REALM contains unsupported characters: $REALM" >&2
  exit 1
fi
if [[ ! "$REVOKE_USER" =~ ^[a-zA-Z0-9._-]+$ ]]; then
  echo "ERROR: REVOKE_TEST_USER contains unsupported characters: $REVOKE_USER" >&2
  exit 1
fi

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || { echo "ERROR: required command '$1' not found" >&2; exit 1; }
}

KCADM="/opt/keycloak/bin/kcadm.sh"
LOGIN_SNIPPET="$KCADM config credentials --server http://127.0.0.1:8080 --realm master --user \"\$KC_BOOTSTRAP_ADMIN_USERNAME\" --password \"\$KC_BOOTSTRAP_ADMIN_PASSWORD\" >/dev/null"

build_container_cmd() {
  case "$ACTION" in
    set-demo-passwords)
      local pw="${DEMO_PASSWORD:-}"
      if [[ "$DRY_RUN" == "true" ]]; then
        pw="<redacted-strong-password>"
      else
        if [[ -z "$pw" ]]; then
          read -r -s -p "Enter strong password for the 5 Brightwater demo users (not 'demo'): " pw
          echo ""
        fi
        if [[ "$pw" == "demo" || ${#pw} -lt 12 ]]; then
          echo "ERROR: DEMO_PASSWORD must be at least 12 characters and must never be 'demo'." >&2
          exit 1
        fi
      fi
      local pw_b64
      pw_b64="$(printf '%s' "$pw" | base64 | tr -d '\n')"
      printf '%s && PW="$(printf '\''%%s'\'' '\''%s'\'' | base64 -d)" && for u in energy.manager fm.dublin fm.cork fm.galway viewer; do %s set-password -r %s --username "$u" --new-password "$PW"; done && echo "PASS: passwords updated for 5 Brightwater users"' \
        "$LOGIN_SNIPPET" "$pw_b64" "$KCADM" "$REALM"
      ;;
    enable-demo-runner)
      printf '%s && CID="$(%s get clients -r %s -q clientId=demo-runner --fields id --format csv --noquotes)" && [ -n "$CID" ] && %s update "clients/$CID" -r %s -s enabled=true && echo "PASS: demo-runner enabled"' \
        "$LOGIN_SNIPPET" "$KCADM" "$REALM" "$KCADM" "$REALM"
      ;;
    disable-demo-runner)
      printf '%s && CID="$(%s get clients -r %s -q clientId=demo-runner --fields id --format csv --noquotes)" && [ -n "$CID" ] && %s update "clients/$CID" -r %s -s enabled=false && echo "PASS: demo-runner disabled"' \
        "$LOGIN_SNIPPET" "$KCADM" "$REALM" "$KCADM" "$REALM"
      ;;
    create-revoke-test-user)
      local pw="${REVOKE_TEST_PASSWORD:-}"
      if [[ "$DRY_RUN" == "true" ]]; then
        pw="<redacted-revoke-password>"
      else
        if [[ -z "$pw" ]]; then
          read -r -s -p "Enter temporary password for disposable user ${REVOKE_USER}: " pw
          echo ""
        fi
        if [[ "$pw" == "demo" || ${#pw} -lt 12 ]]; then
          echo "ERROR: REVOKE_TEST_PASSWORD must be at least 12 characters and must never be 'demo'." >&2
          exit 1
        fi
      fi
      local pw_b64
      pw_b64="$(printf '%s' "$pw" | base64 | tr -d '\n')"
      printf '%s && PW="$(printf '\''%%s'\'' '\''%s'\'' | base64 -d)" && EXIST="$(%s get users -r %s -q username=%s -q exact=true --fields id --format csv --noquotes)" && if [ -n "$EXIST" ]; then %s delete "users/$EXIST" -r %s; fi && %s create users -r %s -s username=%s -s enabled=true -s emailVerified=true -s email=success+%s@simulator.amazonses.com -s firstName=Revoke -s lastName=Test && %s set-password -r %s --username %s --new-password "$PW" && %s add-roles -r %s --uusername %s --rolename FACILITY_MANAGER --rolename STAFF && echo "PASS: created disposable user %s (FACILITY_MANAGER + STAFF)"' \
        "$LOGIN_SNIPPET" "$pw_b64" "$KCADM" "$REALM" "$REVOKE_USER" "$KCADM" "$REALM" "$KCADM" "$REALM" "$REVOKE_USER" "$REVOKE_USER" "$KCADM" "$REALM" "$REVOKE_USER" "$KCADM" "$REALM" "$REVOKE_USER" "$REVOKE_USER"
      ;;
    revoke-test-user-role)
      printf '%s && %s remove-roles -r %s --uusername %s --rolename FACILITY_MANAGER && echo "PASS: removed FACILITY_MANAGER from %s (STAFF retained per ADR-0022)"' \
        "$LOGIN_SNIPPET" "$KCADM" "$REALM" "$REVOKE_USER" "$REVOKE_USER"
      ;;
    delete-revoke-test-user)
      printf '%s && UID_VAL="$(%s get users -r %s -q username=%s -q exact=true --fields id --format csv --noquotes)" && if [ -n "$UID_VAL" ]; then %s delete "users/$UID_VAL" -r %s; fi && echo "PASS: deleted disposable user %s"' \
        "$LOGIN_SNIPPET" "$KCADM" "$REALM" "$REVOKE_USER" "$KCADM" "$REALM" "$REVOKE_USER"
      ;;
    *)
      echo "ERROR: unknown action '$ACTION'" >&2
      exit 1
      ;;
  esac
}

CONTAINER_CMD="$(build_container_cmd)"

if [[ "$DRY_RUN" == "true" ]]; then
  echo "DRY RUN: keycloak-admin action='$ACTION' realm='$REALM' region='$REGION'"
  echo "Would execute via aws ecs execute-command (--container keycloak):"
  echo "  sh -c '<kcadm.sh ${ACTION} commands (passwords redacted)>'"
  exit 0
fi

require_cmd aws
require_cmd terraform
require_cmd python3

CLUSTER="$(terraform -chdir="$DEMO_DIR" output -raw ecs_cluster_name)"
KC_SVC="$(terraform -chdir="$DEMO_DIR" output -json ecs_service_names | python3 -c 'import json,sys; print(json.load(sys.stdin)["keycloak"])')"
EXEC_ENABLED="$(aws ecs describe-services --region "$REGION" --cluster "$CLUSTER" --services "$KC_SVC" \
  --query 'services[0].enableExecuteCommand' --output text)"
if [[ "$EXEC_ENABLED" != "True" && "$EXEC_ENABLED" != "true" ]]; then
  echo "ERROR: ECS Exec is disabled on $KC_SVC. Temporarily apply with enable_execute_command = true, rerun, then set back to false." >&2
  exit 1
fi

KC_TASK_ARN="$(aws ecs list-tasks --region "$REGION" --cluster "$CLUSTER" --service-name "$KC_SVC" \
  --desired-status RUNNING --query 'taskArns[0]' --output text)"
if [[ -z "$KC_TASK_ARN" || "$KC_TASK_ARN" == "None" ]]; then
  echo "ERROR: no RUNNING keycloak task found in $CLUSTER/$KC_SVC" >&2
  exit 1
fi

aws ecs execute-command \
  --region "$REGION" \
  --cluster "$CLUSTER" \
  --task "$KC_TASK_ARN" \
  --container keycloak \
  --interactive \
  --command "sh -c $(python3 -c 'import shlex,sys; print(shlex.quote(sys.argv[1]))' "$CONTAINER_CMD")"
