-- Edge reconciliation is queued per VPC.
ALTER TYPE entity_type ADD VALUE IF NOT EXISTS 'VPC';
