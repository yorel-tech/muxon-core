# Muxon edge agent

The edge agent is the data plane for a registered Proxmox edge appliance. It serves an mTLS gRPC API and installs only Muxon-owned nftables chains, VRFs, and policy routes. It does not flush host firewall state.

## API

Service `muxon.edge.v1.EdgeAgent` (`libs/core-proto/src/main/proto/edge_agent.proto`):

- `Health` — requires a trusted client certificate.
- `Validate` — checks one desired-state generation, including nftables syntax, and does not install it.
- `ApplyGeneration` — installs a newer generation. The same generation is a no-op. An older generation is rejected and leaves the previous rules in place.
- `Observe` — returns the active generation for a VPC (`0` when none has been applied).
- `ObserveTunnels` — says for each VPN tunnel whether it is up. An agent that is older than this call answers `UNIMPLEMENTED`, and Muxon shows the tunnel state as `UNKNOWN`.
- `Rollback` — reinstalls the previous generation.

## How the state gets there

1. A change to a route, gateway, floating IP, load balancer, VPN tunnel, subnet, or VM address queues one `EDGE_STATE_RECONCILE_COMMAND` for the VPC after the database transaction commits.
2. The orchestrator claims it and runs `EdgeStateReconciler`. It reads the VPC, attaches missing tenant NICs to the edge machine, and sends the complete state.
3. When the agent has accepted the state, the internet gateway, NAT gateways, load balancers, and VPN tunnels become `ACTIVE`. Until then they are `PENDING`.
4. When nothing in the VPC needs the edge node any more, the agent gets an empty state, and the tenant NICs are removed.

`edge_vpc_state` holds what each edge node was last told. Nothing is sent when the content is the same and the agent reports the expected generation. A replaced machine reports generation `0` and gets the state again.

A failed run is retried up to five times. After that, resources that never worked become `ERROR`; resources that already work stay `ACTIVE`. Every VPC that uses an edge node is also reconciled every five minutes (`muxon.edge.reconcile-interval-ms`), so an outage repairs itself. Without an active edge node in the datacenter, the resources stay `PENDING`.

The result of each run is in `network_operation` with `resource_type = VPC`.

Client certificates must chain to the agent's trust store. The certificate common name must be one of the configured `--identity` values. Any other name is rejected before nftables or `ip` runs.

## Install

Build the distribution:

```bash
./gradlew :services:muxon-edge-agent:installDist
```

The layout is `services/muxon-edge-agent/build/install/muxon-edge-agent/`. Copy that directory to the appliance as `/opt/muxon-edge-agent`.

The agent needs Java 25. On Ubuntu 24.04:

```bash
apt-get install -y openjdk-25-jre-headless iproute2 nftables linux-modules-extra-$(uname -r)
useradd --system --home-dir /var/lib/muxon-edge --shell /usr/sbin/nologin muxon-edge
```

The cloud image of Ubuntu does not contain the `vrf` kernel module. It is in `linux-modules-extra`, which must match every kernel that the appliance boots, so install it again with each kernel update.

Generate the listener material on the appliance (do not reuse the unit-test CA). `EDGE_STORE_PASS` is the password of all the stores:

```bash
umask 077
mkdir -p /etc/muxon-edge
export EDGE_STORE_PASS="$(openssl rand -hex 24)"
keytool -genkeypair -alias ca -dname CN=muxon-edge-ca -ext bc:c \
  -keyalg RSA -keysize 2048 -validity 825 -storetype PKCS12 \
  -keystore /etc/muxon-edge/ca.p12 -storepass:env EDGE_STORE_PASS
keytool -exportcert -rfc -alias ca -keystore /etc/muxon-edge/ca.p12 \
  -storepass:env EDGE_STORE_PASS -file /etc/muxon-edge/ca.crt
keytool -genkeypair -alias server -dname CN=muxon-edge-agent \
  -keyalg RSA -keysize 2048 -validity 825 -storetype PKCS12 \
  -keystore /etc/muxon-edge/server.p12 -storepass:env EDGE_STORE_PASS
keytool -certreq -alias server -keystore /etc/muxon-edge/server.p12 \
  -storepass:env EDGE_STORE_PASS -file /tmp/server.csr
keytool -gencert -rfc -alias ca -keystore /etc/muxon-edge/ca.p12 \
  -storepass:env EDGE_STORE_PASS -infile /tmp/server.csr \
  -outfile /tmp/server.crt -ext san=dns:edge-1.example.net
keytool -importcert -noprompt -alias ca -keystore /etc/muxon-edge/server.p12 \
  -storepass:env EDGE_STORE_PASS -file /etc/muxon-edge/ca.crt
keytool -importcert -noprompt -alias server -keystore /etc/muxon-edge/server.p12 \
  -storepass:env EDGE_STORE_PASS -file /tmp/server.crt
keytool -importcert -noprompt -alias ca -keystore /etc/muxon-edge/clients.p12 \
  -storepass:env EDGE_STORE_PASS -file /etc/muxon-edge/ca.crt
```

The name in `san=dns:` must be the `agentIdentity` of the edge node record. The control plane checks the server certificate against it.

The control plane needs a client certificate with the common name `muxon-control-plane`, and the CA of the agents as its truststore. The control-plane credential is not a Proxmox API token.

```bash
keytool -genkeypair -alias control-plane -dname CN=muxon-control-plane \
  -keyalg RSA -keysize 2048 -validity 825 -storetype PKCS12 \
  -keystore /etc/muxon-edge/control-plane.p12 -storepass:env EDGE_STORE_PASS
keytool -certreq -alias control-plane -keystore /etc/muxon-edge/control-plane.p12 \
  -storepass:env EDGE_STORE_PASS -file /tmp/control-plane.csr
keytool -gencert -rfc -alias ca -keystore /etc/muxon-edge/ca.p12 \
  -storepass:env EDGE_STORE_PASS -infile /tmp/control-plane.csr -outfile /tmp/control-plane.crt
keytool -importcert -noprompt -alias ca -keystore /etc/muxon-edge/control-plane.p12 \
  -storepass:env EDGE_STORE_PASS -file /etc/muxon-edge/ca.crt
keytool -importcert -noprompt -alias control-plane -keystore /etc/muxon-edge/control-plane.p12 \
  -storepass:env EDGE_STORE_PASS -file /tmp/control-plane.crt
keytool -importcert -noprompt -alias ca -keystore /etc/muxon-edge/agents.p12 \
  -storepass:env EDGE_STORE_PASS -file /etc/muxon-edge/ca.crt
```

Move `control-plane.p12` and `agents.p12` to the Muxon host (see [Connect the control plane](#connect-the-control-plane)). Move `ca.p12` off the appliance too: whoever holds it can issue a certificate that every agent accepts.

Save the password for the service and let the agent read its two stores:

```bash
printf 'EDGE_STORE_PASS=%s\n' "$EDGE_STORE_PASS" > /etc/muxon-edge/agent.env
chgrp muxon-edge /etc/muxon-edge /etc/muxon-edge/server.p12 /etc/muxon-edge/clients.p12
chmod 750 /etc/muxon-edge
chmod 640 /etc/muxon-edge/server.p12 /etc/muxon-edge/clients.p12
```

The agent reads the password only from the environment variable `EDGE_STORE_PASS`. It is not an argument, because every local user can see the arguments of a process.

Start:

```bash
/opt/muxon-edge-agent/bin/muxon-edge-agent \
  --port 7443 \
  --keystore /etc/muxon-edge/server.p12 \
  --truststore /etc/muxon-edge/clients.p12 \
  --state-dir /var/lib/muxon-edge \
  --identity muxon-control-plane
```

`--identity` is the common name of the control-plane certificate. `--bind` sets the listen address (default `0.0.0.0`); use the management address to keep the port off the other networks. `--state-dir` keeps the applied state, so the agent reinstalls it after a reboot. Without it the network of every VPC is down until the next reconciliation.

`Health` from a trusted client returns `SERVING`. The unit test `EdgeMtlsServerTest` performs that check with a keytool-generated certificate.

## Prepare the appliance

- Install the packages listed under [Install](#install). The systemd unit loads the kernel modules `vrf` and `8021q`; for the container, load them on the host.
- Rename the public uplink NIC to `muxonpub`, for example with a systemd `.link` file that matches its MAC address. All VPCs share this NIC.
- Give the uplink an address only if the machine itself needs one. Muxon adds the public addresses.
- The management card may be on the same network as the uplink. The agent sets `net.ipv4.conf.all.arp_ignore=1` and `net.ipv4.conf.all.arp_announce=2` as soon as a VPC uses the uplink, so each card answers only for its own addresses. These settings apply to the whole machine and stay when the last VPC is removed, so use a machine that does nothing else.
- Do not name or configure the tenant NICs. The agent finds them by MAC address and names them.

## Connect the control plane

Set these for **both** `core-services` (checks that the agent answers) and `orchestrator` (sends the state):

| Property | Environment variable | Meaning |
|---|---|---|
| `muxon.edge.tls.keystore` | `MUXON_EDGE_TLS_KEYSTORE` | PKCS12 file with the client certificate and key |
| `muxon.edge.tls.truststore` | `MUXON_EDGE_TLS_TRUSTSTORE` | PKCS12 file with the CA of the agents |
| `muxon.edge.tls.password` | `MUXON_EDGE_TLS_PASSWORD` | Password of both files |
| `muxon.edge.deadline-seconds` | `MUXON_EDGE_DEADLINE_SECONDS` | Time limit of one call, default 30 |

With Docker Compose, add an override file and pass it with a second `-f`:

```yaml
services:
  core-services: &edge
    environment:
      MUXON_EDGE_TLS_KEYSTORE: /run/muxon-edge/control-plane.p12
      MUXON_EDGE_TLS_TRUSTSTORE: /run/muxon-edge/agents.p12
      MUXON_EDGE_TLS_PASSWORD: ${EDGE_STORE_PASS}
    volumes:
      - ./edge:/run/muxon-edge:ro
  orchestrator: *edge
```

Both files must be readable by the user the services run as. Without them every edge node stays `INACTIVE`.

## systemd

`services/muxon-edge-agent/packaging/muxon-edge-agent.service` runs the same binary as user `muxon-edge` with `CAP_NET_ADMIN` only. That capability is what `nft` and `ip link` need. The password comes from `/etc/muxon-edge/agent.env`. The unit sets `NoNewPrivileges`, `ProtectSystem=strict`, and a writable state directory.

## Container

`services/muxon-edge-agent/packaging/Dockerfile` copies the `installDist` tree onto `eclipse-temurin:25-jre-noble` and adds `ip`, `nft`, and `sysctl`. Build it only from that distribution so the image matches the Gradle resolution:

```bash
./gradlew :services:muxon-edge-agent:installDist
docker build -f services/muxon-edge-agent/packaging/Dockerfile \
  -t muxon-edge-agent:0.1.0 services/muxon-edge-agent
```

Run it with host networking, `NET_ADMIN` as the only capability, and writable network settings under `/proc/sys`:

```bash
docker run -d --name muxon-edge-agent --restart unless-stopped --network host \
  --cap-drop ALL --cap-add NET_ADMIN --security-opt systempaths=unconfined \
  -e EDGE_STORE_PASS -v /etc/muxon-edge:/etc/muxon-edge:ro -v muxon-edge-state:/var/lib/muxon-edge \
  muxon-edge-agent:0.1.0 --port 7443 \
  --keystore /etc/muxon-edge/server.p12 --truststore /etc/muxon-edge/clients.p12 \
  --state-dir /var/lib/muxon-edge \
  --identity muxon-control-plane
```

The process is root inside the container, because Docker gives added capabilities only to root. Load the kernel modules on the host. The two certificate files must be readable by root without `CAP_DAC_OVERRIDE`, so root must own them.

The container cannot serve VPN tunnels, because the image has no strongSwan client. Use the systemd service on an edge node with tunnels.

## VPN tunnels

An edge node needs strongSwan only if a VPC uses a site-to-site tunnel. Without it, the edge node keeps its other functions, and a VPC with a tunnel keeps its previous state and reports the error.

```bash
apt-get install -y charon-systemd strongswan-swanctl
cat > /etc/strongswan.d/muxon.conf <<'EOF'
charon-systemd {
  # Lets the agent use the control socket.
  group = muxon-edge
  # The agent sets the routes.
  install_routes = no
}
EOF
# AppArmor allows swanctl to read only /etc/swanctl.
echo '/var/lib/muxon-edge/** r,' >> /etc/apparmor.d/local/usr.sbin.swanctl
apparmor_parser -r /etc/apparmor.d/usr.sbin.swanctl
systemctl restart strongswan muxon-edge-agent
```

strongSwan on an edge node belongs to Muxon alone. The agent loads the complete configuration each time and removes every connection that it does not know. The upstream network must let ESP (IP protocol 50) and UDP ports 500 and 4500 through to the public pool.

How it works:

- Each tunnel ends on a floating IP and has an XFRM interface (`mxv…`) in the VRF of the VPC. The interface ID is the number of the routing table of the VPC, so two VPCs can use the same private networks, and so can their remote sites.
- The remote networks are routed to that interface. No route table entry is needed.
- Each remote network is a separate IPsec connection (child), because many gateways accept only one network pair for each.
- TCP connections through the tunnel are limited to segments of 1360 bytes.
- The encrypted packets leave through routing table `999`, whose default route is the upstream router.
- After a change of the pre-shared key, the agent closes the connection and connects again with the new key.
- `core-services` asks each agent for the state of its tunnels every 30 seconds (`muxon.edge.vpn-status-interval-ms`). If strongSwan was restarted, the same call loads the tunnels again.

The state directory holds the pre-shared keys. The files in it are readable only by the agent.

Settings for the other side: IKEv2 with a pre-shared key, tunnel mode, and one of these algorithm sets. Forward secrecy (PFS) is preferred and not required.

| | Encryption and integrity | Group |
|---|---|---|
| IKE | AES-256-GCM with PRF SHA-384 | ECP-384 (20) |
| IKE | AES-256 with SHA-256 | ECP-256 (19) or MODP-2048 (14) |
| IKE | AES-128 with SHA-256 | MODP-2048 (14) |
| ESP | AES-256-GCM | ECP-384 (20) or none |
| ESP | AES-256 with SHA-256 | ECP-256 (19), MODP-2048 (14) or none |
| ESP | AES-128 with SHA-256 | MODP-2048 (14) |

To see the connections on the edge node, run `swanctl --list-sas` and `journalctl -u strongswan`.

## What the agent will not change

- nftables tables other than `inet muxon`. The rendered script is rejected if it contains `flush ruleset` or names another table.
- The main routing table. VPN tunnels use the additional table `999`. Each VPC gets its own VRF, routing table, and connection-tracking zone, so two tenants can both use `10.0.0.0/24`. The public uplink is shared and belongs to no VRF.
- Proxmox `/etc/network/interfaces`. Tenant and uplink NICs are attached by the control plane through the QEMU config.

## Edge node record

`network_edge_node.capabilities` must be JSON with `providerVmId`, `providerNode`, `agentIdentity`, `publicBridge`, `attachmentMode` (`SDN_VNET`, `VLAN_TRUNK`, or `TAGGED_NIC`), `maxNics`, `maxSubnets`, and `managementEndpoint` (`host:port`). The node stays `INACTIVE` until that document is valid and a health probe reaches the agent. NIC capacity is checked again before a subnet is marked active; a retry that finds the same VNet or VLAN does not add another NIC.

Three optional fields describe the public uplink: `advertisementMode` (`ON_LINK`, the default, or `STATIC_ROUTE`), `upstreamNextHop`, the address of the upstream router, and `upstreamOnLinkCidr`, the network that the uplink is connected to. Set `upstreamOnLinkCidr` if machines on that network connect to floating IPs or load balancers. See [public pools](edge-public-pools.md). The router address is never given out as a floating IP.

Example:

```json
{
  "providerVmId": "900",
  "providerNode": "pve1",
  "agentIdentity": "edge-1.example.net",
  "managementEndpoint": "10.0.0.20:7443",
  "publicBridge": "vmbr1",
  "attachmentMode": "SDN_VNET",
  "maxNics": 16,
  "maxSubnets": 14,
  "upstreamNextHop": "203.0.113.1",
  "upstreamOnLinkCidr": "203.0.113.0/24"
}
```

The control plane attaches one NIC per SDN network. For bridge/VLAN subnets it uses one trunk NIC with `VLAN_TRUNK`, and one tagged NIC per subnet otherwise.

## Limits

- **SDN simple zones are rejected.** There the Proxmox hosts own the subnet gateway address, so traffic never reaches the edge node. Use a vxlan zone, or `BRIDGE_VLAN`.
- **One routing table per VPC.** Subnets may differ only in internet gateway versus NAT gateway for the same destination. Any other difference fails with a message that names the destination.
- **A route is needed.** As in the route table API, traffic leaves the VPC only with a route to the internet or NAT gateway, also for floating IPs and load balancers.
- **No health checks.** A load balancer target counts as healthy while its VM runs. Connections to a target whose service has stopped fail.
- **Public addresses are for clients outside the VPCs.** A VM cannot connect to a floating IP or load balancer address on its own edge node.
- **`INTERNAL` load balancers stay `PENDING`**, because Muxon does not assign private frontend addresses yet.
- **One VPN tunnel per VPC**, on one edge node, with static networks and IPv4 only.
- **A tunnel cannot connect two VPCs on the same edge node**, because both ends would be on one machine.
- **`EDGE_DHCP` is not served.** The control plane does not send DHCP ranges to the agent, and the agent does not start a DHCP server.
