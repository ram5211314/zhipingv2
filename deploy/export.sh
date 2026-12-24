#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p release/deploy release/docs
cp compose.yaml release/
cp deploy/start.sh deploy/backup.sh release/deploy/
cp docs/docker.md release/docs/
docker save zhipingv2/gateway:local zhipingv2/server:local zhipingv2/ai:local mysql:8.4 | gzip -1 >release/images.tar.gz
cd release
sha256sum images.tar.gz >images.tar.gz.sha256
