#!/usr/bin/env bash
# Measures the SRS performance requirements PE-page, PE-scale, and PE-shortlist (issue #33): starts
# a fresh PostgreSQL 16 and the built jar, generates data at the scale of PE-scale through the HTTP
# API, runs the k6 load script with 50 virtual users, and writes the results to
# perf/results/<date>-<commit>.md. See perf/README.md.
#
# Usage: perf/run.sh [options]
#
#   --reuse          skip generation: use the database a previous run kept with --keep
#   --keep           keep the database container and its volume afterwards (for --reuse)
#   --clean          remove the database container and volume of earlier runs, and stop
#   --generate-only  start, generate, and stop without the load run (with --keep to reuse later)
#   --build          rebuild the jar first (mvn -DskipTests package); done anyway when it is missing
#   --vus N          virtual users (default 50)
#   --steady D       steady load after the ramp-up, a k6 duration (default 4m)
#
# Needs Docker, curl, JDK 25, and Node 24 on the PATH; in this repository, run it through the
# toolchain wrapper, for example `.scratch/bin/devenv perf/run.sh`. k6 runs from the grafana/k6 image.
#
# Environment:
#   PERF_PORT       the application's port (default 8094; never 8080, which the demo uses)
#   PERF_NAME       the name of the database container and volume (default ob-agent-perf)
#   PERF_REQUESTS   the Requests to generate (default 10000, PE-scale's year; fewer for a trial)
#   PERF_NOTE       a line about the conditions for the results page, such as "Other builds ran."
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
PERF="$ROOT/perf"
RAW="$PERF/results/raw"
PORT="${PERF_PORT:-8094}"
NAME="${PERF_NAME:-ob-agent-perf}"
URL="http://localhost:$PORT"
K6_IMAGE=grafana/k6:1.4.2
PG_IMAGE=postgres:16-alpine

die() {
    echo "perf: $*" >&2
    exit 1
}

usage() {
    sed -n '2,25s/^# \{0,1\}//p' "$0"
}

reuse=false keep=false clean=false generate_only=false build=false vus=50 steady=4m
while [ $# -gt 0 ]; do
    case "$1" in
        --reuse) reuse=true ;;
        --keep) keep=true ;;
        --clean) clean=true ;;
        --generate-only) generate_only=true ;;
        --build) build=true ;;
        --vus) vus="$2"; shift ;;
        --steady) steady="$2"; shift ;;
        -h | --help) usage; exit 0 ;;
        *) usage >&2; exit 2 ;;
    esac
    shift
done

remove_database() {
    docker rm -f "$NAME" >/dev/null 2>&1 || true
    docker volume rm "$NAME" >/dev/null 2>&1 || true
}

if $clean; then
    remove_database
    echo "Removed the container and volume $NAME."
    exit 0
fi

# --- Checks -----------------------------------------------------------------------------------

command -v docker >/dev/null 2>&1 || die "docker is not installed"
docker info >/dev/null 2>&1 || die "Docker is not running"
command -v curl >/dev/null 2>&1 || die "curl is not installed"
command -v java >/dev/null 2>&1 || die "java is not on the PATH (JDK 25); run through the toolchain wrapper"
command -v node >/dev/null 2>&1 || die "node is not on the PATH (Node 24); run through the toolchain wrapper"
[ "$PORT" != 8080 ] || die "port 8080 belongs to the demo; choose another PERF_PORT"
if (exec 3<>"/dev/tcp/127.0.0.1/$PORT") 2>/dev/null; then
    die "port $PORT is taken; stop what listens there or set PERF_PORT"
fi

mkdir -p "$RAW"
STAMP=$(date +%Y%m%d-%H%M%S)
COMMIT=$(git -C "$ROOT" rev-parse --short HEAD)
APP_LOG="$RAW/app-$STAMP.log"
FIXTURE="$RAW/fixture-$NAME.json"
K6_SUMMARY="$RAW/k6-summary-$STAMP.json"
RESULT="$PERF/results/$(date +%Y-%m-%d)-$COMMIT.md"

JAR=$(ls "$ROOT"/target/openbench-*.jar 2>/dev/null | grep -v plain | head -1 || true)
if $build || [ -z "$JAR" ]; then
    command -v mvn >/dev/null 2>&1 || die "mvn is not on the PATH; run through the toolchain wrapper"
    echo "Building the jar (mvn -DskipTests package)..."
    (cd "$ROOT" && mvn -q -DskipTests -Djacoco.skip=true package)
    JAR=$(ls "$ROOT"/target/openbench-*.jar | grep -v plain | head -1)
fi

# --- Database ---------------------------------------------------------------------------------

if $reuse; then
    docker inspect "$NAME" >/dev/null 2>&1 || die "no kept database $NAME; run once with --keep first"
    [ -f "$FIXTURE" ] || die "no fixture $FIXTURE from the run that generated $NAME"
    docker start "$NAME" >/dev/null
else
    remove_database
    echo "Starting PostgreSQL 16 as the container $NAME..."
    docker run -d --name "$NAME" \
        -e POSTGRES_DB=openbench -e POSTGRES_USER=openbench -e POSTGRES_PASSWORD=openbench \
        -v "$NAME:/var/lib/postgresql/data" \
        -v "$ROOT/docker/postgres-init:/docker-entrypoint-initdb.d:ro" \
        -p 127.0.0.1::5432 "$PG_IMAGE" >/dev/null
fi
for _ in $(seq 60); do
    docker exec "$NAME" pg_isready -h 127.0.0.1 -U openbench -d openbench >/dev/null 2>&1 && break
    sleep 1
done
docker exec "$NAME" pg_isready -h 127.0.0.1 -U openbench -d openbench >/dev/null 2>&1 \
    || die "PostgreSQL did not become ready within 60 s"
DB_PORT=$(docker port "$NAME" 5432/tcp | head -1 | sed 's/.*://')

# --- Application ------------------------------------------------------------------------------

APP_PID=""
cleanup() {
    if [ -n "$APP_PID" ] && kill -0 "$APP_PID" 2>/dev/null; then
        kill "$APP_PID" 2>/dev/null || true
        wait "$APP_PID" 2>/dev/null || true
    fi
    docker rm -f "$NAME-k6" >/dev/null 2>&1 || true
    if $keep; then
        docker stop "$NAME" >/dev/null 2>&1 || true
        echo "Kept the database $NAME (stopped); perf/run.sh --reuse uses it, perf/run.sh --clean removes it."
    else
        remove_database
    fi
}
trap cleanup EXIT

# The demo profile bootstraps the first Administrator (carol), Capacity Planner (erin), and
# Resource Owner (dave) that the generator signs in as; without it a fresh installation has no
# Member at all. The demo world's 8 Members, 3 Teams, and 5 Resources count towards PE-scale.
echo "Starting $(basename "$JAR") on port $PORT (log: ${APP_LOG#$ROOT/})..."
SPRING_PROFILES_ACTIVE=demo \
SPRING_DOCKER_COMPOSE_ENABLED=false \
SPRING_DATASOURCE_URL="jdbc:postgresql://127.0.0.1:$DB_PORT/openbench" \
SPRING_DATASOURCE_USERNAME=openbench \
SPRING_DATASOURCE_PASSWORD=openbench \
    java -jar "$JAR" --server.port="$PORT" >"$APP_LOG" 2>&1 &
APP_PID=$!
for _ in $(seq 180); do
    status=$(curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$URL/api/me" || true)
    [ "$status" = 401 ] && break
    kill -0 "$APP_PID" 2>/dev/null || die "the application stopped; see ${APP_LOG#$ROOT/}"
    sleep 1
done
[ "$status" = 401 ] || die "the application did not answer within 180 s; see ${APP_LOG#$ROOT/}"

# --- Data -------------------------------------------------------------------------------------

if ! $reuse; then
    echo "Generating PE-scale data through the API..."
    node "$PERF/generate.mjs" --base "$URL" --out "$FIXTURE" --requests "${PERF_REQUESTS:-10000}"
fi
if $generate_only; then
    exit 0
fi

# --- Load -------------------------------------------------------------------------------------

LOAD_BEFORE=$(uptime | sed 's/.*load average[s]*: //')
STARTED=$(date -u +%Y-%m-%dT%H:%M:%SZ)
echo "Running k6 with $vus virtual users, $steady of steady load (load average before: $LOAD_BEFORE)..."
set +e
docker run --rm --name "$NAME-k6" \
    -v "$PERF:/perf" \
    -e BASE_URL="http://host.docker.internal:$PORT" \
    -e FIXTURE="/perf/results/raw/$(basename "$FIXTURE")" \
    -e SUMMARY="/perf/results/raw/$(basename "$K6_SUMMARY")" \
    -e VUS="$vus" -e STEADY="$steady" \
    "$K6_IMAGE" run --quiet /perf/load.js
k6_status=$?
set -e
LOAD_AFTER=$(uptime | sed 's/.*load average[s]*: //')
[ -f "$K6_SUMMARY" ] || die "k6 wrote no summary (exit $k6_status)"

# --- Results ----------------------------------------------------------------------------------

node "$PERF/summarize.mjs" \
    --summary "$K6_SUMMARY" --fixture "$FIXTURE" --out "$RESULT" \
    --commit "$COMMIT" --date "$(date +%Y-%m-%d)" --started "$STARTED" --vus "$vus" --steady "$steady" \
    --load-before "$LOAD_BEFORE" --load-after "$LOAD_AFTER" --k6-status "$k6_status" \
    --reused "$reuse" --base "$URL" --note "${PERF_NOTE:-}"
echo "Results: ${RESULT#$ROOT/}"
