# Proxmox Network Compatibility

Minimum supported cluster version: **PVE 8.0** (see `ProxmoxCompatibility`; older clusters fail
closed at attach time with a clear message).

## Why PVE 8+

| Capability | PVE 7 | PVE 8+ | Muxon use |
|---|---|---|---|
| SDN zones / VNets / subnets (`/cluster/sdn/*`) | tech preview, API churn | stable | VPC/subnet realization (EVPN/VXLAN/VLAN) |
| SDN apply task (`PUT /cluster/sdn` → UPID) | inconsistent | stable UPID + task log | `ProxmoxTaskPoller` waits |
| Cluster firewall groups + nested group refs | partial | stable | security-group enforcement |
| Cluster IP sets | yes | stable | SG remote-IP-set rules |
| QEMU NIC hot-rewire via `/config` | yes | stable | subnet re-attachment |

## API paths used (PVE 8 and 9)

- `GET /version` — version gate.
- `GET /nodes/{node}/network` — fabric discovery (bridges, bonds, VLAN-aware flags).
- `GET/POST /cluster/sdn/zones[/{zone}]`, `GET/POST/DELETE /cluster/sdn/vnets[/{vnet}]`,
  `GET/POST/PUT/DELETE /cluster/sdn/vnets/{vnet}/subnets[/{id}]`, `PUT /cluster/sdn` — SDN
  lifecycle.
- `GET /nodes/{node}/sdn/zones/{zone}/content` — whether a VNet works on a node.
- `GET /nodes/{node}/tasks/{upid}/status` — UPID waiter.
- `GET/POST/DELETE /cluster/firewall/groups[/{group}[/{pos}]]`,
  `GET/POST/DELETE /cluster/firewall/ipset[/{name}[/{cidr}]]` — SG/IP-set enforcement.
- `GET/PUT /nodes/{node}/qemu/{vmid}/firewall/options`,
  `GET/POST /nodes/{node}/qemu/{vmid}/firewall/rules`,
  `PUT /nodes/{node}/qemu/{vmid}/config` — VM firewall + NIC rewiring.

## Credentials

- Preferred: API token (`apiToken` = `user@realm!tokenid=secret`, `PVEAPIToken=` prefix optional).
- Fallback: username/password (+ optional `realm`) ticket flow with transparent re-auth on 401.
- TLS verification is lenient toward self-signed cluster certificates (same posture as the
  existing storage uploader); token-scoped credentials remain recommended.

## Error handling

All REST failures surface as `ProxmoxApiException` with a machine-readable `Kind`
(`INVALID_REQUEST`, `AUTHENTICATION`, `FORBIDDEN`, `NOT_FOUND`, `CONFLICT`, `SERVER_ERROR`,
`NETWORK`, `TIMEOUT`), an HTTP status (`-1` when no exchange happened), a `retryable` flag, and
a message that has passed through `ProxmoxApiClient.redact` — safe to log and to persist into
`network_operation` rows. Duplicate-create races are absorbed by the idempotent `ensure*`
operations, which re-list rather than fail.
