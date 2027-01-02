rootProject.name = "muxon-core"

include(
    "libs:core-api",
    "libs:core-persistence",
    "libs:core-plugins",
    "libs:core-proto",
    "libs:core-auth",
    "libs:core-commons",
    "libs:core-customization",
    "libs:core-edge",
    "libs:core-initializer",
    "libs:core-provider",
    "libs:core-worker",
    "libs:plugin-sdk",
    "services:auth-api",
    "services:muxon-initializer",
    "services:core-services",
    "services:orchestrator",
    "services:console-proxy",
    "services:muxon-edge-agent",
    "providers:mock",
    "providers:libvirt",
    "providers:proxmox",
    "samples:sample-plugin",
    "integration-tests"
)
