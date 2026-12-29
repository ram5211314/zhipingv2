#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p release/deploy release/docs
cp compose.yaml compose.search.yaml compose.tasks.yaml compose.discovery.yaml compose.https.yaml release/
cp deploy/start.sh deploy/https.sh deploy/rotate.sh deploy/backup.sh deploy/snapshot.sh deploy/restore.sh deploy/mongo-init.js release/deploy/
cp deploy/observe.py deploy/report.py deploy/rollout.py release/deploy/
cp docs/docker.md docs/rollout.md release/docs/
images=(zhipingv2/gateway:local zhipingv2/server:local zhipingv2/ai:local zhipingv2/analytics:local mysql:8.4 redis:7.4-alpine mongo:8.0)
if [[ "${COMPOSE_FILE:-}" == *compose.search.yaml* ]]; then
  images+=(docker.elastic.co/elasticsearch/elasticsearch:8.17.4)
fi
if [[ "${COMPOSE_FILE:-}" == *compose.tasks.yaml* ]]; then
  images+=(chrislusf/seaweedfs:4.59 apache/kafka:3.9.1)
fi
if [[ "${COMPOSE_FILE:-}" == *compose.discovery.yaml* ]]; then
  images+=(zhipingv2/notifications:local zhipingv2/users:local zhipingv2/companies:local zhipingv2/jobs:local zhipingv2/resumes:local zhipingv2/applications:local zhipingv2/fairs:local nacos/nacos-server:v3.1.1)
fi
docker save "${images[@]}" | gzip -1 >release/images.tar.gz
cd release
sha256sum images.tar.gz >images.tar.gz.sha256
