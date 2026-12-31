-- Jobs that delete a backup and restore one. VM_BACKUP is there already.
ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_BACKUP_DELETE';
ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_RESTORE';

-- VM numbers of a hypervisor cluster that no new VM may get, because backups of the VM that had the
-- number still exist. The hypervisor tells backups apart by this number only. The Enterprise
-- edition fills this table.
CREATE TABLE held_vm_numbers (
    provider_id UUID NOT NULL REFERENCES providers (id) ON DELETE CASCADE,
    vm_number INTEGER NOT NULL,
    PRIMARY KEY (provider_id, vm_number)
);
