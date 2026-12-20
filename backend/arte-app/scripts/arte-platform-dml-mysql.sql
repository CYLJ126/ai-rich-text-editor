-- Platform seed data for a fresh database. Run after the matching DDL.
SET NAMES utf8mb4;

-- section: personal-policy-template
-- Conservative v1; empty connection allowlists prohibit egress. MyEnum JSON uses numeric values.
INSERT INTO arte_platform_personal_policy_template
(version, rules, members_may_create_workspace, policy_schema_version, role_preset_version, published_by, published_at)
VALUES (1,
        '{"allowedCreationTypes":["article","collection","model","assistant"],"extraCreationRoles":{},"guestAiAllowed":false,"personalCredentialsAllowed":true,"allowedProtocols":[],"allowedProviders":[],"allowedDestinations":[],"exportTypes":["article","collection"],"egressTypes":["article","collection"],"shareTargetKinds":[0,1,2]}',
        false, 1, 1, 'deployment:initial', CURRENT_TIMESTAMP(6));
INSERT INTO arte_platform_personal_policy_template_head(id, version)
VALUES (1, 1);

-- section: ai-control
INSERT INTO arte_ai_legacy_model_retirement (id, version, retired)
SELECT 1, 0, FALSE WHERE NOT EXISTS (SELECT 1 FROM arte_ai_legacy_model_retirement WHERE id = 1);

INSERT INTO arte_ai_control_head(id, version)
VALUES (1, 0);
