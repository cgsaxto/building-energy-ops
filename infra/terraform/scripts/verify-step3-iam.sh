#!/usr/bin/env bash
# Live AWS verification of Step 3 completion criteria using the ACTUAL ECS task roles:
#   1. core-api task role: PutObject + GetObject on reports/* succeeds; DeleteObject is AccessDenied.
#   2. core-api task role: PutObject + GetObject + DeleteObject on meter-drop/* succeeds.
#   3. analytics-worker task role: GetObject on a missing jobs/* key returns 404 NoSuchKey (NOT 403).
#   4. analytics-worker task role: PutObject + GetObject on jobs/* succeeds; reports/* is AccessDenied.
#
# Status: 🧪 Requires a live AWS account with `infra/terraform/demo` applied and the caller's SSO role
# ARN temporarily listed in `allow_task_role_assumption_principal_arns`.
#
# Usage:
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/verify-step3-iam.sh
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEMO_DIR="$ROOT_DIR/demo"
REGION="${AWS_REGION:-eu-west-1}"
RUN_ID="step3-verify-$(date -u +%Y%m%dT%H%M%SZ)-$$"

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || { echo "ERROR: required command '$1' not found" >&2; exit 1; }
}

require_cmd aws
require_cmd terraform
require_cmd python3

BUCKET="$(terraform -chdir="$DEMO_DIR" output -raw app_bucket_name)"
TASK_ROLES_JSON="$(terraform -chdir="$DEMO_DIR" output -json task_role_arns)"
CORE_ROLE_ARN="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["core-api"])' "$TASK_ROLES_JSON")"
WORKER_ROLE_ARN="$(python3 -c 'import json,sys; print(json.loads(sys.argv[1])["analytics-worker"])' "$TASK_ROLES_JSON")"

TMP_DIR="$(mktemp -d)"
REPORT_KEY="reports/_iam-verify/${RUN_ID}.pdf"
DROP_KEY="meter-drop/_iam-verify/${RUN_ID}.csv"
JOB_KEY="jobs/_iam-verify/${RUN_ID}/results.json"
MISSING_JOB_KEY="jobs/_iam-verify/${RUN_ID}-does-not-exist/results.json"

cleanup() {
  rm -rf "$TMP_DIR"
  # Remove temporary test objects using the caller's admin session (ignoring missing keys).
  aws s3api delete-object --region "$REGION" --bucket "$BUCKET" --key "$REPORT_KEY" >/dev/null 2>&1 || true
  aws s3api delete-object --region "$REGION" --bucket "$BUCKET" --key "$DROP_KEY" >/dev/null 2>&1 || true
  aws s3api delete-object --region "$REGION" --bucket "$BUCKET" --key "$JOB_KEY" >/dev/null 2>&1 || true
}
trap cleanup EXIT

assume_role_env() {
  local role_arn="$1"
  local session_name="$2"
  local creds
  creds="$(aws sts assume-role --region "$REGION" --role-arn "$role_arn" --role-session-name "$session_name" --duration-seconds 900 --output json)"
  python3 -c '
import json, shlex, sys
c = json.loads(sys.argv[1])["Credentials"]
for k, v in [("AWS_ACCESS_KEY_ID", c["AccessKeyId"]), ("AWS_SECRET_ACCESS_KEY", c["SecretAccessKey"]), ("AWS_SESSION_TOKEN", c["SessionToken"])]:
    print(f"export {k}={shlex.quote(v)}")
' "$creds"
}

printf '%%PDF-1.4\n%% step3 verify %s\n' "$RUN_ID" >"$TMP_DIR/report.pdf"
printf 'mprn,kwh\n10000000001,1.25\n' >"$TMP_DIR/drop.csv"
printf '{"ok":true}\n' >"$TMP_DIR/results.json"

echo "=== 1. Testing core-api task role ($CORE_ROLE_ARN) ==="
(
  eval "$(assume_role_env "$CORE_ROLE_ARN" "verify-core-api")"
  unset AWS_PROFILE

  aws s3api put-object --region "$REGION" --bucket "$BUCKET" --key "$REPORT_KEY" --body "$TMP_DIR/report.pdf" >/dev/null
  aws s3api get-object --region "$REGION" --bucket "$BUCKET" --key "$REPORT_KEY" "$TMP_DIR/report-downloaded.pdf" >/dev/null
  cmp -s "$TMP_DIR/report.pdf" "$TMP_DIR/report-downloaded.pdf"
  echo "PASS: core-api PutObject + GetObject on reports/* succeeded"

  if ERR="$(aws s3api delete-object --region "$REGION" --bucket "$BUCKET" --key "$REPORT_KEY" 2>&1)"; then
    echo "FAIL: core-api was unexpectedly allowed to delete $REPORT_KEY" >&2
    exit 1
  fi
  echo "$ERR" | grep -q "AccessDenied" || { echo "FAIL: expected AccessDenied deleting report, got: $ERR" >&2; exit 1; }
  echo "PASS: core-api DeleteObject on reports/* rejected with AccessDenied"

  aws s3api put-object --region "$REGION" --bucket "$BUCKET" --key "$DROP_KEY" --body "$TMP_DIR/drop.csv" >/dev/null
  aws s3api get-object --region "$REGION" --bucket "$BUCKET" --key "$DROP_KEY" "$TMP_DIR/drop-downloaded.csv" >/dev/null
  aws s3api delete-object --region "$REGION" --bucket "$BUCKET" --key "$DROP_KEY" >/dev/null
  echo "PASS: core-api PutObject + GetObject + DeleteObject on meter-drop/* succeeded"
)

echo "=== 2. Testing analytics-worker task role ($WORKER_ROLE_ARN) ==="
(
  eval "$(assume_role_env "$WORKER_ROLE_ARN" "verify-analytics-worker")"
  unset AWS_PROFILE

  if ERR="$(aws s3api get-object --region "$REGION" --bucket "$BUCKET" --key "$MISSING_JOB_KEY" "$TMP_DIR/missing.json" 2>&1)"; then
    echo "FAIL: missing key $MISSING_JOB_KEY unexpectedly existed" >&2
    exit 1
  fi
  echo "$ERR" | grep -q "NoSuchKey" || { echo "FAIL: expected 404 NoSuchKey for missing worker key, got: $ERR" >&2; exit 1; }
  echo "PASS: analytics-worker GetObject on missing jobs/* key returned 404 NoSuchKey (not 403)"

  aws s3api put-object --region "$REGION" --bucket "$BUCKET" --key "$JOB_KEY" --body "$TMP_DIR/results.json" >/dev/null
  aws s3api get-object --region "$REGION" --bucket "$BUCKET" --key "$JOB_KEY" "$TMP_DIR/results-downloaded.json" >/dev/null
  cmp -s "$TMP_DIR/results.json" "$TMP_DIR/results-downloaded.json"
  echo "PASS: analytics-worker PutObject + GetObject on jobs/* succeeded"

  if ERR="$(aws s3api get-object --region "$REGION" --bucket "$BUCKET" --key "$REPORT_KEY" "$TMP_DIR/forbidden-report.pdf" 2>&1)"; then
    echo "FAIL: analytics-worker was unexpectedly allowed to read $REPORT_KEY" >&2
    exit 1
  fi
  echo "$ERR" | grep -q "AccessDenied" || { echo "FAIL: expected AccessDenied reading report as worker, got: $ERR" >&2; exit 1; }
  echo "PASS: analytics-worker GetObject on reports/* rejected with AccessDenied"
)

echo "ALL LIVE STEP 3 IAM CHECKS PASSED"
