#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
umask 077
if [[ $# != 2 || -e .private || -L .private ]]; then
  echo '首次配置使用 bash deploy/https.sh 证书链文件 私钥文件。不会覆盖已有 .private。' >&2
  exit 1
fi
tmp=$(mktemp -d .private-init-XXXXXXXX)
trap 'rm -f -- "$tmp"/{fullchain.pem,privkey.pem,accounts}; rmdir -- "$tmp"' EXIT
cp -- "$1" "$tmp/fullchain.pem"
openssl x509 -in "$tmp/fullchain.pem" -checkend 0 -noout
openssl pkey -in "$2" -passin pass: -out "$tmp/privkey.pem"
cert=$(openssl x509 -in "$tmp/fullchain.pem" -noout -pubkey)
key=$(openssl pkey -in "$tmp/privkey.pem" -pubout)
[[ "$cert" == "$key" ]] || { echo '证书与私钥不匹配。' >&2; exit 1; }
for account in candidate qinghe.hr xinghe.hr admin; do
  password=$(openssl rand -hex 16)
  printf '%s=%s\n' "$account" "$password" >> "$tmp/accounts"
done
# Bind only individual files into their corresponding non-root containers.
chmod 700 "$tmp"
chmod 640 "$tmp"/{fullchain.pem,privkey.pem,accounts}
mv -T -- "$tmp" .private
trap - EXIT
echo '已准备证书和四个独立账号。请妥善保管 .private/accounts，按原模式执行 bash deploy/start.sh 启用 HTTPS。'
