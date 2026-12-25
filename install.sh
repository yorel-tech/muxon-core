#!/usr/bin/env bash
# Muxon Core Docker Compose installer (kit root entrypoint).
# Phases match INSTALL.md: prerequisites → secrets → render → compose → verify.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT_DIR"

COMPOSE_FILE="compose/muxon.yml"
TEMPLATE_CONFIG="compose/initial-config.yaml.template"
REALM_TEMPLATE="compose/keycloak/realm-muxon-dev.json"
REALM_RUNTIME="compose/keycloak/realm-muxon-dev.runtime.json"
OUT_CONFIG="initial-config.yaml"
ENV_FILE="compose/.env"
CERTS_DIR="certs"
SECRETS_DIR="secrets"
VERSION_FILE="VERSION"
HEALTH_URL="${HEALTH_URL:-http://127.0.0.1:8080/actuator/health}"
HEALTH_TIMEOUT_SEC="${HEALTH_TIMEOUT_SEC:-300}"

PROFILE="internal"
NON_INTERACTIVE=0
REGENERATE_SECRETS=0
RENDER_ONLY=0
SKIP_HEALTH=0

MUXON_VERSION=""
PUBLIC_HOST=""
HTTPS_PORT=""
PUBLIC_URL=""
TLS_CERT=""
TLS_KEY=""
TLS_MODE="internal"
WEB_CLIENT_ID=""
BACKCHANNEL_ISSUER_URI=""
INSTANCE_NAME=""
INSTANCE_ID=""
SYSTEM_ADMIN_USERNAME=""
TENANT_ADMIN_USERNAME=""
ISSUER_URI=""
CLIENT_ID=""
DATASOURCE_URL=""
DATASOURCE_USERNAME=""

usage() {
  cat <<'EOF'
Usage: ./install.sh [options]

  --profile internal|external   Bundled Postgres+Keycloak (default) or external only
  --version TAG                 Image tag (default: contents of VERSION)
  --public-host HOST            Name or IP that browsers will use for this server
  --https-port PORT             Default: 443
  --tls-cert FILE               Certificate for --public-host, PEM with its chain
  --tls-key FILE                Private key for --tls-cert (default: self-signed certificate)
  --admin-user EMAIL            System admin username (IdP user)
  --tenant-admin EMAIL          Tenant admin (default: same as --admin-user)
  --instance-name NAME          Default: docker
  --instance-id ID              Default: 1
  --issuer-uri URI              Required for external; internal uses the bundled Keycloak
  --client-id ID                API client in the IdP. Default: muxon-api
  --web-client-id ID            Public web console client in the IdP. Default: muxon-web
  --datasource-url JDBC         Required for external; internal default postgres URL
  --datasource-user USER        Default: muxon
  --non-interactive             Fail if required inputs missing (no prompts)
  --regenerate-secrets          Overwrite existing secrets/*
  --render-only                 Secrets + templates only; do not start Compose
  --skip-health                 Do not wait for the services to become healthy
  -h, --help                    Show this help
EOF
}

die() {
  echo "ERROR: $*" >&2
  exit 1
}

info() {
  echo "==> $*"
}

have_cmd() {
  command -v "$1" >/dev/null 2>&1
}

json_escape() {
  # Escape for embedding a string in JSON double quotes.
  printf '%s' "$1" | sed -e 's/\\/\\\\/g' -e 's/"/\\"/g' -e 's/'"$(printf '\t')"'/\\t/g'
}

replace_all() {
  # Literal (non-regex) replace of all occurrences in a file.
  local file="$1" search="$2" replacement="$3"
  local tmp
  tmp="$(mktemp)"
  SEARCH="$search" REPL="$replacement" awk '
    BEGIN { s = ENVIRON["SEARCH"]; r = ENVIRON["REPL"] }
    {
      out = $0
      while ((i = index(out, s)) > 0) {
        out = substr(out, 1, i - 1) r substr(out, i + length(s))
      }
      print out
    }
  ' "$file" >"$tmp"
  mv "$tmp" "$file"
}

replace_quoted() {
  # Replace a whole JSON string value in one pass, so the new value is never matched again.
  local file="$1" search="$2" replacement="$3"
  local tmp
  tmp="$(mktemp)"
  SEARCH="\"$search\"" REPL="\"$replacement\"" awk '
    BEGIN { s = ENVIRON["SEARCH"]; r = ENVIRON["REPL"] }
    {
      rest = $0; out = ""
      while ((i = index(rest, s)) > 0) {
        out = out substr(rest, 1, i - 1) r
        rest = substr(rest, i + length(s))
      }
      print out rest
    }
  ' "$file" >"$tmp"
  mv "$tmp" "$file"
}

remove_realm_user() {
  # Remove one entry of the realm template's "users" list (a block indented by four spaces).
  local file="$1" username="$2"
  local tmp
  tmp="$(mktemp)"
  NAME="\"username\": \"$username\"" awk '
    /^    \{$/ { inblock = 1; block = ""; drop = 0 }
    inblock {
      block = block $0 "\n"
      if (index($0, ENVIRON["NAME"]) > 0) drop = 1
      if ($0 ~ /^    \},?$/) { if (!drop) printf "%s", block; inblock = 0 }
      next
    }
    { print }
  ' "$file" >"$tmp"
  mv "$tmp" "$file"
}

require_no_placeholder() {
  local file="$1"
  # Ignore comment lines; only fail on unresolved tokens in active content.
  if grep -vE '^\s*#' "$file" | grep -E '__[A-Z0-9_]+__|\$\{MUXON_API_CLIENT_SECRET\}' >/dev/null 2>&1; then
    die "Unresolved placeholder(s) remain in $file"
  fi
}

parse_args() {
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --profile)
        PROFILE="${2:-}"; shift 2 || die "missing value for --profile"
        ;;
      --version)
        MUXON_VERSION="${2:-}"; shift 2 || die "missing value for --version"
        ;;
      --public-host)
        PUBLIC_HOST="${2:-}"; shift 2 || die "missing value for --public-host"
        ;;
      --https-port)
        HTTPS_PORT="${2:-}"; shift 2 || die "missing value for --https-port"
        ;;
      --tls-cert)
        TLS_CERT="${2:-}"; shift 2 || die "missing value for --tls-cert"
        ;;
      --tls-key)
        TLS_KEY="${2:-}"; shift 2 || die "missing value for --tls-key"
        ;;
      --web-client-id)
        WEB_CLIENT_ID="${2:-}"; shift 2 || die "missing value for --web-client-id"
        ;;
      --admin-user)
        SYSTEM_ADMIN_USERNAME="${2:-}"; shift 2 || die "missing value for --admin-user"
        ;;
      --tenant-admin)
        TENANT_ADMIN_USERNAME="${2:-}"; shift 2 || die "missing value for --tenant-admin"
        ;;
      --instance-name)
        INSTANCE_NAME="${2:-}"; shift 2 || die "missing value for --instance-name"
        ;;
      --instance-id)
        INSTANCE_ID="${2:-}"; shift 2 || die "missing value for --instance-id"
        ;;
      --issuer-uri)
        ISSUER_URI="${2:-}"; shift 2 || die "missing value for --issuer-uri"
        ;;
      --client-id)
        CLIENT_ID="${2:-}"; shift 2 || die "missing value for --client-id"
        ;;
      --datasource-url)
        DATASOURCE_URL="${2:-}"; shift 2 || die "missing value for --datasource-url"
        ;;
      --datasource-user)
        DATASOURCE_USERNAME="${2:-}"; shift 2 || die "missing value for --datasource-user"
        ;;
      --non-interactive)
        NON_INTERACTIVE=1; shift
        ;;
      --regenerate-secrets)
        REGENERATE_SECRETS=1; shift
        ;;
      --render-only)
        RENDER_ONLY=1; shift
        ;;
      --skip-health)
        SKIP_HEALTH=1; shift
        ;;
      -h|--help)
        usage; exit 0
        ;;
      *)
        die "unknown argument: $1 (try --help)"
        ;;
    esac
  done
}

prompt_if_empty() {
  local var_name="$1" prompt="$2" default="${3:-}"
  local current="${!var_name:-}"
  if [[ -n "$current" ]]; then
    return 0
  fi
  if [[ "$NON_INTERACTIVE" -eq 1 ]]; then
    if [[ -n "$default" ]]; then
      printf -v "$var_name" '%s' "$default"
      return 0
    fi
    die "missing required input: $var_name (use flags or unset --non-interactive)"
  fi
  local reply
  if [[ -n "$default" ]]; then
    read -r -p "$prompt [$default]: " reply || true
    printf -v "$var_name" '%s' "${reply:-$default}"
  else
    read -r -p "$prompt: " reply || true
    [[ -n "$reply" ]] || die "missing required input: $var_name"
    printf -v "$var_name" '%s' "$reply"
  fi
}

phase_prerequisites() {
  info "Phase: prerequisites"
  have_cmd openssl || die "openssl is required (used by scripts/create-secrets.sh)"
  have_cmd curl || die "curl is required (health check)"
  have_cmd awk || die "awk is required (template rendering)"
  [[ -f "$COMPOSE_FILE" ]] || die "missing $COMPOSE_FILE (run from kit / muxon-core root)"
  [[ -f "$TEMPLATE_CONFIG" ]] || die "missing $TEMPLATE_CONFIG"
  [[ -f "$REALM_TEMPLATE" ]] || die "missing $REALM_TEMPLATE"
  [[ -f "scripts/create-secrets.sh" ]] || die "missing scripts/create-secrets.sh"
  [[ -f "compose/gateway/Caddyfile" ]] || die "missing compose/gateway/Caddyfile"
  [[ -f "compose/postgres/init-keycloak.sql" ]] || die "missing compose/postgres/init-keycloak.sql"
  case "$PROFILE" in
    internal|external) ;;
    *) die "--profile must be internal or external" ;;
  esac
  if [[ -n "$TLS_CERT" || -n "$TLS_KEY" ]]; then
    [[ -n "$TLS_CERT" && -n "$TLS_KEY" ]] || die "--tls-cert and --tls-key must be used together"
    [[ -r "$TLS_CERT" ]] || die "cannot read $TLS_CERT"
    [[ -r "$TLS_KEY" ]] || die "cannot read $TLS_KEY"
  fi
  if [[ "$RENDER_ONLY" -eq 0 ]]; then
    have_cmd docker || die "docker is required (install Docker Engine 24+)"
    docker info >/dev/null 2>&1 || die "cannot talk to Docker daemon (start Docker or fix permissions)"
    docker compose version >/dev/null 2>&1 || die "docker compose v2 is required"
  fi
}

previous_setting() {
  # Value of KEY in the compose/.env of an earlier run, if any.
  [[ -f "$ENV_FILE" ]] || return 0
  sed -n "s/^$1=//p" "$ENV_FILE" | tail -n 1
}

collect_inputs() {
  info "Phase: collect inputs"
  if [[ -z "$MUXON_VERSION" && -f "$VERSION_FILE" ]]; then
    MUXON_VERSION="$(tr -d '[:space:]' <"$VERSION_FILE")"
  fi
  prompt_if_empty MUXON_VERSION "Image version (MUXON_VERSION)" "latest"
  local previous_host previous_port
  previous_host="$(previous_setting MUXON_PUBLIC_HOST)"
  previous_port="$(previous_setting MUXON_HTTPS_PORT)"
  prompt_if_empty PUBLIC_HOST "Name or IP that browsers will use for this server" \
    "${previous_host:-localhost}"
  [[ "$PUBLIC_HOST" =~ ^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$ ]] ||
    die "--public-host must be a host name or IPv4 address, without https:// or a port"
  # Browsers send host names in lower case, and the issuer in a token must match exactly.
  PUBLIC_HOST="$(printf '%s' "$PUBLIC_HOST" | tr '[:upper:]' '[:lower:]')"
  prompt_if_empty HTTPS_PORT "HTTPS port" "${previous_port:-443}"
  [[ "$HTTPS_PORT" =~ ^[0-9]+$ ]] || die "--https-port must be a number"
  PUBLIC_URL="https://${PUBLIC_HOST}"
  [[ "$HTTPS_PORT" == "443" ]] || PUBLIC_URL="${PUBLIC_URL}:${HTTPS_PORT}"
  prompt_if_empty INSTANCE_NAME "Instance name" "docker"
  prompt_if_empty INSTANCE_ID "Instance id" "1"
  prompt_if_empty SYSTEM_ADMIN_USERNAME "System admin username (IdP email/user)"
  prompt_if_empty TENANT_ADMIN_USERNAME "Tenant admin username" "$SYSTEM_ADMIN_USERNAME"
  prompt_if_empty CLIENT_ID "OIDC client id" "muxon-api"
  prompt_if_empty WEB_CLIENT_ID "OIDC client id of the web console" "muxon-web"
  prompt_if_empty DATASOURCE_USERNAME "Datasource username" "muxon"

  if [[ "$PROFILE" == "internal" ]]; then
    # The bundled Keycloak sits behind the gateway, so its public issuer follows the public URL.
    [[ -z "$ISSUER_URI" ]] || die "--issuer-uri needs --profile external"
    ISSUER_URI="${PUBLIC_URL}/realms/muxon-dev"
    BACKCHANNEL_ISSUER_URI="http://keycloak:8085/realms/muxon-dev"
    prompt_if_empty DATASOURCE_URL "JDBC URL" "jdbc:postgresql://postgres:5432/muxon"
  else
    prompt_if_empty ISSUER_URI "Issuer URI (required for external)"
    prompt_if_empty DATASOURCE_URL "JDBC URL (required for external)"
  fi

  [[ -n "$SYSTEM_ADMIN_USERNAME" ]] || die "system admin username is required"
  [[ -n "$ISSUER_URI" ]] || die "issuer URI is required"
  [[ -n "$DATASOURCE_URL" ]] || die "datasource URL is required"
}

phase_secrets() {
  info "Phase: create secrets"
  if [[ "$REGENERATE_SECRETS" -eq 1 ]]; then
    rm -f "${SECRETS_DIR}/muxon-passphrase" \
      "${SECRETS_DIR}/muxon-oidc-secret" \
      "${SECRETS_DIR}/muxon-db-password" \
      "${SECRETS_DIR}/keycloak-admin-password" \
      "${SECRETS_DIR}/muxon-admin-password" \
      "${SECRETS_DIR}/muxon-tenant-admin-password"
  fi
  # create-secrets.sh skips existing files
  sh scripts/create-secrets.sh
  [[ -f "${SECRETS_DIR}/muxon-oidc-secret" ]] || die "missing ${SECRETS_DIR}/muxon-oidc-secret"
  [[ -f "${SECRETS_DIR}/muxon-db-password" ]] || die "missing ${SECRETS_DIR}/muxon-db-password"
  [[ -f "${SECRETS_DIR}/muxon-passphrase" ]] || die "missing ${SECRETS_DIR}/muxon-passphrase"
  if [[ "$PROFILE" == "internal" ]]; then
    [[ -f "${SECRETS_DIR}/keycloak-admin-password" ]] || die "missing ${SECRETS_DIR}/keycloak-admin-password"
    [[ -s "${SECRETS_DIR}/muxon-admin-password" ]] || die "missing ${SECRETS_DIR}/muxon-admin-password"
    [[ -s "${SECRETS_DIR}/muxon-tenant-admin-password" ]] || die "missing ${SECRETS_DIR}/muxon-tenant-admin-password"
  fi
}

phase_render_templates() {
  info "Phase: render templates"
  local oidc_secret oidc_json admin_json tenant_json admin_password tenant_password
  oidc_secret="$(tr -d '\n\r' <"${SECRETS_DIR}/muxon-oidc-secret")"
  [[ -n "$oidc_secret" ]] || die "muxon-oidc-secret is empty"
  oidc_json="$(json_escape "$oidc_secret")"
  admin_json="$(json_escape "$SYSTEM_ADMIN_USERNAME")"
  tenant_json="$(json_escape "$TENANT_ADMIN_USERNAME")"

  cp "$TEMPLATE_CONFIG" "$OUT_CONFIG"
  replace_all "$OUT_CONFIG" "__INSTANCE_NAME__" "$INSTANCE_NAME"
  replace_all "$OUT_CONFIG" "__INSTANCE_ID__" "$INSTANCE_ID"
  replace_all "$OUT_CONFIG" "__SYSTEM_ADMIN_USERNAME__" "$SYSTEM_ADMIN_USERNAME"
  replace_all "$OUT_CONFIG" "__TENANT_ADMIN_USERNAME__" "$TENANT_ADMIN_USERNAME"
  replace_all "$OUT_CONFIG" "__ISSUER_URI__" "$ISSUER_URI"
  replace_all "$OUT_CONFIG" "__BACKCHANNEL_ISSUER_URI__" "$BACKCHANNEL_ISSUER_URI"
  replace_all "$OUT_CONFIG" "__CLIENT_ID__" "$CLIENT_ID"
  replace_all "$OUT_CONFIG" "__DATASOURCE_URL__" "$DATASOURCE_URL"
  replace_all "$OUT_CONFIG" "__DATASOURCE_USERNAME__" "$DATASOURCE_USERNAME"
  require_no_placeholder "$OUT_CONFIG"

  cp "$REALM_TEMPLATE" "$REALM_RUNTIME"
  # Concrete OIDC secret (also exported into Keycloak env by muxon.yml).
  replace_all "$REALM_RUNTIME" '${MUXON_API_CLIENT_SECRET}' "$oidc_json"
  # First-login passwords (temporary in the realm, so Keycloak asks for a new one).
  admin_password="$(tr -d '\n\r' <"${SECRETS_DIR}/muxon-admin-password")"
  tenant_password="$(tr -d '\n\r' <"${SECRETS_DIR}/muxon-tenant-admin-password")"
  replace_all "$REALM_RUNTIME" '${MUXON_ADMIN_PASSWORD}' "$(json_escape "$admin_password")"
  # The operator may pick a name that is also a template name, so mark the admin entry first.
  replace_quoted "$REALM_RUNTIME" "admin@muxon.dev" "__SYSTEM_ADMIN__"
  if [[ "$TENANT_ADMIN_USERNAME" == "$SYSTEM_ADMIN_USERNAME" ]]; then
    # One person holds both roles: drop the separate tenant admin account.
    remove_realm_user "$REALM_RUNTIME" "tenantadmin@muxon.dev"
  else
    replace_all "$REALM_RUNTIME" '${MUXON_TENANT_ADMIN_PASSWORD}' "$(json_escape "$tenant_password")"
    replace_quoted "$REALM_RUNTIME" "tenantadmin@muxon.dev" "$tenant_json"
  fi
  replace_quoted "$REALM_RUNTIME" "__SYSTEM_ADMIN__" "$admin_json"

  # Checked as a pattern, not by name, so a placeholder added later cannot be missed.
  if grep -E '\$\{MUXON_[A-Z_]+\}' "$REALM_RUNTIME" >/dev/null 2>&1; then
    die "Unresolved placeholder(s) remain in $REALM_RUNTIME"
  fi
  chmod 600 "$OUT_CONFIG" 2>/dev/null || true
  info "Wrote $OUT_CONFIG and $REALM_RUNTIME"
}

phase_render_env() {
  # Compose loads compose/.env by itself, so later docker compose commands see the same settings.
  local image_prefix keycloak_image metrics_token compose_profiles="" console_ws_url
  mkdir -p "$CERTS_DIR"
  if [[ -n "$TLS_CERT" ]]; then
    install -m 0644 "$TLS_CERT" "$CERTS_DIR/tls.crt"
    install -m 0600 "$TLS_KEY" "$CERTS_DIR/tls.key"
  fi
  if [[ -f "$CERTS_DIR/tls.crt" && -f "$CERTS_DIR/tls.key" ]]; then
    TLS_MODE="/certs/tls.crt /certs/tls.key"
  fi
  [[ "$PROFILE" != "internal" ]] || compose_profiles="internal"
  console_ws_url="wss://${PUBLIC_URL#https://}/ws/console"
  image_prefix="${MUXON_IMAGE_PREFIX:-$(previous_setting MUXON_IMAGE_PREFIX)}"
  keycloak_image="${KEYCLOAK_IMAGE:-$(previous_setting KEYCLOAK_IMAGE)}"
  metrics_token="${MUXON_METRICS_TOKEN:-$(previous_setting MUXON_METRICS_TOKEN)}"
  cat >"$ENV_FILE" <<EOF
# Written by ./install.sh.
COMPOSE_PROFILES=${compose_profiles}
MUXON_VERSION=${MUXON_VERSION}
MUXON_PUBLIC_HOST=${PUBLIC_HOST}
MUXON_HTTPS_PORT=${HTTPS_PORT}
MUXON_PUBLIC_URL=${PUBLIC_URL}
MUXON_CONSOLE_WS_URL=${console_ws_url}
MUXON_OIDC_AUTHORITY=${ISSUER_URI}
MUXON_WEB_CLIENT_ID=${WEB_CLIENT_ID}
MUXON_TLS=${TLS_MODE}
EOF
  [[ -z "$image_prefix" ]] || echo "MUXON_IMAGE_PREFIX=${image_prefix}" >>"$ENV_FILE"
  [[ -z "$keycloak_image" ]] || echo "KEYCLOAK_IMAGE=${keycloak_image}" >>"$ENV_FILE"
  if [[ -n "$metrics_token" ]]; then
    echo "MUXON_METRICS_TOKEN=${metrics_token}" >>"$ENV_FILE"
    chmod 0600 "$ENV_FILE"
  fi
  info "Wrote $ENV_FILE"
}

phase_compose_up() {
  info "Phase: start Compose (profile=$PROFILE, MUXON_VERSION=$MUXON_VERSION)"
  # An exported value would win over compose/.env.
  export MUXON_VERSION
  docker compose -f "$COMPOSE_FILE" up -d
}

service_health() {
  local container
  container="$(docker compose -f "$COMPOSE_FILE" ps -q "$1" 2>/dev/null)"
  [[ -n "$container" ]] || { echo "missing"; return 0; }
  docker inspect -f '{{.State.Health.Status}}' "$container" 2>/dev/null || echo "unknown"
}

print_first_login() {
  [[ "$PROFILE" == "internal" ]] || return 0
  echo "First login (Keycloak then asks for a new password):"
  echo "  $SYSTEM_ADMIN_USERNAME: password in ${SECRETS_DIR}/muxon-admin-password"
  if [[ "$TENANT_ADMIN_USERNAME" != "$SYSTEM_ADMIN_USERNAME" ]]; then
    echo "  $TENANT_ADMIN_USERNAME: password in ${SECRETS_DIR}/muxon-tenant-admin-password"
  fi
}

phase_health() {
  if [[ "$SKIP_HEALTH" -eq 1 ]]; then
    info "Skipping health check (--skip-health)"
    return 0
  fi
  info "Phase: verify health (timeout ${HEALTH_TIMEOUT_SEC}s)"
  local deadline=$((SECONDS + HEALTH_TIMEOUT_SEC)) service waiting_for=""
  while [[ "$SECONDS" -lt "$deadline" ]]; do
    waiting_for=""
    curl -sf "$HEALTH_URL" >/dev/null 2>&1 || waiting_for="core-services"
    for service in orchestrator console-proxy web; do
      [[ "$(service_health "$service")" == "healthy" ]] || waiting_for="$waiting_for $service"
    done
    # Through the gateway, the way a browser arrives. -k: the certificate may be self-signed.
    curl -skf --noproxy '*' \
      --connect-to "${PUBLIC_HOST}:${HTTPS_PORT}:127.0.0.1:${HTTPS_PORT}" \
      "${PUBLIC_URL}/api/v1/status" >/dev/null 2>&1 || waiting_for="$waiting_for gateway"
    if [[ -z "$waiting_for" ]]; then
      info "Health check OK"
      echo "Muxon Core is up at ${PUBLIC_URL}"
      if [[ "$TLS_MODE" == "internal" ]]; then
        echo "The certificate is self-signed, so the browser warns on the first visit."
      fi
      echo "Logs: docker compose -f $COMPOSE_FILE logs -f"
      return 0
    fi
    sleep 3
  done
  echo "ERROR: not healthy within ${HEALTH_TIMEOUT_SEC}s: ${waiting_for# }" >&2
  echo "Inspect: docker compose -f $COMPOSE_FILE ps -a" >&2
  echo "         docker compose -f $COMPOSE_FILE logs" >&2
  exit 1
}

main() {
  parse_args "$@"
  phase_prerequisites
  collect_inputs
  phase_secrets
  phase_render_templates
  phase_render_env
  if [[ "$RENDER_ONLY" -eq 1 ]]; then
    info "Render-only complete; not starting Compose"
    print_first_login
    exit 0
  fi
  phase_compose_up
  phase_health
  print_first_login
}

# muxon.sh sources this file for its helpers.
if [[ "${BASH_SOURCE[0]}" == "$0" ]]; then
  main "$@"
fi
