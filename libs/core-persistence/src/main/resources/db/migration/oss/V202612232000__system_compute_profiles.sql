-- Preset VM sizes every tenant can pick from. They are optional: a VM can use any custom size.
INSERT INTO compute_profiles (name, description, spec, is_system)
SELECT p.name, p.description, p.spec::jsonb, true
FROM (VALUES
    ('Small', '1 CPU, 2 GB memory', '{"cpu": {"cores": 1}, "memory": {"sizeMb": 2048}}'),
    ('Medium', '2 CPUs, 4 GB memory', '{"cpu": {"cores": 2}, "memory": {"sizeMb": 4096}}'),
    ('Large', '4 CPUs, 8 GB memory', '{"cpu": {"cores": 4}, "memory": {"sizeMb": 8192}}')
) AS p (name, description, spec)
WHERE NOT EXISTS (
    SELECT 1 FROM compute_profiles e WHERE e.is_system AND e.name = p.name
);
