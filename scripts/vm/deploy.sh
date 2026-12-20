#!/usr/bin/env bash
# Deploys one commit's images from GHCR on the Oracle VM (step 3.2). GitHub Actions runs it after the tests passed
# and the images were pushed; you can run it by hand too (as ubuntu, no sudo):
#
#   bash /opt/flashsale/src/scripts/vm/deploy.sh <full 40-character git sha>
#
# With the CI key's forced command (authorized_keys: restrict,command="bash /opt/flashsale/src/scripts/vm/deploy.sh")
# sshd runs this script whatever the client asked for, and the client's text arrives in SSH_ORIGINAL_COMMAND.
# It must be exactly one sha: nothing else is ever executed (decision 012, section 6).
#
# Steps: check the sha -> check out that commit (compose file + configs match the images) -> IMAGE_TAG=<sha> in .env
# (the old one is kept as PREVIOUS_IMAGE_TAG for rollback.sh) -> pull -> up -> wait healthy -> reload Prometheus
# (config + alert rules of this commit) and Grafana's datasources -> remove older images -> warm up the services.
# Secrets are NOT created here: run manual-deploy.sh once on a new VM.
set -euo pipefail

APP_DIR=/opt/flashsale
SRC=$APP_DIR/src
ENV_FILE=$APP_DIR/.env

DEFAULT_IMAGE_PREFIX=ghcr.io/anurag42work/flashsale

# shellcheck source=scripts/vm/lib.sh
. "$(dirname "$0")/lib.sh"
compose() { compose_with "$SRC" --env-file "$ENV_FILE" "$@"; }

env_value() { grep -E "^$1=" "$ENV_FILE" | tail -n 1 | cut -d= -f2- || true; }
set_env() { # <name> <value>: replace the line, or add it
  if grep -qE "^$1=" "$ENV_FILE"; then sed -i "s|^$1=.*|$1=$2|" "$ENV_FILE"; else echo "$1=$2" >> "$ENV_FILE"; fi
  chmod 600 "$ENV_FILE"
}

# Everything is inside main(), and main is called and the script exited on ONE line at the end: bash has then read
# all of it before `git checkout` replaces this very file on disk.
main() {
  local sha=${1:-${SSH_ORIGINAL_COMMAND:-}}
  [[ "$sha" =~ ^[0-9a-f]{40}$ ]] || die "usage: deploy.sh <full 40-character git sha> (got: '${sha:0:60}')"
  [ "$(id -u)" -ne 0 ] || die "run as ubuntu, not with sudo"
  [ -f "$ENV_FILE" ] || die "$ENV_FILE is missing: run manual-deploy.sh once on a new VM (it creates the secrets)"

  log "Checking out $sha"
  git -C "$SRC" fetch --quiet origin
  git -C "$SRC" cat-file -e "$sha^{commit}" 2>/dev/null || die "commit $sha is not on GitHub (origin)"
  git -C "$SRC" checkout --quiet --detach "$sha"
  git -C "$SRC" log -1 --format='  %h %s (%an, %cr)'

  local current prefix previous
  current=$(env_value IMAGE_TAG)
  prefix=$(env_value IMAGE_PREFIX)
  prefix=${prefix:-$DEFAULT_IMAGE_PREFIX}
  if [[ "$current" =~ ^[0-9a-f]{40}$ ]] && [ "$current" != "$sha" ]; then set_env PREVIOUS_IMAGE_TAG "$current"; fi
  set_env IMAGE_PREFIX "$prefix"
  set_env IMAGE_TAG "$sha"
  previous=$(env_value PREVIOUS_IMAGE_TAG)
  compose config --quiet || die "the compose files in $SRC/deploy or $ENV_FILE are invalid (see the message above; a missing GRAFANA_ADMIN_PASSWORD shows up here)"

  log "Pulling $prefix/<service>:$sha"
  compose pull --quiet

  log "Starting (containers whose image or config changed are recreated, the others keep running)"
  compose up -d --no-build --remove-orphans

  if ! (wait_healthy 600); then
    echo
    echo "Deploy of $sha FAILED. The containers are left as they are, to look at (compose ps / logs)."
    if [ -n "$previous" ]; then
      echo "Roll back: bash $SRC/scripts/vm/rollback.sh   (redeploys $previous)"
    else
      echo "No earlier registry deploy to roll back to: bash $SRC/scripts/vm/manual-deploy.sh"
    fi
    exit 1
  fi

  # The app is up; now make Prometheus read this commit's config and alert rules (it doesn't on its own).
  reload_prometheus
  reload_grafana_datasources "$ENV_FILE"

  log "Removing older images (keeping $sha and the previous deploy for a fast rollback)"
  docker image ls --filter "reference=$prefix/*" --format '{{.Repository}}:{{.Tag}}' \
    | grep -v -e ":$sha\$" ${previous:+-e ":$previous\$"} \
    | xargs -r docker image rm >/dev/null 2>&1 || true
  docker image prune -f >/dev/null

  # Healthy is not yet fast: a flash sale on cold services failed (C2b). Users can already reach the new version
  # during the warm-up. A rollback to a commit from before C2b has no such script.
  if [ -f "$SRC/scripts/vm/warm-up.sh" ]; then
    bash "$SRC/scripts/vm/warm-up.sh" \
      || die "warm-up failed (see above). $sha IS deployed and running, but not proven fast. Check compose logs, then run warm-up.sh again or rollback.sh"
  fi

  log "Deployed $sha"
  compose ps --format 'table {{.Name}}\t{{.Status}}'
}

main "$@"; exit $?
