#!/usr/bin/env bash
set -euo pipefail

# Unified artifact builder & local auto-rebuild watcher for F2LiveScoring.
# Builds the Judge Terminal PWA, packages the executable Spring Boot fat JAR
# (with embedded static assets and META-INF/build-info.properties), archives
# the standalone PWA bundle, computes SHA-256 checksums, and writes a build manifest.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

usage() {
  cat <<'EOF'
Usage: scripts/build-artifacts.sh [options]

Options:
  --version <ver>        Artifact version (default: <revision> in pom.xml)
  --edge                 Shorthand for --version edge
  --out-dir <dir>        Output directory for built artifacts (default: dist)
  --skip-tests           Skip frontend Vitest and backend JUnit test execution
  --skip-frontend-build  Reuse already-built assets in src/main/resources/static
  --include-compose      Copy docker-compose.ghcr.yml into output dir (tag pinned if non-SNAPSHOT)
  --offline              Run Maven offline (-o) and skip npm ci if node_modules exists
  --smoke-test           Boot the produced fat JAR and verify HTTP/PWA/API endpoints
  --docker               Also build a local Docker image tagged f2livescoring:<version>
  --watch                Watch source files and auto-rebuild artifacts on changes
  --interval <seconds>   Polling interval for --watch mode (default: 3)
  -h, --help             Show this help message
EOF
}

read_default_version() {
  sed -n 's|.*<revision>\([^<]*\)</revision>.*|\1|p' "$ROOT_DIR/pom.xml" | head -n 1
}

VERSION=""
OUT_DIR="dist"
SKIP_TESTS="false"
SKIP_FRONTEND_BUILD="false"
INCLUDE_COMPOSE="false"
OFFLINE="false"
SMOKE_TEST="false"
BUILD_DOCKER="false"
WATCH_MODE="false"
WATCH_INTERVAL="3"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --version)
      VERSION="${2:?Missing value for --version}"
      shift 2
      ;;
    --edge)
      VERSION="edge"
      shift
      ;;
    --out-dir)
      OUT_DIR="${2:?Missing value for --out-dir}"
      shift 2
      ;;
    --skip-tests)
      SKIP_TESTS="true"
      shift
      ;;
    --skip-frontend-build)
      SKIP_FRONTEND_BUILD="true"
      shift
      ;;
    --include-compose)
      INCLUDE_COMPOSE="true"
      shift
      ;;
    --offline)
      OFFLINE="true"
      shift
      ;;
    --smoke-test)
      SMOKE_TEST="true"
      shift
      ;;
    --docker)
      BUILD_DOCKER="true"
      shift
      ;;
    --watch)
      WATCH_MODE="true"
      shift
      ;;
    --interval)
      WATCH_INTERVAL="${2:?Missing value for --interval}"
      shift 2
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown option: $1" >&2
      usage >&2
      exit 2
      ;;
  esac
done

if [[ -z "$VERSION" ]]; then
  VERSION="$(read_default_version)"
  VERSION="${VERSION:-0.1.0-SNAPSHOT}"
fi

resolve_mvn() {
  if [[ -n "${MVN_CMD:-}" ]]; then
    echo "$MVN_CMD"
    return
  fi
  if [[ "$OFFLINE" == "true" ]] && command -v mvn >/dev/null 2>&1; then
    echo "mvn"
    return
  fi
  if [[ -x "$ROOT_DIR/mvnw" ]]; then
    echo "$ROOT_DIR/mvnw"
    return
  fi
  if command -v mvn >/dev/null 2>&1; then
    echo "mvn"
    return
  fi
  echo "Error: neither ./mvnw nor mvn was found on PATH." >&2
  exit 1
}

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    echo "Error: sha256sum or shasum is required." >&2
    exit 1
  fi
}

file_size_bytes() {
  wc -c < "$1" | tr -d '[:space:]'
}

json_escape() {
  local s="$1"
  s="${s//\\/\\\\}"
  s="${s//\"/\\\"}"
  printf '%s' "$s"
}

compute_source_fingerprint() {
  local hash_cmd="sha256sum"
  if ! command -v sha256sum >/dev/null 2>&1; then
    hash_cmd="shasum -a 256"
  fi
  find "$ROOT_DIR/src" "$ROOT_DIR/frontend/src" "$ROOT_DIR/frontend/public" \
       "$ROOT_DIR/frontend/index.html" "$ROOT_DIR/frontend/package.json" \
       "$ROOT_DIR/frontend/package-lock.json" "$ROOT_DIR/frontend/vite.config.ts" \
       "$ROOT_DIR/pom.xml" "$ROOT_DIR/Dockerfile" \
       -path "$ROOT_DIR/src/main/resources/static" -prune -o \
       -type f -printf '%p %T@ %s\n' 2>/dev/null \
    | LC_ALL=C sort | $hash_cmd | awk '{print $1}'
}

build_once() {
  local mvn_cmd git_commit git_branch build_time_utc java_ver node_ver
  mvn_cmd="$(resolve_mvn)"
  git_commit="$(git rev-parse --short=12 HEAD 2>/dev/null || echo 'unknown')"
  git_branch="$(git rev-parse --abbrev-ref HEAD 2>/dev/null || echo 'unknown')"
  build_time_utc="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  java_ver="$(java -version 2>&1 | head -n 1 | tr -d '\r')"
  node_ver="$(node -v 2>/dev/null || echo 'skipped')"

  echo "============================================================"
  echo "[build] F2LiveScoring artifact build"
  echo "[build] Version : ${VERSION}"
  echo "[build] Commit  : ${git_commit} (${git_branch})"
  echo "[build] Output  : ${OUT_DIR}"
  echo "============================================================"

  # 1. Frontend Judge Terminal PWA build
  if [[ "$SKIP_FRONTEND_BUILD" != "true" ]]; then
    if ! command -v npm >/dev/null 2>&1; then
      echo "Error: npm is required to build the frontend (or pass --skip-frontend-build)." >&2
      exit 1
    fi
    if [[ "$OFFLINE" == "true" && -d "$ROOT_DIR/frontend/node_modules" ]]; then
      echo "[build] Offline mode: reusing existing frontend/node_modules"
    else
      echo "[build] Installing frontend dependencies (npm ci)..."
      npm --prefix "$ROOT_DIR/frontend" ci
    fi
    if [[ "$SKIP_TESTS" != "true" ]]; then
      echo "[build] Running frontend unit tests (Vitest)..."
      npm --prefix "$ROOT_DIR/frontend" test
    fi
    echo "[build] Building Judge Terminal PWA into src/main/resources/static..."
    npm --prefix "$ROOT_DIR/frontend" run build:static
  else
    echo "[build] Skipping frontend build (reusing src/main/resources/static)"
  fi

  # Ensure PWA assets exist before packaging the JAR
  for required_asset in index.html manifest.webmanifest; do
    if [[ ! -f "$ROOT_DIR/src/main/resources/static/${required_asset}" ]]; then
      echo "Error: missing built frontend asset src/main/resources/static/${required_asset}" >&2
      exit 1
    fi
  done

  # 2. Backend Maven package
  local mvn_args=(-B "-Drevision=${VERSION}" "-Df2.git.commit=${git_commit}")
  if [[ "$SKIP_TESTS" == "true" ]]; then
    mvn_args+=(-DskipTests)
  fi
  if [[ "$OFFLINE" == "true" ]]; then
    mvn_args+=(-o)
  fi

  echo "[build] Packaging Spring Boot fat JAR (${mvn_cmd} ${mvn_args[*]} package)..."
  "$mvn_cmd" "${mvn_args[@]}" package

  local built_jar="$ROOT_DIR/target/f2livescoring-${VERSION}.jar"
  if [[ ! -f "$built_jar" ]]; then
    echo "Error: expected fat JAR not found at ${built_jar}" >&2
    exit 1
  fi

  # 3. Verify embedded PWA & build-info inside the fat JAR
  echo "[build] Verifying embedded PWA assets and build-info inside JAR..."
  local jar_toc
  jar_toc="$(jar tf "$built_jar")"
  for required_entry in \
    "BOOT-INF/classes/static/index.html" \
    "BOOT-INF/classes/static/manifest.webmanifest" \
    "BOOT-INF/classes/META-INF/build-info.properties"; do
    if ! grep -Fqx "$required_entry" <<< "$jar_toc"; then
      echo "Error: fat JAR is missing expected entry '${required_entry}'" >&2
      exit 1
    fi
  done

  # 4. Assemble distributable artifacts in OUT_DIR
  mkdir -p "$OUT_DIR"
  local jar_name="f2livescoring-${VERSION}.jar"
  local fe_name="f2livescoring-frontend-${VERSION}.tar.gz"
  local out_jar="${OUT_DIR}/${jar_name}"
  local out_fe="${OUT_DIR}/${fe_name}"

  cp "$built_jar" "$out_jar"
  tar -czf "$out_fe" -C "$ROOT_DIR/src/main/resources/static" .

  local artifact_files=("$jar_name" "$fe_name")

  if [[ "$INCLUDE_COMPOSE" == "true" ]]; then
    local compose_target="${OUT_DIR}/docker-compose.ghcr.yml"
    if [[ "$VERSION" == *-SNAPSHOT ]]; then
      cp "$ROOT_DIR/docker-compose.ghcr.yml" "$compose_target"
    else
      sed "s|\${F2_IMAGE_TAG:-latest}|\${F2_IMAGE_TAG:-${VERSION}}|g" \
        "$ROOT_DIR/docker-compose.ghcr.yml" > "$compose_target"
    fi
    artifact_files+=("docker-compose.ghcr.yml")
  fi

  # 5. Compute SHA-256 checksums
  local checksums_file="${OUT_DIR}/SHA256SUMS.txt"
  : > "$checksums_file"
  for fname in "${artifact_files[@]}"; do
    local digest
    digest="$(sha256_file "${OUT_DIR}/${fname}")"
    printf '%s  %s\n' "$digest" "$fname" >> "$checksums_file"
  done

  # 6. Write build-manifest.json
  local jar_sha fe_sha jar_size fe_size
  jar_sha="$(sha256_file "$out_jar")"
  fe_sha="$(sha256_file "$out_fe")"
  jar_size="$(file_size_bytes "$out_jar")"
  fe_size="$(file_size_bytes "$out_fe")"

  cat > "${OUT_DIR}/build-manifest.json" <<EOF
{
  "name": "f2livescoring",
  "version": "$(json_escape "$VERSION")",
  "gitCommit": "$(json_escape "$git_commit")",
  "gitBranch": "$(json_escape "$git_branch")",
  "builtAtUtc": "$(json_escape "$build_time_utc")",
  "toolchain": {
    "java": "$(json_escape "$java_ver")",
    "node": "$(json_escape "$node_ver")"
  },
  "artifacts": [
    {
      "file": "$(json_escape "$jar_name")",
      "type": "spring-boot-fat-jar",
      "sizeBytes": ${jar_size},
      "sha256": "${jar_sha}"
    },
    {
      "file": "$(json_escape "$fe_name")",
      "type": "pwa-static-bundle",
      "sizeBytes": ${fe_size},
      "sha256": "${fe_sha}"
    }
  ]
}
EOF

  # 7. Optional runtime smoke test
  if [[ "$SMOKE_TEST" == "true" ]]; then
    "$ROOT_DIR/scripts/smoke-test-jar.sh" "$out_jar"
  fi

  # 8. Optional local Docker image build
  if [[ "$BUILD_DOCKER" == "true" ]]; then
    if ! command -v docker >/dev/null 2>&1; then
      echo "Error: --docker requested but docker CLI is not installed." >&2
      exit 1
    fi
    echo "[build] Building local Docker image f2livescoring:${VERSION}..."
    docker build \
      --build-arg "APP_VERSION=${VERSION}" \
      --build-arg "GIT_COMMIT=${git_commit}" \
      -t "f2livescoring:${VERSION}" \
      "$ROOT_DIR"
  fi

  echo "============================================================"
  echo "[build] Artifacts ready in ${OUT_DIR}/:"
  cat "$checksums_file"
  echo "============================================================"
}

if [[ "$WATCH_MODE" == "true" ]]; then
  echo "[watch] Auto-build watcher active (poll interval: ${WATCH_INTERVAL}s). Press Ctrl+C to stop."
  last_fp=""
  while true; do
    current_fp="$(compute_source_fingerprint)"
    if [[ "$current_fp" != "$last_fp" ]]; then
      if [[ -n "$last_fp" ]]; then
        echo ""
        echo "[watch] Change detected at $(date -u +%H:%M:%SZ) — rebuilding artifacts..."
      fi
      if build_once; then
        echo "[watch] Build succeeded; waiting for next change..."
      else
        echo "[watch] Build failed; will retry on next file change." >&2
      fi
      last_fp="$(compute_source_fingerprint)"
    fi
    sleep "$WATCH_INTERVAL"
  done
else
  build_once
fi
