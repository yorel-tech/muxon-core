-- Roles bound to service accounts had no effect, because this view only joined USER bindings.
-- A service account has an idp_users row like any other subject that can sign in.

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
    rb.scope_id AS role_scope_id
FROM idp_users tu
JOIN role_bindings rb ON tu.id::text = rb.subject_id AND rb.subject_type IN ('USER', 'SERVICE_ACCOUNT');
