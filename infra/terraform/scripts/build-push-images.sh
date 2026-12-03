#!/usr/bin/env bash
# Builds all 6 immutable commit-SHA ARM64 images and pushes them to the persistent ECR repositories:
#   - core-api    (context: repo root, services/core-api/Dockerfile)
#   - analytics   (context: repo root, services/analytics/Dockerfile; deployed as analytics-worker only)
#   - web         (context: web/, web/Dockerfile, rebuilt with AWS VITE_OIDC_AUTHORITY)
#   - keycloak    (context: repo root, infra/aws/keycloak/Dockerfile)
#   - db-init     (context: repo root, infra/aws/db-init/Dockerfile)
#   - demo-runner (context: repo root, infra/aws/demo-runner/Dockerfile; VPC one-off weather & replay task)
#
# Never tags or pushes mutable tags such as :latest.
#
# Status: 🧪 Requires a live AWS account with `infra/terraform/persistent` applied and Docker Desktop / Buildx.
#
# Usage:
#   AWS_PROFILE=energyops-admin ./infra/terraform/scripts/build-push-images.sh
#   AWS_PROFILE=energyops-admin VITE_OIDC_AUTHORITY=https://auth.example.com/realms/energyops \
#     ./infra/terraform/scripts/build-push-images.sh [--allow-dirty]
set -euo pipefail

ALLOW_DIRTY=false
for arg in "$@"; do
  case "$arg" in
    --allow-dirty) ALLOW_DIRTY=true ;;
    *)
      echo "ERROR: unknown argument '$arg' (supported: --allow-dirty)" >&2
      exit 1
      ;;
  esac
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TF_DIR="$(cd "$SCRIPT_DIR/.." && pwd)"
REPO_ROOT="$(cd "$TF_DIR/../.." && pwd)"
PERSISTENT_DIR="$TF_DIR/persistent"
REGION="${AWS_REGION:-eu-west-1}"
PLATFORM="${DOCKER_PLATFORM:-linux/arm64}"

require_cmd() {
  command -v "$1" >/dev/null 2>&1 || { echo "ERROR: required command '$1' not found" >&2; exit 1; }
}

require_cmd aws
require_cmd docker
require_cmd git
require_cmd terraform
require_cmd python3

if [[ "$ALLOW_DIRTY" != "true" ]] && [[ -n "$(git -C "$REPO_ROOT" status --porcelain)" ]]; then
  echo "ERROR: git working tree is dirty; commit changes before tagging immutable ECR images (or pass --allow-dirty)." >&2
  exit 1
fi

IMAGE_TAG="$(git -C "$REPO_ROOT" rev-parse --short=12 HEAD)"
ECR_URLS_JSON="$(terraform -chdir="$PERSISTENT_DIR" output -json ecr_repository_urls)"

ecr_url() {
  python3 -c 'import json,sys; print(json.loads(sys.argv[1])[sys.argv[2]])' "$ECR_URLS_JSON" "$1"
}

if [[ -z "${VITE_OIDC_AUTHORITY:-}" ]]; then
  AUTH_DOMAIN="$(terraform -chdir="$PERSISTENT_DIR" output -json auth_domain_name | python3 -c 'import json,sys; v=json.load(sys.stdin); print("" if v is None else v)')"
  if [[ -z "$AUTH_DOMAIN" ]]; then
    AUTH_DOMAIN="$(terraform -chdir="$PERSISTENT_DIR" output -json domain_name | python3 -c 'import json,sys; v=json.load(sys.stdin); print("" if v is None else v)')"
  fi
  if [[ -z "$AUTH_DOMAIN" ]]; then
    echo "ERROR: VITE_OIDC_AUTHORITY not set and persistent stack has domain_name = null." >&2
    echo "       Export VITE_OIDC_AUTHORITY=https://<auth-domain>/realms/energyops and retry." >&2
    exit 1
  fi
  VITE_OIDC_AUTHORITY="https://${AUTH_DOMAIN}/realms/energyops"
fi

if [[ ! "$VITE_OIDC_AUTHORITY" =~ ^https://.*/realms/energyops$ ]]; then
  echo "ERROR: VITE_OIDC_AUTHORITY must be an HTTPS /realms/energyops URL, got: $VITE_OIDC_AUTHORITY" >&2
  exit 1
fi

CORE_URL="$(ecr_url core-api)"
ANALYTICS_URL="$(ecr_url analytics)"
WEB_URL="$(ecr_url web)"
KEYCLOAK_URL="$(ecr_url keycloak)"
DB_INIT_URL="$(ecr_url db-init)"
DEMO_RUNNER_URL="$(ecr_url demo-runner)"
REGISTRY_HOST="${CORE_URL%%/*}"

echo "=== Logging in to ECR registry $REGISTRY_HOST ($REGION) ==="
aws ecr get-login-password --region "$REGION" | docker login --username AWS --password-stdin "$REGISTRY_HOST"

build_and_push() {
  local name="$1"
  local url="$2"
  local context="$3"
  local dockerfile="$4"
  shift 4

  local ref="${url}:${IMAGE_TAG}"
  echo "=== Building $name ($PLATFORM) -> $ref ==="
  docker buildx build \
    --platform "$PLATFORM" \
    -f "$dockerfile" \
    "$@" \
    -t "$ref" \
    --push \
    "$context"
}

build_and_push "core-api"    "$CORE_URL"        "$REPO_ROOT"     "$REPO_ROOT/services/core-api/Dockerfile"  --build-arg "GIT_SHA=${IMAGE_TAG}"
build_and_push "analytics"   "$ANALYTICS_URL"   "$REPO_ROOT"     "$REPO_ROOT/services/analytics/Dockerfile" --build-arg "GIT_SHA=${IMAGE_TAG}"
build_and_push "web"         "$WEB_URL"         "$REPO_ROOT/web" "$REPO_ROOT/web/Dockerfile"                --build-arg "VITE_OIDC_AUTHORITY=${VITE_OIDC_AUTHORITY}"
build_and_push "keycloak"    "$KEYCLOAK_URL"    "$REPO_ROOT"     "$REPO_ROOT/infra/aws/keycloak/Dockerfile"
build_and_push "db-init"     "$DB_INIT_URL"     "$REPO_ROOT"     "$REPO_ROOT/infra/aws/db-init/Dockerfile"
build_and_push "demo-runner" "$DEMO_RUNNER_URL" "$REPO_ROOT"     "$REPO_ROOT/infra/aws/demo-runner/Dockerfile"

echo ""
echo "ALL 6 IMMUTABLE IMAGES PUSHED SUCCESSFULLY"
echo "Set the following in infra/terraform/demo/terraform.tfvars:"
echo "  image_tag = \"${IMAGE_TAG}\""
