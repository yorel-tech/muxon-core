-- What plugins need to add a whole feature: certificates, accepted capabilities, pages and emails.

ALTER TYPE plugin_capability_type ADD VALUE IF NOT EXISTS 'API';
ALTER TYPE plugin_capability_type ADD VALUE IF NOT EXISTS 'DIRECTORY_READER';
ALTER TYPE plugin_capability_type ADD VALUE IF NOT EXISTS 'EMAIL_SENDER';
ALTER TYPE plugin_capability_type ADD VALUE IF NOT EXISTS 'USAGE_READER';
ALTER TYPE plugin_capability_type ADD VALUE IF NOT EXISTS 'REQUEST_CHECK';

-- Until now a plugin became active without being asked. It has to prove that it works.
UPDATE plugins SET status = 'REGISTERED' WHERE source = 'EXTERNAL' AND status <> 'DISABLED';

ALTER TABLE plugins
    ADD COLUMN last_error TEXT,
    ADD COLUMN when_unavailable TEXT NOT NULL DEFAULT 'ALLOW'
        CHECK (when_unavailable IN ('ALLOW', 'REFUSE'));

CREATE UNIQUE INDEX uq_plugins_one_active_version ON plugins (name)
    WHERE status IN ('ACTIVE', 'DEGRADED');

ALTER TABLE plugin_capabilities
    ADD COLUMN optional BOOLEAN NOT NULL DEFAULT false,
    ADD COLUMN accepted BOOLEAN NOT NULL DEFAULT false;

-- Two versions of a plugin have the same modules.
ALTER TABLE plugin_ui_modules DROP CONSTRAINT uq_plugin_ui_module_id;
ALTER TABLE plugin_ui_modules
    ADD CONSTRAINT uq_plugin_ui_module UNIQUE (plugin_id, module_id);
ALTER TABLE plugin_ui_modules
    ADD COLUMN place TEXT,
    ADD COLUMN nav_group TEXT,
    ADD COLUMN code_hash TEXT,
    ADD COLUMN code BYTEA;
CREATE INDEX idx_plugin_ui_modules_hash ON plugin_ui_modules (code_hash);

-- Signs the certificates of plugins. The key is encrypted.
CREATE TABLE plugin_authority (
    id          SMALLINT PRIMARY KEY CHECK (id = 1),
    certificate TEXT NOT NULL,
    private_key TEXT NOT NULL,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE plugin_certificates (
    plugin_name    TEXT PRIMARY KEY,
    valid_from_ms  BIGINT NOT NULL DEFAULT 0,
    newest_ends_at TIMESTAMPTZ
);
COMMENT ON COLUMN plugin_certificates.valid_from_ms IS
    'Certificates issued before this time do not count. Set by a reset.';

-- An email is sent once for each operation, also when two copies of a plugin ask for it.
CREATE TABLE plugin_emails (
    plugin_name  TEXT NOT NULL,
    operation_id TEXT NOT NULL,
    recipients   INTEGER NOT NULL,
    sent         INTEGER NOT NULL DEFAULT 0,
    failed       INTEGER NOT NULL DEFAULT 0,
    created_at   TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (plugin_name, operation_id)
);
CREATE INDEX idx_plugin_emails_created ON plugin_emails (plugin_name, created_at);

-- What the install kit wants to happen with a plugin. Core does it, because only Core can reach it.
CREATE TABLE plugin_requests (
    plugin_name TEXT PRIMARY KEY,
    enable      BOOLEAN NOT NULL,
    manifest    JSONB,
    accepted    TEXT[],
    done        BOOLEAN NOT NULL DEFAULT false,
    last_error  TEXT,
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);
COMMENT ON COLUMN plugin_requests.accepted IS
    'Capabilities that the operator accepted. NULL keeps what the version before had.';
