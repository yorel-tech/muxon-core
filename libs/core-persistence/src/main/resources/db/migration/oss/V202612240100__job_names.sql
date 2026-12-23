-- ISO attach, ISO detach, template publish and console jobs were recorded as VM_CREATE.

ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_ATTACH_ISO';
ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_DETACH_ISO';
ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_PUBLISH_TEMPLATE';
ALTER TYPE job_type ADD VALUE IF NOT EXISTS 'VM_CONSOLE';

-- Content library jobs were recorded against a provider, with the library's ID.

UPDATE jobs
SET target_entity_type = 'CONTENT_LIBRARY'
WHERE target_entity_type = 'PROVIDER'
  AND job_type IN ('CONTENT_LIBRARY_SYNC', 'CONTENT_LIBRARY_REPLICATE', 'CONTENT_DATACENTER_REPLICATE');
