# How a VM command is carried out

Core records what the user wants. An orchestrator does the work on the hypervisor and reports what happened. They share a
queue in PostgreSQL, so any copy of either can take part, and any of them can stop at any moment.

## From the request to the result

| Step | Where | What happens |
|---|---|---|
| 1 | `VmsService` (Core) | Checks the request and stores the VM as `PENDING` |
| 2 | `RepeatableCalls` (Core) | Calls the orchestrator with a request ID. If the answer is lost, the call is repeated with the same ID |
| 3 | `JobService` (orchestrator) | Stores a job and a command in one transaction. For a repeated request ID it returns the first job |
| 4 | `UnifiedTaskPoller` | Claims commands and hands them to `VmCommandSlots`, which run up to 12 side by side |
| 5 | `TaskRouter`, `VmTaskExecutor` | Calls the `VmProvider` of the hypervisor |
| 6 | `VmTaskExecutor` | Stores the entity event, the task event and the end of the command in one transaction |
| 7 | `EntityEventProcessor` (Core) | Changes the VM. Only it changes the state of a VM |
| 8 | `TaskEventProcessor` (orchestrator) | Changes the job |

Other changes to a VM, such as disks and snapshots, skip step 2: `AfterCommitCommandSender` stores the command in the transaction of
the change.

## The queue

Commands and events are rows of `orchestrator_queue`.

- **Claims.** A worker takes rows with `FOR UPDATE SKIP LOCKED`, so workers never wait for each other. A claim has a `claim_id` and
  ends at `claimed_until`, which is `muxon.worker.claim-timeout-seconds` (120) ahead. `ClaimedCommands` renews it.
- **Order.** Rows with the same `ordering_key` are handed out one after the other, in the order of `seq`. The key is the VM, subnet or
  VPC for commands and entity events, the job for task events, and the provider for library copies.
- **Takeover.** When a worker dies, its claims end and the rows become `PENDING` again. A worker does this only after it has reached
  the database without a break for half the claim timeout, because after an outage every claim has ended although the workers live.
- **Late results.** Whoever ends or renews a command names the `claim_id`. A worker that lost its claim gets a `ClaimLostException`
  and stops.

## Retries

A command may be started more than once, so every step has to be safe to repeat.

- Before the Proxmox provider waits for a task, it saves the ID of the task in the `checkpoint` of the command. A retry waits for
  that task instead of starting another.
- A creation also saves the node and the VM number before it sends the request, and writes `muxon-vm-id: <id>` into the notes of the
  VM. A retry continues with that VM, or deletes it and starts again. It never touches a VM without this ID.
- When a worker loses its claim or the database, the work is **interrupted**, not failed. `Interruptions.rethrow` at the start of
  every catch-all makes sure that nobody reports it as a failure.

## Creations that never started

If Core dies between steps 1 and 3, the VM has no job. `TaskMonitoringService` marks such a VM as `ERROR` after 5 minutes.

## Other queues

Implementations of `CommandQueue`, `TaskEventQueue` and `EntityEventQueue` can replace the database queue. Enterprise has one for Kafka
(`muxon.queue.backend=kafka`), which supports one copy of each service only.
