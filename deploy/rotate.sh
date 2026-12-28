#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
case "${1:-}" in
  admin|candidate|qinghe.hr|xinghe.hr) ;;
  *) echo '指定要更换密码的受控账号。' >&2; exit 1 ;;
esac
[[ -f .private/accounts && ! -L .private/accounts ]] || exit 1
exec 9>.private/rotation.lock
flock -n 9 || { echo '其他账号正在更换密码。' >&2; exit 1; }
docker compose exec -T server sh -ec 'test "$ZHIPING_ACCESS" = https' || {
  echo '请先选择运行中的 HTTPS 项目。' >&2; exit 1
}
[[ "$(stat -c %g .private/accounts)" == "$(id -g)" ]] || {
  echo '请使用配置 HTTPS 时的部署用户。' >&2; exit 1
}
tmp=$(mktemp .private/rotation-XXXXXXXX)
trap 'rm -f -- "$tmp"' EXIT
password=$(openssl rand -hex 16)
found=0
while IFS='=' read -r account value; do
  if [[ "$account" == "$1" ]]; then
    value=$password
    found=$((found+1))
  fi
  printf '%s=%s\n' "$account" "$value" >> "$tmp"
done < .private/accounts
[[ "$found" == 1 ]] || { echo '账号文件格式错误。' >&2; exit 1; }
chmod 640 "$tmp"
mv -T -- "$tmp" .private/accounts
trap - EXIT
# Recreate so that the read-only bind mount uses the new inode.
docker compose up -d --no-deps --force-recreate --no-build --pull never --wait --wait-timeout 240 server
echo '密码已更换，查看 .private/accounts 并通过安全渠道交给本人。'
