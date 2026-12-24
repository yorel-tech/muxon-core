# Integration tests

## Local

```bash
cd muxon-core/integration-tests
DOCKER_HOST=unix:///run/user/1000/podman/podman.sock ../gradlew test --tests "com.yorel.muxon.tests.IntegrationTestSuite"
```

This runs tests in order:

1. InfraDeployer — starts infrastructure (Testcontainers)
2. TenantTests — integration tests
3. InfraCleanup — stops infrastructure

Or run all tests with ordering:

```bash
DOCKER_HOST=unix:///run/user/1000/podman/podman.sock ../gradlew test
```

### Prerequisites

```bash
./gradlew :services:core-services:bootJar --no-daemon
./gradlew :services:muxon-initializer:bootJar --no-daemon
docker build -t muxon-core-services:test -f services/core-services/Dockerfile .
./gradlew :services:orchestrator:bootJar --no-daemon
docker build -t muxon-orchestrator:test -f services/orchestrator/Dockerfile .
```

Prefer pulling a CI-published image when available:

```bash
docker pull ghcr.io/<owner>/yorel/core-services:main
docker tag ghcr.io/<owner>/yorel/core-services:main muxon-core-services:test
docker pull ghcr.io/<owner>/yorel/orchestrator:main
docker tag ghcr.io/<owner>/yorel/orchestrator:main muxon-orchestrator:test
```

### Proxmox tests

`ProxmoxVmTests` creates VMs with one and several disks through the Muxon API and checks them on a real
Proxmox server. The `test` task leaves it out. It has a task of its own:

```bash
export MUXON_ITS_PROXMOX_ENDPOINT=https://<address>:8006
export MUXON_ITS_PROXMOX_USERNAME=root@pam
export MUXON_ITS_PROXMOX_PASSWORD=...
export MUXON_ITS_PROXMOX_TLS_FINGERPRINT=...   # SHA-256, as Proxmox shows it under Certificates
DOCKER_HOST=unix:///run/user/1000/podman/podman.sock ./gradlew :integration-tests:proxmoxTest
```

Use a Proxmox server that you can throw away. It can be a VM with nested virtualization. It needs the
`local-lvm` storage, a `local` storage that accepts import content, the `vmbr0` bridge, and about 7 GB of
free disk space. The containers must be able to reach the address, so do not use `127.0.0.1`. An API token
does not work, because Proxmox does not accept one for image uploads.

The storage class placement test adds a directory storage under `/var/lib/its-*` and removes it from the
Proxmox configuration afterwards, so the user needs permission to manage storage.

The tests delete the VMs they create. The copied template images stay in `local`, because the containers
stop before Muxon removes them. The tests fail, and are not skipped, when a setting is missing.

### Without a hypervisor

No hypervisor is behind the other tests. The orchestrator accepts a Libvirt provider after checking its
settings only, so VMs are created but never run, and starting or stopping one is not covered.

### Debugging

```bash
podman system service --time=0 --log-level debug
```

## GitHub Actions

The private `muxon-enterprise` repository runs these tests with `.github/workflows/integration-tests.yml`,
on a self-hosted runner: after every merge to its `main`, every night against Core `main`, and on demand
for any Core branch. A run is green only when tests ran, all passed and none were skipped, so do not
leave a test disabled.

Each of these runs also creates a Proxmox server in the lab's Muxon, runs `proxmoxTest` against it and
deletes it.

Pull requests in this repository do not run them. See `muxon-docs/admin-guide/ci.md`.
