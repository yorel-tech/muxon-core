-- Audit entries now name tenants and users. Keep the entries when those are deleted, and do not let
-- an entry block the deletion.
ALTER TABLE audit_logs DROP CONSTRAINT audit_logs_tenant_id_fkey;
ALTER TABLE audit_logs
    ADD CONSTRAINT audit_logs_tenant_id_fkey
    FOREIGN KEY (tenant_id) REFERENCES tenants(id) ON DELETE SET NULL;

ALTER TABLE audit_logs DROP CONSTRAINT audit_logs_actor_user_id_fkey;
ALTER TABLE audit_logs
    ADD CONSTRAINT audit_logs_actor_user_id_fkey
    FOREIGN KEY (actor_user_id) REFERENCES idp_users(id) ON DELETE SET NULL;

-- The tenant dashboard reads the latest entries of one tenant.
CREATE INDEX ix_audit_logs_tenant_created ON audit_logs (tenant_id, created_at DESC);
