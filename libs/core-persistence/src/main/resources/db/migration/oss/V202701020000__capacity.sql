-- How much a datacenter may give out. Empty ratios mean no limit, which is how existing datacenters
-- behaved before.
ALTER TABLE datacenters
    ADD COLUMN memory_ratio NUMERIC(4, 2) CHECK (memory_ratio BETWEEN 1 AND 2),
    -- Virtual CPUs for each CPU thread.
    ADD COLUMN cpu_ratio NUMERIC(4, 2) CHECK (cpu_ratio BETWEEN 1 AND 16),
    -- Servers whose capacity stays free for a failure.
    ADD COLUMN spare_nodes INTEGER NOT NULL DEFAULT 0 CHECK (spare_nodes >= 0),
    -- Kept on each server for itself. Empty means a share of its memory.
    ADD COLUMN host_memory_mb BIGINT CHECK (host_memory_mb >= 0);

-- The part of a tenant's limits that is always there for it. Set by the Enterprise edition.
ALTER TABLE tenant_datacenter_grants
    ADD COLUMN guaranteed_cpu_percent INTEGER NOT NULL DEFAULT 0
        CHECK (guaranteed_cpu_percent BETWEEN 0 AND 100),
    ADD COLUMN guaranteed_memory_percent INTEGER NOT NULL DEFAULT 0
        CHECK (guaranteed_memory_percent BETWEEN 0 AND 100);

-- The CPU weight and minimum memory that the hypervisor last got for a VM. Null means that Muxon
-- never set them.
ALTER TABLE vms ADD COLUMN applied_tuning TEXT;
