#!/bin/sh
# Create secret files for Docker Compose and Kubernetes examples.
# Run from the muxon-core directory:
#   ./scripts/create-secrets.sh
#
# Writes to ./secrets/ — add that directory to .gitignore and restrict permissions.

set -e
ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
SECRETS_DIR="${ROOT_DIR}/secrets"
mkdir -p "$SECRETS_DIR"
umask 077

gen() {
  if [ ! -f "$1" ]; then
    openssl rand -base64 32 | tr -d '\n' > "$1"
    echo "Created $1"
  else
    echo "Skipped (exists): $1"
  fi
}

# First-login passwords. Keycloak asks for a new one, so these are short enough to type.
gen_login() {
  if [ ! -f "$1" ]; then
    openssl rand -hex 12 | tr -d '\n' > "$1"
    echo "Created $1"
  else
    echo "Skipped (exists): $1"
  fi
}

gen "${SECRETS_DIR}/muxon-passphrase"
gen "${SECRETS_DIR}/muxon-oidc-secret"
gen "${SECRETS_DIR}/muxon-db-password"
gen "${SECRETS_DIR}/keycloak-admin-password"
gen_login "${SECRETS_DIR}/muxon-admin-password"
gen_login "${SECRETS_DIR}/muxon-tenant-admin-password"

chmod 600 "${SECRETS_DIR}"/* 2>/dev/null || true

echo ""
echo "Done. Keep ${SECRETS_DIR} private."
echo "Align muxon-oidc-secret with your Keycloak client's secret (see realm import / admin console)."
