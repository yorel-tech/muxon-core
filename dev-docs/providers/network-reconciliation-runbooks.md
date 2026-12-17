# Network reconciliation runbooks

Operator diagnostics live at `GET /api/v1/providers/{providerId}/network-operations`. The caller must have `SYSTEM_SETTINGS`. Tenant users are denied. On-demand reconciliation is `POST /api/v1/providers/{providerId}/network-operations/reconcile`. History rows include the resource id, operation, provider task id, attempt, status, and error category. Error text is redacted.

## SDN apply failure

When `error_category` is `SDN_APPLY_FAILED`, read the provider task id from the operation row and the `sdn_apply_duration_ms` sample. Leave the subnet non-active. After the Proxmox task is no longer running, call the reconcile endpoint. Do not apply the SDN configuration by hand and do not flush unrelated VNets.

## VLAN exhaustion

When `error_category` is `VLAN_EXHAUSTED`, read `vlan_used` against the configured pool. Stop creating subnets in that datacenter. Reconciliation does not steal a VLAN tag from an operator bridge. Free a Muxon-owned tag only after the subnet that holds it has been deleted.

## Edge outage

When `error_category` is `EDGE_OUTAGE`, read `edge_generation` and `edge_capacity`. Gateways, floating IPs, and load balancers stay non-active. Retry the reconcile endpoint once the edge health check returns `SERVING`. Do not install nftables or IPVS rules from the operator shell.

## Firewall drift

When `error_category` is `FIREWALL_DRIFT` or reconciliation reports `MISSING_OWNED` for a firewall rule, the next reconcile recreates that Muxon-owned rule. An `UNOWNED_COLLISION` or `INCOMPATIBLE_DRIFT` decision is reported and the observed rule is not overwritten. Confirm the ownership comment before any manual edit.

## Safe cleanup

Delete only objects whose ownership comment matches the Muxon provider and subnet. The reconcile endpoint is the cleanup trigger for missing owned objects. Do not run `ipvsadm -C`, `nft flush ruleset`, or delete a VNet whose alias is empty or belongs to another owner. Disabling `muxon.proxmox.networking.enabled` stops new mutations and leaves existing provider objects in place.
