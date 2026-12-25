-- VMs that existed on the hypervisor before Muxon managed them.
ALTER TABLE vms ADD COLUMN adopted_at TIMESTAMPTZ;

COMMENT ON COLUMN vms.adopted_at IS
    'When an administrator put this existing hypervisor VM under Muxon; NULL if Muxon created it';
