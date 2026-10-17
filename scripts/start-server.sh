#!/usr/bin/env bash
# Start the local Muxon JVM services (core-services, console-proxy, orchestrator).
# Postgres and Keycloak should already be up (compose/dev-stack.yml).
# Run from anywhere:
#   ./scripts/start-server.sh
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$REPO_ROOT"

if [[ -z "${MUXON_PASSPHRASE:-}" ]]; then
  secret="${HOME}/.secrets/passphrase"
  if [[ ! -f "$secret" ]]; then
    echo "MUXON_PASSPHRASE is unset and ${secret} does not exist." >&2
    echo "Create it before starting (see dev-docs/development_setup.md), or export MUXON_PASSPHRASE." >&2
    exit 1
  fi
  MUXON_PASSPHRASE="$(tr -d '\n' < "$secret")"
  export MUXON_PASSPHRASE
fi

echo "Starting core-services (:8080), console-proxy (:8082), and orchestrator (gRPC :9090)."
echo "Ctrl-C stops all three."

exec "$REPO_ROOT/gradlew" --parallel \
  :services:core-services:bootRun \
  :services:console-proxy:bootRun \
  :services:orchestrator:bootRun
