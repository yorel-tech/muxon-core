-- The console gave every new datacenter the made-up storage classes "gold" and "silver". VM create
-- now enforces the list, so leaving them would make every real class unavailable. Remove the list
-- where it still holds exactly those names and neither is a registered class.
UPDATE datacenters
SET settings = settings - 'storageClasses'
WHERE settings -> 'storageClasses' = '["gold", "silver"]'::jsonb
  AND NOT EXISTS (SELECT 1 FROM storage_classes WHERE name IN ('gold', 'silver'));
