# Muxon Core — Docker Compose install kit

This kit installs Muxon Core with Docker Compose. You can use the guided script or the manual steps below (same order).

**Requirements:** 64-bit x86 host, Docker Engine 24+, Docker Compose v2, OpenSSL, curl. About 6 GB RAM recommended for the internal (bundled Postgres + Keycloak) profile. Port 443 must be free, or choose another with `--https-port`.

## What runs

| Service | Role |
|---------|------|
| `gateway` | HTTPS entry point, the only port open to the network |
| `web` | Web console |
| `core-services` | REST API |
| `orchestrator` | Worker that carries out VM, storage and content jobs on the hypervisors |
| `console-proxy` | Relays VM consoles to the browser |
| `bootstrap` | Runs once per start: migrates the database and writes the service config, then exits |
| `postgres`, `keycloak` | Bundled database and IdP (internal profile only) |

## Guided install (recommended)

```bash
./install.sh
```

Non-interactive example (internal profile):

```bash
./install.sh --non-interactive \
  --profile internal \
  --public-host muxon.example.com \
  --admin-user admin@example.com
```

`--public-host` is the name or IP address that browsers will use for this server. Choose it before the first install: sign-in is tied to it. The default, `localhost`, only works in a browser on the server itself.

Then open `https://<public host>`. The certificate is self-signed unless you pass your own with `--tls-cert` and `--tls-key`, so the browser warns on the first visit.

Flags: `--help` lists all options. `--render-only` creates secrets and rendered config/realm without starting Compose. `--regenerate-secrets` overwrites existing secret files.

## Manual steps

### 1. Prerequisites

```bash
docker version
docker compose version
openssl version
curl --version
```

### 2. Create secrets

```bash
./scripts/create-secrets.sh
```

Creates `secrets/` (mode 600 files):

| File | Purpose |
|------|---------|
| `muxon-passphrase` | Encryption passphrase |
| `muxon-oidc-secret` | OIDC client secret for `muxon-api` |
| `muxon-db-password` | PostgreSQL / app DB password |
| `keycloak-admin-password` | Keycloak admin console (internal profile) |
| `muxon-admin-password` | First Muxon login of the system admin (internal profile) |
| `muxon-tenant-admin-password` | First Muxon login of the tenant admin, if it is a different user (internal profile) |

Do **not** put these values into `initial-config.yaml` for runtime auth.

### 3. Render templates (placeholders)

Copy and substitute placeholders, or run `./install.sh --render-only`.

**`compose/initial-config.yaml.template` → `initial-config.yaml` (kit root)**

| Placeholder | Source |
|-------------|--------|
| `__INSTANCE_NAME__` | Operator input (default `docker`) |
| `__INSTANCE_ID__` | Operator input (default `1`) |
| `__SYSTEM_ADMIN_USERNAME__` | Operator input (must exist in IdP) |
| `__TENANT_ADMIN_USERNAME__` | Operator input (default: same as system admin) |
| `__ISSUER_URI__` | Internal: `https://<public host>/realms/muxon-dev`; else your IdP issuer |
| `__BACKCHANNEL_ISSUER_URI__` | Internal: `http://keycloak:8085/realms/muxon-dev`; else empty |
| `__CLIENT_ID__` | Default `muxon-api` |
| `__DATASOURCE_URL__` | Internal: `jdbc:postgresql://postgres:5432/muxon` |
| `__DATASOURCE_USERNAME__` | Default `muxon` |
| `clientSecret` / `password` | Leave as placeholders — real values from secret files |

**`compose/keycloak/realm-muxon-dev.json` → `compose/keycloak/realm-muxon-dev.runtime.json`**

| Value in template | Replaced with |
|-------------------|---------------|
| `${MUXON_API_CLIENT_SECRET}` | Contents of `secrets/muxon-oidc-secret` |
| `${MUXON_ADMIN_PASSWORD}` | Contents of `secrets/muxon-admin-password` |
| `${MUXON_TENANT_ADMIN_PASSWORD}` | Contents of `secrets/muxon-tenant-admin-password` |
| Primary admin `username` / `email` (`admin@muxon.dev`) | Same as `__SYSTEM_ADMIN_USERNAME__` |
| Tenant admin `username` / `email` (`tenantadmin@muxon.dev`) | Same as `__TENANT_ADMIN_USERNAME__`. If that is the system admin, delete this user from the file instead |

The kit has no built-in login. Both passwords are random and temporary: Keycloak asks for a new one at first login. Keycloak **admin console** password is only in `secrets/keycloak-admin-password`.

**`compose/.env`** (Compose loads it by itself; it holds no secrets)

| Key | Value |
|-----|-------|
| `COMPOSE_PROFILES` | `internal` for the bundled Postgres and Keycloak, empty for external ones |
| `MUXON_VERSION` | Contents of `VERSION` |
| `MUXON_PUBLIC_HOST` | Name or IP that browsers use, lower case |
| `MUXON_HTTPS_PORT` | `443` |
| `MUXON_PUBLIC_URL` | `https://<public host>`, plus `:<port>` when it is not 443 |
| `MUXON_CONSOLE_WS_URL` | `wss://<public host>/ws/console`, with the same port |
| `MUXON_OIDC_AUTHORITY` | Same as `__ISSUER_URI__` |
| `MUXON_WEB_CLIENT_ID` | `muxon-web`, or your IdP's client for the console |
| `MUXON_TLS` | `internal` for a self-signed certificate, or `/certs/tls.crt /certs/tls.key` |

For your own certificate, put `tls.crt` and `tls.key` in `certs/` at the kit root. Create that directory even when it stays empty.

With an external IdP, register a public client for the console with the redirect address `<public URL>/auth/callback` and the web origin `<public URL>`.

### 4. Start Compose

```bash
docker compose -f compose/muxon.yml up -d
```

### 5. Verify

```bash
docker compose -f compose/muxon.yml ps
curl -sS http://127.0.0.1:8080/actuator/health
docker compose -f compose/muxon.yml logs -f core-services
```

`bootstrap` should show `Exited (0)` and the others `Up`. The API port 8080 is open on this host only; other machines reach the API at `https://<public host>/api/v1`.

Add more users in the bundled Keycloak at `https://<public host>/admin`: sign in as `admin` with the password in `secrets/keycloak-admin-password` and switch to the `muxon-dev` realm.

### 6. Back up, restore and upgrade

`./muxon.sh` works on an install made by `./install.sh`. Run it on the server, as a user who can use Docker.

**Back up**

```bash
./muxon.sh backup                          # writes backups/muxon-backup-<time>.tar.gz
./muxon.sh backup -o /mnt/nas/muxon/       # or to another directory or file name
```

The archive holds the `muxon` and `keycloak` databases, `secrets/`, `certs/`, `initial-config.yaml`, `compose/.env`, the Keycloak realm file, the uploaded images and content libraries, and the gateway's certificates. It contains every secret of the install, so copy it to another machine that only administrators can read. Muxon keeps no schedule and removes no old backups; use `cron` or your backup tool for that.

- Muxon keeps running during a backup. Add `--stop` to stop its services while the data is copied, so that the database and the files match exactly. Jobs that are running are interrupted.
- `--skip-content` leaves out uploaded images and content libraries, for a much smaller archive.
- With an external database, back up the database and the IdP with their own tools and add `--without-database`.
- Virtual machines and their disks live on the hypervisor and are not part of this backup.

**Restore**

```bash
./muxon.sh restore /mnt/nas/muxon/muxon-backup-20260101T020000Z.tar.gz
```

This replaces the database, secrets and settings of the install in this kit, after asking you to confirm. It first saves what is there to `backups/muxon-before-restore-<time>.tar.gz`. On a new server, unpack the kit, then run the same command; no `./install.sh` is needed. The restored install keeps its public address and image version.

**Upgrade**

Unpack the new kit next to the old one and point it at the old one:

```bash
cd new-kit
./muxon.sh upgrade --from ../old-kit
```

This copies the install's files into the new kit, fetches the new images, backs up, and starts the new version. If an image cannot be fetched, nothing is upgraded. If the new version does not become healthy, the command prints the `restore` command that goes back. Upgrades interrupt running jobs, and downgrades between release numbers are refused because database changes cannot be undone. Keep using the new kit afterwards.

To move to another image tag with the same kit, run `./muxon.sh upgrade --version <tag>`.

Keep `secrets/`, `instanceName` and `instanceId` unchanged. Together they form the key that decrypts the stored credentials.

### 7. Uninstall

```bash
docker compose -f compose/muxon.yml down
# add -v to destroy the database, uploaded images and certificates (destructive)
```

## Metrics

Muxon publishes Prometheus metrics at `https://<your address>/metrics`. Nothing can read them until you set
a token:

```bash
echo "MUXON_METRICS_TOKEN=$(openssl rand -hex 32)" >> compose/.env
docker compose -f compose/muxon.yml up -d core-services gateway
```

Then point Prometheus at it:

```yaml
scrape_configs:
  - job_name: muxon
    scheme: https
    authorization:
      credentials: <the token>
    static_configs:
      - targets: ['<your address>']
```

With the self-signed certificate, also set `tls_config`. Alerts and where they are sent are set up in the
console under **Alerts**.

## Layout

```text
.
  INSTALL.md
  install.sh
  muxon.sh                # backup, restore, upgrade
  VERSION                 # default image tag (MUXON_VERSION)
  compose/muxon.yml
  compose/.env                                   # generated
  compose/gateway/Caddyfile
  compose/postgres/init-keycloak.sql
  compose/initial-config.yaml.template
  compose/keycloak/realm-muxon-dev.json          # pristine
  compose/keycloak/realm-muxon-dev.runtime.json  # generated
  scripts/create-secrets.sh
  secrets/                                       # generated
  certs/                                         # generated; your own certificate, if any
  initial-config.yaml                            # generated
  backups/                                       # generated by ./muxon.sh
```
