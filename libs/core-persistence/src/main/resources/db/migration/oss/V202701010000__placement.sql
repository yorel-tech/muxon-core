-- What the choice of a node for a new VM needs to know. The Enterprise edition fills the tables for
-- groups, policies and hardware types. The choice itself is in Core.

-- Read from the hypervisor. Null means not read yet, which rules out nothing.
ALTER TABLE nodes
    ADD COLUMN cpu_vendor TEXT,
    ADD COLUMN cpu_flags TEXT[],
    ADD COLUMN cpu_models TEXT[],
    ADD COLUMN storages TEXT[],
    ADD COLUMN devices JSONB,
    -- Guests that Muxon does not manage.
    ADD COLUMN other_guests INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN other_vcpus INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN other_memory_mb BIGINT NOT NULL DEFAULT 0;

CREATE TABLE placement_groups (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_datacenter_grant_id UUID NOT NULL
        REFERENCES tenant_datacenter_grants (id) ON DELETE CASCADE,
    stack_id UUID REFERENCES stack (id) ON DELETE CASCADE,
    name VARCHAR(320) NOT NULL,
    rule TEXT NOT NULL CHECK (rule IN ('APART', 'TOGETHER')),
    strength TEXT NOT NULL DEFAULT 'PREFERRED' CHECK (strength IN ('REQUIRED', 'PREFERRED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (tenant_datacenter_grant_id, name)
);
CREATE INDEX idx_placement_groups_stack ON placement_groups (stack_id);

CREATE TABLE host_groups (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    datacenter_id UUID NOT NULL REFERENCES datacenters (id) ON DELETE CASCADE,
    name VARCHAR(63) NOT NULL,
    description TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (datacenter_id, name)
);

CREATE TABLE host_group_nodes (
    host_group_id UUID NOT NULL REFERENCES host_groups (id) ON DELETE CASCADE,
    node_id UUID NOT NULL REFERENCES nodes (id) ON DELETE CASCADE,
    PRIMARY KEY (host_group_id, node_id)
);

CREATE TABLE cpu_types (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    datacenter_id UUID NOT NULL REFERENCES datacenters (id) ON DELETE CASCADE,
    name VARCHAR(63) NOT NULL,
    description TEXT,
    model TEXT NOT NULL,
    flags TEXT[] NOT NULL DEFAULT '{}',
    vendor TEXT CHECK (vendor IN ('INTEL', 'AMD')),
    is_default BOOLEAN NOT NULL DEFAULT false,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (datacenter_id, name)
);
CREATE UNIQUE INDEX uk_cpu_types_default ON cpu_types (datacenter_id) WHERE is_default;

CREATE TABLE device_types (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    datacenter_id UUID NOT NULL REFERENCES datacenters (id) ON DELETE CASCADE,
    name VARCHAR(63) NOT NULL,
    description TEXT,
    -- A PCI resource mapping on Proxmox, or vendor:product on libvirt.
    source TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (datacenter_id, name),
    UNIQUE (datacenter_id, source)
);

CREATE TABLE placement_policies (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    datacenter_id UUID NOT NULL REFERENCES datacenters (id) ON DELETE CASCADE,
    name VARCHAR(63) NOT NULL,
    description TEXT,
    host_group_id UUID NOT NULL REFERENCES host_groups (id),
    effect TEXT NOT NULL CHECK (effect IN ('RUN_ON', 'KEEP_OFF')),
    strength TEXT NOT NULL CHECK (strength IN ('REQUIRED', 'PREFERRED')),
    exclusive BOOLEAN NOT NULL DEFAULT false,
    -- An empty list is no condition.
    os_types TEXT[] NOT NULL DEFAULT '{}',
    tenant_ids UUID[] NOT NULL DEFAULT '{}',
    template_ids UUID[] NOT NULL DEFAULT '{}',
    device_type_ids UUID[] NOT NULL DEFAULT '{}',
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (datacenter_id, name),
    CHECK (NOT exclusive OR effect = 'RUN_ON'),
    CHECK (cardinality(os_types) + cardinality(tenant_ids) + cardinality(template_ids)
        + cardinality(device_type_ids) > 0)
);

ALTER TABLE vms
    ADD COLUMN placement_group_id UUID REFERENCES placement_groups (id) ON DELETE SET NULL,
    ADD COLUMN cpu_type_id UUID REFERENCES cpu_types (id) ON DELETE SET NULL;
CREATE INDEX idx_vms_placement_group ON vms (placement_group_id);

-- One row per device. It belongs to the VM until the VM is deleted, also while the VM is stopped.
CREATE TABLE vm_devices (
    vm_id UUID NOT NULL REFERENCES vms (id) ON DELETE CASCADE,
    slot INTEGER NOT NULL,
    device_type_id UUID NOT NULL REFERENCES device_types (id) ON DELETE CASCADE,
    -- The PCI address on libvirt, set with the choice of the node. Proxmox picks its own.
    address TEXT,
    PRIMARY KEY (vm_id, slot)
);
CREATE INDEX idx_vm_devices_type ON vm_devices (device_type_id);
