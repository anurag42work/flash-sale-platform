#!/usr/bin/env bash
# Shared by manual-deploy.sh, deploy.sh and scripts/ci/stack.sh (step 3.2). Source it, don't run it.
# The caller defines compose(), usually: compose() { compose_with "$SRC" --env-file "$ENV_FILE" "$@"; }

log() { printf '\n==> %s\n' "$*"; }

# docker compose with the compose files of the commit checked out in <repo root>: the app stack, plus
# observability (Prometheus, Grafana: step 4.1) when that commit has it. Decided on every call, because deploy.sh
# checks out another commit first: a rollback to a commit from before step 4.1 must not ask for a missing file
# (and --remove-orphans then stops Prometheus/Grafana, which that commit didn't have).
compose_with() { # <repo root> <docker compose arguments...>
  local root=$1
  shift
  local files=(-f "$root/deploy/compose.yml")
  if [ -f "$root/deploy/compose.obs.yml" ]; then
    files+=(-f "$root/deploy/compose.obs.yml")
  fi
  docker compose "${files[@]}" "$@"
}
die() { printf '\nERROR: %s\n' "$*" >&2; exit 1; }

# Wait until every container of the project is healthy. On timeout, print why for each unhealthy one
# (restart loop, OOM kill, last log lines) and fail.
wait_healthy() { # [timeout seconds, default 300]
  local timeout=${1:-300} deadline unhealthy entry service container
  log "Waiting until every container is healthy (up to $timeout s)"
  deadline=$(( $(date +%s) + timeout ))
  while :; do
    unhealthy=$(compose ps --all --format '{{.Service}} {{.Health}}' \
      | awk '$2 != "healthy" { printf "%s%s(%s)", sep, $1, ($2 == "" ? "no health" : $2); sep = " " }')
    [ -z "$unhealthy" ] && break
    if [ "$(date +%s)" -ge "$deadline" ]; then
      compose ps --all
      for entry in $unhealthy; do
        service=${entry%%(*}
        container=$(compose ps --all -q "$service")
        log "$service: $(docker inspect "$container" \
          --format 'restarts={{.RestartCount}} last exit code={{.State.ExitCode}} OOM-killed={{.State.OOMKilled}}')"
        echo "  (restarts > 0 = it crashes and Docker restarts it; OOM-killed=true or exit 137 = mem_limit too small)"
        echo "  last log lines (stack-trace lines left out, each cut to 400 characters):"
        # JSON logs (step 4.2) keep a stack trace inside one line; text logs (before 4.2, rollback) have "at ..." lines.
        compose logs --no-log-prefix --tail=200 "$service" | grep -v '^[[:space:]]*at ' | tail -25 | cut -c1-400 \
          | sed 's/^/    /'
      done
      die "not healthy after $timeout s: $unhealthy"
    fi
    echo "  waiting for: $unhealthy"
    sleep 5
  done
  echo "  all healthy"
}
