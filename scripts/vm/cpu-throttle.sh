#!/usr/bin/env bash
# Was a container held back by its CPU cap? (incident 010, docs/incidents/010-hot-stock-key.md). Run on the VM as
# ubuntu, once BEFORE and once AFTER a load test, and compare:
#
#   bash /opt/flashsale/src/scripts/vm/cpu-throttle.sh
#
# Before this script is merged: copy it out of the branch (not into /opt/flashsale/src) and point ROOT at the checkout:
#   ROOT=/opt/flashsale/src bash /opt/flashsale/cpu-throttle-test.sh
#
# Read-only. Prints the kernel's CPU counters of each container's cgroup (read from inside the container, which sees
# its own cgroup as /sys/fs/cgroup). compose.yml caps each service with `cpus:` (1.5 for the Java services): the kernel
# gives a container that much CPU time per 100 ms period, and when it has used it up, ALL its threads wait for the next
# period ("throttled"). A burst of requests can hit the cap many periods in a row even though the 15 s CPU average in
# Prometheus looks low. The counters count from the container's start; only the difference before -> after a run counts.
#   cpu s          : CPU time used (seconds)
#   periods        : 100 ms periods in which the container wanted CPU
#   throttled      : periods in which it hit its cap
#   throttled s    : total time its threads were held back (summed over the periods, so it can exceed wall time)
set -euo pipefail

ROOT=${ROOT:-$(cd "$(dirname "$0")/../.." && pwd)}
ENV_FILE=${ENV_FILE:-/opt/flashsale/.env}
SERVICES=${SERVICES:-gateway-service auth-service catalog-service order-service payment-service postgres kafka redis}

# shellcheck source=scripts/vm/lib.sh
. "$ROOT/scripts/vm/lib.sh"
compose() { compose_with "$ROOT" --env-file "$ENV_FILE" "$@"; }

printf '%s UTC\n' "$(date -u +%FT%TZ)"
printf '%-16s %10s %10s %10s %12s   %s\n' service 'cpu s' periods throttled 'throttled s' 'counting since (UTC)'
for s in $SERVICES; do
  since=$(docker inspect -f '{{.State.StartedAt}}' "$(compose ps -q "$s")" | cut -c1-19)
  # cgroup v2: one cpu.stat in microseconds. cgroup v1: cpuacct.usage (ns) + cpu/cpu.stat with throttled_time (ns).
  stat=$(compose exec -T "$s" sh -c 'if [ -f /sys/fs/cgroup/cpu.stat ]; then cat /sys/fs/cgroup/cpu.stat;
    else f=/sys/fs/cgroup/cpu/cpu.stat; grep -v "^throttled_time" "$f";
      echo "usage_usec $(( $(cat /sys/fs/cgroup/cpuacct/cpuacct.usage) / 1000 ))";
      echo "throttled_usec $(( $(sed -n "s/^throttled_time //p" "$f") / 1000 ))"; fi')
  printf '%s\n' "$stat" | awk -v s="$s" -v since="$since" '
    { v[$1] = $2 }
    END { printf "%-16s %10.1f %10d %10d %12.1f   %s\n", s, v["usage_usec"] / 1e6, v["nr_periods"],
                 v["nr_throttled"], v["throttled_usec"] / 1e6, since }'
done
