-- Moves of VMs between servers.
CREATE TABLE vm_moves (
    id               UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    vm_id            UUID NOT NULL REFERENCES vms (id) ON DELETE CASCADE,
    datacenter_id    UUID NOT NULL REFERENCES datacenters (id) ON DELETE CASCADE,
    from_node_id     UUID REFERENCES nodes (id) ON DELETE SET NULL,
    -- While the move runs, the VM counts on this server too.
    to_node_id       UUID REFERENCES nodes (id) ON DELETE SET NULL,
    -- The server that somebody asked for, if they named one.
    wanted_node_id   UUID REFERENCES nodes (id) ON DELETE SET NULL,
    -- ADMIN, or why Muxon moves it. The list grows, so it is not checked here.
    cause            TEXT NOT NULL,
    state            TEXT NOT NULL CHECK (state IN
        ('SUGGESTED', 'WAITING', 'RUNNING', 'DONE', 'FAILED', 'CANCELLED')),
    -- Whether it waits until the VM is stopped.
    when_stopped     BOOLEAN NOT NULL DEFAULT false,
    cancel_requested BOOLEAN NOT NULL DEFAULT false,
    reason           TEXT,
    error            TEXT,
    -- The devices that are held on the new server.
    devices          JSONB NOT NULL DEFAULT '[]',
    local_disk_bytes BIGINT,
    requested_by     UUID REFERENCES idp_users (id) ON DELETE SET NULL,
    job_id           UUID,
    created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
    started_at       TIMESTAMPTZ,
    ended_at         TIMESTAMPTZ
);
CREATE UNIQUE INDEX uk_vm_moves_open ON vm_moves (vm_id) WHERE state IN ('WAITING', 'RUNNING');
CREATE INDEX idx_vm_moves_vm ON vm_moves (vm_id, ended_at);
CREATE INDEX idx_vm_moves_datacenter ON vm_moves (datacenter_id, created_at);
COMMENT ON TABLE vm_moves IS 'Moves of VMs between servers; ended ones are kept for 90 days';

ALTER TABLE vms ADD COLUMN move_while_running BOOLEAN NOT NULL DEFAULT true;
COMMENT ON COLUMN vms.move_while_running IS 'False when the owner wants the VM moved only while it is stopped';
