-- Work that only one copy of Muxon may do at a time.
CREATE TABLE work_claims (
    name          TEXT PRIMARY KEY,
    claim_id      UUID NOT NULL,
    claimed_until TIMESTAMPTZ NOT NULL
);
COMMENT ON TABLE work_claims IS 'Work that one copy of a service does; its copy renews the claim until the work is done';

-- The nodes chosen for VMs that are still being built.
CREATE TABLE vm_placements (
    vm_id     UUID PRIMARY KEY REFERENCES vms (id) ON DELETE CASCADE,
    node_id   UUID NOT NULL REFERENCES nodes (id) ON DELETE CASCADE,
    memory_mb BIGINT NOT NULL
);
CREATE INDEX idx_vm_placements_node ON vm_placements (node_id);
COMMENT ON TABLE vm_placements IS 'Node chosen for a VM until its own row has the node';

-- Replaced by work_claims.
DROP TABLE lease_job_claims;

-- A repeated request to the orchestrator returns the job of the first one. Until now nothing filled the column.
CREATE UNIQUE INDEX idx_jobs_request ON jobs (request_id);
