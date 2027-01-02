# Proxmox SDN Operations

Who owns what in SDN mode, what the operator must provide up front, and how cleanup stays
safe. Behavior pins: `ProxmoxSubnetProvisioner`, `ProxmoxVnetNaming`,
`ProxmoxSubnetOwnership`, `SubnetProviderHandleCodec`, and the runbook at
`dev-docs/runbooks/subnet-lifecycle.md`.

## Ownership boundary

| Object | Owner | Muxon behavior |
|---|---|---|
| SDN zone of a provider network with `manageZone: true` | Muxon | Created, its peers kept up to date, and deleted with the provider network, see [Managed zones](#managed-zones) |
| Cluster firewall rule with the comment `muxon vxlan network=<uuid>` | Muxon | Lets VXLAN through between the nodes of a managed zone |
| Any other SDN zone, underlay bridge, MTU of the nodes | Operator | Never created, changed or deleted |
| VNet `mx` + 6-char id | Muxon | Created, converged, updated, deleted per subnet |
| VXLAN tag of a VNet | Muxon | Chosen when the VNet is created, from 1000000 to 15999999, and kept in the VNet |
| SDN subnet section | Muxon | Simple zones only: created, converged, updated, deleted per subnet |
| Anything without a Muxon alias | Operator/foreign | Never adopted, updated, or deleted — collisions fail terminally |

## Managed zones

With `manageZone: true`, zone type `vxlan` and no `zoneId`, Muxon creates the zone when the provider network is added.
Code: `ProxmoxManagedZones`, `FabricNetworkExecutor`, `FabricReconcileJob`.

1. The provider network is stored as `INACTIVE` with a `FABRIC_PROVISION_COMMAND`. No subnet can use it yet.
2. The worker checks the rights of the account, and reads the IPv4 address and the MTU of the underlay bridge on every
   node. A node without an address stops the creation, because another address could put tenant traffic on the wrong
   network.
3. It adds the firewall rule for UDP 4789 from and to these addresses, stores that the zone is Muxon's
   (`fabric_network.zone_claimed`), creates the zone and applies the SDN configuration.
4. When every online node has the zone, the provider network becomes `ACTIVE`.

- The zone is called `mx` and six characters that come from the ID of the provider network. A zone has no comment field, so
  `zone_claimed` is the proof of ownership. Without it, a zone with that name is a conflict and stays as it is.
- The MTU of the zone is the smallest underlay MTU minus 50, or the `mtu` of the configuration minus 50. It stays the same
  afterwards, because the network cards of the VMs and of the edge VM have it too. A node that joins with a smaller one is
  reported.
- `FabricReconcileJob` queues the same command every five minutes (`muxon.fabric.reconcile-interval-ms`). Nodes that
  joined or left become or stop being peers. A node that is offline stays a peer with its last address. A cluster that
  matches is only read.
- `fabric_network.last_error` has the reason of the last failure. `POST .../fabric-networks/{id}/provision` tries again at
  once.
- Deleting removes the zone, applies, removes the rule and then the record. Deleting a whole provider only removes the
  records, because its cluster may be gone.

## Prerequisites for a zone of the operator


1. Create the zone before any fabric network references it — provisioning fails closed with
   `SDN zone '<id>' does not exist` otherwise. Set the fabric network `external_id` to the
   zone id.
2. Use type `simple` or `vxlan`. A `vlan` zone needs a VLAN tag for each VNet, which Muxon
   cannot choose, so subnets in it fail; use `BRIDGE_VLAN` with a VLAN pool instead. `evpn` is rejected with an Enterprise-only
   diagnostic, both from config validation and from live cluster inspection.
3. The zone's declared type must match the fabric config `zoneType`; a mismatch fails
   closed naming both sides.
4. Keep the zone MTU at or above the tenant MTU plus encapsulation overhead (50 bytes for
   VXLAN). Readiness evaluates the MTU matrix; provisioning never changes zone MTU.
5. Set `addressService` to `EXTERNAL` or `NONE` for a `vxlan` zone (default `NONE`). Proxmox
   serves DHCP only in simple zones.
6. Create and delete subnets when a short network reload is acceptable: each change applies the
   SDN configuration of the cluster, which reloads the network on every node. The apply also
   covers pending SDN changes of others.
7. Grant the Muxon token `SDN.Allocate` (plus the read probes) — see
   `proxmox-api-token-roles.md`.

## Muxon-owned naming and comments

- VNet id: `mx` plus six lowercase base32 characters from SHA-256 over the subnet UUID
  (always 8 characters, e.g. `mx4f7k2q`). Deterministic, so retries converge instead of
  leaking one VNet per attempt — but the name alone never proves ownership.
- VNet `alias` comment: `muxon provider=<uuid> vpc=<uuid> subnet=<uuid>`. A same-name VNet
  is adopted only on an exact provider+subnet match; a missing or foreign alias fails with
  `CONFLICT` telling the operator to rename or remove the object.
- Provider handle (`subnet.provider_handle`): versioned JSON with `mode: SDN`, `zone`,
  `vnet`, the PVE subnet section id (simple zones only), `bridge` (= vnet, since the VNet appears as a bridge
  on nodes), and a SHA-256 digest binding every field plus the Muxon subnet id. Tampered
  or cross-provider handles are rejected before any cluster call.

## Per-subnet wiring

- VXLAN zones: only the VNet and its tag. Proxmox does not use a subnet section there, and it
  allows each CIDR only once per zone, so two VPCs with the same range could not share the zone.
- Simple zones, SDN subnet section: Muxon CIDR, gateway, the first DNS server, DHCP ranges derived from the CIDR
  minus gateway (only for `PROXMOX_DHCP`; other address services send no ranges), and
  `snat` disabled — north-south traffic is owned by the Muxon edge, so the SDN subnet
  never NATs itself.
- Drift (zone move, gateway/DHCP/DNS change) is repaired in place with `PUT`; converged
  objects are not rewritten.
- Cluster apply (`PUT /cluster/sdn`) is serialized per provider; concurrent provisions
  coalesce onto one apply. Success is reported only after the task succeeds **and** the
  VNet is `available` on every eligible node (explicit list, else all online cluster nodes).

## Cleanup that preserves shared zones

Deletion order per segment: verify VNet ownership → refuse while foreign subnets share
the VNet → delete the SDN subnet, if any → delete the VNet → apply → verify the VNet is gone
from every online node. Absent objects succeed silently, so failed deletes are safe to
retry. Deleting a subnet whose creation failed removes what the attempt left behind, found by the
VNet name and its Muxon alias. Deleting a subnet never touches the zone; a VNet carrying foreign subnets is left in place with a
`CONFLICT` diagnostic naming the blockers.

Manual recovery mirrors the same order (see the runbook for exact commands): remove the
SDN subnet section first, then the Muxon-owned VNet, then apply with `pvesh set /cluster/sdn`
and confirm that the VNet is gone from `pvesh get /cluster/sdn/vnets` and from each node. Never delete a zone
to clean up tenant segments.

## Integration gate

`ProxmoxSdnIntegrationTest` exercises provision → same-handle retry → delete against a
real cluster when `MUXON_PROXMOX_SDN_ENDPOINT`, `MUXON_PROXMOX_SDN_TOKEN`, and
`MUXON_PROXMOX_SDN_ZONE` are set (documentation-range `192.0.2.0/24`, random subnet UUID,
zone untouched). It skips otherwise and never runs in CI by default.
