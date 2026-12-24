#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
docker compose version
docker info >/dev/null
if [[ ! -e .env ]]; then
  if docker volume inspect zhipingv2_db-data >/dev/null 2>&1; then
    echo "检测到已有数据库卷。请先恢复原来的 .env 文件。" >&2
    exit 1
  fi
  (
    umask 077
    set -C
    random_hex() { od -An -N24 -tx1 /dev/urandom | tr -d ' \n'; }
    password=$(random_hex)
    root_password=$(random_hex)
    printf 'DB_PASSWORD=%s\nDB_ROOT_PASSWORD=%s\nWEB_PORT=8090\n' "$password" "$root_password" > .env
  )
fi
docker compose config -q
if [[ -f images.tar.gz ]]; then
  sha256sum -c images.tar.gz.sha256
  docker load -i images.tar.gz
else
  docker compose -f compose.yaml -f compose.build.yaml --parallel 1 build
  docker compose pull db
fi
docker compose up --no-build --pull never -d --wait --wait-timeout 240
docker compose ps
echo "智聘云图已启动。网关仅绑定服务器本机，访问端口见上方 PORTS。"
