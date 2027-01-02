# Muxon CLI and Terraform provider

Both are written in Go and share the API client in [`muxon/`](muxon).

```bash
make build   # bin/muxon and bin/terraform-provider-muxon
```

## Signing in

Use an API token, or a service account of the identity provider (OAuth2 client credentials). Both
programs read these environment variables:

| Variable | Meaning |
|---|---|
| `MUXON_ENDPOINT` | URL of Muxon, such as `https://muxon.example.com` |
| `MUXON_TOKEN` | API token |
| `MUXON_CLIENT_ID`, `MUXON_CLIENT_SECRET`, `MUXON_TOKEN_URL` | Service account, instead of a token |
| `MUXON_CA_FILE` | PEM file of the CA that signed the server certificate |
| `MUXON_TENANT` | CLI only: tenant name or ID |

## CLI

```bash
muxon login --endpoint https://muxon.example.com --token-stdin < token.txt
export MUXON_TENANT=default
muxon vpc create app --cidr 10.0.0.0/16
muxon subnet create front --vpc app --cidr 10.0.1.0/24 --datacenter east
muxon vm create web --datacenter east --compute-profile Small --disk 20
muxon vm list -o json
muxon api GET /storage-classes   # any other endpoint
```

Commands: `tenant`, `datacenter`, `compute-profile`, `vpc`, `subnet`, `security-group`, `stack`, `vm`,
`job`, `placement-group`, `backup`, `approval`, `api`. VM and backup commands wait for the job; pass `--wait=false` to return at once. `--timeout` limits how
long a command waits.

With approval rules (Enterprise), `muxon vm create` can end with an error that names a waiting request:
the VM does not exist yet. Add `--approval-note` to tell the approver why you need it. `muxon approval`
lists, shows, cancels, approves and rejects requests; `--all-tenants` is for platform administrators.

`muxon backup` (Enterprise) lists policies and backups, makes a backup, and restores one:

```bash
muxon backup policies
muxon backup set-policy web nightly
muxon backup create web --note "Before the update"
muxon backup list web
muxon backup restore BACKUP_ID --name web-restored --datacenter east
muxon backup restore-over web BACKUP_ID   # asks for the name of the VM; scripts pass --confirm web
muxon backup deleted-vms
```

`muxon placement-group` keeps VMs on different servers, or on one, in a datacenter with at least three servers.
New VMs can name a group, USB devices of the server and, with Enterprise, a CPU type and PCI devices such as GPUs:

```bash
muxon placement-group create db --datacenter east --apart --required
muxon vm create db1 --datacenter east --compute-profile Small --disk 20 --placement-group db
muxon vm create ai --datacenter east --compute-profile Large --disk 100 --cpu-type x86-64-v4 --device gpu:2
muxon vm devices ai
muxon vm add-device ai license-key   # a USB device, also while the VM runs
muxon vm remove-device ai gpu        # a PCI device needs a stopped VM
muxon placement-group add-vm db web --datacenter east   # web stays on its server
```

Platform administrators move VMs to another server of their datacenter:

```bash
muxon vm move-targets web            # which servers fit, and why the others do not
muxon vm move web --to pve2          # without --to, Muxon chooses the server
muxon vm move db --when-stopped      # waits until the VM is stopped for another reason
muxon vm moves --datacenter east
muxon vm cancel-move db
muxon vm noncompliant --datacenter east   # VMs that break a placement rule, why, and where a fix moves them
muxon vm fix web db --datacenter east     # or --all
```

`muxon vm create --move-while-running=false` and `muxon vm update db --move-while-running=false` mark a VM that
must not be moved while it runs.

`muxon datacenter` shows how much of a datacenter is given out, and says whether its VMs may have more memory than its
servers. Guarantees (Enterprise) are a part of the limits of a tenant, or an amount for one VM:

```bash
muxon datacenter capacity east
muxon datacenter set-capacity east --memory-overcommit=false
muxon datacenter guarantee east --tenant dev --cpu-percent 50 --memory-percent 50
muxon vm create db1 --datacenter east --compute-profile Small --disk 20 --guaranteed-memory-mb 4096
muxon vm guarantee db1 --cpus 2 --memory-mb share   # "share" is the percentage of the tenant
```

`muxon login` saves the credentials in your user configuration directory (`MUXON_CONFIG` overrides the
file), readable only by you. A saved token is only sent to the endpoint it was saved for.

## Terraform and OpenTofu

The provider is not published to a registry yet. To use a local build, add this to `~/.terraformrc`
(`~/.tofurc` for OpenTofu) and run `terraform plan` without `terraform init`:

```hcl
provider_installation {
  dev_overrides {
    "yorel-tech/muxon" = "/path/to/muxon-core/clients/bin"
  }
  direct {}
}
```

See [`examples/basic`](examples/basic/main.tf).

| Resource | Changes in place | Import ID |
|---|---|---|
| `muxon_tenant` | display name | `id` |
| `muxon_datacenter_grant` | limits, guaranteed parts | `tenant_id/datacenter_id` |
| `muxon_vpc` | name, description | `tenant_id/id` |
| `muxon_subnet` | none | `tenant_id/vpc_id/id` |
| `muxon_security_group` | none | `tenant_id/vpc_id/id` |
| `muxon_security_group_rule` | none | `tenant_id/vpc_id/security_group_id/id` |
| `muxon_stack` | name, description | `tenant_id/datacenter_id/id` |
| `muxon_placement_group` | name, rule, strength | `tenant_id/datacenter_id/id` |
| `muxon_vm` | description, backup policy, placement group, guarantee, devices, `move_while_running` | `tenant_id/id` |

A change that cannot be made in place replaces the object, which destroys a VM and its disks. Check the
plan.

If a VM needs approval (Enterprise), the apply fails with the ID of the request and the VM is not in the
state. After approval, `muxon approval get ID` shows the ID of the VM. Import it with
`terraform import muxon_vm.NAME tenant_id/id`.

Without `backup_policy_id`, a VM gets the default policy of its tenant (Enterprise) and keeps the one that it
has. An empty text means no backups.

`placement_group_id` needs a datacenter with at least three servers, and `cpu_type` needs Enterprise. Another
group does not move a VM, and another CPU type replaces it. `max_devices` of a grant says how many devices the
tenant can use.

`device` blocks name USB devices and, with Enterprise, PCI devices such as GPUs. A change adds and removes them
without replacing the VM. A running VM loses a removed USB device at once. PCI devices need a stopped VM: the
provider does not stop it, and the apply ends with the message to do so.

`move_while_running = false` keeps Muxon from moving the VM to another server while it runs, which can pause it
for a moment. The VM then only moves while it is stopped. Terraform does not move VMs, and a VM that was moved
causes no change in the plan.

`guaranteed_cpu_percent` and `guaranteed_memory_percent` of a grant, and `guaranteed_cpus` and `guaranteed_memory_mb` of a
VM need Enterprise. A VM without them gets the percentage of its tenant.

Data sources `muxon_tenant`, `muxon_datacenter`, `muxon_compute_profile` and `muxon_backup_policy` find an ID
by `name`.
`muxon_datacenter` needs a system role.

## Current limits of the server

- A VM that was never built cannot be deleted. Remove it from the Terraform state with a `removed` block.
- A deleted VPC or stack keeps its name, so it cannot be created again under the same name.
- A tenant that ever had a VPC cannot be deleted.

## Tests

```bash
go test ./...
```

The provider tests start a real Terraform. They are skipped unless `TF_ACC_TERRAFORM_PATH` names a
`terraform` or `tofu` binary.

The integration tests in [`test/`](test) run the CLI and the provider against a running Core. Use one you
can throw away: they create tenants, datacenters and networks and do not remove all of them. No hypervisor
is needed. Pull request checks do not run these tests.

```bash
export MUXON_ITS_ENDPOINT=http://localhost:8080
export MUXON_ITS_TOKEN=...            # of a system administrator
export MUXON_ITS_CLIENT_ID=...        # a service account
export MUXON_ITS_CLIENT_SECRET=...
export MUXON_ITS_TOKEN_URL=http://keycloak:8085/realms/muxon-dev/protocol/openid-connect/token
export TF_ACC_TERRAFORM_PATH="$(command -v terraform)"
make integration-test
```
