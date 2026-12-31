-- Uploads of library files, so that any copy of Core can continue one. The bytes are in the staging folder.
CREATE TABLE content_uploads (
    id                UUID PRIMARY KEY,
    library_id        UUID NOT NULL,
    item_id           UUID NOT NULL REFERENCES content_items (id) ON DELETE CASCADE,
    tenant_id         UUID,
    total_size        BIGINT NOT NULL,
    uploaded_bytes    BIGINT NOT NULL DEFAULT 0,
    chunk_size        BIGINT NOT NULL,
    expected_checksum TEXT NOT NULL,
    disk_index        INT,
    completed         BOOLEAN NOT NULL DEFAULT FALSE,
    expires_at        TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_content_uploads_item ON content_uploads (item_id);
CREATE INDEX idx_content_uploads_expiry ON content_uploads (expires_at);
COMMENT ON COLUMN content_uploads.uploaded_bytes IS 'How much was written completely; the next part starts here';
COMMENT ON COLUMN content_uploads.disk_index IS 'The disk of a VM template that the file becomes, set before the file is moved there';
COMMENT ON COLUMN content_uploads.completed IS 'Kept until it expires, so that a repeated request to complete it succeeds';
