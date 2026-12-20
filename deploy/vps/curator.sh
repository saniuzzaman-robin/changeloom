#!/usr/bin/env bash
# Runs a prod curator job on the VPS:
#   curator.sh [nightly|breaking]   (default: nightly)
# changeloom-curator.service runs nightly; changeloom-curator-breaking.service runs breaking every 4h.
# Starts curator-db, runs the image tag recorded in curator-tag by curator-deploy.sh, and stops curator-db
# again, also when the job fails or is stopped. Exits with the job's code.
# See deploy/README.md, section VPS.
set -euo pipefail

mode="${1:-nightly}"
case "$mode" in
	nightly|breaking) ;;
	*) echo "usage: $0 [nightly|breaking]" >&2; exit 2 ;;
esac

APP_DIR="${APP_DIR:-/srv/changeloom}"
IMAGE_REPO="${IMAGE_REPO:-ghcr.io/saniuzzaman-robin/changeloom-curator}"
# Seconds compose waits for curator-db's healthcheck to pass.
DB_READY_TIMEOUT="${DB_READY_TIMEOUT:-60}"
JOB_CONTAINER=changeloom-curator-job

# journald timestamps each line.
log() { echo "==> $*"; }
die() {
	echo "curator: $*" >&2
	exit 1
}

cd "$APP_DIR"
for f in curator.compose.yaml curator.env curator-db.env curator-tag; do
	[[ -r $f ]] || die "missing $APP_DIR/$f (see deploy/README.md, section VPS)"
done
for f in curator.env curator-db.env; do
	[[ $(stat -c %a "$f") == 600 ]] || die "$APP_DIR/$f must be mode 600: chmod 600 $APP_DIR/$f"
done

tag="$(<curator-tag)"
[[ $tag =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]] || die "invalid image tag in $APP_DIR/curator-tag: $tag"

# One job at a time. A breaking pulse skips cleanly when the nightly job is still running.
exec 9>"$APP_DIR/.curator.lock"
if ! flock -n 9; then
	if [[ $mode == breaking ]]; then
		log "Another curator job is running; skipping breaking pulse"
		exit 0
	fi
	die "another curator job is running"
fi

[[ $(docker inspect -f '{{.State.Health.Status}}' changeloom-db 2>/dev/null) == healthy ]] ||
	die "the prod database container changeloom-db is not healthy; see: docker logs changeloom-db"

CURATOR_IMAGE="$IMAGE_REPO:$tag"
export CURATOR_IMAGE
compose() { docker compose -f "$APP_DIR/curator.compose.yaml" "$@"; }

cleanup() {
	if [[ -n $(docker ps -q --filter "name=^${JOB_CONTAINER}\$") ]]; then
		log "Stopping $JOB_CONTAINER"
		docker stop "$JOB_CONTAINER" >/dev/null || echo "curator: could not stop $JOB_CONTAINER" >&2
	fi
	compose stop curator-db >/dev/null || echo "curator: could not stop curator-db" >&2
}
trap cleanup EXIT

started=$SECONDS
log "Start $CURATOR_IMAGE ($mode)"
compose up -d --wait --wait-timeout "$DB_READY_TIMEOUT" curator-db ||
	die "curator-db did not become healthy; see: docker compose -f $APP_DIR/curator.compose.yaml logs curator-db"

status=0
compose run --rm -T --name "$JOB_CONTAINER" curator /app/job.sh "$mode" || status=$?
log "End $CURATOR_IMAGE ($mode): exit $status after $(((SECONDS - started) / 60))m"
exit "$status"
