# Muxon edge agent

The edge agent is the data plane for a registered Proxmox edge appliance. It serves an mTLS gRPC API and installs only Muxon-owned nftables chains, VRFs, and policy routes. It does not flush host firewall state.

## API

Service `muxon.edge.v1.EdgeAgent` (`libs/core-proto/src/main/proto/edge_agent.proto`):

- `Health` — requires a trusted client certificate.
- `Validate` — checks one desired-state generation, including nftables syntax, and does not install it.
- `ApplyGeneration` — installs a newer generation. The same generation is a no-op. An older generation is rejected and leaves the previous rules in place.
- `Observe` — returns the active generation for a VPC (`0` when none has been applied).
- `Rollback` — reinstalls the previous generation.

Client certificates must chain to the agent's trust store. The certificate common name must be one of the configured `--identity` values. Any other name is rejected before nftables or `ip` runs.

## Install

Build the distribution:

```bash
./gradlew :services:muxon-edge-agent:installDist
```

The layout is `services/muxon-edge-agent/build/install/muxon-edge-agent/`. Copy that directory to the appliance as `/opt/muxon-edge-agent`.

Generate the listener material on the appliance (do not reuse the unit-test CA):

```bash
keytool -genkeypair -alias ca -dname CN=muxon-edge-ca -ext bc:c \
  -keyalg RSA -keysize 2048 -validity 825 -storetype PKCS12 \
  -keystore /etc/muxon-edge/ca.p12 -storepass "$EDGE_STORE_PASS"
keytool -exportcert -rfc -alias ca -keystore /etc/muxon-edge/ca.p12 \
  -storepass "$EDGE_STORE_PASS" -file /etc/muxon-edge/ca.crt
keytool -genkeypair -alias server -dname CN=muxon-edge-agent \
  -keyalg RSA -keysize 2048 -validity 825 -storetype PKCS12 \
  -keystore /etc/muxon-edge/server.p12 -storepass "$EDGE_STORE_PASS"
keytool -certreq -alias server -keystore /etc/muxon-edge/server.p12 \
  -storepass "$EDGE_STORE_PASS" -file /tmp/server.csr
keytool -gencert -rfc -alias ca -keystore /etc/muxon-edge/ca.p12 \
  -storepass "$EDGE_STORE_PASS" -infile /tmp/server.csr \
  -outfile /tmp/server.crt -ext san=ip:127.0.0.1
keytool -importcert -noprompt -alias ca -keystore /etc/muxon-edge/server.p12 \
  -storepass "$EDGE_STORE_PASS" -file /etc/muxon-edge/ca.crt
keytool -importcert -noprompt -alias server -keystore /etc/muxon-edge/server.p12 \
  -storepass "$EDGE_STORE_PASS" -file /tmp/server.crt
keytool -importcert -noprompt -alias ca -keystore /etc/muxon-edge/clients.p12 \
  -storepass "$EDGE_STORE_PASS" -file /etc/muxon-edge/ca.crt
```

Issue a separate client certificate for the control plane and import that client CA into `clients.p12`. The control-plane credential is not a Proxmox API token.

Start:

```bash
/opt/muxon-edge-agent/bin/muxon-edge-agent \
  --port 7443 \
  --keystore /etc/muxon-edge/server.p12 \
  --truststore /etc/muxon-edge/clients.p12 \
  --password "$EDGE_STORE_PASS" \
  --identity edge-1
```

`Health` from a trusted client returns `SERVING`. The unit test `EdgeMtlsServerTest` performs that check with a keytool-generated certificate.

## systemd

`services/muxon-edge-agent/packaging/muxon-edge-agent.service` runs the same binary as user `muxon-edge` with `CAP_NET_ADMIN` only. That capability is what `nft` and `ip link` need. The unit sets `NoNewPrivileges`, `ProtectSystem=strict`, and a writable state directory.

## Container

`services/muxon-edge-agent/packaging/Dockerfile` copies the `installDist` tree onto `eclipse-temurin:25-jre-noble` and runs as `muxon-edge`. Build it only from that distribution so the image matches the Gradle resolution:

```bash
./gradlew :services:muxon-edge-agent:installDist
docker build -f services/muxon-edge-agent/packaging/Dockerfile \
  -t muxon-edge-agent:0.1.0 services/muxon-edge-agent
```

The container needs `CAP_NET_ADMIN` and host networking (or an equivalent network namespace) to program the appliance interfaces. Mount the keystore and truststore read-only.

## What the agent will not change

- nftables tables other than `inet muxon`. The rendered script is rejected if it contains `flush ruleset` or names another table.
- The main routing table. Each VPC gets its own VRF and table id derived from the VPC id, so two tenants can both use `10.0.0.0/24`.
- Proxmox `/etc/network/interfaces`. Tenant and uplink NICs are attached by the control plane through the QEMU config.

## Edge node record

`network_edge_node.capabilities` must be JSON with `providerVmId`, `providerNode`, `agentIdentity`, `publicBridge`, `attachmentMode` (`SDN_VNET`, `VLAN_TRUNK`, or `TAGGED_NIC`), `maxNics`, `maxSubnets`, and `managementEndpoint` (`host:port`). The node stays `INACTIVE` until that document is valid and a health probe reaches the agent. NIC capacity is checked again before a subnet is marked active; a retry that finds the same VNet or VLAN does not add another NIC.
