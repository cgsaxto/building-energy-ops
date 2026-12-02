#!/usr/bin/env bash
# Verifies static state-isolation invariants between infra/terraform/persistent and
# infra/terraform/demo with zero AWS API calls and zero spend.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PERSISTENT_DIR="$ROOT_DIR/persistent"
DEMO_DIR="$ROOT_DIR/demo"

fail() {
  echo "FAIL: $*" >&2
  exit 1
}

extract_backend_key() {
  local file="$1"
  grep -E '^[[:space:]]*key[[:space:]]*=[[:space:]]*"[^"]+"' "$file" \
    | head -n 1 \
    | sed -E 's/.*"([^"]+)".*/\1/'
}

# 1. Verify S3 backend keys, encryption, and native lockfiles in both stacks.
PERSISTENT_KEY="$(extract_backend_key "$PERSISTENT_DIR/backend.s3.tf.example")"
DEMO_KEY="$(extract_backend_key "$DEMO_DIR/versions.tf")"

[[ "$PERSISTENT_KEY" == "persistent/terraform.tfstate" ]] \
  || fail "persistent backend key must be persistent/terraform.tfstate (got: '$PERSISTENT_KEY')"
[[ "$DEMO_KEY" == "demo/terraform.tfstate" ]] \
  || fail "demo backend key must be demo/terraform.tfstate (got: '$DEMO_KEY')"
[[ "$PERSISTENT_KEY" != "$DEMO_KEY" ]] \
  || fail "persistent and demo state keys must not collide"

for backend_file in "$PERSISTENT_DIR/backend.s3.tf.example" "$DEMO_DIR/versions.tf"; do
  grep -Eq '^[[:space:]]*encrypt[[:space:]]*=[[:space:]]*true' "$backend_file" \
    || fail "$backend_file must enable encrypt = true"
  grep -Eq '^[[:space:]]*use_lockfile[[:space:]]*=[[:space:]]*true' "$backend_file" \
    || fail "$backend_file must enable use_lockfile = true (ADR-0011)"
done

# 2. Verify prevent_destroy guards on irreplaceable shared resources in persistent.
for guarded_file in state_bucket.tf kms.tf ecr.tf dns_acm.tf; do
  grep -Eq '^[[:space:]]*prevent_destroy[[:space:]]*=[[:space:]]*true' "$PERSISTENT_DIR/$guarded_file" \
    || fail "persistent/$guarded_file must declare lifecycle { prevent_destroy = true }"
done

# 3. Verify demo has no prevent_destroy blocks so `terraform destroy` leaves nothing behind.
if grep -rnE '^[[:space:]]*prevent_destroy[[:space:]]*=[[:space:]]*true' "$DEMO_DIR" --include='*.tf' >/dev/null 2>&1; then
  fail "demo stack must not declare prevent_destroy = true"
fi

# 4. Verify demo does not declare any shared persistent resource types.
FORBIDDEN_DEMO_RESOURCES=(
  'resource[[:space:]]+"aws_s3_bucket"[[:space:]]+"tfstate"'
  'resource[[:space:]]+"aws_kms_key"'
  'resource[[:space:]]+"aws_ecr_repository"'
  'resource[[:space:]]+"aws_route53_zone"'
  'resource[[:space:]]+"aws_acm_certificate"'
  'resource[[:space:]]+"aws_ses_domain_identity"'
  'resource[[:space:]]+"aws_ses_email_identity"'
  'resource[[:space:]]+"aws_iam_openid_connect_provider"'
  'resource[[:space:]]+"aws_budgets_budget"'
  'resource[[:space:]]+"aws_xray_trace_segment_destination"'
  'resource[[:space:]]+"aws_xray_indexing_rule"'
)

for pattern in "${FORBIDDEN_DEMO_RESOURCES[@]}"; do
  if grep -rnE "^[[:space:]]*${pattern}" "$DEMO_DIR" --include='*.tf' >/dev/null 2>&1; then
    fail "demo stack must not manage persistent shared resource matching: $pattern"
  fi
done

# 5. Verify Option A zero-secrets-in-state invariant: no secret values or random_password in demo.
for forbidden_secret_pattern in \
  'resource[[:space:]]+"aws_secretsmanager_secret_version"' \
  'resource[[:space:]]+"random_password"'; do
  if grep -rnE "^[[:space:]]*${forbidden_secret_pattern}" "$DEMO_DIR" --include='*.tf' >/dev/null 2>&1; then
    fail "demo stack must not store secret values in Terraform state (matched: $forbidden_secret_pattern)"
  fi
done

# 6. Verify demo reads persistent outputs strictly via read-only terraform_remote_state.
grep -rnE '^[[:space:]]*data[[:space:]]+"terraform_remote_state"[[:space:]]+"persistent"' "$DEMO_DIR" --include='*.tf' >/dev/null 2>&1 \
  || fail "demo stack must consume persistent outputs via data \"terraform_remote_state\" \"persistent\""

echo "PASS: Terraform state isolation invariants verified (persistent=$PERSISTENT_KEY, demo=$DEMO_KEY)"
