-- Roles can be given to directory groups. Muxon keeps the groups each person was last seen in, and the
-- view turns a group's role into a role of each of its members, so permission checks stay as they are.

CREATE TABLE idp_user_groups (
    idp_user_id UUID NOT NULL REFERENCES idp_users(id) ON DELETE CASCADE,
    group_name TEXT NOT NULL,
    PRIMARY KEY (idp_user_id, group_name)
);

-- A group's role appears once per member, so binding_id no longer identifies a row. row_id does.
CREATE OR REPLACE VIEW user_role_bindings AS
SELECT
    tu.id AS user_id,
    tu.external_id,
    tu.identity_provider_id,
    tu.username,
    tu.email,
    tu.display_name,
    tu.metadata AS user_metadata,
    tu.created_at AS user_created_at,
    tu.updated_at AS user_updated_at,
    rb.id AS binding_id,
    NULL::uuid AS role_id,
    rb.subject_type::text AS subject_type,
    rb.subject_id,
    rb.scope_type::text AS scope_type,
    rb.scope_id,
    rb.expires_at,
    rb.created_by,
    rb.created_at AS binding_created_at,
    rb.role_name AS role_name,
    NULL::text AS role_description,
    rb.scope_type::text AS role_scope_type,
    rb.scope_id AS role_scope_id,
    rb.id AS row_id
FROM idp_users tu
JOIN role_bindings rb ON tu.id::text = rb.subject_id AND rb.subject_type IN ('USER', 'SERVICE_ACCOUNT')
UNION ALL
SELECT
    tu.id,
    tu.external_id,
    tu.identity_provider_id,
    tu.username,
    tu.email,
    tu.display_name,
    tu.metadata,
    tu.created_at,
    tu.updated_at,
    rb.id,
    NULL::uuid,
    rb.subject_type::text,
    rb.subject_id,
    rb.scope_type::text,
    rb.scope_id,
    rb.expires_at,
    rb.created_by,
    rb.created_at,
    rb.role_name,
    NULL::text,
    rb.scope_type::text,
    rb.scope_id,
    md5(rb.id::text || tu.id::text)::uuid
FROM idp_users tu
JOIN idp_user_groups g ON g.idp_user_id = tu.id
JOIN role_bindings rb ON rb.subject_type = 'GROUP' AND rb.subject_id = g.group_name;
