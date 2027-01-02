# Proxmox API Token Roles

Source of truth for privilege names: `ProxmoxRequiredPrivileges` (probes) and the example role
below. The readiness check validates the example role against those probes in
`ProxmoxRequiredPrivilegesTest` — if a probe needs a privilege the role lacks, the test fails.

## What Muxon needs and why

| Operation | Privilege | Path | Notes |
|---|---|---|---|
| Audit nodes + interfaces | `Sys.Audit` | `/` | `GET /nodes`, per-node `/network` |
| Audit SDN zones/VNets | `SDN.Audit` | `/` | SDN mode only |
| Audit cluster firewall | `Sys.Audit` | `/` | groups, rules, IP sets, options |
| Manage SDN zones/VNets/subnets + cluster apply | `SDN.Allocate` | `/` | SDN mode only; never writes node network files |
| Attach/rewire VM NICs | `VM.Config.Network` | `/` | `PUT .../qemu/{vmid}/config` net devices |
| VM firewall options + VM rules | `VM.Config.Options` | `/` | `PUT .../firewall/options`, VM-scope rules |
| Manage cluster firewall | `Sys.Modify` | `/` | groups, rules, IP sets, options — PVE cannot scope this to a URI prefix |
| Use SDN VNets from VMs | `SDN.Use` | `/` | evaluated per-VNet at provisioning; not probed |
| Start, stop, restart, resume VMs | `VM.PowerMgmt` | `/vms` | not probed; also needs `VM.Audit` to find the VM |
| Suspend VMs to disk | `VM.PowerMgmt`, `VM.Config.Disk`, `Datastore.AllocateSpace` | `/vms`, `/storage` | not probed; the VM's memory is saved on its state storage |
| Move VMs to another server | `VM.Migrate` | `/vms` | only for moves; the storages and networks must exist on both nodes |
| Backup jobs (Enterprise) | `Sys.Modify` | `/` | Proxmox has no smaller right for them |
| Back up and restore VMs (Enterprise) | `VM.Backup` | `/vms` | a restore as a new VM also needs `VM.Allocate` |
| Write backups (Enterprise) | `Datastore.AllocateSpace` | `/storage/{id}` | the storage that holds the backups |
| Retention and deleting backups (Enterprise) | `Datastore.Allocate` | `/storage/{id}` | the same storage |
| See PCI resource mappings (Enterprise) | `Mapping.Audit` | `/mapping/pci` | without it no device can be offered |
| Give VMs mapped PCI devices, such as GPUs (Enterprise) | `Mapping.Use` | `/mapping/pci/{id}` | the mapping of the device type |
| See USB resource mappings | `Mapping.Audit` | `/mapping/usb` | without it no USB device can be offered |
| Give VMs mapped USB devices | `Mapping.Use` | `/mapping/usb/{id}` | every mapping of the device type |

The readiness check reports missing rights for backups as warnings that start with `backups only:`,
those for devices as warnings that start with `devices only:`, and the one for moves as a warning that starts
with `moving VMs only:`, because everything else works without them. Turning a backup policy on for a cluster fails until they
are there.

Muxon never writes node `/etc/network/interfaces`, so `Sys.Modify` is needed **only** for
firewall management and backup jobs. There is deliberately no `Administrator`, `Permissions.Modify`, or
`User.Modify` in the role.

## Example role (least privilege)

This role covers networking only. A token that also manages VMs needs the VM privileges from the
table above as well.

```bash
# Dedicated user + token with privilege separation (token gets ONLY this role).
pveum user add muxon-net@pve
pveum role add MuxonNetAdmin -privs "Sys.Audit SDN.Audit SDN.Allocate SDN.Use VM.Audit VM.Config.Network VM.Config.Options Sys.Modify"
pveum acl modify / -user muxon-net@pve -role MuxonNetAdmin
pveum user token add muxon-net@pve muxon --privsep 1
pveum acl modify / --tokens 'muxon-net@pve!muxon' -role MuxonNetAdmin
```

Apply permissions to the **token**, not just the user (`--privsep 1` keeps the token limited to
its own ACLs). Store the token secret (`user@realm!tokenid=secret`) as the provider's
`apiToken` credential.

## How readiness validates the credential

1. `GET /access/permissions` (no params) returns the caller's own effective map
   `{"/path": {"PRIV": 1}}`.
2. Each probe in `ProxmoxRequiredPrivileges.PROBES` is evaluated: `GRANTED` (present),
   `DENIED` (absent), `UNKNOWN` (endpoint unreadable).
3. `DENIED` on a mutation probe fails readiness **before** tenant provisioning with the exact
   missing privilege, path, and operation. `UNKNOWN` warns; first real use still fails closed.
4. A read-only token (e.g. `PVEAuditor`) therefore reports missing `SDN.Allocate`,
   `VM.Config.Network`, `VM.Config.Options`, and `Sys.Modify` up front instead of failing
   mid-provision.

## Verifying by hand

```bash
# Effective permissions for the token (omit userid for self):
curl -sk -H "Authorization: PVEAPIToken=muxon-net@pve!muxon=<secret>" \
  'https://pve.example.com:8006/api2/json/access/permissions' | jq '.data."/ "'
```
