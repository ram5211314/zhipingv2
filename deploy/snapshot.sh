# Shared by backup.sh and restore.sh. Only the shipped Compose layouts are supported.
die() { echo "$*" >&2; exit 1; }

select_layout() {
  export COMPOSE_FILE=compose.yaml
  case "${1#https-}" in
    core) ;;
    search) COMPOSE_FILE+=:compose.search.yaml ;;
    tasks) COMPOSE_FILE+=:compose.tasks.yaml ;;
    search-tasks) COMPOSE_FILE+=:compose.search.yaml:compose.tasks.yaml ;;
    full) COMPOSE_FILE+=:compose.search.yaml:compose.tasks.yaml:compose.discovery.yaml ;;
    *) die "未知的备份模式。" ;;
  esac
  if [[ "$1" == https-* || -d .private ]]; then
    [[ -s .private/accounts ]] || die "该备份需要 HTTPS，请先运行 bash deploy/https.sh 配置新环境。"
    COMPOSE_FILE+=:compose.https.yaml
    export ZP_HTTPS_GID=$(stat -c %g .private/accounts)
  fi
}

mysql_app() {
  docker compose exec -T db sh -ec 'MYSQL_PWD="$MYSQL_PASSWORD" exec mysql --binary-mode --max-allowed-packet=64M -N -B -u zhiping zhiping'
}

inventory() {
  mysql_app <<'SQL'
SELECT o.file_id, o.object_key, f.size, f.content_type
FROM resume_file_objects o LEFT JOIN resume_files f ON f.id=o.file_id ORDER BY o.file_id;
SQL
}

transfer() {
  local operation=$1 mount="$2:/snapshot"
  [[ -s "$2/objects.tsv" ]] || return 0
  [[ "$COMPOSE_FILE" == *compose.tasks.yaml* ]] || die "存在外部附件，需启用对象存储。"
  if [[ "$operation" == restore ]]; then mount+=:ro; fi
  docker compose run --no-deps --rm -T --entrypoint java \
    --user "$(id -u):$(id -g)" -v "$mount" server \
    -Dloader.main=cn.zhiping.AttachmentTransfer -cp /app/app.jar \
    org.springframework.boot.loader.launch.PropertiesLauncher "$operation"
}

checksums() (
  cd "$1"
  local files=(layout database.sql.gz objects.tsv)
  if [[ -s objects.tsv ]]; then files+=(objects.zip); fi
  for file in "${files[@]}"; do
    [[ -f "$file" && ! -L "$file" ]] || die "备份文件缺失或是链接。"
  done
  sha256sum -- "${files[@]}"
)
