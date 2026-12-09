# F2LiveScoring

A **FOSS (GPL-3.0), self-hostable Live Scoring & Competition Management backend** for Functional Fitness / CrossFit events — built as an open-source alternative to **Circle21** for single-event, local-box or arena deployments.

---

## Key Features

- **Zero-Config Self-Hosting & Production Ready**:
  - Default **H2 file database** (`./data/f2livescoring`, PostgreSQL compatibility mode) — start with a single command and zero external dependencies.
  - Ready-to-use **PostgreSQL profile**, `Dockerfile`, and `docker-compose.yml` for large competitions.
  - **Flyway** schema migrations (`V1__init_schema.sql`) and **65 pre-seeded Functional Fitness movements** (`V2__seed_movements.sql`).
- **Event Setup, Branding & Custom Registration**:
  - Singleton event configuration (name, dates, location, rulebook, waiver, brand colors, logo).
  - Configurable custom registration form fields (`TEXT`, `NUMBER`, `SELECT`, `BOOLEAN`, `DATE`).
  - **Individual (`teamSize = 1`) and Team (`teamSize >= 2`) Divisions** with gender rules (`ANY`, `MALE`, `FEMALE`, `MIXED`), age bounds, spot capacity & waitlist.
  - **QR Code Check-In** with built-in **PNG QR image generation** (`GET /api/v1/participants/{id}/qr`) and personalized athlete schedules (`GET /api/v1/participants/{id}/schedule`).
- **Multi-Score Workouts & Cuts**:
  - Ordered `WorkoutBlock`s (`AMRAP`, `EMOM`, `FOR_TIME`, `FOR_WEIGHT`, `LADDER`, `INTERVAL`, `REST`).
  - Double, triple, or quadruple scoring per workout (e.g., `1A`, `1B`, `1C`, `1D`) with `TIME` (including `CAP + reps`), `REPS`, `WEIGHT`, `DISTANCE`, `CALORIES`, `WATTS`, `POINTS`, tiebreak times, and per-block point multipliers.
  - One-click workout cloning across divisions, `DRAFT`/`PUBLISHED` reveal control, and competition **Cut/Finals** (`POST /api/v1/workouts/{id}/apply-cut`).
- **Leaderboard Engine**:
  - Configurable **Low-Point** (rank sum) and **High-Point** (custom point table or linear step) scoring systems per event or division.
  - Tiebreak countback (most 1st places, then 2nds, ...) + last workout fallback, `CAP+reps`, `DNS`/`DNF`/`WD`/`DQ`, cut line preservation, and **Leaderboard Freeze / Score Reveal** for pre-podium suspense.
- **Multi-Arena Heat Scheduling & Live Judging (STOMP WebSocket)**:
  - Multi-floor `Arena` management + one-click **Automated Heat Generator** with `RANDOM`, `ALPHABETICAL`, `LEADERBOARD_ASC` (with CrossFit/Circle21 **center-lane seeding**), optional automatic **judge pairing**, manual lane swap, and **bulk schedule delay shift**.
  - Server-authoritative **Heat Timer** (countdown, start, pause, resume, stop, reset) without client clock drift.
  - Real-time **rep-by-rep Live Judging** over **STOMP WebSocket** (`/ws` & `/ws-sockjs`) pushing live lane rankings to spectators and broadcast overlays.
- **Score Confirmation, Appeals & Audit Log**:
  - Athlete score confirmation via 4-digit PIN, Head Judge validation & locking.
  - Athlete protest/appeal workflow with atomic Head Judge score adjustments and immutable `ScoreAuditLog`.
- **Broadcast / Live-Drop, Speaker Cards, Announcements & Judge Notes**:
  - Aggregated **OBS/TV overlay API** + real-time `/topic/broadcast` scene switching (`LIVE_HEAT`, `UPCOMING_HEAT`, `FINISHED_HEAT`, `TOP_10_LEADERBOARD`, `DIVISION_LEADERS`, `SPONSOR_SLIDE`, `CUSTOM_SLIDE`).
  - Enriched **Host / Speaker briefing** endpoint (`GET /api/v1/speaker/heat/{heatId}`) with athlete bios, PR highlights, division leader flags, and prior placements.
  - Real-time **Announcements** (`/topic/announcements`) and private **Judge Notes** (`/topic/judge-notes`).
- **CSV Import & Exports**:
  - Bulk participant CSV import and CSV exports for participants, division leaderboards, workout scores, and printable heat sheets.
- **Interactive OpenAPI / Swagger UI**:
  - Available at `/swagger-ui.html` (OpenAPI spec at `/v3/api-docs`).
- **Offline-First Judge Terminal PWA (`frontend/`)**:
  - Lightweight Preact + TypeScript + Tailwind CSS v4 + STOMP WebSocket + IndexedDB PWA served same-origin at `/` (`Daylight Chalk` light mode & `Arena Graphite` dark mode, EN/IT).
  - Floor Judge live judging pad (Circle21 guided movement progression + adaptive `FOR_WEIGHT` / free counter, undo, no-rep, tiebreak, multi-block scorecard, isolated athlete 4-digit PIN handoff, Lane Station Lock & My Heats, Wake Lock, haptics, optional Web Audio cues).
  - Conditional **Head Judge Console** (server-authoritative heat timer controls, live multi-lane grid, score validation/locking, lane swaps, private judge notes).
  - Full offline resilience: IndexedDB event cache, clock-offset continuous timer + offline fallback stopwatch, coalesced idempotent live sync, conflict-aware score outbox, and JSON backup receipt export.

---

## Quick Start

### 1. Local Box Mode (H2 file DB, zero dependencies)
```bash
# Build Judge Terminal PWA into Spring Boot static assets (one-time or after frontend edits)
npm --prefix frontend install
npm --prefix frontend run build:static

mvn spring-boot:run
```
- Judge Terminal PWA: `http://localhost:8080/`
- API base URL: `http://localhost:8080/api/v1`
- Swagger UI: `http://localhost:8080/swagger-ui.html`
- WebSocket STOMP: `ws://localhost:8080/ws` (SockJS at `/ws-sockjs`)
- H2 Console: `http://localhost:8080/h2-console`

For live frontend development with HMR proxied to `:8080`:
```bash
npm --prefix frontend run dev
```

### 2. Docker Compose (PostgreSQL + Backend + Judge Terminal PWA)
```bash
# Build from source:
docker compose up --build

# Or run directly from pre-built multi-arch GHCR images (amd64 / arm64):
docker compose -f docker-compose.ghcr.yml up -d
# Use F2_IMAGE_TAG=edge for the latest rolling build from master
```

### 3. Pre-Built Standalone Fat JAR (Zero Build Toolchain)
Download `f2livescoring-<version>.jar` (or the rolling `f2livescoring-edge.jar`) from **GitHub Releases** — it already embeds the Judge Terminal PWA and H2 database:
```bash
java -jar f2livescoring-edge.jar
```

---

## Lightweight LAN Authentication

Pass the role key in either `X-API-Key: <key>` or `Authorization: Bearer <key>` (and optional `X-Judge-Code: <code-from-roster>` to attribute live judging & judge notes to a specific judge).

| Environment Variable | Default (dev) | Role Capabilities |
|---|---|---|
| `F2_SECURITY_ENABLED` | `true` | Set to `false` to grant all requests `ADMIN` access on trusted local networks |
| `F2_ADMIN_KEY` | `f2-admin-dev-key` | Full event configuration, divisions, workouts, heats, cuts, freeze, CSV import |
| `F2_HEAD_JUDGE_KEY` | `f2-head-judge-dev-key` | Timer control, lane swaps, score validation/locking, appeal review, broadcast scenes, announcements |
| `F2_JUDGE_KEY` | `f2-judge-dev-key` | QR check-in, live rep-by-rep judging, score submission, audit log read, private judge notes |
| *(none)* | — | Public read-only access to event info, published workouts, schedule, leaderboard, overlay, announcements, QR PNG, plus public registration (when open) and athlete PIN score confirmation/appeals |

---

## WebSocket STOMP Protocol

Connect to `/ws` (or SockJS `/ws-sockjs`) with optional STOMP `CONNECT` header `X-API-Key` and `X-Judge-Code`.

### Inbound Destinations (`/app/...`)
- `/app/heats/{heatId}/lanes/{laneNumber}/update` *(JUDGE+)* — Real-time rep/round/movement/no-rep/weight/finish updates
- `/app/heats/{heatId}/timer` *(HEAD_JUDGE+)* — Timer action (`warmup`, `start`, `pause`, `resume`, `stop`, `complete`, `reset`)
- `/app/judge-notes` *(JUDGE+)* — Post a private judge collaboration note

### Outbound Topics (`/topic/...`)
- `/topic/heats/{heatId}` — Server timer state + live lane progress + live heat rankings
- `/topic/leaderboard/{divisionId}` — Updated division standings whenever scores change
- `/topic/broadcast` — Live OBS/TV overlay payload on scene/ticker changes
- `/topic/announcements` — New and updated event announcements
- `/topic/judge-notes` *(JUDGE+)* — Real-time private judge notes

---

## Running Tests

```bash
# Backend unit, security, STOMP WebSocket, stress & E2E tests (H2)
./mvnw test

# Frontend unit tests (Vitest) & TypeScript typecheck
npm --prefix frontend test
npm --prefix frontend exec tsc -- --noEmit
```

---

## Building Artifacts & CI/CD

### Local Unified Artifact Builder
Build the executable fat JAR (with embedded Judge Terminal PWA + `META-INF/build-info.properties`), standalone PWA tarball, `SHA256SUMS.txt`, and `build-manifest.json` into `dist/`:

```bash
# Full build + tests + runtime smoke test
./scripts/build-artifacts.sh --smoke-test

# Auto-rebuild artifacts continuously whenever backend or frontend sources change
./scripts/build-artifacts.sh --watch --skip-tests

# Versioned build including local Docker image
./scripts/build-artifacts.sh --version 1.0.0 --smoke-test --docker
```

### Automated GitHub Actions Pipelines
- **CI (`.github/workflows/ci.yml`)**: Runs on pushes and PRs to `master` — frontend typecheck/Vitest/PWA build, full backend test suite on H2, Flyway `V1..V8` + E2E verification against real PostgreSQL 16, fat JAR runtime smoke test, and Docker container smoke test.
- **Auto-Build Artifacts (`.github/workflows/artifacts.yml`)**: Automatically triggers after every successful `CI` run on `master` (or manually via `workflow_dispatch`) — builds, smoke-tests, and publishes:
  - Rolling `edge` GitHub Pre-Release (`f2livescoring-edge.jar`, `f2livescoring-frontend-edge.tar.gz`, `docker-compose.ghcr.yml`, `SHA256SUMS.txt`, `build-manifest.json`)
  - Multi-arch Docker image (`linux/amd64`, `linux/arm64`) to `ghcr.io/claudiodemarzo/f2livescoring:edge` and `:sha-<short>`
  - SLSA build provenance attestations
- **Versioned Releases (`.github/workflows/release.yml`)**: Triggered by pushing a SemVer tag (e.g. `git tag v1.0.0 && git push origin v1.0.0`) — gates on full H2, PostgreSQL 16, and frontend tests, then publishes versioned GitHub Release assets, multi-arch GHCR tags (`1.0.0`, `1.0`, `1`, `latest`), checksums, and provenance attestations.
- **Security & Dependencies (`.github/workflows/security.yml`, `.github/dependabot.yml`)**: Secret scanning, Trivy dependency/Dockerfile vulnerability & misconfiguration scans, frontend production `npm audit`, and weekly grouped Dependabot updates.

## License

GNU General Public License v3.0 — see [LICENSE](LICENSE).
