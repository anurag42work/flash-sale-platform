#!/usr/bin/env bash
# Deploys the whole platform on the Oracle VM by hand, building the images ON the VM (step 2.8). Since step 3.2
# GitHub Actions deploys registry images with deploy.sh; this script stays as the fallback (and creates the
# first-time secrets).
# Run as the ubuntu user (no sudo), after scripts/vm/bootstrap.sh:
#
#   bash /opt/flashsale/src/scripts/vm/manual-deploy.sh          # pull, build all images, start, wait
#   bash /opt/flashsale/src/scripts/vm/manual-deploy.sh --no-pull # deploy the code that is already there
#
# First run only: creates /opt/flashsale/.env with random passwords and /opt/flashsale/keys with the JWT key
# pair (both readable by you only, never in git). Later runs keep them as they are.
set -euo pipefail

APP_DIR=/opt/flashsale
SRC=$APP_DIR/src
ENV_FILE=$APP_DIR/.env
KEYS_DIR=$APP_DIR/keys

# Built one after the other (2 cores, and every build runs Maven): parallel builds would just fight for CPU/RAM.
SERVICES=(auth-service catalog-service order-service payment-service gateway-service)

# Local builds are always flashsale/<service>:local, even when .env holds the registry values of the last CI deploy
# (deploy.sh). Shell variables win over --env-file values in compose.
export IMAGE_PREFIX=flashsale IMAGE_TAG=local

# shellcheck source=scripts/vm/lib.sh
. "$(dirname "$0")/lib.sh"
compose() { compose_with "$SRC" --env-file "$ENV_FILE" "$@"; }

[ "$(id -u)" -ne 0 ] || die "run as ubuntu, not with sudo (docker works without sudo after bootstrap.sh docker)"
[ -d "$SRC/.git" ] || die "$SRC is missing: run 'sudo bash bootstrap.sh app' first"
docker info >/dev/null 2>&1 || die "docker is not usable: did you log out and in again after 'bootstrap.sh docker'?"

if [ "${1:-}" != "--no-pull" ]; then
  log "Updating the code (fast-forward only)"
  # deploy.sh leaves the clone on a detached commit: go back to main first.
  git -C "$SRC" switch --quiet main
  git -C "$SRC" pull --ff-only
fi
log "Deploying commit $(git -C "$SRC" log -1 --format='%h %s')"

# --- secrets: only ADD what is missing, never change an existing value -----------------------------------------
# Postgres creates the per-service roles with these passwords on its FIRST start only. Changing a password later
# in .env would lock the service out of its database.
log "Checking $ENV_FILE"
[ -f "$ENV_FILE" ] || install -m 600 /dev/null "$ENV_FILE"
chmod 600 "$ENV_FILE"
add_if_missing() { # <name> <value>
  if ! grep -q "^$1=" "$ENV_FILE"; then
    echo "$1=$2" >> "$ENV_FILE"
    echo "  added $1"
  fi
}
# GRAFANA_ADMIN_PASSWORD: Grafana's admin login (step 4.1). Read it with: grep GRAFANA_ADMIN_PASSWORD .env
for name in POSTGRES_PASSWORD AUTH_DB_PASSWORD CATALOG_DB_PASSWORD ORDER_DB_PASSWORD PAYMENT_DB_PASSWORD \
    GRAFANA_ADMIN_PASSWORD; do
  add_if_missing "$name" "$(openssl rand -hex 24)" # 48 hex chars: no quoting problems in .env or JDBC
done
# auth-service runs with your uid/gid so it can read the private key below (chmod 600).
add_if_missing APP_UID "$(id -u)"
add_if_missing APP_GID "$(id -g)"
add_if_missing KEYS_DIR "$KEYS_DIR"

log "Checking the JWT signing keys in $KEYS_DIR"
mkdir -p "$KEYS_DIR"
chmod 700 "$KEYS_DIR"
if [ -f "$KEYS_DIR/jwt-private.pem" ]; then
  echo "  key pair exists (kept: replacing it would log every user out)"
else
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$KEYS_DIR/jwt-private.pem" 2>/dev/null
  openssl pkey -in "$KEYS_DIR/jwt-private.pem" -pubout -out "$KEYS_DIR/jwt-public.pem"
  chmod 600 "$KEYS_DIR/jwt-private.pem"
  chmod 644 "$KEYS_DIR/jwt-public.pem"
  echo "  created a new RS256 key pair"
fi

compose config --quiet || die "the compose files in $SRC/deploy or $ENV_FILE are invalid (see the message above; a missing GRAFANA_ADMIN_PASSWORD shows up here)"

# --- build -------------------------------------------------------------------------------------------------------
total_start=$(date +%s)
for service in "${SERVICES[@]}"; do
  log "Building $service"
  start=$(date +%s)
  compose build "$service"
  echo "  $service built in $(( $(date +%s) - start )) s"
done
echo "  all images built in $(( $(date +%s) - total_start )) s"

# --- start -------------------------------------------------------------------------------------------------------
log "Starting (containers whose image or config changed are recreated, the others keep running)"
compose up -d --remove-orphans

wait_healthy 600
reload_prometheus
reload_grafana_datasources "$ENV_FILE"

log "Removing dangling images from earlier builds (keeps the disk from filling up)"
docker image prune -f >/dev/null

# Healthy is not yet fast (C2b), as in deploy.sh.
bash "$SRC/scripts/vm/warm-up.sh" || die "warm-up failed (see above). The new version IS running: check compose logs"

log "Status"
compose ps --format 'table {{.Name}}\t{{.Status}}'
echo
# One argument per container id, so word splitting is wanted here.
# shellcheck disable=SC2046
docker stats --no-stream --format 'table {{.Name}}\t{{.MemUsage}}\t{{.CPUPerc}}' \
  $(compose ps -q)
echo
echo "Gateway: http://127.0.0.1:8080 on the VM. From the laptop: ssh -L 8080:localhost:8080 ... (docs/deploy/oracle-vm.md)"
echo "End-to-end check: bash $SRC/scripts/vm/e2e-flow.sh"
