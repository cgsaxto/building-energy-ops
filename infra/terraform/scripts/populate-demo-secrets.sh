#!/usr/bin/env bash
# Populates the empty KMS-encrypted Secrets Manager containers created by infra/terraform/demo
# (Option A: zero secret values ever enter Terraform state or plan output).
#
# Status: 🧪 Requires a live AWS account and an applied `infra/terraform/demo` stack.
# Usage:
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/populate-demo-secrets.sh
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEMO_DIR="$ROOT_DIR/demo"
REGION="${AWS_REGION:-eu-west-1}"

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || { echo "ERROR: required command '$1' not found" >&2; exit 1; }
}

require_cmd aws
require_cmd terraform
require_cmd python3

SECRET_ARNS_JSON="$(terraform -chdir="$DEMO_DIR" output -json app_secret_arns)"

secret_arn() {
  python3 -c 'import json,sys; print(json.loads(sys.argv[1])[sys.argv[2]])' "$SECRET_ARNS_JSON" "$1"
}

has_current_version() {
  local arn="$1"
  aws secretsmanager describe-secret --region "$REGION" --secret-id "$arn" \
    --query 'VersionIdsToStages.*[]' --output text 2>/dev/null | grep -qw "AWSCURRENT"
}

gen_password() {
  aws secretsmanager get-random-password \
    --region "$REGION" \
    --password-length 32 \
    --exclude-punctuation \
    --require-each-included-type \
    --query RandomPassword \
    --output text
}

populate_plain_secret() {
  local key="$1"
  local arn
  arn="$(secret_arn "$key")"
  if has_current_version "$arn"; then
    echo "SKIP: $key already has an AWSCURRENT version"
    return 0
  fi
  local pw
  pw="$(gen_password)"
  aws secretsmanager put-secret-value \
    --region "$REGION" \
    --secret-id "$arn" \
    --secret-string "$pw" >/dev/null
  unset pw
  echo "SET:  $key populated with a random 32-char password (not printed)"
}

populate_json_secret() {
  local key="$1"
  local field_a="$2"
  local field_b="$3"
  local arn
  arn="$(secret_arn "$key")"
  if has_current_version "$arn"; then
    echo "SKIP: $key already has an AWSCURRENT version"
    return 0
  fi
  local val_a val_b payload
  val_a="$(gen_password)"
  val_b="$(gen_password)"
  payload="$(python3 -c 'import json,sys; print(json.dumps({sys.argv[1]: sys.argv[2], sys.argv[3]: sys.argv[4]}))' "$field_a" "$val_a" "$field_b" "$val_b")"
  aws secretsmanager put-secret-value \
    --region "$REGION" \
    --secret-id "$arn" \
    --secret-string "$payload" >/dev/null
  unset val_a val_b payload
  echo "SET:  $key populated with random JSON fields {$field_a, $field_b} (not printed)"
}

populate_plain_secret "db_owner"
populate_plain_secret "db_app"
populate_plain_secret "db_keycloak"
populate_plain_secret "keycloak_admin"
populate_json_secret "keycloak_clients" "METER_INGESTION_CLIENT_SECRET" "DEMO_RUNNER_CLIENT_SECRET"

SES_ARN="$(secret_arn "ses_smtp")"
if has_current_version "$SES_ARN"; then
  echo "SKIP: ses_smtp already has an AWSCURRENT version"
else
  echo "NOTE: ses_smtp ($SES_ARN) requires real Amazon SES SMTP credentials; populate manually via:"
  echo "  aws secretsmanager put-secret-value --region $REGION --secret-id '$SES_ARN' --secret-string '{\"username\":\"...\",\"password\":\"...\"}'"
fi
