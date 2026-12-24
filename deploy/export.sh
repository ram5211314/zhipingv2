#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p release/deploy release/docs
cp compose.yaml release/
cp deploy/start.sh deploy/backup.sh deploy/mongo-init.js release/deploy/
cp docs/docker.md release/docs/
docker save zhipingv2/gateway:local zhipingv2/server:local zhipingv2/ai:local zhipingv2/analytics:local mysql:8.4 redis:7.4-alpine mongo:8.0 | gzip -1 >release/images.tar.gz
cd release
sha256sum images.tar.gz >images.tar.gz.sha256
