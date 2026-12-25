-- Jobs that add and remove disks and network cards of existing VMs.

ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_ADD_DISK';
ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_REMOVE_DISK';
ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_ADD_NIC';
ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_REMOVE_NIC';
