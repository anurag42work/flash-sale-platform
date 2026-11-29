#!/usr/bin/env bash
# Redeploys an earlier commit's images (step 3.2). Run on the VM as ubuntu:
#
#   bash /opt/flashsale/src/scripts/vm/rollback.sh            # back to the deploy before the current one
#   bash /opt/flashsale/src/scripts/vm/rollback.sh <sha>      # a given commit (short sha is fine)
#
# It's deploy.sh with an older sha: the images of the previous deploy are still on the VM, so that one doesn't
# even need GHCR. Careful with DB changes: Flyway migrations only go forward. Old code must still work with the
# new schema (add columns, don't rename or drop them in the same release).
set -euo pipefail

SRC=/opt/flashsale/src
ENV_FILE=/opt/flashsale/.env

sha=${1:-}
if [ -z "$sha" ]; then
  sha=$(grep -E '^PREVIOUS_IMAGE_TAG=' "$ENV_FILE" | tail -n 1 | cut -d= -f2- || true)
  [ -n "$sha" ] || { echo "ERROR: no PREVIOUS_IMAGE_TAG in $ENV_FILE: give a sha (git -C $SRC log --oneline)" >&2; exit 1; }
fi
git -C "$SRC" fetch --quiet origin
full=$(git -C "$SRC" rev-parse --verify --quiet "$sha^{commit}") || { echo "ERROR: unknown commit '$sha'" >&2; exit 1; }

echo "==> Rolling back to $(git -C "$SRC" log -1 --format='%h %s' "$full")"
# Run deploy.sh from a copy: it checks out the target commit, which replaces the files in $SRC.
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cp "$SRC/scripts/vm/deploy.sh" "$SRC/scripts/vm/lib.sh" "$tmp/"
bash "$tmp/deploy.sh" "$full"
