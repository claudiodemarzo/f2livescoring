#!/usr/bin/env bash
set -euo pipefail

# Runtime smoke test for an assembled F2LiveScoring executable fat JAR.
# Boots the JAR in an isolated temporary directory (H2 file DB), verifies the
# Judge Terminal PWA, SPA forwarding, REST API, Flyway seed data, and OpenAPI.

usage() {
  cat <<'EOF'
Usage: scripts/smoke-test-jar.sh <path-to-jar> [--port <port>] [--timeout <seconds>]

Options:
  --port <port>       HTTP port for the test instance (default: 18080)
  --timeout <seconds> Startup timeout in seconds (default: 60)
  -h, --help          Show this help message
EOF
}

JAR_PATH=""
PORT="18080"
TIMEOUT="60"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --port)
      PORT="${2:?Missing value for --port}"
      shift 2
      ;;
    --timeout)
      TIMEOUT="${2:?Missing value for --timeout}"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    -*)
      echo "Unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
    *)
      if [[ -z "$JAR_PATH" ]]; then
        JAR_PATH="$1"
      else
        echo "Unexpected argument: $1" >&2
        usage >&2
        exit 2
      fi
      shift
      ;;
  esac
done

if [[ -z "$JAR_PATH" ]]; then
  echo "Error: path to JAR is required." >&2
  usage >&2
  exit 2
fi

if [[ ! -f "$JAR_PATH" ]]; then
  echo "Error: JAR not found at '$JAR_PATH'" >&2
  exit 1
fi

JAR_ABS="$(cd "$(dirname "$JAR_PATH")" && pwd)/$(basename "$JAR_PATH")"
WORK_DIR="$(mktemp -d -t f2livescoring-smoke.XXXXXX)"
APP_PID=""

cleanup() {
  local exit_code=$?
  if [[ -n "$APP_PID" ]] && kill -0 "$APP_PID" 2>/dev/null; then
    kill "$APP_PID" 2>/dev/null || true
    for _ in $(seq 1 15); do
      if ! kill -0 "$APP_PID" 2>/dev/null; then
        break
      fi
      sleep 0.2
    done
    if kill -0 "$APP_PID" 2>/dev/null; then
      kill -9 "$APP_PID" 2>/dev/null || true
    fi
    wait "$APP_PID" 2>/dev/null || true
  fi
  if [[ "$exit_code" -ne 0 && -f "$WORK_DIR/app.log" ]]; then
    echo "=== Application log (smoke test failed) ===" >&2
    cat "$WORK_DIR/app.log" >&2
    echo "===========================================" >&2
  fi
  rm -rf "$WORK_DIR"
  exit "$exit_code"
}
trap cleanup EXIT

echo "[smoke] Starting $JAR_ABS on 127.0.0.1:${PORT}..."
(
  cd "$WORK_DIR"
  exec java -Djava.awt.headless=true -Dh2.bindAddress=127.0.0.1 -jar "$JAR_ABS" \
    --server.address=127.0.0.1 \
    --server.port="$PORT" \
    --f2.security.enabled=true
) >"$WORK_DIR/app.log" 2>&1 &
APP_PID=$!

BASE_URL="http://127.0.0.1:${PORT}"

ready=false
for _ in $(seq 1 "$TIMEOUT"); do
  if ! kill -0 "$APP_PID" 2>/dev/null; then
    echo "[smoke] Application process exited prematurely." >&2
    exit 1
  fi
  if curl -fsS --max-time 2 "${BASE_URL}/api/v1/event-config" >/dev/null 2>&1; then
    ready=true
    break
  fi
  sleep 1
done

if [[ "$ready" != "true" ]]; then
  echo "[smoke] Timed out after ${TIMEOUT}s waiting for ${BASE_URL}/api/v1/event-config" >&2
  exit 1
fi

assert_contains() {
  local label="$1"
  local url="$2"
  local expected="$3"
  local accept="${4:-*/*}"
  local body
  body="$(curl -fsS --max-time 5 -H "Accept: ${accept}" "$url")"
  if [[ "$body" != *"$expected"* ]]; then
    echo "[smoke] FAIL ${label}: expected substring '${expected}' in response from ${url}" >&2
    echo "[smoke] Response preview: ${body:0:400}" >&2
    exit 1
  fi
  echo "[smoke] OK   ${label}"
}

assert_contains "PWA root HTML (/)" "${BASE_URL}/" '<div id="app"></div>' "text/html"
assert_contains "PWA manifest (/manifest.webmanifest)" "${BASE_URL}/manifest.webmanifest" "F2LiveScoring"
assert_contains "SPA route forwarding (/login)" "${BASE_URL}/login" '<div id="app"></div>' "text/html"
assert_contains "Event config API (/api/v1/event-config)" "${BASE_URL}/api/v1/event-config" '"scoringSystem":"LOW_POINT"'
assert_contains "Flyway seeded movements (/api/v1/movements)" "${BASE_URL}/api/v1/movements" '"Deadlift"'
assert_contains "Auth introspection (/api/v1/auth/me)" "${BASE_URL}/api/v1/auth/me" '"role":"PUBLIC"'
assert_contains "OpenAPI v3 spec (/v3/api-docs)" "${BASE_URL}/v3/api-docs" '"F2LiveScoring API"'

echo "[smoke] All runtime smoke checks passed."
