-- Every running copy of a service reports here, so that Muxon sees when one is missing.
CREATE TABLE service_instances (
    id           UUID PRIMARY KEY,
    service      TEXT NOT NULL,
    name         TEXT NOT NULL,
    server       TEXT NOT NULL,
    version      TEXT NOT NULL,
    started_at   TIMESTAMPTZ NOT NULL,
    last_seen_at TIMESTAMPTZ NOT NULL,
    stopped_at   TIMESTAMPTZ
);
COMMENT ON TABLE service_instances IS 'Running copies of the services; a copy that ends without setting stopped_at was lost';

-- One row, written only where the database has replicas.
CREATE TABLE database_copies (
    id          BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (id),
    complete_at TIMESTAMPTZ NOT NULL
);
COMMENT ON TABLE database_copies IS 'When the database last had as many copies as expected';
