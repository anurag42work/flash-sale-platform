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
# A container WITHOUT a health check (Loki: distroless image, nothing to probe with, step C1) counts as ready when
# it is running; restarting or exited still fails.
wait_healthy() { # [timeout seconds, default 300]
  local timeout=${1:-300} deadline unhealthy entry service container
  log "Waiting until every container is healthy (up to $timeout s)"
  deadline=$(( $(date +%s) + timeout ))
  while :; do
    unhealthy=$(compose ps --all --format '{{.Service}} {{.State}} {{.Health}}' \
      | awk '!($3 == "healthy" || ($3 == "" && $2 == "running")) {
          printf "%s%s(%s)", sep, $1, ($3 == "" ? $2 "/no-healthcheck" : $3); sep = " " }')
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

# Prometheus reads deploy/prometheus/ (prometheus.yml + alert rules, bind-mounted from the checkout) only when it
# starts, and `compose up -d` recreates it only when its image or compose settings change, so a deploy that changes
# only rules left the old ones running (incident 018's rule was loaded by hand). SIGHUP = re-read both without a
# restart (no gap in the data). Decision 014 ("Reload Prometheus on every deploy").
# Checked on Prometheus's own /metrics (wget is in the image, no scrape needed): the reload counts only if it
# succeeded AND happened after our signal. A failed reload keeps the previous rules running, so it fails the deploy
# loudly instead of leaving us believing the new alerts are live.
reload_prometheus() {
  if [ -z "$(compose ps -q prometheus 2>/dev/null)" ]; then
    echo "  no Prometheus in this commit's compose files: nothing to reload"
    return 0
  fi
  log "Reloading Prometheus config and alert rules (SIGHUP, no restart)"
  local sent metrics state i
  sent=$(date +%s)
  # Quiet: compose prints "Killing / Killed" for any signal, which reads like a restart. If the signal didn't
  # arrive, the check below fails anyway.
  compose kill -s HUP prometheus >/dev/null 2>&1
  for i in $(seq 1 15); do
    sleep 2
    metrics=$(compose exec -T prometheus wget -qO- http://localhost:9090/metrics 2>/dev/null || true)
    # ok = the last reload succeeded and is not older than our signal; failed = the last reload failed.
    state=$(printf '%s\n' "$metrics" | awk -v sent="$sent" '
      $1 == "prometheus_config_last_reload_successful" { ok = $2 }
      $1 == "prometheus_config_last_reload_success_timestamp_seconds" { ts = $2 }
      $1 ~ /^prometheus_rule_group_rules[{]/ { rules += $2 }
      END { if (ok == "0") print "failed"; else if (ok == "1" && ts + 0 >= sent) print "ok " rules + 0; else print "waiting" }')
    case $state in
      ok*)
        echo "  reloaded after $(( i * 2 )) s: ${state#ok } rules loaded"
        return 0
        ;;
      # A reload takes well under a second; the first few seconds may still show an EARLIER failed reload.
      failed) if [ "$i" -ge 3 ]; then break; fi ;;
    esac
  done
  compose logs --no-log-prefix --tail=5 prometheus | cut -c1-400 | sed 's/^/    /'
  die "Prometheus did not load the new config (state: $state). The app is deployed; Prometheus keeps running with the PREVIOUS rules. Check: promtool check rules, compose logs prometheus"
}

# Same gap in Grafana: it reads its datasource files (deploy/grafana/provisioning/datasources) only at start, and
# `compose up -d` doesn't recreate it for file changes, so after the C1 deploy the new Loki datasource stayed missing
# until it was reloaded by hand. Grafana's admin API re-reads them without a restart (dashboards don't need this:
# Grafana re-reads their folder by itself). Called on the VM, where port 3000 is published on the loopback.
# Prints the datasource uids; a failed reload fails the deploy like reload_prometheus. Decision 024.
reload_grafana_datasources() { # <env file with GRAFANA_ADMIN_PASSWORD>
  if [ -z "$(compose ps -q grafana 2>/dev/null)" ]; then
    echo "  no Grafana in this commit's compose files: nothing to reload"
    return 0
  fi
  log "Reloading Grafana datasources (admin API, no restart)"
  local password answer uids api=http://127.0.0.1:3000/grafana/api
  password=$(grep -E '^GRAFANA_ADMIN_PASSWORD=' "$1" | tail -n 1 | cut -d= -f2-)
  [ -n "$password" ] || die "GRAFANA_ADMIN_PASSWORD is missing in $1"
  answer=$(curl -sS -m 20 -X POST -u "admin:$password" "$api/admin/provisioning/datasources/reload" 2>&1 || true)
  if [[ "$answer" != *"Datasources config reloaded"* ]]; then
    die "Grafana did not reload its datasources (answer: ${answer:0:300}). The app is deployed; Grafana keeps the PREVIOUS datasources. Check: compose logs grafana"
  fi
  # Top-level "uid" only ("datasourceUid" inside a derived field doesn't match).
  uids=$(curl -sS -m 10 -u "admin:$password" "$api/datasources" | grep -o '"uid":"[^"]*"' | cut -d'"' -f4 | sort | paste -sd, -)
  echo "  reloaded: ${uids//,/, }"
}
