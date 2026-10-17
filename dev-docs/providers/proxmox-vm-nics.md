# Proxmox VM NICs

How a Muxon VM NIC becomes a QEMU `netN` device. Subnet lifecycle is in
`dev-docs/runbooks/subnet-lifecycle.md`. Bridge/VLAN lab addressing is in
`proxmox-bridge-vlan-lab.md`.

## Order

`spec.network.nics` is the guest order. Each entry may carry `subnetId` and
`securityGroupIds`. When the array is absent, the VM's single `subnetId` is NIC 0.
The worker resolves every NIC after the placement node is known and before
`VmProvider.createVm`. One unresolved subnet, or a node outside that subnet's fabric,
fails the create. Proxmox is not called.

## What is rendered

| Attachment | Example `net0` |
|---|---|
| SDN VNet | `virtio,bridge=mx4f7k2q,firewall=1` |
| Bridge/VLAN | `virtio=AA:BB:CC:DD:EE:FF,bridge=vmbr0,tag=120,firewall=1,rate=50,mtu=1500` |
| Legacy, no subnet | `virtio,bridge=vmbr0` |

A subnet-backed request with no resolved attachment never uses `vmbr0`. The legacy
device is only for an explicit NIC that has no `subnetId`, and only while provider
metadata `legacyVmbr0Nic` is not `false`. That path logs a deprecation warning.

Security-group ids stay on the NIC payload in the same index as `netN`. Firewall
rules for those groups are applied by security-group enforcement, after the VM exists.
