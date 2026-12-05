#!/usr/bin/env bash
# Deploys one changeloom api image on the VPS. Runs on the server as the deploy user, from /srv/changeloom
# next to compose.yaml and changeloom.caddy; the CI deploy job calls it over SSH.
# Usage: deploy.sh <tag>   (the image tag, normally the commit SHA)
# Steps: install the Caddy site file if it changed, pull the image, start the Postgres container (db), run goose
# migrations on the changeloom-db network with MIGRATE_DATABASE_URL from migrate.env, start the api and wait
# until its healthcheck and /ready pass. If the api does not
# become healthy it restarts the previous tag (from current-tag). Migrations are not rolled back, so they must
# stay compatible with the previous release.
# See deploy/README.md, section VPS.
set -euo pipefail

APP_DIR="${APP_DIR:-/srv/changeloom}"
IMAGE_REPO="${IMAGE_REPO:-ghcr.io/saniuzzaman-robin/changeloom-api}"
SITE_FILE="${SITE_FILE:-/etc/caddy/sites/changeloom.caddy}"
# Seconds compose waits for the api's healthcheck to pass.
READY_TIMEOUT="${READY_TIMEOUT:-90}"
# Seconds compose waits for the db container's healthcheck to pass.
DB_READY_TIMEOUT="${DB_READY_TIMEOUT:-90}"

log() { echo "==> $*"; }
die() {
	echo "deploy: $*" >&2
	exit 1
}

(($# == 1)) || die "usage: $0 <tag>"
tag="$1"
[[ $tag =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]] || die "invalid image tag: $tag"

cd "$APP_DIR"
for f in compose.yaml changeloom.caddy api.env migrate.env db.env fcm.json; do
	[[ -r $f ]] || die "missing $APP_DIR/$f (see deploy/README.md, section VPS)"
done
for f in api.env migrate.env db.env fcm.json; do
	[[ $(stat -c %a "$f") == 600 ]] || die "$APP_DIR/$f must be mode 600: chmod 600 $APP_DIR/$f"
done

# One deploy at a time.
exec 9>"$APP_DIR/.deploy.lock"
flock -n 9 || die "another deploy is running"

RUN_AS="$(id -u):$(id -g)"
export RUN_AS
compose() { docker compose -f "$APP_DIR/compose.yaml" "$@"; }

# up <tag>: starts that tag, waits for the healthcheck, then checks the database once (/ready; the
# healthcheck's /health does not touch it).
up() {
	local image="$IMAGE_REPO:$1" attempt
	API_IMAGE="$image" compose up -d --wait --wait-timeout "$READY_TIMEOUT" api || return 1
	for attempt in 1 2 3 4 5; do
		API_IMAGE="$image" compose exec -T api wget -q -O /dev/null http://127.0.0.1:8080/ready && return 0
		sleep 3
	done
	return 1
}

previous=""
[[ -s current-tag ]] && previous="$(<current-tag)"

if ! cmp -s changeloom.caddy "$SITE_FILE"; then
	log "Caddy site file"
	backup=""
	if [[ -f $SITE_FILE ]]; then
		backup="$(mktemp)"
		cp "$SITE_FILE" "$backup"
	fi
	cp changeloom.caddy "$SITE_FILE"
	# Caddy keeps its running config when the new one fails to load, so restore the file to match it.
	if ! sudo systemctl reload caddy; then
		if [[ -n $backup ]]; then cp "$backup" "$SITE_FILE"; else rm -f "$SITE_FILE"; fi
		die "Caddy rejected changeloom.caddy; see journalctl -u caddy -n 50"
	fi
	[[ -z $backup ]] || rm -f "$backup"
fi

log "Pull $IMAGE_REPO:$tag"
docker pull -q "$IMAGE_REPO:$tag"

log "Database"
API_IMAGE="$IMAGE_REPO:$tag" compose up -d --wait --wait-timeout "$DB_READY_TIMEOUT" db ||
	die "db did not become healthy; see: docker logs changeloom-db"

log "Migrations"
(
	# Read the value literally, not by sourcing: URLs may contain '&', which the shell would run as a command
	# separator. One pair of surrounding quotes is dropped.
	url="$(sed -n 's/^[[:space:]]*MIGRATE_DATABASE_URL=//p' "$APP_DIR/migrate.env" | tail -n 1)"
	url="${url%$'\r'}"
	[[ $url == \"*\" || $url == \'*\' ]] && url="${url:1:${#url}-2}"
	[[ -n $url ]] || die "MIGRATE_DATABASE_URL is empty in $APP_DIR/migrate.env"
	GOOSE_DRIVER=postgres GOOSE_DBSTRING="$url" docker run --rm --user "$RUN_AS" --network changeloom-db \
		-e GOOSE_DRIVER -e GOOSE_DBSTRING "$IMAGE_REPO:$tag" /app/goose -dir /app/migrations up
)

log "Start $tag"
if ! up "$tag"; then
	compose logs --tail 50 api >&2 || true
	if [[ -n $previous && $previous != "$tag" ]]; then
		log "Rolling back to $previous"
		up "$previous" || die "$tag failed and rollback to $previous failed too; the api may be down"
		die "$tag did not become healthy; rolled back to $previous"
	fi
	die "$tag did not become healthy and there is no previous tag to roll back to"
fi
echo "$tag" >current-tag

# Keep the running and previous images; drop older changeloom ones.
keep="$tag ${previous:-}"
docker image ls "$IMAGE_REPO" --format '{{.Tag}}' | while read -r t; do
	[[ " $keep " == *" $t "* ]] || docker image rm "$IMAGE_REPO:$t" >/dev/null ||
		echo "deploy: could not remove old image $IMAGE_REPO:$t" >&2
done

log "Deployed $tag"
