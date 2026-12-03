#!/usr/bin/env bash
# Runs Trivy IaC misconfiguration scanning against infra/terraform with pinned version parity
# between local `make lint` / `make test-terraform` and GitHub Actions CI.
#
# Uses local `trivy` when present (unless TRIVY_USE_DOCKER=1), otherwise falls back to the
# pinned official GHCR container image so developers and CI run the exact same checks without
# depending on third-party GitHub Action wrapper tags.
set -euo pipefail

TF_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TRIVY_VERSION="${TRIVY_VERSION:-0.77.0}"
TRIVY_IMAGE="${TRIVY_IMAGE:-ghcr.io/aquasecurity/trivy:${TRIVY_VERSION}}"
TRIVY_SEVERITY="${TRIVY_SEVERITY:-HIGH,CRITICAL}"
IGNORE_FILE="$TF_DIR/.trivyignore.yaml"

if [[ ! -f "$IGNORE_FILE" ]]; then
  echo "ERROR: missing $IGNORE_FILE" >&2
  exit 1
fi

if [[ "${TRIVY_USE_DOCKER:-0}" != "1" ]] && command -v trivy >/dev/null 2>&1; then
  exec trivy config \
    --ignorefile "$IGNORE_FILE" \
    --severity "$TRIVY_SEVERITY" \
    --exit-code 1 \
    --format table \
    "$TF_DIR"
fi

if ! command -v docker >/dev/null 2>&1; then
  echo "ERROR: neither 'trivy' nor 'docker' is installed; install Trivy ${TRIVY_VERSION} or Docker to run IaC security scanning." >&2
  exit 1
fi

CACHE_DIR="${TRIVY_CACHE_DIR:-$HOME/.cache/trivy}"
mkdir -p "$CACHE_DIR"

exec docker run --rm \
  -v "$TF_DIR:/src:ro" \
  -v "$CACHE_DIR:/root/.cache" \
  "$TRIVY_IMAGE" config \
  --ignorefile /src/.trivyignore.yaml \
  --severity "$TRIVY_SEVERITY" \
  --exit-code 1 \
  --format table \
  /src
