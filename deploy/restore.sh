#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
source deploy/snapshot.sh
umask 077
[[ $# == 3 ]] || die "用法 bash deploy/restore.sh 备份目录 zprestore-新项目名 新端口"
[[ "$2" =~ ^zprestore-[a-z0-9][a-z0-9-]{0,39}$ ]] || die "请使用以 zprestore- 开头的新项目名。"
[[ "$3" =~ ^[1-9][0-9]{3,4}$ && "$3" -ge 1024 && "$3" -le 65535 ]] || die "请指定独立端口。"
dir=$(realpath -e -- "$1")
[[ -d "$dir" && -f "$dir/SHA256SUMS" && ! -L "$dir/SHA256SUMS" ]] || die "未找到备份清单。"
checksums "$dir" | cmp -s - "$dir/SHA256SUMS" || die "备份校验失败，尚未写入数据。"
gzip -t "$dir/database.sql.gz"
layout=$(cat "$dir/layout")
select_layout "$layout"
export COMPOSE_PROJECT_NAME="$2" WEB_PORT="$3"

# A second invocation must never reuse even a stopped project's volumes.
exec 9>".local-restore-$2.lock"
flock -n 9 || die "该目标正在恢复。"
containers=$(docker ps -aq --filter "label=com.docker.compose.project=$2")
networks=$(docker network ls -q --filter "label=com.docker.compose.project=$2")
volumes=$(docker volume ls --format '{{.Name}}')
if [[ -n "$containers$networks" ]] || grep -q "^${2}_" <<< "$volumes"; then
  die "目标已存在，请换用全新的项目名。"
fi
ZHIPING_PREPARE_ONLY=1 bash deploy/start.sh
services=(db)
if [[ "$COMPOSE_FILE" == *compose.tasks.yaml* ]]; then services+=(objects); fi
docker compose up -d --no-build --pull never --wait --wait-timeout 240 "${services[@]}"
tables=$(mysql_app <<< "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE()")
[[ "$tables" == 0 ]] || die "目标数据库非空。"
gzip -dc "$dir/database.sql.gz" | mysql_app
inventory | cmp -s - "$dir/objects.tsv" || die "数据库引用与附件清单不一致。"
invalid=$(mysql_app <<'SQL'
SELECT (SELECT COUNT(*) FROM applications a LEFT JOIN resume_files f
 ON a.resume_file_id=f.id AND a.candidate_id=f.candidate_id WHERE a.resume_file_id IS NOT NULL AND f.id IS NULL)
 + (SELECT COUNT(*) FROM resume_files f LEFT JOIN resume_file_objects o ON f.id=o.file_id
 WHERE OCTET_LENGTH(f.data) <> IF(o.file_id IS NULL, f.size, 0));
SQL
)
[[ "$invalid" == 0 ]] || die "简历文件长度或投递附件归属不正确。"
transfer restore "$dir"
ZHIPING_IMAGES_READY=1 bash deploy/start.sh
address=http://127.0.0.1
if [[ "$COMPOSE_FILE" == *compose.https.yaml* ]]; then address=https://证书对应主机; fi
printf '恢复完成，项目 %s，访问 %s:%s ，请重新登录。\n' "$2" "$address" "$3"
printf '维护此实例请在独立终端执行 export COMPOSE_PROJECT_NAME=%s WEB_PORT=%s COMPOSE_FILE=%s\n' "$2" "$3" "$COMPOSE_FILE"
