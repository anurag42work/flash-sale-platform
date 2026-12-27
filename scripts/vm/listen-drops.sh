#!/usr/bin/env bash
# Did a service's listen queue overflow? (incident 010, docs/incidents/010-hot-stock-key.md). Run on the VM as ubuntu,
# once BEFORE and once AFTER a load test, and compare:
#
#   bash /opt/flashsale/src/scripts/vm/listen-drops.sh
#
# Before this script is merged: copy it out of the branch (not into /opt/flashsale/src) and point ROOT at the checkout:
#   ROOT=/opt/flashsale/src bash /opt/flashsale/listen-drops-test.sh
#
# Read-only. Prints the kernel's TCP counters from /proc/net/netstat inside each Java service's container (every
# container has its own network namespace, so the counters are per service). They count from the container's start,
# so only the difference before -> after a run means anything; a restart sets them back to 0.
#   ListenOverflows : a connection was ready but the accept queue (Tomcat: server.tomcat.accept-count, default 100)
#                     was full. Linux then drops the client's last handshake packet: the client thinks it is
#                     connected and sends its request, which waits until a retry gets in (about 1 s, then 2 s, ...)
#   ListenDrops     : all connections dropped at a listening socket (includes the overflows)
#   TCPReqQFullDrop : SYNs dropped because the half-open queue was full
#   TCPBacklogDrop  : packets dropped because a socket was busy
set -euo pipefail

ROOT=${ROOT:-$(cd "$(dirname "$0")/../.." && pwd)}
ENV_FILE=${ENV_FILE:-/opt/flashsale/.env}
SERVICES=${SERVICES:-gateway-service auth-service catalog-service order-service payment-service}

# shellcheck source=scripts/vm/lib.sh
. "$ROOT/scripts/vm/lib.sh"
compose() { compose_with "$ROOT" --env-file "$ENV_FILE" "$@"; }

printf '%s UTC\n' "$(date -u +%FT%TZ)"
printf '%-16s %16s %12s %16s %15s   %s\n' service ListenOverflows ListenDrops TCPReqQFullDrop TCPBacklogDrop \
  'counting since (container start, UTC)'
for s in $SERVICES; do
  up=$(docker inspect -f '{{.State.StartedAt}}' "$(compose ps -q "$s")" | cut -c1-19)
  compose exec -T "$s" cat /proc/net/netstat | awk -v s="$s" -v up="$up" '
    /^TcpExt:/ { if (!seen) { split($0, name); seen = 1; next }
                 for (i = 2; i <= NF; i++) v[name[i]] = $i }
    END { printf "%-16s %16s %12s %16s %15s   %s\n", s, v["ListenOverflows"], v["ListenDrops"],
          v["TCPReqQFullDrop"], v["TCPBacklogDrop"], up }'
done
