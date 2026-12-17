-- Proxmox networking operations support
-- Covers: provider_network_allocation, network_operation
--
-- provider_network_allocation implements transactional VLAN (and future resource) allocation
-- per fabric network. The UNIQUE constraints are the final race guard for concurrent
-- reservations: two transactions reserving the same tag fail with a unique violation and
-- exactly one wins. VLANs 1 and 4095 are never allocatable (reserved).
--
-- network_operation retains provider task diagnostics (task id, attempt, error category,
-- redacted error) for subnet/gateway/edge operations and reconciliation.

-- ─── provider_network_allocation ─────────────────────────────────────────────

CREATE TABLE provider_network_allocation (
    id                UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    fabric_network_id UUID NOT NULL REFERENCES fabric_network (id) ON DELETE CASCADE,
    resource_type     TEXT NOT NULL DEFAULT 'VLAN',
    numeric_value     INTEGER NOT NULL,
    owner_type        TEXT NOT NULL DEFAULT 'SUBNET',
    owner_id          UUID NOT NULL,
    status            TEXT NOT NULL DEFAULT 'RESERVED',
    created_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_pna_fabric_resource_value UNIQUE (fabric_network_id, resource_type, numeric_value),
    CONSTRAINT uq_pna_fabric_owner UNIQUE (fabric_network_id, owner_type, owner_id),
    CONSTRAINT chk_pna_vlan_range CHECK (
        resource_type != 'VLAN' OR (numeric_value BETWEEN 2 AND 4094)
    )
);

CREATE INDEX idx_pna_fabric ON provider_network_allocation (fabric_network_id);
CREATE INDEX idx_pna_owner ON provider_network_allocation (fabric_network_id, owner_type, owner_id);
CREATE INDEX idx_pna_status ON provider_network_allocation (status);

CREATE TRIGGER trg_provider_network_allocation_updated
    BEFORE UPDATE ON provider_network_allocation
    FOR EACH ROW EXECUTE FUNCTION trigger_set_timestamp();

-- ─── network_operation ───────────────────────────────────────────────────────
-- Error messages stored here MUST already be redacted (no tokens, tickets, or keys).

CREATE TABLE network_operation (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    resource_type    TEXT NOT NULL,
    resource_id      UUID,
    operation        TEXT NOT NULL,
    provider_task_id TEXT,
    attempt          INTEGER NOT NULL DEFAULT 1,
    status           TEXT NOT NULL DEFAULT 'PENDING',
    error_category   TEXT,
    error_message    TEXT,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at       TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_network_operation_resource ON network_operation (resource_type, resource_id);
CREATE INDEX idx_network_operation_status ON network_operation (status);

CREATE TRIGGER trg_network_operation_updated
    BEFORE UPDATE ON network_operation
    FOR EACH ROW EXECUTE FUNCTION trigger_set_timestamp();
