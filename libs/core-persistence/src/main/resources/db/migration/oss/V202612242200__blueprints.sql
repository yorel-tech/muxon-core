-- Blueprints: a tenant's reusable description of a stack, in YAML.
CREATE TABLE blueprint (
    id          UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id   UUID NOT NULL REFERENCES tenants (id) ON DELETE CASCADE,
    name        TEXT NOT NULL,
    description TEXT,
    definition  TEXT NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_blueprint_tenant_name UNIQUE (tenant_id, name)
);

CREATE TRIGGER trg_blueprint_updated
    BEFORE UPDATE ON blueprint
    FOR EACH ROW EXECUTE FUNCTION trigger_set_timestamp();

-- A stack outlives the blueprint it was deployed from.
ALTER TABLE stack ADD COLUMN blueprint_id UUID REFERENCES blueprint (id) ON DELETE SET NULL;
CREATE INDEX idx_stack_blueprint ON stack (blueprint_id);

-- A deleted VM keeps its row. It must not keep its name, or a stack could be deployed only once.
ALTER TABLE vms DROP CONSTRAINT unique_vm_name_grant;
CREATE UNIQUE INDEX uq_vm_name_grant ON vms (tenant_datacenter_grant_id, name)
    WHERE status <> 'DELETED';
