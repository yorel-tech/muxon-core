-- Further nodes of the same Proxmox cluster, used when the endpoint does not answer.
ALTER TABLE providers
    ADD COLUMN additional_endpoints jsonb NOT NULL DEFAULT '[]'::jsonb;
