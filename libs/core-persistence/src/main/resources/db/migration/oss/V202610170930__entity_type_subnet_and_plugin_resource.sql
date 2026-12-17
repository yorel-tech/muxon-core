-- Java EntityType gained PLUGIN_RESOURCE and SUBNET after the original entity_type enum.
-- The orchestrator poller queries SUBNET; Postgres rejects any label missing from the enum.

ALTER TYPE entity_type ADD VALUE IF NOT EXISTS 'PLUGIN_RESOURCE';
ALTER TYPE entity_type ADD VALUE IF NOT EXISTS 'SUBNET';
