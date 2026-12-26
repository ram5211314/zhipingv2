#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
case "${1:-}" in
  --search) export COMPOSE_FILE=compose.yaml:compose.search.yaml ;;
  --tasks) export COMPOSE_FILE=compose.yaml:compose.tasks.yaml ;;
  --full) export COMPOSE_FILE=compose.yaml:compose.search.yaml:compose.tasks.yaml ;;
  "") ;;
  *) echo '使用 bash deploy/start.sh，可选 --search、--tasks 或 --full' >&2; exit 1 ;;
esac
docker compose version
docker info >/dev/null
umask 077
random_hex() { od -An -N24 -tx1 /dev/urandom | tr -d ' \n'; }
if [[ ! -e .env ]]; then
  if docker volume inspect zhipingv2_db-data >/dev/null 2>&1; then
    echo "检测到已有数据库卷。请先恢复原来的 .env 文件。" >&2
    exit 1
  fi
  (
    umask 077
    set -C
    password=$(random_hex)
    root_password=$(random_hex)
    printf 'DB_PASSWORD=%s\nDB_ROOT_PASSWORD=%s\nWEB_PORT=8090\n' "$password" "$root_password" > .env
  )
fi
for name in REDIS_PASSWORD MONGO_ROOT_PASSWORD MONGO_APP_PASSWORD ANALYTICS_TOKEN STATS_PASSWORD AI_TOKEN S3_APP_PASSWORD; do
  if ! grep -q "^${name}=" .env; then
    printf '\n%s=%s\n' "$name" "$(random_hex)" >> .env
  fi
done
docker compose config -q
if [[ -f images.tar.gz ]]; then
  sha256sum -c images.tar.gz.sha256
  docker load -i images.tar.gz
else
  docker compose -f compose.yaml -f compose.build.yaml --parallel 1 build
  docker compose pull db redis mongo
fi
if [[ "${COMPOSE_FILE:-}" == *compose.search.yaml* ]]; then
  docker compose pull --policy missing search
  docker compose up -d --no-build --pull never --wait --wait-timeout 240 search
fi
if [[ "${COMPOSE_FILE:-}" == *compose.tasks.yaml* ]]; then
  docker compose pull --policy missing objects kafka
  docker compose up -d --no-build --pull never --wait --wait-timeout 240 objects kafka
  for topic in zhiping.resume.parse.v1 zhiping.business.tasks.v1; do
    docker compose exec -T kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 \
      --create --if-not-exists --topic "$topic" --partitions 1 --replication-factor 1
  done
fi
docker compose up --no-build --pull never -d --wait --wait-timeout 240 server
# Only grant access to the columns used in aggregate queries, once the schema exists.
stats_password=${STATS_PASSWORD:-$(sed -n 's/^STATS_PASSWORD=//p' .env)}
[[ "$stats_password" =~ ^[0-9a-fA-F]{48}$ ]] || { echo 'STATS_PASSWORD 需要 48 位十六进制字符串。' >&2; exit 1; }
docker compose exec -T db sh -ec 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot zhiping' <<SQL
CREATE USER IF NOT EXISTS 'zhiping_stats'@'%' IDENTIFIED BY '$stats_password';
ALTER USER 'zhiping_stats'@'%' IDENTIFIED BY '$stats_password';
GRANT SELECT (created_at) ON zhiping.accounts TO 'zhiping_stats'@'%';
GRANT SELECT (id,status,created_at) ON zhiping.companies TO 'zhiping_stats'@'%';
GRANT SELECT (company_id,status,created_at) ON zhiping.jobs TO 'zhiping_stats'@'%';
GRANT SELECT (applied_at) ON zhiping.applications TO 'zhiping_stats'@'%';
SQL
docker compose up --no-build --pull never -d --wait --wait-timeout 240
docker compose ps
echo "智聘云图已启动。网关仅绑定服务器本机，访问端口见上方 PORTS。"
