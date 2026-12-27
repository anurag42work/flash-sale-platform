#!/usr/bin/env bash
# Which container uses the VM's CPU, second by second? (incident 010, docs/incidents/010-hot-stock-key.md)
# Run on the VM as ubuntu while a load test runs (start it when k6 prints "sale starts in ..."):
#
#   DURATION=120 bash /opt/flashsale/src/scripts/vm/cpu-watch.sh
#
# Before this script is merged: copy it out of the branch (not into /opt/flashsale/src) and run the copy.
#
# Read-only and light: once a second it reads /proc/stat (the whole VM) and each running container's cgroup counter
# (/sys/fs/cgroup/system.slice/docker-<id>.scope/cpu.stat, usage_usec) from the host; no docker exec, no extra tool.
# Covers every container, the observability stack included. Nginx runs on the host, so it is only in the VM total.
# For each second in which the VM was at least THRESHOLD % busy it prints the busy and steal share and the 5
# containers that used the most CPU, in cores (2.00 = both cores of this VM). At the end: CPU seconds per container
# over those busy seconds, which is what to compare.
# Why not Prometheus: it scrapes every 15 s, and a flash sale lasts about 5 s. Why not docker stats: about 2 s per
# sample, and it does not say what the whole VM was doing.
set -euo pipefail

DURATION=${DURATION:-120}
THRESHOLD=${THRESHOLD:-50}
CG=${CG:-/sys/fs/cgroup/system.slice}

ids=()
names=()
while read -r id name; do
  f="$CG/docker-$id.scope/cpu.stat"
  if [[ ! -r $f ]]; then
    printf 'ERROR: %s not readable (expected cgroup v2 with the systemd driver; set CG=...)\n' "$f" >&2
    exit 1
  fi
  name=${name#flashsale-}
  ids+=("$id")
  names+=("${name%-1}")
done < <(docker ps --no-trunc --format '{{.ID}} {{.Names}}')

# One line: <epoch ns> <hh:mm:ss UTC> <usage_usec per container...> <the "cpu" line of /proc/stat>
sample() {
  local id k v line
  printf '%s' "$(date -u '+%s%N %T')"
  for id in "${ids[@]}"; do
    v=0
    if [[ -r $CG/docker-$id.scope/cpu.stat ]]; then
      while read -r k v; do [[ $k == usage_usec ]] && break; done < "$CG/docker-$id.scope/cpu.stat"
    fi
    printf ' %s' "${v:-0}"
  done
  read -r line < /proc/stat
  printf ' %s\n' "$line"
}

printf 'Sampling CPU every 1 s for %s s from %s UTC (%s containers); seconds with the VM >= %s %% busy:\n\n' \
  "$DURATION" "$(date -u +%T)" "${#ids[@]}" "$THRESHOLD"

end=$((SECONDS + DURATION))
{
  sample
  while (( SECONDS < end )); do
    sleep 1
    sample
  done
} | awk -v names="${names[*]}" -v thr="$THRESHOLD" -v cpus="$(nproc)" '
  BEGIN { n = split(names, name, " ") }
  {
    t = $1 / 1e9
    c = n + 3                                      # field "cpu"; then user nice system idle iowait irq softirq steal
    tot = 0
    for (i = c + 1; i <= c + 8; i++) tot += $i
    idle = $(c + 4) + $(c + 5)
    steal = $(c + 8)
    if (NR > 1 && tot > ptot && t > pt) {
      dt = t - pt
      busy = 100 * (1 - (idle - pidle) / (tot - ptot))
      if (busy >= thr) {
        busysec += dt
        for (j = 1; j <= n; j++) { d[j] = ($(j + 2) - p[j]) / 1e6 / dt; sum[j] += d[j] * dt; used[j] = 0 }
        top = ""
        for (k = 1; k <= 5 && k <= n; k++) {
          best = 0
          for (j = 1; j <= n; j++) if (!used[j] && (best == 0 || d[j] > d[best])) best = j
          used[best] = 1
          top = top sprintf("  %s %.2f", name[best], d[best])
        }
        printf "  %s busy %3.0f %%  steal %2.0f %% |%s\n", $2, busy, 100 * (steal - psteal) / (tot - ptot), top
      }
    }
    pt = t; ptot = tot; pidle = idle; psteal = steal
    for (j = 1; j <= n; j++) p[j] = $(j + 2)
  }
  END {
    if (busysec == 0) { printf "\n  no second with the VM >= %s %% busy\n", thr; exit }
    printf "\n  CPU seconds per container over the %.0f busy seconds (VM capacity: %.0f CPU s):\n", busysec, cpus * busysec
    for (j = 1; j <= n; j++) used[j] = 0
    for (k = 1; k <= n; k++) {
      best = 0
      for (j = 1; j <= n; j++) if (!used[j] && (best == 0 || sum[j] > sum[best])) best = j
      used[best] = 1
      printf "    %-18s %6.1f\n", name[best], sum[best]
    }
  }'
