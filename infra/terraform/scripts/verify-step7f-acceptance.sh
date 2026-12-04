#!/usr/bin/env bash
# Phase 7f Step 4: Master acceptance verification runner covering all 8 live acceptance criteria:
#   1. Story outcome   : Cork EN-2026-0001 = RECOVERED + INDICATIVE, annualKwh ~19,303 kWh (CLOSED)
#   2. RBAC            : fm.cork sees only Cork (CRK-01); viewer gets daily only (403 on hourly)
#   3. Revocation      : Disposable `revoke.test` loses last platform role (keeps STAFF) -> fresh
#                        token gets 403 and staff directory clears role -> user deleted
#   4. Reports         : Downloaded PDF SHA-256 matches metadata/ETag/Repr-Digest; task role
#                        cannot delete reports/* (via verify-step3-iam.sh)
#   5. Worker          : 0 -> 1 -> 0 scaling & zero empty-queue alarms (via verify-step5-scaling.sh)
#   6. Telemetry       : X-Ray full 8-span trace & shared traceId across logs (verify-step6-telemetry.sh)
#   7. External sec    : /actuator/* and Keycloak /admin + /realms/master blocked externally;
#                        `demo` password, old dev secret, and disabled `demo-runner` rejected
#   8. Browser / CSP   : Strict CSP headers (no localhost, exact auth origin, frame-ancestors none)
#                        + manual DevTools zero-error / zero-CSP-violation checklist
#
# Safety net: always disables `demo-runner` and removes disposable `revoke.test` on exit.
#
# Status: 🧪 Live execution requires a deployed `infra/terraform/demo` stack after Step 3 story run.
#         Use `--dry-run` for US$0 validation of the exact acceptance workflow.
#
# Usage:
#   ./infra/terraform/scripts/verify-step7f-acceptance.sh --dry-run
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/verify-step7f-acceptance.sh [--with-infra-checks]
set -euo pipefail

DRY_RUN=false
WITH_INFRA_CHECKS=false

for arg in "$@"; do
  case "$arg" in
    --dry-run)           DRY_RUN=true ;;
    --with-infra-checks) WITH_INFRA_CHECKS=true ;;
    -h|--help)
      sed -n '2,25p' "$0"
      exit 0
      ;;
    *)
      echo "ERROR: unknown argument '$arg' (supported: --dry-run, --with-infra-checks)" >&2
      exit 1
      ;;
  esac
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TF_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$TF_DIR/../.." && pwd)"
DEMO_DIR="$TF_DIR/demo"
REGION="${AWS_REGION:-eu-west-1}"

if [[ "$DRY_RUN" == "true" ]]; then
  echo "=== Phase 7f Step 4 Acceptance Suite (DRY RUN — US\$0) ==="
  "$SCRIPT_DIR/keycloak-admin.sh" --dry-run enable-demo-runner
  "$SCRIPT_DIR/run-demo-task.sh" --dry-run verify-acceptance --checks story,rbac,report
  "$SCRIPT_DIR/keycloak-admin.sh" --dry-run create-revoke-test-user
  REVOKE_TEST_USER="revoke.test" REVOKE_TEST_PASSWORD="redacted" \
    "$SCRIPT_DIR/run-demo-task.sh" --dry-run verify-acceptance --checks revocation-before
  "$SCRIPT_DIR/keycloak-admin.sh" --dry-run revoke-test-user-role
  REVOKE_TEST_USER="revoke.test" REVOKE_TEST_PASSWORD="redacted" \
    "$SCRIPT_DIR/run-demo-task.sh" --dry-run verify-acceptance --checks revocation-after
  "$SCRIPT_DIR/keycloak-admin.sh" --dry-run delete-revoke-test-user
  "$SCRIPT_DIR/keycloak-admin.sh" --dry-run disable-demo-runner
  echo "+ python3 -m simulator verify-acceptance --checks external,demo-runner-disabled --console-url https://<console> --auth-url https://<auth>"
  echo "+ Infra checks (--with-infra-checks): verify-step3-iam.sh, verify-step5-scaling.sh --observe-cycle, verify-step6-telemetry.sh --fault-test-collector"
  echo "+ Manual browser check: open https://<console> in DevTools -> 0 console errors, 0 CSP violations"
  exit 0
fi

for cmd in aws terraform python3; do
  command -v "$cmd" >/dev/null 2>&1 || { echo "ERROR: required command '$cmd' not found" >&2; exit 1; }
done

if [[ -z "${DEMO_PASSWORD:-}" ]]; then
  read -r -s -p "Enter Keycloak password for Brightwater demo users (not echoed): " DEMO_PASSWORD
  echo ""
  export DEMO_PASSWORD
fi

export REVOKE_TEST_USER="${REVOKE_TEST_USER:-revoke.test}"
if [[ -z "${REVOKE_TEST_PASSWORD:-}" ]]; then
  REVOKE_TEST_PASSWORD="$(aws secretsmanager get-random-password --region "$REGION" --password-length 24 --exclude-punctuation --require-each-included-type --query RandomPassword --output text)"
  export REVOKE_TEST_PASSWORD
fi

CONSOLE_DOMAIN="$(terraform -chdir="$DEMO_DIR" output -json console_domain_name | python3 -c 'import json,sys; v=json.load(sys.stdin); print("" if v is None else v)')"
AUTH_DOMAIN="$(terraform -chdir="$DEMO_DIR" output -json auth_domain_name | python3 -c 'import json,sys; v=json.load(sys.stdin); print("" if v is None else v)')"
if [[ -z "$CONSOLE_DOMAIN" || -z "$AUTH_DOMAIN" ]]; then
  echo "ERROR: Both console_domain_name and auth_domain_name are required for live Step 4 acceptance." >&2
  exit 1
fi
CONSOLE_URL="https://${CONSOLE_DOMAIN}"
AUTH_URL="https://${AUTH_DOMAIN}"

DEMO_RUNNER_ENABLED=false
REVOKE_USER_CREATED=false

cleanup() {
  if [[ "$REVOKE_USER_CREATED" == "true" ]]; then
    echo "=== Cleanup: deleting disposable user ${REVOKE_TEST_USER} ==="
    "$SCRIPT_DIR/keycloak-admin.sh" delete-revoke-test-user >/dev/null 2>&1 || true
  fi
  if [[ "$DEMO_RUNNER_ENABLED" == "true" ]]; then
    echo "=== Cleanup: ensuring demo-runner client is disabled ==="
    "$SCRIPT_DIR/keycloak-admin.sh" disable-demo-runner >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

echo "=== 1. Temporarily enabling demo-runner for automated VPC API checks ==="
"$SCRIPT_DIR/keycloak-admin.sh" enable-demo-runner
DEMO_RUNNER_ENABLED=true

echo "=== 2. Acceptance items #1 (Story), #2 (RBAC), #4a (Report SHA-256) ==="
"$SCRIPT_DIR/run-demo-task.sh" verify-acceptance --checks story,rbac,report

echo "=== 3. Acceptance item #3 (Role revocation with disposable user ${REVOKE_TEST_USER}) ==="
"$SCRIPT_DIR/keycloak-admin.sh" create-revoke-test-user
REVOKE_USER_CREATED=true
"$SCRIPT_DIR/run-demo-task.sh" verify-acceptance --checks revocation-before
"$SCRIPT_DIR/keycloak-admin.sh" revoke-test-user-role
"$SCRIPT_DIR/run-demo-task.sh" verify-acceptance --checks revocation-after
"$SCRIPT_DIR/keycloak-admin.sh" delete-revoke-test-user
REVOKE_USER_CREATED=false

echo "=== 4. Disabling demo-runner & verifying items #7 (External security) + #8a (CSP headers) ==="
"$SCRIPT_DIR/keycloak-admin.sh" disable-demo-runner
DEMO_RUNNER_ENABLED=false

KC_SECRET_ARN="$(terraform -chdir="$DEMO_DIR" output -json app_secret_arns | python3 -c 'import json,sys; print(json.load(sys.stdin)["keycloak_clients"])')"
DEMO_CLIENT_SECRET="$(aws secretsmanager get-secret-value --region "$REGION" --secret-id "$KC_SECRET_ARN" --query SecretString --output text \
  | python3 -c 'import json,sys; print(json.load(sys.stdin)["DEMO_RUNNER_CLIENT_SECRET"])')"

PYTHONPATH="$REPO_ROOT/tools/simulator/src" DEMO_CLIENT_SECRET="$DEMO_CLIENT_SECRET" \
  python3 -m simulator verify-acceptance \
  --checks external,demo-runner-disabled \
  --api "$CONSOLE_URL" \
  --keycloak-url "$AUTH_URL" \
  --console-url "$CONSOLE_URL" \
  --auth-url "$AUTH_URL" \
  --demo-client-id demo-runner
unset DEMO_CLIENT_SECRET

if [[ "$WITH_INFRA_CHECKS" == "true" ]]; then
  echo "=== 5. Running linked infra checks (#4b IAM, #5 Worker, #6 Telemetry) ==="
  "$SCRIPT_DIR/verify-step3-iam.sh"
  "$SCRIPT_DIR/verify-step5-scaling.sh" --observe-cycle
  "$SCRIPT_DIR/verify-step6-telemetry.sh" --fault-test-collector
else
  echo ""
  echo "NOTE: Run the linked infrastructure checks separately (or pass --with-infra-checks):"
  echo "  #4b Report delete denied : ./infra/terraform/scripts/verify-step3-iam.sh"
  echo "  #5  Worker 0 -> 1 -> 0   : ./infra/terraform/scripts/verify-step5-scaling.sh --observe-cycle"
  echo "  #6  Telemetry & traceId  : ./infra/terraform/scripts/verify-step6-telemetry.sh --fault-test-collector"
fi

echo ""
echo "=== 6. Manual browser DevTools checklist (Acceptance item #8b) ==="
echo "  1. Open ${CONSOLE_URL} in Chrome/Firefox with DevTools Console + Network open."
echo "  2. Sign in via PKCE as energy.manager, inspect portfolio overview, Cork building chart, case EN-2026-0001, and download the PDF report."
echo "  3. Confirm ZERO Console errors and ZERO Content-Security-Policy violations."
echo "  4. Record results in docs/aws-deployment.md §7, then immediately run terraform destroy in infra/terraform/demo."
