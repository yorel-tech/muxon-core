-- VMs that are not where the rules want them, and since when. The rules decide, this only remembers.
CREATE TABLE placement_breaks (
    vm_id     UUID NOT NULL REFERENCES vms (id) ON DELETE CASCADE,
    -- GROUP, POLICY or CPU_TYPE
    rule_kind TEXT NOT NULL,
    -- The placement group or policy. A VM has only one CPU type, so its own ID stands for that.
    rule_id   UUID NOT NULL,
    -- How it came about. The list can grow, so it is not checked here.
    cause     TEXT NOT NULL,
    move_id   UUID REFERENCES vm_moves (id) ON DELETE SET NULL,
    since     TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (vm_id, rule_kind, rule_id)
);

ALTER TABLE vm_moves ADD COLUMN outside_user TEXT;
COMMENT ON COLUMN vm_moves.outside_user IS 'Who moved the VM in the hypervisor, where it says so';

ALTER TABLE vms ADD COLUMN marked_at TIMESTAMPTZ;
COMMENT ON COLUMN vms.marked_at IS 'When the VM got the note on the hypervisor that Muxon manages it';
