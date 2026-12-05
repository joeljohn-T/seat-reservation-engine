#!/usr/bin/env bash
# Runs every load-test scenario against every strategy and saves the evidence for BENCHMARKS.md.
#
#   load-tests/run-benchmarks.sh                         # everything, 3 rounds (about 2 hours)
#   load-tests/run-benchmarks.sh redis optimistic        # only these strategies
#   SCENARIOS="thundering_herd" REPEATS=1 load-tests/run-benchmarks.sh naive
#
# The whole matrix is repeated REPEATS times (default 3) as rounds: round 1 runs every strategy
# and scenario, then round 2, and so on. Burst scenarios vary a lot between runs, so one run per
# cell proves little; interleaving the rounds means slow drift (e.g. a laptop warming up and
# throttling) affects every strategy alike instead of whichever ran last.
#
# For each (round, strategy, scenario):
#   1. `docker compose down -v`, then start postgres, redis and the app with that strategy
#      (and the naive profile for naive) and the hold TTL the scenario needs. Every run starts
#      from an empty database, so runs can't affect each other.
#   2. Run warmup.js (not reported), then the scenario with k6 in Docker.
#   3. Run the invariant checker and load-tests/sql/after_run.sql, and save a snapshot of the
#      app's metrics.
# Everything goes to load-tests/results/<strategy>/<scenario>.r<round>.*; make_tables.py turns it
# into tables (medians across rounds, plus ranges and worst cases).
# Prometheus and Grafana are not started, so they don't take CPU away from the measured stack.
set -euo pipefail

cd "$(dirname "$0")/.."
# Git Bash on Windows rewrites arguments that look like paths (/scripts/x.js -> C:/Program Files/Git/...).
export MSYS_NO_PATHCONV=1

STRATEGIES=("$@")
if [ ${#STRATEGIES[@]} -eq 0 ]; then
  STRATEGIES=(naive pessimistic optimistic redis)
fi
read -r -a SCENARIO_LIST <<< "${SCENARIOS:-thundering_herd idempotency_storm expiry_churn steady_mixed}"
REPEATS=${REPEATS:-3}
RESULTS=load-tests/results
APP_URL="http://localhost:${APP_PORT:-8080}"

log() { echo "[$(date +%H:%M:%S)] $*"; }

# The hold TTL each scenario needs: expiry_churn and steady_mixed want abandoned holds back quickly.
ttl_for() {
  case "$1" in
    expiry_churn) echo 10s ;;
    steady_mixed) echo 15s ;;
    *) echo 10m ;;
  esac
}

# psql inside the postgres container; the naive strategy lives in the "naive" schema.
psql_for() {
  local strategy=$1; shift
  local options=""
  [ "$strategy" = naive ] && options="-c search_path=naive"
  docker compose exec -T -e PGOPTIONS="$options" postgres psql -U seats -d seats -v ON_ERROR_STOP=1 "$@"
}

start_stack() {
  local strategy=$1 ttl=$2 profile=""
  [ "$strategy" = naive ] && profile=naive
  docker compose down -v --remove-orphans >/dev/null 2>&1
  RESERVATION_STRATEGY=$strategy SPRING_PROFILES_ACTIVE=$profile RESERVATION_HOLD_TTL=$ttl \
    docker compose up -d app >/dev/null 2>&1
  for _ in $(seq 1 90); do
    if curl -fs "$APP_URL/actuator/health" >/dev/null 2>&1; then
      return 0
    fi
    sleep 2
  done
  echo "app did not become healthy" >&2
  docker compose logs app | tail -50 >&2
  exit 1
}

k6_run() {
  local strategy=$1 round=$2; shift 2
  # --no-deps: don't let compose recreate the app (with default settings) before k6 starts.
  docker compose --profile loadtest run --rm --no-deps -e STRATEGY="$strategy" -e RUN="$round" k6 run --quiet "$@"
}

# Polls the age of the oldest ACTIVE hold that is already past its expiry, once a second. If
# the sweeper keeps up, this stays below the sweep interval (5s) plus one sweep's run time.
poll_sweeper_lag() {
  local strategy=$1 out=$2
  : > "$out"
  while true; do
    psql_for "$strategy" -At -c \
      "SELECT round(coalesce(extract(epoch FROM max(now() - expires_at)), 0)::numeric, 2) FROM hold WHERE status = 'ACTIVE' AND expires_at < now()" \
      >> "$out" 2>/dev/null || true
    sleep 1
  done
}

record_machine() {
  local out=$RESULTS/machine.txt
  {
    echo "date: $(date -u +%Y-%m-%dT%H:%M:%SZ)"
    echo "git commit: $(git rev-parse --short HEAD)$(git diff --quiet HEAD -- src || echo ' (+ uncommitted src changes)')"
    echo "cpu: $(powershell.exe -NoProfile -Command '(Get-CimInstance Win32_Processor).Name' 2>/dev/null | tr -d '\r' || echo unknown)"
    echo "cpu cores/threads: $(powershell.exe -NoProfile -Command '$p=Get-CimInstance Win32_Processor; "$($p.NumberOfCores)/$($p.NumberOfLogicalProcessors)"' 2>/dev/null | tr -d '\r' || echo unknown)"
    echo "ram (GB): $(powershell.exe -NoProfile -Command '[math]::Round((Get-CimInstance Win32_ComputerSystem).TotalPhysicalMemory/1GB,1)' 2>/dev/null | tr -d '\r' || echo unknown)"
    echo "os: $(powershell.exe -NoProfile -Command '(Get-CimInstance Win32_OperatingSystem).Caption + " " + (Get-CimInstance Win32_OperatingSystem).Version' 2>/dev/null | tr -d '\r' || uname -a)"
    echo "docker: $(docker version --format '{{.Server.Version}}') ($(docker info --format '{{.OperatingSystem}}, kernel {{.KernelVersion}}'))"
    echo "docker resources: $(docker info --format '{{.NCPU}} CPUs, {{.MemTotal}} bytes memory')"
    echo "k6: $(docker compose --profile loadtest run --rm --no-deps k6 version 2>/dev/null | tr -d '\r')"
  } > "$out"
  log "machine info -> $out"
}

mkdir -p "$RESULTS"
log "building the app image"
docker compose build app >/dev/null
record_machine

for round in $(seq 1 "$REPEATS"); do
  for strategy in "${STRATEGIES[@]}"; do
    out_dir=$RESULTS/$strategy
    mkdir -p "$out_dir"
    for scenario in "${SCENARIO_LIST[@]}"; do
      ttl=$(ttl_for "$scenario")
      run=$scenario.r$round
      log "round $round / $strategy / $scenario: starting a clean stack (hold TTL $ttl)"
      start_stack "$strategy" "$ttl"

      log "round $round / $strategy / $scenario: warm-up"
      k6_run "$strategy" "$round" /scripts/warmup.js >/dev/null 2>&1

      lag_pid=""
      if [ "$scenario" = expiry_churn ]; then
        poll_sweeper_lag "$strategy" "$out_dir/$run.lag.txt" &
        lag_pid=$!
      fi

      log "round $round / $strategy / $scenario: running"
      # A failed k6 threshold (e.g. a steady_mixed step over 200 ms) exits non-zero; that is a
      # result, not a reason to stop the whole matrix.
      k6_status=0
      k6_run "$strategy" "$round" "/scripts/$scenario.js" > "$out_dir/$run.k6.txt" 2>&1 || k6_status=$?
      echo "k6 exit code: $k6_status" >> "$out_dir/$run.k6.txt"

      if [ -n "$lag_pid" ]; then
        kill "$lag_pid" 2>/dev/null || true
        wait "$lag_pid" 2>/dev/null || true
      fi

      psql_for "$strategy" < scripts/check_invariants.sql > "$out_dir/$run.invariants.txt"
      psql_for "$strategy" -At < load-tests/sql/after_run.sql > "$out_dir/$run.db.json"
      curl -fs "$APP_URL/actuator/prometheus" \
        | grep -E '^(holds_|bookings_|hold_latency_seconds_(sum|count)|seatmap_cache|hikaricp_connections_(max|timeout_total|acquire_seconds_(sum|count|max)|usage_seconds_(sum|count|max)))' \
        > "$out_dir/$run.metrics.txt" || true
      # ERROR and WARN log lines grouped by level, logger, message and exception (ids replaced),
      # so e.g. "No database connection available" (pool exhausted, 503) can be told apart from a bug.
      docker compose logs app --no-log-prefix 2>/dev/null | python load-tests/log_summary.py \
        > "$out_dir/$run.logs.txt" || true
      log "round $round / $strategy / $scenario: done (k6 exit $k6_status); db: $(cat "$out_dir/$run.db.json")"
    done
  done
done

docker compose down -v --remove-orphans >/dev/null 2>&1
log "all runs finished; build the tables with: python load-tests/make_tables.py"
