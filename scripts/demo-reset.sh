#!/usr/bin/env bash
# Resets the demo database and starts OpenBench with the demo data, then prints the URL, the demo
# logins, the demo's Day D, and how to stop the application.
#
# Usage: scripts/demo-reset.sh [--docker]
#
#   (default)  mvn spring-boot:run -Dspring-boot.run.profiles=demo, in the background, with its log
#              in target/demo-app.log. Needs JDK 25 and Maven 3.9 (mvn on the PATH) and Docker.
#   --docker   docker compose --profile app up -d --build: the application in a container. Needs
#              only Docker.
#
# Environment:
#   OPENBENCH_PORT        the host port of the application (default 8080)
#   COMPOSE_PROJECT_NAME  the Compose project, as for docker compose (default: this directory's name)
#
# Running it again removes the database and the application it started, and starts afresh.
set -euo pipefail

cd "$(dirname "$0")/.."

PORT="${OPENBENCH_PORT:-8080}"
URL="http://localhost:$PORT"
LOG=target/demo-app.log
PIDFILE=target/demo-app.pid
# The company zone, as in application.yaml; the seed computes Day D in it.
ZONE=America/New_York

die() {
    echo "demo-reset: $*" >&2
    exit 1
}

usage() {
    sed -n '2,17s/^# \{0,1\}//p' "$0"
}

docker_mode=false
case "${1:-}" in
    "") ;;
    --docker) docker_mode=true ;;
    -h | --help) usage; exit 0 ;;
    *) usage >&2; exit 2 ;;
esac

port_in_use() {
    (exec 3<>"/dev/tcp/127.0.0.1/$PORT") 2>/dev/null
}

# The HTTP status of GET /api/me, or 000 when nothing answers.
me_status() {
    curl -s -o /dev/null -w '%{http_code}' --max-time 5 "$URL/api/me" || true
}

# Stops the application this script started in the background last time, if it still runs.
# spring-boot:run forks the application; on SIGTERM Maven stops it, and the application stops the
# database container on its way out.
stop_previous_maven_app() {
    [ -f "$PIDFILE" ] || return 0
    local pid
    pid=$(cat "$PIDFILE")
    if kill -0 "$pid" 2>/dev/null; then
        echo "Stopping the application started last time (process $pid)..."
        kill "$pid" 2>/dev/null || true
        local waited=0
        while kill -0 "$pid" 2>/dev/null; do
            [ "$waited" -lt 60 ] || die "process $pid did not stop within 60 s; stop it and try again"
            sleep 1
            waited=$((waited + 1))
        done
    fi
    rm -f "$PIDFILE"
}

# --- Checks -----------------------------------------------------------------------------------

command -v docker >/dev/null 2>&1 || die "docker is not installed; install Docker Desktop and try again"
docker info >/dev/null 2>&1 || die "Docker is not running; start Docker Desktop and try again"
command -v curl >/dev/null 2>&1 || die "curl is not installed"
if ! $docker_mode; then
    command -v mvn >/dev/null 2>&1 ||
        die "mvn is not on the PATH; install JDK 25 and Maven 3.9, or run with --docker"
fi

# --- 1. Remove the database (and the application, if it runs) ---------------------------------

stop_previous_maven_app
echo "Removing the database..."
docker compose --profile app down -v --remove-orphans

# An application that is shutting down can hold the port for a few seconds more.
waited=0
while port_in_use && [ "$waited" -lt 10 ]; do
    sleep 1
    waited=$((waited + 1))
done
if port_in_use; then
    if command -v lsof >/dev/null 2>&1; then
        lsof -nP -iTCP:"$PORT" -sTCP:LISTEN >&2 || true
    fi
    die "port $PORT is taken; stop the program above, or set OPENBENCH_PORT to a free port"
fi

# --- 2. Start the application with the demo data -----------------------------------------------

export OPENBENCH_PORT="$PORT"
mkdir -p target
if $docker_mode; then
    echo "Building and starting the application in Docker (the first build takes a few minutes)..."
    docker compose --profile app up -d --build
else
    echo "Starting the application with Maven; log in $LOG (the first build takes a few minutes)..."
    mvn_args="-Dspring-boot.run.profiles=demo"
    if [ "$PORT" != 8080 ]; then
        mvn_args="$mvn_args -Dspring-boot.run.arguments=--server.port=$PORT"
    fi
    # shellcheck disable=SC2086 # mvn_args is a list of words
    nohup mvn -B $mvn_args spring-boot:run >"$LOG" 2>&1 </dev/null &
    echo $! >"$PIDFILE"
fi

# --- 3. Wait until it answers ------------------------------------------------------------------

printf 'Waiting for %s/api/me to answer 401' "$URL"
waited=0
until [ "$(me_status)" = 401 ]; do
    if $docker_mode; then
        if [ -z "$(docker compose --profile app ps -q --status running app)" ]; then
            echo >&2
            docker compose --profile app logs --tail 40 app >&2 || true
            die "the application container stopped; its log is above"
        fi
    elif ! kill -0 "$(cat "$PIDFILE")" 2>/dev/null; then
        echo >&2
        tail -n 40 "$LOG" >&2 || true
        die "the application stopped; the end of $LOG is above"
    fi
    [ "$waited" -lt 900 ] || die "no answer from $URL after 15 minutes; see the log"
    printf .
    sleep 2
    waited=$((waited + 2))
done
echo " ready."

# --- 4. Day D, exactly as V1003__demo_matched.sql computes it ------------------------------------

day_d=$(docker compose exec -T postgres psql -U openbench -d openbench -Atc "
    WITH today AS (SELECT (now() AT TIME ZONE '$ZONE')::date AS day)
    SELECT to_char(day + 14 + (3 - extract(isodow FROM day + 14)::int + 7) % 7, 'Dy YYYY-MM-DD')
    FROM today")

if [ -n "${COMPOSE_PROJECT_NAME:-}" ]; then
    compose="docker compose -p $COMPOSE_PROJECT_NAME"
else
    compose="docker compose"
fi

cat <<EOF

OpenBench is running at $URL with a fresh demo world.

Day D: $day_d (the first Wednesday at least 14 days after today, $ZONE)

Demo logins (every password is demo):

  Username  Name         Team        Roles besides Member
  alice     Alice Chen   Platform    Manager
  ben       Ben Ortiz    Platform
  bob       Bob Patel    Research    Manager
  rita      Rita Gomez   Research
  oscar     Oscar Reed   Operations  Manager
  carol     Carol Davis  Operations  Administrator
  dave      Dave Kim     Operations  Resource Owner
  erin      Erin Walsh   Operations  Capacity Planner

EOF

if $docker_mode; then
    cat <<EOF
To stop it:     $compose --profile app stop       (keeps the data; 'start' resumes)
To remove it:   $compose --profile app down -v
EOF
else
    cat <<EOF
Log:            $LOG
To stop it:     kill $(cat "$PIDFILE")       (also stops the database container; keeps the data)
EOF
fi
echo "To reset:       run this script again."
