#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/.."

MODE="${1:-demo}"

if ! docker info >/dev/null 2>&1; then
  echo "[ERROR] Docker is not running. Please start Docker first." >&2
  exit 1
fi

if [ "$MODE" = "test" ]; then
  echo "[INFO] Running full build and Testcontainers integration tests..."
  ./gradlew clean build --no-daemon
  exit 0
fi

echo "[INFO] Starting Redis container..."
docker compose up -d --wait

export QUEUE_OPS_TOKEN="${QUEUE_OPS_TOKEN:-dev-token}"

if [ "$MODE" = "database" ]; then
  PROFILES="database,demo"
else
  PROFILES="demo"
fi

echo "[INFO] Starting Spring Boot app (profiles=${PROFILES}, QUEUE_OPS_TOKEN=${QUEUE_OPS_TOKEN})"
echo "[INFO] Ops API example: curl -H \"Authorization: Bearer ${QUEUE_OPS_TOKEN}\" http://127.0.0.1:8080/ops/queues"
./gradlew clean bootRun --args="--spring.profiles.active=${PROFILES}"
