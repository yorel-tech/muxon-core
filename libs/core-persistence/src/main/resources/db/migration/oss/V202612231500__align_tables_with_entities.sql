-- The migrations created these tables under names, or without columns, that the JPA entities do
-- not use, so on a fresh install every content library, provider storage and compute profile
-- request failed with "relation does not exist". Databases that already have the entity's shape
-- are left as they are.

DO $$
DECLARE
    names TEXT[][] := ARRAY[
        ['content_storage', 'content_storages'],
        ['content_library_distribution', 'content_library_distributions'],
        ['content_item_distribution', 'content_item_distributions'],
        ['provider_storage', 'provider_storages']
    ];
    i INT;
BEGIN
    FOR i IN 1 .. array_length(names, 1) LOOP
        IF to_regclass(names[i][1]) IS NOT NULL AND to_regclass(names[i][2]) IS NULL THEN
            EXECUTE format('ALTER TABLE %I RENAME TO %I', names[i][1], names[i][2]);
        END IF;
    END LOOP;
END $$;

ALTER TABLE compute_profiles ADD COLUMN IF NOT EXISTS is_system BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE compute_profiles ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;

CREATE TABLE IF NOT EXISTS compute_profile_tags (
    profile_id UUID NOT NULL REFERENCES compute_profiles (id) ON DELETE CASCADE,
    tag TEXT
);
CREATE INDEX IF NOT EXISTS idx_compute_profile_tags_profile ON compute_profile_tags (profile_id);
