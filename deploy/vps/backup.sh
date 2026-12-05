#!/usr/bin/env bash
# Dumps one project's Postgres container on the VPS to a custom-format file and keeps the newest KEEP dumps.
# Runs as the deploy user; changeloom-backup.service starts it nightly, and `make db-dump` in vps-logs runs it
# on demand. The dump is written under /srv/backups, so File Browser can download it. A dump on the same disk
# does not survive losing the VPS: copy it off the server (`make db-dump`).
# Usage: backup.sh            (changeloom defaults)
#        DB_CONTAINER=<name> BACKUP_DIR=<dir> PREFIX=<name> backup.sh   (another project's container)
# Prints the path of the new dump on its last line. Restore: deploy/README.md, section VPS.
set -euo pipefail

DB_CONTAINER="${DB_CONTAINER:-changeloom-db}"
BACKUP_DIR="${BACKUP_DIR:-/srv/backups/changeloom}"
PREFIX="${PREFIX:-changeloom}"
KEEP="${KEEP:-14}"

die() {
	echo "backup: $*" >&2
	exit 1
}

[[ $KEEP =~ ^[1-9][0-9]*$ ]] || die "KEEP must be a positive number: $KEEP"
[[ $PREFIX =~ ^[A-Za-z0-9_-]+$ ]] || die "invalid PREFIX: $PREFIX"
[[ $(docker inspect -f '{{.State.Health.Status}}' "$DB_CONTAINER" 2>/dev/null) == healthy ]] ||
	die "$DB_CONTAINER is not running and healthy; see: docker logs $DB_CONTAINER"

install -d -m 700 "$BACKUP_DIR"
# One dump at a time per directory.
exec 9>"$BACKUP_DIR/.lock"
flock -n 9 || die "another backup is running for $BACKUP_DIR"

final="$BACKUP_DIR/$PREFIX-$(date -u +%Y%m%dT%H%M%SZ).dump"
tmp="$final.partial"
trap 'rm -f "$tmp"' EXIT

echo "==> Dump $DB_CONTAINER"
# The container's own POSTGRES_USER/POSTGRES_DB, so this script holds no credentials. --no-owner/--no-acl: the
# dump restores into any role.
docker exec "$DB_CONTAINER" sh -c 'pg_dump -Fc --no-owner --no-acl -U "$POSTGRES_USER" -d "$POSTGRES_DB"' >"$tmp"
[[ -s $tmp ]] || die "the dump is empty"
# A dump that cannot be read back is not a backup: list its table of contents.
docker exec -i "$DB_CONTAINER" pg_restore --list <"$tmp" >/dev/null || die "the dump is unreadable: $tmp"
chmod 600 "$tmp"
mv "$tmp" "$final"

# Drop the oldest beyond KEEP (names sort by timestamp).
while IFS= read -r f; do
	[[ -z $f ]] || rm -f -- "$f"
done < <(ls -1 "$BACKUP_DIR/$PREFIX"-*.dump | sort -r | tail -n +"$((KEEP + 1))")

echo "==> $(du -h "$final" | cut -f1)"
echo "$final"
