#!/usr/bin/env bash
# End-to-end checks against a running `docker compose` stack. Used locally (`make smoke`) and in CI.
set -uo pipefail

CORE=${CORE_URL:-http://localhost:8080}
MANAGEMENT=${CORE_MANAGEMENT_URL:-http://localhost:8081}
ANALYTICS=${ANALYTICS_URL:-http://localhost:8001}
IOT_BRIDGE=${IOT_BRIDGE_URL:-http://localhost:9101}
KC=${KEYCLOAK_URL:-http://localhost:8180}/realms/energyops/protocol/openid-connect/token
SQS=${SQS_URL:-http://localhost:9324}
S3=${S3_URL:-http://localhost:9090}
MAILPIT=${MAILPIT_URL:-http://localhost:8025}
WEB=${WEB_URL:-http://localhost:3000}
PROMETHEUS=${PROMETHEUS_URL:-http://localhost:9095}
GRAFANA=${GRAFANA_URL:-http://localhost:3001}
TEMPO=${TEMPO_URL:-http://localhost:3200}

failures=0
check() { # check <description> <command...>
  local description=$1; shift
  if "$@" >/dev/null 2>&1; then printf '  PASS  %s\n' "$description"
  else printf '  FAIL  %s\n' "$description"; failures=$((failures + 1)); fi
}
json() { python3 -c "import json,sys; d=json.load(sys.stdin); print(eval(sys.argv[1], {'d': d}))" "$1"; }
token() { curl -sf "$KC" "$@" | json "d['access_token']"; }

echo "Smoke test"
check "core-api health is UP"            sh -c "curl -sf $MANAGEMENT/actuator/health | grep -q '\"UP\"'"
check "core-api metrics for Prometheus"  sh -c "curl -sf $MANAGEMENT/actuator/prometheus | grep -q '^energyops_cases_open'"
check "no actuator on the API's port"    sh -c "[ \"\$(curl -s -o /dev/null -w '%{http_code}' $CORE/actuator/health)\" = 404 ]"
check "analytics health is UP"           sh -c "curl -sf $ANALYTICS/health | grep -q '\"UP\"'"
check "API rejects missing token (401)"  sh -c "[ \"\$(curl -s -o /dev/null -w '%{http_code}' $CORE/api/v1/me)\" = 401 ]"

FM=$(token -d grant_type=password -d client_id=energyops-console -d username=fm.cork -d password=demo)
check "Keycloak issues a token for fm.cork" test -n "$FM"
check "/api/v1/me returns fm.cork as FACILITY_MANAGER" sh -c \
  "curl -sf -H 'Authorization: Bearer $FM' $CORE/api/v1/me | grep -q '\"roles\":\[\"FACILITY_MANAGER\",\"STAFF\"\]'"

ING=$(token -d grant_type=client_credentials -d client_id=meter-ingestion \
            -d client_secret=meter-ingestion-dev-secret -d scope=readings:write)
check "ingestion client gets readings:write scope" sh -c \
  "curl -sf -H 'Authorization: Bearer $ING' $CORE/api/v1/me | grep -q 'readings:write'"

# Import pipeline: upload a one-row file for the demo Cork meter, the scheduled worker must apply it.
# Re-running the smoke test sends the same bytes, which returns the existing batch (200) instead of 202.
SMOKE_CSV=$'mprn,interval_start,kwh,quality\n10000000201,2026-01-05T10:00Z,1.5,ACTUAL\n'
UPLOAD=$(printf '%s' "$SMOKE_CSV" | curl -s -H "Authorization: Bearer $ING" \
  -F "file=@-;filename=smoke.csv;type=text/csv" "$CORE/api/v1/imports")
BATCH=$(printf '%s' "$UPLOAD" | json "d['id']" 2>/dev/null)
check "upload accepted and a batch created" test -n "$BATCH"
batch_completed() {
  for _ in $(seq 1 30); do
    status=$(curl -sf -H "Authorization: Bearer $ING" "$CORE/api/v1/imports/$BATCH" | json "d['status']" 2>/dev/null)
    [ "$status" = COMPLETED ] && return 0
    sleep 1
  done
  return 1
}
check "scheduled worker applies the batch (COMPLETED)" batch_completed

# IoT Secure Edge Ingestion Gateway (M2): TLS 1.3 mTLS + Ed25519 + anti-replay -> core-api.
metric_val() {
  curl -sf "$IOT_BRIDGE/metrics" | awk -v m="$1" '$1 == m {print int($2); found=1} END {if (!found) print 0}'
}
check "iot-bridge health is UP (mTLS connected)" sh -c \
  "curl -sf $IOT_BRIDGE/health | grep -q '\"mqtt_connected\": true'"
check "iot-bridge exposes Prometheus metrics" sh -c \
  "curl -sf $IOT_BRIDGE/metrics | grep -q '^iot_bridge_messages_total'"

IOT_ACCEPTED_BEFORE=$(metric_val 'iot_bridge_messages_total{outcome="accepted",reason="none"}')
IOT_REPLAY_BEFORE=$(metric_val 'iot_bridge_messages_total{outcome="rejected",reason="REPLAY_DETECTED"}')
IOT_TAMPER_BEFORE=$(metric_val 'iot_bridge_messages_total{outcome="rejected",reason="INVALID_SIGNATURE"}')
IOT_BATCHES_BEFORE=$(( $(metric_val 'iot_bridge_batches_flushed_total{outcome="accepted"}') + $(metric_val 'iot_bridge_batches_flushed_total{outcome="duplicate"}') ))

check "iot-edge-sim publishes signed reading + immediate replay over mTLS" \
  docker compose run --rm --no-deps iot-edge-sim \
    --device-id meter-10000000201 --interval-start 2026-01-05T10:30:00Z --kwh 2.25 --seq auto --replay

iot_ingested_and_replayed() {
  for _ in $(seq 1 20); do
    acc=$(metric_val 'iot_bridge_messages_total{outcome="accepted",reason="none"}')
    rep=$(metric_val 'iot_bridge_messages_total{outcome="rejected",reason="REPLAY_DETECTED"}')
    bat=$(( $(metric_val 'iot_bridge_batches_flushed_total{outcome="accepted"}') + $(metric_val 'iot_bridge_batches_flushed_total{outcome="duplicate"}') ))
    if [ "$acc" -gt "$IOT_ACCEPTED_BEFORE" ] && [ "$rep" -gt "$IOT_REPLAY_BEFORE" ] && [ "$bat" -gt "$IOT_BATCHES_BEFORE" ]; then
      return 0
    fi
    sleep 1
  done
  return 1
}
check "iot-bridge accepts valid frame, blocks replay, and flushes to core-api" iot_ingested_and_replayed

EM=$(token -d grant_type=password -d client_id=energyops-console -d username=energy.manager -d password=demo)
iot_batch_completed() {
  for _ in $(seq 1 30); do
    if curl -sf -H "Authorization: Bearer $EM" "$CORE/api/v1/imports?limit=20" | python3 -c "
import json, sys
batches = json.load(sys.stdin)
ok = any(b.get('originalFilename', '').startswith('iot-edge-batch-') and b.get('status') == 'COMPLETED' for b in batches)
sys.exit(0 if ok else 1)
"; then
      return 0
    fi
    sleep 1
  done
  return 1
}
check "core-api completes the IoT micro-batch (COMPLETED)" iot_batch_completed

iot_tamper_rejected() {
  docker compose run --rm --no-deps iot-edge-sim \
    --device-id meter-10000000201 --interval-start 2026-01-05T11:00:00Z --kwh 5.0 --tamper-kwh 0.01 --seq auto >/dev/null 2>&1 || return 1
  for _ in $(seq 1 15); do
    now=$(metric_val 'iot_bridge_messages_total{outcome="rejected",reason="INVALID_SIGNATURE"}')
    [ "$now" -gt "$IOT_TAMPER_BEFORE" ] && return 0
    sleep 1
  done
  return 1
}
check "iot-bridge rejects tampered payload (INVALID_SIGNATURE)" iot_tamper_rejected
iot_tls_rejected() {
  local out
  out=$(docker compose run --rm --no-deps iot-edge-sim "$@" 2>&1) && return 1
  printf '%s' "$out" | grep -Eqi 'refused|ssl|tls|revoked|certificate|alert|timed out'
}
check "mosquitto rejects revoked meter certificate at TLS 1.3 CRL" \
  iot_tls_rejected --device-id meter-10000000999 --timeout 5
check "mosquitto rejects untrusted rogue CA certificate at TLS 1.3" \
  iot_tls_rejected --use-rogue --timeout 5

check "SQS has analysis queues and DLQs" sh -c \
  "[ \"\$(curl -sf '$SQS/?Action=ListQueues' | grep -o '<QueueUrl>' | wc -l | tr -d ' ')\" = 4 ]"
check "S3 bucket 'energyops' exists"     sh -c "curl -sf $S3/ | grep -q '<Name>energyops</Name>'"
check "Mailpit UI reachable"             curl -sf "$MAILPIT/api/v1/info"

check "console serves the app on its routes" sh -c "curl -sf $WEB/cases | grep -q '<div id=\"root\">'"
check "console sends a Content-Security-Policy" sh -c "curl -sfI $WEB/ | grep -qi '^content-security-policy:'"
check "console proxies /api to core-api"  sh -c \
  "curl -sf -H 'Authorization: Bearer $FM' $WEB/api/v1/me | grep -q '\"username\":\"fm.cork\"'"
check "console allows >1 MB API uploads (client_max_body_size 21m)" python3 -c "
import sys, urllib.error, urllib.request
req = urllib.request.Request('$WEB/api/v1/imports', data=b'x' * (2 * 1024 * 1024), method='POST')
try:
    urllib.request.urlopen(req, timeout=15)
    sys.exit(1)
except urllib.error.HTTPError as e:
    sys.exit(0 if e.code == 401 else 1)
"
check "console rejects >21 MB API uploads (413)" python3 -c "
import http.client, sys, urllib.parse
u = urllib.parse.urlparse('$WEB/api/v1/imports')
c = http.client.HTTPConnection(u.hostname, u.port, timeout=5)
c.putrequest('POST', u.path)
c.putheader('Content-Length', str(22 * 1024 * 1024))
c.endheaders()
sys.exit(0 if c.getresponse().status == 413 else 1)
"

# Observability (NFR-05): both targets scraped and up, rules loaded, dashboards provisioned.
target_up() { # target_up <job>: Prometheus has scraped it and it answered (allow a first scrape to happen)
  for _ in $(seq 1 30); do
    curl -sf "$PROMETHEUS/api/v1/query" --data-urlencode "query=up{job=\"$1\"}" | grep -q '"value":\[[^]]*,"1"\]' && return 0
    sleep 2
  done
  return 1
}
check "Prometheus scrapes core-api"           target_up core-api
check "Prometheus scrapes the analytics worker" target_up analytics-worker
check "Prometheus scrapes the IoT bridge"     target_up iot-bridge
check "Prometheus has the energyops alert rules" sh -c "curl -sf $PROMETHEUS/api/v1/rules | grep -q '\"name\":\"energyops\"'"
check "Grafana is up"                          curl -sf "$GRAFANA/api/health"
check "Grafana has both dashboards"            sh -c \
  "[ \"\$(curl -sf -u admin:admin '$GRAFANA/api/search?tag=energyops' | grep -o '\"uid\"' | wc -l | tr -d ' ')\" = 2 ]"

traced() { # traced <service>: Tempo holds a trace with a span of that service (spans are exported in batches)
  for _ in $(seq 1 30); do
    curl -sf -G "$TEMPO/api/search" --data-urlencode "q={ resource.service.name = \"$1\" }" | grep -q '"traceID"' && return 0
    sleep 2
  done
  return 1
}
check "Tempo has traces from core-api"         traced core-api
check "Grafana has the Tempo data source"      curl -sf -u admin:admin "$GRAFANA/api/datasources/uid/tempo"

if [ "$failures" -eq 0 ]; then echo "All checks passed."; else echo "$failures check(s) failed."; fi
exit "$failures"
