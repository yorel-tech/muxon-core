-- Personal API tokens. Only the SHA-256 hash of a token is stored.
CREATE TABLE api_tokens (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES idp_users(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    token_hash TEXT NOT NULL,
    token_prefix TEXT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    last_used_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT uq_api_tokens_hash UNIQUE (token_hash)
);
CREATE INDEX idx_api_tokens_user ON api_tokens (user_id);

-- Custom roles. Role bindings refer to them by name, like the built-in roles.
CREATE TABLE custom_roles (
    id UUID PRIMARY KEY,
    name TEXT NOT NULL,
    description TEXT,
    scope_type role_scope NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX uq_custom_roles_name ON custom_roles (lower(name));

CREATE TABLE custom_role_permissions (
    role_id UUID NOT NULL REFERENCES custom_roles(id) ON DELETE CASCADE,
    action TEXT NOT NULL,
    PRIMARY KEY (role_id, action)
);
