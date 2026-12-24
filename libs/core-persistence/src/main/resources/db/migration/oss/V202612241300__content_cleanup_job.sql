-- Removes the copies of deleted library items from provider storage.

ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'CONTENT_DATACENTER_CLEANUP';
