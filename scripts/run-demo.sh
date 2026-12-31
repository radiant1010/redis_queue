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
  exec ./gradlew clean build --no-daemon
fi

echo "[INFO] Starting Redis container..."
docker compose up -d --wait

export QUEUE_OPS_TOKEN="${QUEUE_OPS_TOKEN:-dev-token}"
PROFILES="demo"
if [ "$MODE" = "database" ]; then PROFILES="database,demo"; fi

echo "[INFO] Starting Spring Boot app (profiles=${PROFILES})"
echo "[INFO] Dashboard: http://127.0.0.1:8080/  (token: ${QUEUE_OPS_TOKEN})"
exec ./gradlew bootRun --args="--spring.profiles.active=${PROFILES}"
