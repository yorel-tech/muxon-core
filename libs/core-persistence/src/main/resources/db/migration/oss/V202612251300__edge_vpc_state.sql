-- What each edge node was last told about each VPC.
--
-- vpc_id has no foreign key on purpose: the row must outlive the VPC until the edge node has
-- removed that VPC's rules.
CREATE TABLE edge_vpc_state (
    id             UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    vpc_id         UUID NOT NULL,
    edge_node_id   UUID NOT NULL REFERENCES network_edge_node (id) ON DELETE CASCADE,
    generation     BIGINT NOT NULL DEFAULT 0,
    content_digest TEXT,
    attachments    JSONB,
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_edge_vpc_state UNIQUE (vpc_id, edge_node_id)
);

CREATE INDEX idx_edge_vpc_state_node ON edge_vpc_state (edge_node_id);

COMMENT ON COLUMN edge_vpc_state.attachments IS
    'Tenant NICs that Muxon added to the edge machine for this VPC, so they can be removed later.';

CREATE TRIGGER trg_edge_vpc_state_updated
    BEFORE UPDATE ON edge_vpc_state
    FOR EACH ROW EXECUTE FUNCTION trigger_set_timestamp();

-- Nothing was ever sent to an edge node before this version, so no gateway is really active yet.
-- The next reconciliation sets the status again.
UPDATE internet_gateway SET status = 'PENDING' WHERE status = 'ACTIVE';
UPDATE nat_gateway SET status = 'PENDING' WHERE status = 'ACTIVE';
UPDATE load_balancer SET status = 'PENDING' WHERE status = 'ACTIVE';
