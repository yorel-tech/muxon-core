#!/usr/bin/env bash
# Muxon Core Compose operations (kit root): backup, restore and upgrade of an install made by ./install.sh.
set -euo pipefail

CALLER_DIR="$PWD"
# Shares the installer's helpers and health check. Sourcing it also changes to the kit root.
# shellcheck source=install.sh
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/install.sh"
# An exported value, even an empty one, would win over compose/.env.
unset MUXON_VERSION

PROJECT="${COMPOSE_PROJECT_NAME:-muxon}"
HELPER_IMAGE="${MUXON_HELPER_IMAGE:-caddy:2-alpine}"
BACKUP_FORMAT=1
DATABASES=(muxon keycloak)
# What belongs to one install, relative to the kit root.
INSTALL_FILES=(secrets certs initial-config.yaml compose/.env compose/keycloak/realm-muxon-dev.runtime.json compose/enterprise.yml)
# Services that write to the database or the shared files.
WRITERS=(core-services orchestrator console-proxy keycloak)

WORK_DIR=""
PARTIAL_FILE=""
FAILURE_HINT=""
STOPPED=()

usage() {
  cat <<'USAGE'
Usage: ./muxon.sh <command> [options]

  backup                      Save the database, secrets, settings and uploaded files to one archive
    -o, --output PATH         Archive file or directory (default: backups/ in the kit)
    --stop                    Stop the Muxon services while copying, so database and files match exactly
    --skip-content            Leave out uploaded images and content libraries
    --without-database        Required with an external database, which you back up yourself

  restore FILE                Replace this install with the contents of a backup
    --yes                     Do not ask for confirmation
    --no-safety-backup        Do not back up the current install first
    --no-start                Restore the data but do not start the services
    --skip-health             Do not wait for the services to become healthy

  upgrade                     Back up, then move the install to this kit's version
    --from DIR                The kit directory of the current install, when this is a newly unpacked kit
    --version TAG             Image tag (default: contents of VERSION)
    --skip-backup             Do not back up first
    --without-database        Required with an external database, which you back up yourself
    --skip-health             Do not wait for the services to become healthy

A backup holds every secret of the install. Store it where only administrators can read it.
USAGE
}

cleanup() {
  local status=$?
  if [[ ${#STOPPED[@]} -gt 0 ]]; then
    dc start "${STOPPED[@]}" >&2 || echo "ERROR: could not restart: ${STOPPED[*]}" >&2
  fi
  [[ -z "$WORK_DIR" ]] || rm -rf "$WORK_DIR"
  [[ -z "$PARTIAL_FILE" ]] || rm -f "$PARTIAL_FILE"
  [[ "$status" -eq 0 || -z "$FAILURE_HINT" ]] || echo "$FAILURE_HINT" >&2
  return "$status"
}

dc() {
  local files=(-f "$COMPOSE_FILE")
  # The Enterprise upgrade copies its overlay next to the Core file.
  [[ ! -f compose/enterprise.yml ]] || files+=(-f compose/enterprise.yml)
  docker compose "${files[@]}" "$@"
}

absolute_path() {
  case "$1" in
    /*) printf '%s' "$1" ;;
    *) printf '%s/%s' "$CALLER_DIR" "$1" ;;
  esac
}

require_tools() {
  local tool
  for tool in docker tar sha256sum awk sed; do
    have_cmd "$tool" || die "$tool is required"
  done
  docker info >/dev/null 2>&1 || die "cannot talk to Docker daemon (start Docker or fix permissions)"
  docker compose version >/dev/null 2>&1 || die "docker compose v2 is required"
}

is_installed() {
  [[ -f "$ENV_FILE" && -f "$OUT_CONFIG" && -s "$SECRETS_DIR/muxon-passphrase" ]]
}

require_install() {
  is_installed || die "no Muxon install here (missing $ENV_FILE, $OUT_CONFIG or $SECRETS_DIR/muxon-passphrase)"
}

uses_bundled_database() {
  [[ ",$(previous_setting COMPOSE_PROFILES)," == *,internal,* ]]
}

start_database() {
  dc up -d --wait postgres >&2 || die "the bundled PostgreSQL did not start"
}

volume_exists() {
  docker volume inspect "${PROJECT}_$1" >/dev/null 2>&1
}

# --- backup -----------------------------------------------------------------

# do_backup OUTPUT STOP SKIP_CONTENT WITHOUT_DATABASE LABEL
do_backup() {
  local output="$1" stop="$2" skip_content="$3" without_database="$4" label="$5"
  local database=none db service volume file target
  local -a present=()

  if uses_bundled_database; then
    database=bundled
  elif [[ "$without_database" -ne 1 ]]; then
    die "this install uses an external database. Back it up with your own tools, then add --without-database"
  fi

  umask 077
  if [[ -z "$output" ]]; then
    output="$PWD/backups/"
    mkdir -p "$output"
  fi
  if [[ -d "$output" || "$output" == */ ]]; then
    mkdir -p "$output"
    output="${output%/}/muxon-${label}-$(date -u +%Y%m%dT%H%M%SZ).tar.gz"
  fi
  [[ ! -e "$output" ]] || die "$output already exists"
  mkdir -p "$(dirname "$output")"
  # Next to the result: it needs the same space, and /tmp is often small.
  WORK_DIR="$(mktemp -d "$(dirname "$output")/.muxon-work.XXXXXX")"
  mkdir "$WORK_DIR/db" "$WORK_DIR/volumes"

  if [[ "$database" == bundled ]]; then
    start_database
  fi
  if [[ "$stop" -eq 1 ]]; then
    for service in "${WRITERS[@]}"; do
      [[ -z "$(dc ps -q --status running "$service" 2>/dev/null)" ]] || STOPPED+=("$service")
    done
    if [[ ${#STOPPED[@]} -gt 0 ]]; then
      info "Stopping ${STOPPED[*]}" >&2
      dc stop "${STOPPED[@]}" >&2
    fi
  fi

  if [[ "$database" == bundled ]]; then
    for db in "${DATABASES[@]}"; do
      info "Dumping database $db" >&2
      dc exec -T postgres pg_dump -U muxon -Fc "$db" >"$WORK_DIR/db/$db.dump" ||
        die "could not dump database $db"
    done
  fi

  info "Copying secrets and settings" >&2
  for file in "${INSTALL_FILES[@]}"; do
    [[ ! -e "$file" ]] || present+=("$file")
  done
  tar -cf "$WORK_DIR/files.tar" "${present[@]}"

  local -a volumes=(gateway_data)
  [[ "$skip_content" -eq 1 ]] || volumes+=(app_data)
  for volume in "${volumes[@]}"; do
    volume_exists "$volume" || continue
    info "Copying volume $volume" >&2
    docker run --rm -v "${PROJECT}_${volume}:/data:ro" --entrypoint tar "$HELPER_IMAGE" \
      -C /data -cf - . >"$WORK_DIR/volumes/$volume.tar" || die "could not copy volume $volume"
  done

  target="$(previous_setting MUXON_VERSION)"
  cat >"$WORK_DIR/manifest" <<MANIFEST
format=${BACKUP_FORMAT}
created=$(date -u +%Y-%m-%dT%H:%M:%SZ)
version=${target}
database=${database}
content=$([[ "$skip_content" -eq 1 ]] && echo no || echo yes)
MANIFEST
  (cd "$WORK_DIR" && find . -type f ! -name SHA256SUMS -print0 | sort -z | xargs -0 sha256sum >SHA256SUMS)
  PARTIAL_FILE="$output.partial"
  tar -C "$WORK_DIR" -czf "$PARTIAL_FILE" .
  mv "$PARTIAL_FILE" "$output"
  PARTIAL_FILE=""
  rm -rf "$WORK_DIR"
  WORK_DIR=""

  if [[ ${#STOPPED[@]} -gt 0 ]]; then
    info "Starting ${STOPPED[*]}" >&2
    dc start "${STOPPED[@]}" >&2
    STOPPED=()
  fi
  BACKUP_FILE="$output"
}

cmd_backup() {
  local output="" stop=0 skip_content=0 without_database=0
  while [[ $# -gt 0 ]]; do
    case "$1" in
      -o | --output)
        [[ -n "${2:-}" ]] || die "missing value for $1"
        output="$(absolute_path "$2")"
        shift 2
        ;;
      --stop) stop=1; shift ;;
      --skip-content) skip_content=1; shift ;;
      --without-database) without_database=1; shift ;;
      *) die "unknown argument: $1 (try --help)" ;;
    esac
  done
  require_tools
  require_install
  do_backup "$output" "$stop" "$skip_content" "$without_database" backup
  info "Backup written to $BACKUP_FILE"
  echo "It holds every secret of this install. Keep a copy on another machine."
  [[ "$without_database" -eq 0 ]] || echo "The database is NOT in this backup."
}

# --- restore ----------------------------------------------------------------

manifest_value() {
  sed -n "s/^$1=//p" "$WORK_DIR/manifest" | head -n 1
}

psql_admin() {
  dc exec -T postgres psql -U muxon -d postgres -v ON_ERROR_STOP=1 -q "$@"
}

restore_database() {
  local db password
  start_database
  # An existing database volume keeps its old password; align it with the restored secret.
  password="$(tr -d '\n\r' <"$SECRETS_DIR/muxon-db-password")"
  printf "ALTER ROLE muxon PASSWORD '%s';\n" "${password//\'/\'\'}" | psql_admin >&2 ||
    die "could not set the database password"
  for db in "${DATABASES[@]}"; do
    info "Restoring database $db"
    psql_admin -c "DROP DATABASE IF EXISTS $db WITH (FORCE)" </dev/null
    psql_admin -c "CREATE DATABASE $db" </dev/null
    dc exec -T postgres pg_restore -U muxon -d "$db" --exit-on-error <"$WORK_DIR/db/$db.dump" ||
      die "could not restore database $db"
  done
}

restore_volume() {
  local volume="$1" archive="$2"
  if ! volume_exists "$volume"; then
    # Labelled the way Compose labels its own volumes, so that it adopts this one.
    docker volume create --label "com.docker.compose.project=$PROJECT" \
      --label "com.docker.compose.volume=$volume" "${PROJECT}_${volume}" >/dev/null
  fi
  info "Restoring volume $volume"
  docker run --rm -i -v "${PROJECT}_${volume}:/data" --entrypoint sh "$HELPER_IMAGE" \
    -c 'find /data -mindepth 1 -delete && tar -C /data -xf -' <"$archive" ||
    die "could not restore volume $volume"
}

load_health_settings() {
  PROFILE=external
  if uses_bundled_database; then PROFILE=internal; fi
  PUBLIC_HOST="$(previous_setting MUXON_PUBLIC_HOST)"
  HTTPS_PORT="$(previous_setting MUXON_HTTPS_PORT)"
  PUBLIC_URL="$(previous_setting MUXON_PUBLIC_URL)"
  TLS_MODE="$(previous_setting MUXON_TLS)"
}

cmd_restore() {
  local archive="" yes=0 safety=1 start=1 reply database volume_tar without_database=0
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --yes) yes=1; shift ;;
      --no-safety-backup) safety=0; shift ;;
      --no-start) start=0; shift ;;
      --skip-health) SKIP_HEALTH=1; shift ;;
      -*) die "unknown argument: $1 (try --help)" ;;
      *)
        [[ -z "$archive" ]] || die "give one backup file"
        archive="$(absolute_path "$1")"
        shift
        ;;
    esac
  done
  [[ -n "$archive" ]] || die "usage: ./muxon.sh restore FILE"
  [[ -r "$archive" ]] || die "cannot read $archive"
  require_tools

  if [[ "$yes" -ne 1 ]]; then
    read -r -p "This replaces the database, secrets and settings of this install. Type yes to continue: " reply || true
    [[ "${reply:-}" == yes ]] || die "not confirmed; nothing was changed"
  fi

  # Kept apart from the safety backup, which uses its own work directory.
  if [[ "$safety" -eq 1 ]] && is_installed; then
    info "Backing up the current install first"
    uses_bundled_database || without_database=1
    do_backup "" 0 0 "$without_database" before-restore
    info "Current install saved to $BACKUP_FILE"
    FAILURE_HINT="The install as it was is saved in $BACKUP_FILE"
  fi

  umask 077
  WORK_DIR="$(mktemp -d "$PWD/.muxon-work.XXXXXX")"
  tar -xzf "$archive" -C "$WORK_DIR" || die "$archive is not a readable backup"
  [[ -f "$WORK_DIR/manifest" && -f "$WORK_DIR/SHA256SUMS" && -f "$WORK_DIR/files.tar" ]] ||
    die "$archive is not a Muxon backup"
  [[ "$(manifest_value format)" == "$BACKUP_FORMAT" ]] ||
    die "this kit cannot read backup format '$(manifest_value format)'"
  (cd "$WORK_DIR" && sha256sum --check --quiet SHA256SUMS >&2) || die "$archive is damaged; nothing was changed"
  database="$(manifest_value database)"
  if [[ "$database" == bundled ]]; then
    local db
    for db in "${DATABASES[@]}"; do
      [[ -s "$WORK_DIR/db/$db.dump" ]] || die "$archive lacks the $db database; nothing was changed"
    done
  fi

  info "Stopping Muxon"
  if is_installed; then
    COMPOSE_PROFILES=internal dc down --remove-orphans >&2
  fi
  info "Restoring secrets and settings"
  # The Enterprise overlay comes back only if the backup is of an Enterprise install.
  rm -rf "$SECRETS_DIR" "$CERTS_DIR" compose/enterprise.yml
  tar -xf "$WORK_DIR/files.tar"
  mkdir -p "$CERTS_DIR"
  require_install

  [[ "$database" != bundled ]] || restore_database
  for volume_tar in "$WORK_DIR"/volumes/*.tar; do
    [[ -f "$volume_tar" ]] || continue
    restore_volume "$(basename "$volume_tar" .tar)" "$volume_tar"
  done
  [[ "$database" == bundled ]] ||
    echo "The backup holds no database. Restore your external database to the same point in time."
  info "Restored version $(manifest_value version) from $(manifest_value created)"

  if [[ "$start" -eq 0 ]]; then
    echo "Start it with: docker compose -f $COMPOSE_FILE up -d"
    return 0
  fi
  dc up -d
  load_health_settings
  phase_health
}

# --- upgrade ----------------------------------------------------------------

is_release() {
  [[ "$1" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
}

set_setting() {
  local key="$1" value="$2" tmp
  tmp="$(mktemp)"
  KEY="$key" VALUE="$value" awk '
    BEGIN { k = ENVIRON["KEY"] "="; v = ENVIRON["VALUE"] }
    index($0, k) == 1 { print k v; found = 1; next }
    { print }
    END { if (!found) print k v }
  ' "$ENV_FILE" >"$tmp"
  # Keeps the file's own permissions.
  cat "$tmp" >"$ENV_FILE"
  rm -f "$tmp"
}

adopt_install() {
  local from="$1" file
  [[ -d "$from" ]] || die "$from is not a directory"
  from="$(cd "$from" && pwd)"
  [[ "$from" != "$PWD" ]] || die "--from is this kit; leave it out to upgrade in place"
  [[ -f "$from/$ENV_FILE" && -f "$from/$OUT_CONFIG" && -s "$from/$SECRETS_DIR/muxon-passphrase" ]] ||
    die "no Muxon install in $from"
  # A second run after a failed one finds the same install already copied.
  if [[ -s "$SECRETS_DIR/muxon-passphrase" ]] &&
    ! cmp -s "$SECRETS_DIR/muxon-passphrase" "$from/$SECRETS_DIR/muxon-passphrase"; then
    die "this kit already holds a different install; not overwriting it"
  fi
  info "Copying secrets and settings from $from"
  for file in "${INSTALL_FILES[@]}"; do
    [[ -e "$from/$file" ]] || continue
    # An overlay already put into the new kit is newer than the old one.
    [[ "$file" != compose/enterprise.yml || ! -f "$file" ]] || continue
    if [[ -d "$from/$file" ]]; then
      mkdir -p "$file"
      cp -a "$from/$file/." "$file/"
    else
      cp -a "$from/$file" "$file"
    fi
  done
}

pull_images() {
  local target="$1" images image
  images="$(MUXON_VERSION="$target" dc config --images)" || die "could not read the Compose file"
  info "Fetching images for $target"
  while IFS= read -r image; do
    [[ -n "$image" ]] || continue
    # Images built on this host are in no registry.
    docker pull -q "$image" >/dev/null 2>&1 || docker image inspect "$image" >/dev/null 2>&1 ||
      die "cannot get $image; nothing was upgraded"
  done <<<"$images"
}

cmd_upgrade() {
  local from="" target="" backup=1 without_database=0 current
  while [[ $# -gt 0 ]]; do
    case "$1" in
      --from)
        [[ -n "${2:-}" ]] || die "missing value for --from"
        from="$(absolute_path "$2")"
        shift 2
        ;;
      --version)
        [[ -n "${2:-}" ]] || die "missing value for --version"
        target="$2"
        shift 2
        ;;
      --skip-backup) backup=0; shift ;;
      --without-database) without_database=1; shift ;;
      --skip-health) SKIP_HEALTH=1; shift ;;
      *) die "unknown argument: $1 (try --help)" ;;
    esac
  done
  require_tools
  if [[ -z "$target" && -f "$VERSION_FILE" ]]; then
    target="$(tr -d '[:space:]' <"$VERSION_FILE")"
  fi
  [[ -n "$target" ]] || die "give the new version with --version"
  [[ "$target" =~ ^[A-Za-z0-9._+-]+$ ]] || die "--version contains unsupported characters"

  [[ -z "$from" ]] || adopt_install "$from"
  require_install
  current="$(previous_setting MUXON_VERSION)"
  if is_release "$current" && is_release "$target" && [[ "$current" != "$target" ]] &&
    [[ "$(printf '%s\n%s\n' "$current" "$target" | sort -V | head -n 1)" == "$target" ]]; then
    die "$target is older than $current. Database changes cannot be undone; restore a backup instead"
  fi
  if [[ "$backup" -eq 1 && "$without_database" -ne 1 ]] && ! uses_bundled_database; then
    die "this install uses an external database. Back it up with your own tools, then add --without-database"
  fi

  pull_images "$target"
  BACKUP_FILE=""
  if [[ "$backup" -eq 1 ]]; then
    info "Backing up before the upgrade"
    do_backup "" 0 0 "$without_database" before-upgrade
    info "Backup written to $BACKUP_FILE"
  fi

  info "Upgrading from ${current:-unknown} to $target"
  set_setting MUXON_VERSION "$target"
  # A newer release may need a secret that older installs lack. Existing files are kept.
  sh scripts/create-secrets.sh >/dev/null
  load_health_settings
  if ! (dc up -d && phase_health); then
    echo "ERROR: the upgrade to $target did not come up." >&2
    if [[ -n "$BACKUP_FILE" ]]; then
      echo "To go back: ./muxon.sh restore $BACKUP_FILE" >&2
    fi
    exit 1
  fi
  info "Upgrade to $target finished"
}

muxon_main() {
  trap cleanup EXIT
  local command="${1:-}"
  [[ $# -eq 0 ]] || shift
  case "$command" in
    backup) cmd_backup "$@" ;;
    restore) cmd_restore "$@" ;;
    upgrade) cmd_upgrade "$@" ;;
    -h | --help | help) usage ;;
    "") usage >&2; exit 2 ;;
    *) die "unknown command: $command (try --help)" ;;
  esac
}

muxon_main "$@"
