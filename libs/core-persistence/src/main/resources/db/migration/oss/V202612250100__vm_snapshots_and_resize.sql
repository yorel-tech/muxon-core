-- Snapshots of VMs, and the resources a VM holds while a resize or revert is in progress.

ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_SNAPSHOT_DELETE';
ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_SNAPSHOT_REVERT';

-- While set, the VM counts against its grant's limits with this spec instead of its own.
ALTER TABLE vms ADD COLUMN reserved_spec JSONB;

CREATE TABLE vm_snapshots (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    vm_id UUID NOT NULL REFERENCES vms (id) ON DELETE CASCADE,
    name VARCHAR(64) NOT NULL,
    description VARCHAR(255),
    include_memory BOOLEAN NOT NULL DEFAULT false,
    status VARCHAR(16) NOT NULL,
    -- Whether the hypervisor finished taking it. A failed delete leaves a finished one usable.
    complete BOOLEAN NOT NULL DEFAULT false,
    -- What the VM was when the snapshot was taken, so that a revert can record it again.
    vm_spec JSONB NOT NULL,
    attached_iso_item_ids UUID[],
    install JSONB,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uk_vm_snapshots_name UNIQUE (vm_id, name),
    CONSTRAINT chk_vm_snapshots_status
        CHECK (status IN ('CREATING', 'AVAILABLE', 'DELETING', 'REVERTING', 'ERROR'))
);

CREATE INDEX idx_vm_snapshots_vm ON vm_snapshots (vm_id);
