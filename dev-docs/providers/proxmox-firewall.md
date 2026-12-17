# Proxmox firewall and security groups

Muxon security groups become cluster firewall groups. The NIC `firewall=1` flag and the VM
firewall enable flag are turned on only after the managed rules are observed. Until then the
VM is not reported active. Behavior pins: `ProxmoxSecurityGroupTranslator`,
`ProxmoxSecurityGroupApplier`, and `ProxmoxSecurityGroupNames`.

## Prerequisites

- Cluster firewall enabled (`/cluster/firewall/options` `enable=1`). Readiness already fails
  closed when this flag is off or unreadable.
- The API token needs `Sys.Modify` on `/` for firewall writes and `VM.Config.Network` /
  `VM.Config.Options` to set the NIC and VM firewall flags. See
  `proxmox-api-token-roles.md`.
- Muxon never edits a group, rule, or IP-set entry whose comment lacks
  `muxon sg=<security-group-uuid>`.

## Names and revisions

| Object | Name | Comment |
|---|---|---|
| Cluster group | `sg` + 6 base32 characters of the security-group UUID | `muxon sg=<uuid> rev=<8 hex>` |
| Member IP set | `ip` + the same kind of suffix for the peer group | same marker for that peer |
| VM rule | references the group on `netN` | same marker and revision |

A retry of the same revision does not post another copy of a rule. A policy change deletes
only rules carrying this group's marker and a different revision, then inserts the new set.
The ingress `DROP` is posted before allow rules are inserted ahead of it, so a failed update
does not leave the group open.

## Default policy

With a security group attached:

- Unmatched ingress is denied (`IN` / `DROP`).
- Unmatched egress is allowed (`OUT` / `ACCEPT`).
- TCP and UDP use `dport` as a single port or `min:max`.
- ICMP sets `proto=icmp` and carries no ports.
- `ALL` omits `proto`.
- A CIDR is `source` on ingress and `dest` on egress.
- A peer security group is `+<ipset>` instead of a CIDR.

## SG-to-SG address learning

The IP set starts empty. An empty set matches no addresses, so unknown members are granted
no access. When a member address is learned (guest inventory or a later reconcile), the set
gains that `/32` and does not duplicate addresses already present. Operator entries in the
set, which have no Muxon comment, are left alone.

Example, matching the translator tests: ingress TCP 22 from group `22222222-2222-2222-2222-222222222222`
renders `source=+ip…` and, once `10.0.0.5` is known, the set contains `10.0.0.5/32` only.
`10.0.0.9` is not installed until it is reported.

## Apply failure

If the group cannot be created or the observed rules do not match the revision, VM creation
publishes `VM_CREATION_FAILED` with `error_code=FIREWALL_POLICY_FAILED` and does not publish
`VM_CREATED`.
