#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
source deploy/snapshot.sh
umask 077
mkdir -p backups

# Detect the running stack even when start.sh --full ran in a different shell.
layout=$(docker compose exec -T server sh -ec '
  if [ "$ZHIPING_ACCESS" = https ]; then printf "https-"; fi
  if [ -n "$ZHIPING_NACOS_URL" ]; then echo full
  elif [ -n "$ZHIPING_SEARCH_URL" ] && [ "$ZHIPING_S3_ENABLED" = true ]; then echo search-tasks
  elif [ "$ZHIPING_S3_ENABLED" = true ]; then echo tasks
  elif [ -n "$ZHIPING_SEARCH_URL" ]; then echo search
  else echo core; fi')
select_layout "$layout"
tmp=$(mktemp -d "$PWD/backups/.partial-XXXXXXXX")
trap 'rm -f -- "$tmp"/{layout,database.sql.gz,objects.tsv,objects.zip,SHA256SUMS}; rmdir -- "$tmp"' EXIT
printf '%s\n' "$layout" > "$tmp/layout"

# ResumeStorage uses fresh UUIDs and never mutates committed objects. If an upload
# commits during the InnoDB dump the two inventories differ, so publish nothing.
inventory > "$tmp/objects.tsv"
docker compose exec -T db sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysqldump -u zhiping --single-transaction --quick --hex-blob --no-tablespaces --set-gtid-purged=OFF --skip-add-drop-table --skip-add-locks zhiping' | gzip > "$tmp/database.sql.gz"
gzip -t "$tmp/database.sql.gz"
inventory | cmp -s - "$tmp/objects.tsv" || die "附件清单发生变化或不可读，请重新备份。"
transfer backup "$tmp" >&2
checksums "$tmp" > "$tmp/SHA256SUMS"
target="backups/zhiping-$(date -u +%Y%m%dT%H%M%SZ)-${tmp##*-}"
mv -T -- "$tmp" "$target"
trap - EXIT
echo "$target"
