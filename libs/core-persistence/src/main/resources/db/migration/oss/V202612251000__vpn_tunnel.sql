-- Site-to-site IPsec tunnels of a VPC. The edge node ends the tunnel on the floating IP.
CREATE TABLE vpn_tunnel (
    id                     UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    vpc_id                 UUID NOT NULL REFERENCES vpc (id) ON DELETE CASCADE,
    floating_ip_id         UUID NOT NULL REFERENCES floating_ip (id),
    network_edge_node_id   UUID REFERENCES network_edge_node (id) ON DELETE SET NULL,
    name                   TEXT NOT NULL,
    type                   TEXT NOT NULL DEFAULT 'IPSEC',
    peer_address           TEXT NOT NULL,
    peer_id                TEXT,
    remote_cidrs           TEXT[] NOT NULL,
    pre_shared_key         TEXT NOT NULL,
    pre_shared_key_version INTEGER NOT NULL DEFAULT 1,
    status                 TEXT NOT NULL DEFAULT 'PENDING',
    connection_state       TEXT NOT NULL DEFAULT 'UNKNOWN',
    connection_checked_at  TIMESTAMPTZ,
    created_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at             TIMESTAMPTZ NOT NULL DEFAULT now(),
    -- Core allows one tunnel for each VPC.
    CONSTRAINT uq_vpn_tunnel_vpc UNIQUE (vpc_id),
    CONSTRAINT uq_vpn_tunnel_floating_ip UNIQUE (floating_ip_id),
    CONSTRAINT ck_vpn_tunnel_connection_state CHECK (connection_state IN ('UP', 'DOWN', 'UNKNOWN'))
);

COMMENT ON COLUMN vpn_tunnel.pre_shared_key IS 'Encrypted with the instance encryption key.';
COMMENT ON COLUMN vpn_tunnel.pre_shared_key_version IS
    'Grows with each new key, so a change can be detected without comparing keys.';
COMMENT ON COLUMN vpn_tunnel.status IS 'Whether the edge node has accepted the tunnel.';
COMMENT ON COLUMN vpn_tunnel.connection_state IS 'Whether the tunnel is connected to its peer.';

CREATE TRIGGER trg_vpn_tunnel_updated
    BEFORE UPDATE ON vpn_tunnel
    FOR EACH ROW EXECUTE FUNCTION trigger_set_timestamp();
