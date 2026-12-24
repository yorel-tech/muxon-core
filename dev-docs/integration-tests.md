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

No hypervisor is behind these tests. The orchestrator accepts a Libvirt provider after checking its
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

Pull requests in this repository do not run them. See `muxon-docs/admin-guide/ci.md`.
