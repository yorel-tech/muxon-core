# Bootstrap initializer (developer notes)

The **muxon-initializer** JAR runs before **core-services** to:

- Read **`initial-config.yaml`**
- Read **secret files** (passphrase, OIDC client secret, DB password)
- Run **Flyway** migrations
- Seed initial IdP / tenant data
- Write generated Spring configuration under **`/etc/muxon/`** as **per-service** files:
  - `core-services-application.yaml`
  - `orchestrator-application.yaml`
  - `console-proxy-application.yaml`

Each service loads only its own generated file via `--spring.config.additional-location=optional:file:/etc/muxon/<service>-application.yaml`.

## Enterprise bootstrap

Enterprise runs a separate init step, **`nexus-initializer`**, which:

- Invokes the OSS initializer logic first (Flyway OSS + seed + the three OSS config files)
- Then runs enterprise migrations and writes `nexus-services-application.yaml`

## Admin installation guides

End-to-end installation (Docker, Kubernetes/Helm, appliance, cloud-init) is documented for operators in:

- [install-core.md](../../../muxon-docs/admin-guide/install-core.md)
- [install-nexus.md](../../../muxon-docs/admin-guide/install-nexus.md)

## Docker (compose)

Use [compose/muxon.yml](../compose/muxon.yml) with **secrets** and **configs** (not raw `environment:` for passwords).

## Kubernetes

The **muxon-core** Helm chart renders a **ConfigMap** for `initial-config.yaml` and runs bootstrap in **one job for each release**. An **init container** of every service runs the initializer with `--config-only`: it waits until that job has migrated the database, and then only writes the config files. It never changes the database, and it also works when a newer release has already migrated the database.

The chart writes the file from its values. Pass a whole file with:

```bash
helm install muxon ./deploy/helm/muxon-core -n muxon \
  --set-file bootstrap.initialConfigYaml=./initial-config.yaml
```

For the **muxon-nexus** parent chart, use:

```bash
--set-file muxon-core.bootstrap.initialConfigYaml=./initial-config.yaml
```
