#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
mkdir -p backups
file="backups/zhiping-$(date -u +%Y%m%dT%H%M%SZ).sql.gz"
set -C
docker compose exec -T db sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysqldump -u zhiping --single-transaction --quick --hex-blob --no-tablespaces --set-gtid-purged=OFF zhiping' | gzip > "$file.part"
gzip -t "$file.part"
mv "$file.part" "$file"
echo "$file"
