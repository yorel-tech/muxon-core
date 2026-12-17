# Proxmox bridge/VLAN lab profile

Operator guide for the three-node single-NIC lab. Production tenants should use SDN
(`proxmox-sdn-operations.md`). This profile is explicitly non-production: one 2.5 Gb/s NIC
per node shares management, storage, migration, and tenant traffic, so there is no link
redundancy and no traffic isolation beyond 802.1Q.

## Recommended VLAN plan

Each switch port facing a Proxmox node is an 802.1Q trunk. Do not put tenant tags on an
access port.

| VLAN | Role | Example subnet |
|---|---|---|
| 10 | Management / Proxmox API / Corosync | `192.168.10.0/24` |
| 20 | Tenant overlay underlay, or lab tenant traffic | `192.168.20.0/24` |
| 30 | Storage | `192.168.30.0/24` |
| 40 | Live migration | `192.168.40.0/24` |
| 100–399 | Tenant segment pool (Muxon allocates from here) | Tenant-defined |

`vmbr0` is VLAN-aware and carries the single physical NIC. Host addresses for management,
storage, and migration stay on the operator's VLAN interfaces (`vmbr0.10` and the matching
role interfaces). Muxon never creates those interfaces and never writes
`/etc/network/interfaces`.

VLANs 1 and 4095 are reserved by the standard and are never allocated. Tags 10, 20, 30, and
40 stay out of the tenant pool (they are outside 100–399; list them in `excludedVlans` as
well if a wider pool could otherwise reach them).

## Example fabric configuration

```json
{
  "schemaVersion": 1,
  "realizationMode": "BRIDGE_VLAN",
  "bridge": "vmbr0",
  "bridgeType": "LINUX",
  "vlanPool": {"start": 100, "end": 399},
  "excludedVlans": [10, 20, 30, 40],
  "mtu": 1500,
  "addressService": "EDGE_DHCP"
}
```

Set the fabric network `external_id` to `vmbr0`. `bridgeType` may be `LINUX` or `OVS`; both
resolve a VM NIC to `bridge=vmbr0,tag=<vlan>,firewall=1`. Muxon does not invent a host
interface such as `vmbr0.120`.

`PROXMOX_DHCP` is rejected in this mode (Proxmox DHCP is SDN-only). `EDGE_DHCP` activates
only when an edge node is actually available; an unknown edge fails closed at subnet
activation. `EXTERNAL` and `NONE` are operator-owned addressing.

## What readiness checks

Before a subnet becomes ACTIVE, every eligible node must show:

- `vmbr0` present, active, and of the declared type (`bridge` or `ovsbridge`)
- VLAN-aware (`bridge_vlan_aware=1`). An access port (`bridge_vlan_aware=0`) fails with
  that fact named, and the subnet is not activated
- Bridge MTU at or above the configured tenant MTU (unknown MTU fails closed)
- Cluster firewall readable and enabled
- Address-service ownership (edge present when the fabric asks for `EDGE_DHCP`)

A single active physical NIC produces a non-production warning and does not by itself
block the lab. The same warning is the dry-run result for this three-node profile.

## Allocation and cleanup

Muxon reserves the lowest free tag in the pool for the subnet, then stores it on the
provider handle (`mode: BRIDGE_VLAN`, `bridge`, `vlan`). A retry adopts the same tag.
The pool unique constraint is the race guard; exhaustion fails the subnet terminally and
names the pool.

Deleting the subnet releases the allocation row. It does not touch `vmbr0`, the trunk, or
any host VLAN interface.
