-- VXLAN zones that Muxon creates for provider networks.

ALTER TYPE entity_type ADD VALUE IF NOT EXISTS 'FABRIC_NETWORK';

ALTER TABLE fabric_network
    ADD COLUMN managed_zone BOOLEAN NOT NULL DEFAULT FALSE,
    -- Set before the zone is created, because a zone in Proxmox has no place for a mark.
    ADD COLUMN zone_claimed BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN zone_mtu INTEGER,
    -- The address of each node on the underlay bridge, by the name of the node.
    ADD COLUMN zone_peers JSONB,
    ADD COLUMN deleting BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN last_error TEXT;
