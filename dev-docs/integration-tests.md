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

### Tests with several copies

The tests in `integration/scaleout` run several copies of Core and the orchestrator on one PostgreSQL and a simulated Proxmox
cluster, and stop, kill, freeze or cut off some of them. They need Docker or Podman, but no images:

```bash
./gradlew :integration-tests:test --tests '*integration.scaleout*'
```

- `OrchestratorProcess` starts an orchestrator from its JAR in a process of its own, with a claim timeout of 6 seconds.
- `SecondCore` starts another copy of Core inside the test.
- `SimulatedDatacenter` stores a provider and requests VMs. `FakePveCluster` records what is built, and can call the test before or
  after a request, for example to kill a worker at that moment.

### Kubernetes tests

`kubernetesTest` renders the Helm chart, installs it on k3s in Docker, signs in through the gateway, creates VMs on a simulated
Proxmox cluster, and kills copies of the services while requests are sent. It takes about 6 minutes and 6 GB of memory. It needs
Docker on Linux, which must allow privileged containers, and `helm` on the path or in `MUXON_ITS_HELM`.

It uses the images `localhost:5000/yorel/<name>:0.1.0` of the local Docker. Build them with `make images-oss` in `muxon-core-build`,
and pull `caddy:2-alpine`, `postgres:18` and `quay.io/keycloak/keycloak:26.4.0`. Then:

```bash
./gradlew :integration-tests:kubernetesTest
```

### Scale test

`MuxonScaleTest` creates the v1 target of 100 tenants and 2,000 VMs through the API, on a simulated
three-node Proxmox cluster (`FakePveCluster`), then times the reads the console makes. No hypervisor is
needed. The `test` task leaves it out. A full-size run takes about 20 minutes on 4 CPUs:

```bash
./gradlew :integration-tests:scaleTest
```

It builds on the same images as the other integration tests. The containers reach the simulated cluster
on the gateway address of their Docker network, so the test machine's firewall must allow that. The
report is written to `integration-tests/build/reports/scale/report.md`.

| Variable | Default | Meaning |
|---|---|---|
| `MUXON_SCALE_TENANTS` | 100 | Tenants to create |
| `MUXON_SCALE_VMS` | 2000 | VMs, spread evenly over the tenants |
| `MUXON_SCALE_CLIENTS` | 8 | Requests sent at the same time |
| `MUXON_SCALE_READ_SAMPLES` | 200 | Requests per kind of read |
| `MUXON_SCALE_PVE_TASK_MS` | 0 | How long each simulated Proxmox task takes |
| `MUXON_SCALE_READ_P95_MS` | 2000 | The test fails when a read is slower than this at the 95th percentile |
| `MUXON_SCALE_PROVISION_TIMEOUT_MIN` | 90 | How long to wait for all VMs to be created |
| `MUXON_ITS_ORCHESTRATORS` | 1 | Orchestrators to start, here and in the other tests that use the images |

The run fails when a request fails, a VM does not reach `ACTIVE`, a tenant sees the wrong number of VMs
or a read is over its budget. The simulated cluster answers at once unless told otherwise, so the times
are Muxon's own. A real cluster is slower.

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
