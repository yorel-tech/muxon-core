-- The bootstrap did not mark its identity provider as the system one, so the settings API could not
-- find it and failed when it tried to add a second OIDC provider.

UPDATE identity_providers
SET is_system = true
WHERE id = '62083d54-cb8c-521f-9374-65e9f21c8991'
  AND NOT EXISTS (SELECT 1 FROM identity_providers WHERE is_system);
