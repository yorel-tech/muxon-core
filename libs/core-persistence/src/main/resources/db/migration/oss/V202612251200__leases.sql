-- Expiry dates of VMs and stacks, and the emails about them.

-- A VM in a stack that has a lease follows the stack and has no row of its own.
CREATE TABLE leases (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    vm_id UUID UNIQUE REFERENCES vms (id) ON DELETE CASCADE,
    stack_id UUID UNIQUE REFERENCES stack (id) ON DELETE CASCADE,
    expires_at TIMESTAMPTZ NOT NULL,
    -- When expires_at was last set. Warnings that were due before it are not sent.
    set_at TIMESTAMPTZ NOT NULL,
    -- Who set it last, and so who is warned.
    set_by UUID REFERENCES idp_users (id) ON DELETE SET NULL,
    -- How often it was moved to a later date.
    renewals INTEGER NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT lease_has_one_target CHECK (num_nonnulls(vm_id, stack_id) = 1)
);

CREATE INDEX ix_leases_expires ON leases (expires_at);

CREATE TABLE lease_notices (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    lease_id UUID NOT NULL REFERENCES leases (id) ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK (kind IN ('EXPIRING', 'EXPIRED', 'DELETING')),
    -- The expiry or deletion time that the notice is about, and how long before it is sent.
    about TIMESTAMPTZ NOT NULL,
    lead_minutes BIGINT NOT NULL DEFAULT 0,
    status TEXT NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'SENT', 'FAILED', 'SKIPPED')),
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    last_error TEXT,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT lease_notice_once UNIQUE (lease_id, kind, about, lead_minutes)
);

CREATE INDEX ix_lease_notices_pending ON lease_notices (next_attempt_at) WHERE status = 'PENDING';

-- One row. Whoever moves claimed_until forward runs the lease job, so that several copies of Core
-- do not all run it.
CREATE TABLE lease_job_claims (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    claimed_until TIMESTAMPTZ NOT NULL
);

INSERT INTO lease_job_claims (id, claimed_until) VALUES (1, '2000-01-01T00:00:00Z');
