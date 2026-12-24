#!/bin/sh
# Run on the Docker host from the Compose project directory.
set -eu
umask 077
dir=/var/backups/receipts
mkdir -p "$dir"
chmod 700 "$dir"
exec 9>"$dir/.lock"
flock -n 9 || exit 0
if docker compose version >/dev/null 2>&1; then
    set -- docker compose
else
    set -- docker-compose
fi
tmp=$(mktemp "$dir/.dump.XXXXXX")
trap 'rm -f "$tmp"' EXIT
"$@" exec -T postgres pg_dump -U receipts -d receipts -Fc >"$tmp"
# Read the complete archive before rotating any verified copy.
"$@" exec -T postgres pg_restore --exit-on-error --file=/dev/null <"$tmp"
mv "$tmp" "$dir/receipts-$(date -u +%F).dump"
find "$dir" -maxdepth 1 -type f -name 'receipts-????-??-??.dump' |
    sort -r | tail -n +15 | while IFS= read -r old; do rm -f -- "$old"; done
