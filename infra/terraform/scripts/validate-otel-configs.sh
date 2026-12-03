#!/usr/bin/env bash
# Zero-spend local validation of the Step 6 ADOT Collector YAML configs against the pinned
# ARM64 AWS Distro for OpenTelemetry Collector image (no AWS account or credentials required).
#
# Proves:
#   - Both core-api.yaml and analytics-worker.yaml parse cleanly via AOT_CONFIG_CONTENT.
#   - Pinned ADOT v0.47.0 compiles in prometheusreceiver, otlpreceiver, sigv4auth (monitoring + xray),
#     otlphttp, memory_limiter, batch, and health_check.
#   - Built-in /healthcheck binary returns 0 and SIGTERM triggers clean shutdown.
#
# Usage:
#   ./infra/terraform/scripts/validate-otel-configs.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/../../.." && pwd)"
OTEL_DIR="$REPO_ROOT/infra/aws/otel"
ADOT_IMAGE="${ADOT_IMAGE:-public.ecr.aws/aws-observability/aws-otel-collector:v0.47.0}"
if [[ -n "${DOCKER_PLATFORM:-}" ]]; then
  PLATFORM="$DOCKER_PLATFORM"
else
  case "$(uname -m)" in
    arm64|aarch64) PLATFORM="linux/arm64" ;;
    *)             PLATFORM="linux/amd64" ;;
  esac
fi

command -v docker >/dev/null 2>&1 || { echo "ERROR: docker is required" >&2; exit 1; }
command -v python3 >/dev/null 2>&1 || { echo "ERROR: python3 is required" >&2; exit 1; }

# Pre-pull synchronously so `docker run` never races with readiness checks on cold CI runners.
docker pull --quiet --platform "$PLATFORM" "$ADOT_IMAGE" >/dev/null

python3 - "$OTEL_DIR" "$ADOT_IMAGE" "$PLATFORM" <<'PY'
import pathlib, subprocess, sys, time

otel_dir = pathlib.Path(sys.argv[1])
image = sys.argv[2]
platform = sys.argv[3]

for name in ("core-api", "analytics-worker"):
    cfg = (otel_dir / f"{name}.yaml").read_text(encoding="utf-8")
    cname = f"energyops-adot-validate-{name}"
    subprocess.run(["docker", "rm", "-f", cname], capture_output=True)
    proc = subprocess.Popen(
        [
            "docker", "run", "--rm", "--name", cname, "--platform", platform,
            "-e", "AWS_ACCESS_KEY_ID=local-validate",
            "-e", "AWS_SECRET_ACCESS_KEY=local-validate",
            "-e", "AWS_REGION=eu-west-1",
            "-e", f"AOT_CONFIG_CONTENT={cfg}",
            image,
            "--config=env:AOT_CONFIG_CONTENT",
        ],
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
    )
    try:
        hc = None
        deadline = time.monotonic() + 20.0
        while time.monotonic() < deadline:
            if proc.poll() is not None:
                break
            hc = subprocess.run(["docker", "exec", cname, "/healthcheck"], capture_output=True, text=True)
            if hc.returncode == 0:
                break
            time.sleep(0.5)
        subprocess.run(["docker", "stop", "-t", "5", cname], capture_output=True)
        out, _ = proc.communicate(timeout=15)
    finally:
        subprocess.run(["docker", "rm", "-f", cname], capture_output=True)

    required_markers = [
        "sigv4auth/metrics",
        "sigv4auth/traces",
        "127.0.0.1:4318",
        "Everything is ready",
        "Shutdown complete",
    ]
    missing = [m for m in required_markers if m not in out]
    if hc is None or hc.returncode != 0 or missing:
        rc = None if hc is None else hc.returncode
        print(f"FAIL: {name}.yaml validation failed (healthcheck_rc={rc}, missing={missing})", file=sys.stderr)
        print(out, file=sys.stderr)
        sys.exit(1)
    print(f"PASS: {name}.yaml validated in {image} ({platform}); /healthcheck=0, SIGTERM shutdown clean")
PY
