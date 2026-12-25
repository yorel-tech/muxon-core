# Network Provider SPI — Developer Guide

How to implement (or stub) networking for a Muxon infrastructure provider.
Sources: `libs/core-provider/.../providers/network/`, OpenSpec change `implement-proxmox-networking`.

## Contracts

| Contract | File | What it covers |
|---|---|---|
| `NetworkProvider` | `network/NetworkProvider.java` | Subnet segment lifecycle, NIC resolution, NIC policy, capabilities, fabric validation, observed state |
| `ResolvedNicAttachment` | `network/ResolvedNicAttachment.java` | Enriched NIC result: kind (`NETWORK` legacy / `BRIDGE` / `VNET`), name, VLAN tag, model, MAC, firewall flag, rate limit, MTU, provider metadata |
| `NetworkCapabilities` | `network/NetworkCapabilities.java` | Advertised modes (`supportsMode("SDN" \| "BRIDGE_VLAN")`), zone/bridge types, address-service modes |
| `FabricValidationRequest/Result` | `network/FabricValidation*.java` | Per-node usability check with diagnostics, no secrets |
| `ObservedNetworkState` | `network/ObservedNetworkState.java` | Existence/convergence/fingerprint read for reconciliation |
| `NetworkProviderException` + `ProviderErrorCategory` | `network/NetworkProvider*.java` | Stable category (`INVALID_CONFIGURATION`, `CONFLICT`, `PERMISSION_DENIED`, `PROVIDER_TASK_FAILED`, `TIMEOUT_UNKNOWN`, `UNAVAILABLE`, `UNSUPPORTED`) + retryability + provider task id |
| `EdgeNetworkProvider` | `network/EdgeNetworkProvider.java` | Desired-state replace semantics per VPC generation (`applyDesiredState`, `observeGeneration`, `rollbackToPrevious`) |
| `EdgeDesiredState` | `network/EdgeDesiredState.java` | Routes, floating IPs, NAT gateways, DHCP subnets, L4 load balancers; `withDigest()` for byte-stable generations |
| `EdgeAgentNetworkProvider` | `libs/core-edge` | The implementation: calls the edge agent over mTLS |
| `EdgeApplyResult` | `network/EdgeApplyResult.java` | Applied generation + changed flag |
| Factories + `TenantAwareNetworkProviderRegistry` | `network/*Factory.java`, `network/TenantAwareNetworkProviderRegistry.java` | UUID-keyed instances, 5-minute TTL (`CACHE_TTL_MS = 300_000`) |

## Rules for implementors

1. **Fail closed.** Leave `capabilities()` / `validateFabric()` / `observeSubnet()` at their
   `UNSUPPORTED` defaults until the mode is really implemented. Orchestration rejects
   unadvertised modes before any mutation.
2. **Stable handles.** A retried `createSubnetSegment` for the same subnet returns the same
   handle (adopt the already-created segment; never duplicate).
3. **Never fall back silently.** A subnet-backed NIC that cannot be resolved fails the VM
   create; only an explicit legacy NIC without `subnetId` may use the provider default bridge.
4. **No secrets in errors.** `NetworkProviderException` messages and logs are redacted —
   no API tokens, tickets, or keys.
5. **One factory per cluster.** Instances are cached per provider UUID; never stash
   endpoint/credential state in a shared singleton.

## Contract tests (every capability maps to one)

| Capability | Test |
|---|---|
| Enriched NIC contract + legacy factories | `ResolvedNicAttachmentTest` (defaults, VLAN/firewall, VNET, range validation, immutable metadata) |
| Fail-closed defaults + error retryability | `NetworkProviderContractTest` (`UNSUPPORTED` non-retryable validate/observe, category retry matrix, idempotent-create handle stability) |
| Edge desired-state + digest + transport | `EdgeDesiredStateTest` (digest stability, generation sensitivity, Jackson round-trip) |
| UUID isolation + 5-min cached resolution | `TenantAwareNetworkProviderRegistryTest` (isolation, reuse, invalidate, expiry recreation, TTL constant) |

Run them (Gradle is the canonical path; `javac` + JUnit launcher works when the daemon is busy):

```bash
./gradlew :libs:core-provider:test --tests "com.yorel.muxon.providers.network.*"
```
