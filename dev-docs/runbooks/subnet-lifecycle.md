# Subnet Lifecycle Runbook

How provider subnets move through Muxon, where to look when they get stuck, and how to
recover. Source of truth for names and states: `NetworkQueueCommands`, `EntityEventTypes`,
`SubnetEntity.SubnetStatus`, and `NetworkRetryPolicy` — the examples below quote them
verbatim, and the unit tests (`NetworkTaskExecutorTest`, `SubnetServiceTest`,
`SubnetEntityEventHandlerTest`, `SubnetQueueSerializationTest`) pin the behavior.

## Lifecycle

```text
POST /api/v1/tenants/{t}/vpcs/{v}/subnets
  └─ row saved as PENDING, SUBNET_PROVISION_COMMAND enqueued after commit
       ├─ worker: createSubnetSegment → subnet.provisioned → ACTIVE (+ provider handle)
       ├─ retryable failure → re-enqueued with attempt+1 (up to 5 attempts)
       └─ terminal failure → subnet.provisioning.failed → ERROR (row kept)

DELETE /api/v1/tenants/{t}/vpcs/{v}/subnets/{s}
  ├─ VMs still attached → 409, nothing enqueued (detach them first)
  ├─ already DELETING → no-op, nothing enqueued (cleanup in flight)
  └─ else row → DELETING, SUBNET_DELETE_COMMAND enqueued
       ├─ worker: deleteSubnetSegment → subnet.deleted → row + RBAC bindings removed
       └─ terminal failure → subnet.deletion.failed → ERROR (row kept for recovery)
```

Rules that never bend:

- A rollback never enqueues: the provision command is registered with
  `TransactionSynchronizationManager.afterCommit`, so a failed `POST` leaves no orphan work.
- Control-plane rows are deleted **only** on `subnet.deleted` — never before the worker
  confirms provider cleanup.
- Repeated deliveries converge: provisioning an `ACTIVE` row with a handle is adopted,
  deleting a missing row is a no-op.

## Queue, event, and task names

| Step | Queue command (`queue_type`) | Entity event (`event_type`) |
|---|---|---|
| Provision | `SUBNET_PROVISION_COMMAND` | `subnet.provisioned` / `subnet.provisioning.failed` |
| Delete | `SUBNET_DELETE_COMMAND` | `subnet.deleted` / `subnet.deletion.failed` |

All four carry `entity_type = SUBNET` and a payload with `subnetId` plus a 1-based `attempt`.
The worker also emits task events (`task.started` / `task.completed` / `task.failed`) on the
same command id for the orchestrator pipeline. Related vocabulary that shares the same
machinery but is owned by later groups: `NIC_POLICY_APPLY_COMMAND`,
`EDGE_STATE_RECONCILE_COMMAND`, `FABRIC_READINESS_REFRESH_COMMAND`.

## Retry and backoff

`NetworkRetryPolicy.classify` decides per attempt (max 5); delays are advisory — the OSS
queue has no delayed-visibility primitive, so the delay rides on the re-enqueued command's
metadata (`retryAfterSeconds`) until the reconciler honors it.

| Failure | Path | Backoff (attempt 1–4) |
|---|---|---|
| Provider call timeout, `SERVER_ERROR`/`NETWORK`/`TIMEOUT`, name conflicts, unknown errors | retry, `RETRYING` row | 5s, 10s, 20s, 40s |
| `AUTHENTICATION`/`FORBIDDEN`, `NOT_FOUND`/`INVALID_REQUEST`, `UnsupportedOperationException`, interrupted, budget exhausted | terminal, `FAILED` row + `ERROR` subnet | — |

Every persisted message passes through `ProxmoxApiClient.redact`: passwords, `PVEAPIToken=`
secrets, `PVE:` ticket values, and CSRF tokens are masked before they reach
`network_operation` or the queue.

## Diagnostics

Subnet rows live in `subnet` (`status` is one of `PENDING`, `ACTIVE`, `ERROR`, `DELETING`);
per-attempt evidence lives in `network_operation`; queue state lives in
`orchestrator_queue` (`status` is `PENDING`, `PROCESSING`, `COMPLETED`, or `FAILED`).

```sql
-- Why did this subnet fail? (newest attempt first; messages are pre-redacted)
SELECT operation, attempt, status, error_category, error_message, provider_task_id
  FROM network_operation
 WHERE resource_type = 'SUBNET' AND resource_id = '<subnet-uuid>'
 ORDER BY attempt DESC;

-- Is work still queued for it?
SELECT queue_type, status, created_at
  FROM orchestrator_queue
 WHERE entity_type = 'SUBNET' AND entity_id = '<subnet-uuid>'
 ORDER BY created_at DESC;
```

Fail-closed readiness (no mutation) for the subnet's fabric, as a system admin:

```bash
curl -H "Authorization: Bearer $ADMIN_JWT" \
  'https://muxon.example.com/api/v1/datacenters/<dc>/fabric-networks/<fabric>/proxmox-readiness' | jq .
```

Compare with the provider side (same paths the worker calls):

```bash
pvesh get /cluster/sdn/zones --output-format json | jq '.[] | {zone, type, mtu}'
pvesh get /cluster/sdn/vnets --output-format json | jq '.[] | {vnet, zone, alias}'
pvesh get /cluster/sdn/vnets/<vnet>/subnets --output-format json   # simple zones only
pvesh get /nodes/<node>/sdn/zones/<zone>/content --output-format json   # wants "available"
```

## Recovery recipes

**Stuck `PENDING`.** Check `orchestrator_queue`: a `FAILED` provision entry plus zero
`network_operation` rows means the failure happened before the provider call (missing fabric,
non-Proxmox provider, bad command) — the queue error text names it. A `PENDING` entry with
old `created_at` means no worker claimed it — check worker liveness, then wait or restart
workers; commands are idempotent.

**`ERROR` after provisioning failed.** Read the newest `network_operation` row:
`PERMISSION_DENIED` → fix the token role (see `proxmox-api-token-roles.md`) then delete and
recreate the subnet; `INVALID_CONFIGURATION` → fix the fabric config and recreate;
`TIMEOUT_UNKNOWN`/`PROVIDER_TASK_FAILED` after attempt 5 → the provider may have applied a
lost success, so look for a VNet whose `alias` names the subnet before recreating to avoid a
duplicate segment.

**`ERROR` after deletion failed.** The provider segment still exists. Remove it by hand
(in a simple zone first `pvesh delete /cluster/sdn/vnets/<vnet>/subnets/<id>`, then, only when
the VNet is Muxon-owned and empty, `pvesh delete /cluster/sdn/vnets/<vnet>` and
`pvesh set /cluster/sdn` — never touch operator-owned zones), then `DELETE` the subnet again: a non-`DELETING` row re-enqueues cleanup, and the now-absent
segment completes idempotently. (PVE subnet ids are `<zone>-<cidr>` with `/` written as `-`,
e.g. `zone1-10.0.1.0-24` — copy the exact id from the `pvesh get` output above.)

**`DELETE` returns 409.** Detach or delete the attached VMs first; the API names the
blocking subnet. Re-issuing `DELETE` while `DELETING` is safe — it is a no-op.
