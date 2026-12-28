#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ "${1:-}" == --https ]]; then
  [[ -d .private ]] || { echo '请先执行 bash deploy/https.sh 配置证书和账号。' >&2; exit 1; }
  shift
fi
case "${1:-}" in
  --search) export COMPOSE_FILE=compose.yaml:compose.search.yaml ;;
  --tasks) export COMPOSE_FILE=compose.yaml:compose.tasks.yaml ;;
  --full) export COMPOSE_FILE=compose.yaml:compose.search.yaml:compose.tasks.yaml:compose.discovery.yaml ;;
  "") ;;
  *) echo '使用 bash deploy/start.sh [--https] [--search|--tasks|--full]' >&2; exit 1 ;;
esac
docker compose version
docker info >/dev/null
umask 077
random_hex() { od -An -N24 -tx1 /dev/urandom | tr -d ' \n'; }
if [[ ! -e .env ]]; then
  if docker volume inspect "${COMPOSE_PROJECT_NAME:-zhipingv2}_db-data" >/dev/null 2>&1; then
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
saved=$(sed -n 's/^COMPOSE_FILE=//p' .env)
export COMPOSE_FILE=${COMPOSE_FILE:-${saved:-compose.yaml}}
if [[ -d .private || "$COMPOSE_FILE" == *compose.https.yaml* || "$saved" == *compose.https.yaml* ]]; then
  for file in .private/{fullchain.pem,privkey.pem,accounts}; do
    [[ -s "$file" && -f "$file" && ! -L "$file" ]] || { echo 'HTTPS 文件缺失或是链接。' >&2; exit 1; }
  done
  [[ "$COMPOSE_FILE" == *compose.https.yaml* ]] || COMPOSE_FILE+=:compose.https.yaml
  export ZP_HTTPS_GID=$(stat -c %g .private/accounts)
  if [[ -n "$saved" && "$saved" != "$COMPOSE_FILE" ]]; then
    echo '部署模式与 .env 中的 COMPOSE_FILE 不同，请先核对原部署配置。' >&2; exit 1
  fi
  if [[ -z "$saved" ]]; then printf '\nCOMPOSE_FILE=%s\n' "$COMPOSE_FILE" >> .env; fi
  if ! grep -q '^ZP_HTTPS_GID=' .env; then printf 'ZP_HTTPS_GID=%s\n' "$ZP_HTTPS_GID" >> .env; fi
fi
for name in REDIS_PASSWORD MONGO_ROOT_PASSWORD MONGO_APP_PASSWORD ANALYTICS_TOKEN STATS_PASSWORD AI_TOKEN S3_APP_PASSWORD NOTICE_PASSWORD NOTIFICATION_TOKEN NACOS_IDENTITY; do
  if ! grep -q "^${name}=" .env; then
    printf '\n%s=%s\n' "$name" "$(random_hex)" >> .env
  fi
done
if ! grep -q '^NACOS_SIGNING_KEY=' .env; then
  printf '\nNACOS_SIGNING_KEY=%s\n' "$(random_hex | base64)" >> .env
fi
if [[ "${COMPOSE_FILE:-}" == *compose.discovery.yaml* ]]; then
  if [[ "$COMPOSE_FILE" != *compose.tasks.yaml* ]]; then
    echo '独立通知服务需要 Kafka，请用 --full 启动。' >&2
    exit 1
  fi
  for name in USERS_TOKEN COMPANIES_TOKEN JOBS_TOKEN RESUMES_TOKEN APPLICATIONS_TOKEN FAIRS_TOKEN \
    USERS_PASSWORD COMPANIES_PASSWORD JOBS_PASSWORD RESUMES_PASSWORD APPLICATIONS_PASSWORD FAIRS_PASSWORD; do
    if ! grep -q "^${name}=" .env; then
      printf '\n%s=%s\n' "$name" "$(random_hex)" >> .env
    fi
    printf -v "$name" '%s' "${!name:-$(sed -n "s/^${name}=//p" .env)}"
    [[ "${!name}" =~ ^[0-9a-fA-F]{48}$ ]] || { echo "$name 需要 48 位十六进制字符串。" >&2; exit 1; }
  done
fi
docker compose config -q
if [[ "${ZHIPING_IMAGES_READY:-}" == 1 ]]; then
  : # restore.sh has already checked and imported this bundle.
elif [[ -f images.tar.gz ]]; then
  sha256sum -c images.tar.gz.sha256
  docker load -i images.tar.gz
else
  targets=(server gateway analytics ai)
  if [[ "${COMPOSE_FILE:-}" == *compose.discovery.yaml* ]]; then targets+=(notifications users companies jobs resumes applications fairs); fi
  docker compose -f compose.yaml -f compose.build.yaml --parallel 1 build "${targets[@]}"
  docker compose pull db redis mongo
fi
if [[ "${ZHIPING_PREPARE_ONLY:-}" == 1 ]]; then
  if [[ "$COMPOSE_FILE" == *compose.tasks.yaml* ]]; then docker compose pull --policy missing objects; fi
  exit 0
fi
if [[ "${COMPOSE_FILE:-}" == *compose.discovery.yaml* ]]; then
  docker compose pull --policy missing nacos
  docker compose up -d --no-build --pull never nacos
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
if [[ "$COMPOSE_FILE" == *compose.https.yaml* ]]; then
  # Never route new credentials through the previous plaintext gateway during migration.
  docker compose stop gateway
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
GRANT SELECT (id,company_id,status,created_at) ON zhiping.jobs TO 'zhiping_stats'@'%';
GRANT SELECT (id,job_id,status,applied_at) ON zhiping.applications TO 'zhiping_stats'@'%';
GRANT SELECT (application_id,status,starts_at) ON zhiping.interviews TO 'zhiping_stats'@'%';
SQL
if [[ "${COMPOSE_FILE:-}" == *compose.discovery.yaml* ]]; then
  notice_password=${NOTICE_PASSWORD:-$(sed -n 's/^NOTICE_PASSWORD=//p' .env)}
  [[ "$notice_password" =~ ^[0-9a-fA-F]{48}$ ]] || { echo 'NOTICE_PASSWORD 需要 48 位十六进制字符串。' >&2; exit 1; }
  docker compose exec -T db sh -ec 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot zhiping' <<SQL
CREATE USER IF NOT EXISTS 'zhiping_notice'@'%' IDENTIFIED BY '$notice_password';
ALTER USER 'zhiping_notice'@'%' IDENTIFIED BY '$notice_password';
GRANT SELECT, DELETE ON zhiping.notice_tasks TO 'zhiping_notice'@'%';
GRANT SELECT, INSERT, UPDATE (is_read) ON zhiping.notices TO 'zhiping_notice'@'%';
CREATE USER IF NOT EXISTS 'zhiping_users'@'%' IDENTIFIED BY '$USERS_PASSWORD';
ALTER USER 'zhiping_users'@'%' IDENTIFIED BY '$USERS_PASSWORD';
GRANT SELECT (id,display_name,role,company_id,status,session_version) ON zhiping.accounts TO 'zhiping_users'@'%';
CREATE USER IF NOT EXISTS 'zhiping_companies'@'%' IDENTIFIED BY '$COMPANIES_PASSWORD';
ALTER USER 'zhiping_companies'@'%' IDENTIFIED BY '$COMPANIES_PASSWORD';
GRANT SELECT (id,name,industry,mark,intro,address,size,status) ON zhiping.companies TO 'zhiping_companies'@'%';
CREATE USER IF NOT EXISTS 'zhiping_jobs'@'%' IDENTIFIED BY '$JOBS_PASSWORD';
ALTER USER 'zhiping_jobs'@'%' IDENTIFIED BY '$JOBS_PASSWORD';
GRANT SELECT (id,title,salary,city,experience,education,skills,description,requirements,status,updated_at,created_at,company_id,district,address,category,channel) ON zhiping.jobs TO 'zhiping_jobs'@'%';
GRANT SELECT (id,name,industry,mark,status) ON zhiping.companies TO 'zhiping_jobs'@'%';
CREATE USER IF NOT EXISTS 'zhiping_resumes'@'%' IDENTIFIED BY '$RESUMES_PASSWORD';
ALTER USER 'zhiping_resumes'@'%' IDENTIFIED BY '$RESUMES_PASSWORD';
GRANT SELECT (candidate_id,content,version,updated_at) ON zhiping.resumes TO 'zhiping_resumes'@'%';
GRANT SELECT (id,candidate_id,name,size) ON zhiping.resume_files TO 'zhiping_resumes'@'%';
GRANT SELECT (id,candidate_id,job_id,resume_snapshot,resume_version,resume_file_id) ON zhiping.applications TO 'zhiping_resumes'@'%';
GRANT SELECT (id,company_id) ON zhiping.jobs TO 'zhiping_resumes'@'%';
GRANT SELECT (id,status) ON zhiping.companies TO 'zhiping_resumes'@'%';
CREATE USER IF NOT EXISTS 'zhiping_applications'@'%' IDENTIFIED BY '$APPLICATIONS_PASSWORD';
ALTER USER 'zhiping_applications'@'%' IDENTIFIED BY '$APPLICATIONS_PASSWORD';
GRANT SELECT (id,display_name,role,company_id,status,session_version) ON zhiping.accounts TO 'zhiping_applications'@'%';
GRANT SELECT (id,name,mark,status) ON zhiping.companies TO 'zhiping_applications'@'%';
GRANT SELECT (id,company_id,title,status,salary,city,district,education,experience) ON zhiping.jobs TO 'zhiping_applications'@'%';
GRANT SELECT (id,candidate_id,job_id,status,applied_at,updated_at,resume_version,resume_file_id) ON zhiping.applications TO 'zhiping_applications'@'%';
GRANT SELECT (id,application_id,status,changed_at,note) ON zhiping.application_events TO 'zhiping_applications'@'%';
GRANT SELECT (candidate_id,content,version) ON zhiping.resumes TO 'zhiping_applications'@'%';
GRANT SELECT (id,candidate_id,name) ON zhiping.resume_files TO 'zhiping_applications'@'%';
GRANT INSERT (candidate_id,job_id,resume_snapshot,resume_version,resume_file_id,status), UPDATE (status,updated_at) ON zhiping.applications TO 'zhiping_applications'@'%';
GRANT INSERT (application_id,status,note) ON zhiping.application_events TO 'zhiping_applications'@'%';
GRANT INSERT (account_id,content) ON zhiping.notice_tasks TO 'zhiping_applications'@'%';
GRANT INSERT (account_id,action,target) ON zhiping.audit_logs TO 'zhiping_applications'@'%';
CREATE USER IF NOT EXISTS 'zhiping_fairs'@'%' IDENTIFIED BY '$FAIRS_PASSWORD';
ALTER USER 'zhiping_fairs'@'%' IDENTIFIED BY '$FAIRS_PASSWORD';
GRANT SELECT (id,username,display_name,status,role,session_version,permissions) ON zhiping.accounts TO 'zhiping_fairs'@'%';
GRANT SELECT (id,status) ON zhiping.companies TO 'zhiping_fairs'@'%';
GRANT SELECT (id,title,place,event_time,status), INSERT (title,place,event_time,status), UPDATE (title,place,event_time,status) ON zhiping.fairs TO 'zhiping_fairs'@'%';
GRANT SELECT (fair_id,company_id), INSERT (fair_id,company_id), DELETE ON zhiping.fair_companies TO 'zhiping_fairs'@'%';
GRANT SELECT (fair_id,candidate_id,joined_at), INSERT (fair_id,candidate_id) ON zhiping.fair_members TO 'zhiping_fairs'@'%';
GRANT SELECT (operation_id,actor_id,fair_id), INSERT (operation_id,actor_id), UPDATE (fair_id) ON zhiping.fair_operations TO 'zhiping_fairs'@'%';
GRANT INSERT (account_id,action,target) ON zhiping.audit_logs TO 'zhiping_fairs'@'%';
SQL
fi
docker compose up --no-build --pull never -d --wait --wait-timeout 240
docker compose ps
echo "智聘云图已启动。网关仅绑定服务器本机，访问端口见上方 PORTS。"
