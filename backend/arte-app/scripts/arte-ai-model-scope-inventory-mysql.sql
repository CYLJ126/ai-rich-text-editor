-- V2 M01. Run on a consistent MySQL 8 snapshot with a read-only account.
-- Set @arte_model_inventory_tenant to a known tenant ID before running the file to limit the report.
SET TRANSACTION ISOLATION LEVEL REPEATABLE READ;
START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;

SELECT h.version AS catalog_revision, r.published_at,
       COALESCE(JSON_LENGTH(r.payload, '$.connections'), 0) AS connections,
       COALESCE(JSON_LENGTH(r.payload, '$.reviewedPlans'), 0) AS reviewed_plans,
       COALESCE(JSON_LENGTH(r.payload, '$.rates'), 0) AS rate_definitions
FROM arte_ai_control_head h
LEFT JOIN arte_ai_control_revision r ON r.version = h.version
WHERE h.id = 1;

-- Exact draft and release dependencies. The rate in the publication is authoritative for the release.
SELECT m.tenant_id, m.workspace_id AS management_workspace, m.resource_id, m.version AS model_version,
       JSON_UNQUOTE(JSON_EXTRACT(m.payload, '$.state')) AS model_state,
       a.workspace_id AS owner_workspace, a.acl_version, d.version AS draft_version,
       JSON_EXTRACT(d.payload, '$.settings.planRef') AS draft_plan,
       JSON_EXTRACT(d.payload, '$.plan.connection') AS draft_connection,
       JSON_EXTRACT(d.payload, '$.plan.rate') AS draft_rate,
       v.binding_id, v.binding_version, p.digest AS publication_digest,
       JSON_EXTRACT(p.payload, '$.planRef') AS release_plan,
       JSON_EXTRACT(p.payload, '$.template') AS release_connection,
       JSON_EXTRACT(v.payload, '$.publication.rate.definition') AS release_rate,
       JSON_EXTRACT(p.payload, '$.credentialVersion') AS release_credential_version,
       c.version AS current_credential_version,
       JSON_EXTRACT(c.payload, '$.responsibleSubjectId') AS credential_responsible_subject,
       JSON_EXTRACT(c.payload, '$.revoked') AS credential_revoked
FROM arte_ai_model_resource m
LEFT JOIN arte_platform_resource_access a ON a.resource_key = m.resource_key AND a.resource_type = 'model'
LEFT JOIN arte_ai_model_draft d ON d.resource_key = m.resource_key
LEFT JOIN arte_ai_model_credential c ON c.resource_key = m.resource_key
LEFT JOIN arte_ai_model_version v ON v.resource_key = m.resource_key AND v.tenant_id = m.tenant_id
LEFT JOIN arte_ai_model_publication p ON p.binding_key = v.binding_key AND p.resource_key = m.resource_key
WHERE @arte_model_inventory_tenant IS NULL OR m.tenant_id = @arte_model_inventory_tenant
ORDER BY m.tenant_id, m.workspace_id, m.resource_id, v.binding_id, v.binding_version;

-- Selections are evidence of adoption. Rows only in the sharing index require a separate decision.
WITH selected AS (
    SELECT c.tenant_id, c.workspace_id, c.version AS configuration_version,
           JSON_UNQUOTE(JSON_EXTRACT(c.payload, '$.enabled')) = 'true' AS enabled,
           j.resource_id, j.binding_id, j.binding_version
    FROM arte_ai_workspace_configuration c
    JOIN JSON_TABLE(c.payload, '$.models[*]' COLUMNS (
        resource_id VARCHAR(256) PATH '$.resourceId' ERROR ON EMPTY ERROR ON ERROR,
        binding_id VARCHAR(256) PATH '$.binding.id' ERROR ON EMPTY ERROR ON ERROR,
        binding_version VARCHAR(256) PATH '$.binding.version' ERROR ON EMPTY ERROR ON ERROR
    )) j
    WHERE @arte_model_inventory_tenant IS NULL OR c.tenant_id = @arte_model_inventory_tenant
), placements AS (
    SELECT s.tenant_id, s.workspace_id, s.resource_id, s.configuration_version, s.binding_id, s.binding_version,
           IF(p.binding_key IS NULL OR a.resource_key IS NULL, 'BROKEN_REFERENCE',
               IF(a.workspace_id IS NOT NULL AND a.workspace_id <> s.workspace_id
                  OR a.workspace_id IS NULL AND u.workspace_id IS NULL, 'OUTSIDE_SCOPE',
                  IF(s.enabled, 'ENABLED_SELECTION', 'DISABLED_SELECTION'))) AS disposition
    FROM selected s
    LEFT JOIN arte_ai_model_resource m ON m.tenant_id = s.tenant_id AND m.resource_id = s.resource_id
    LEFT JOIN arte_platform_resource_access a ON a.resource_key = m.resource_key AND a.resource_type = 'model'
    LEFT JOIN arte_ai_model_version v ON v.resource_key = m.resource_key AND v.binding_id = s.binding_id
       AND v.binding_version = s.binding_version AND v.tenant_id = s.tenant_id
    LEFT JOIN arte_ai_model_publication p ON p.binding_key = v.binding_key AND p.resource_key = m.resource_key
    LEFT JOIN arte_ai_model_use_scope u ON u.resource_key = m.resource_key AND u.tenant_id = s.tenant_id
       AND u.workspace_id = s.workspace_id
    UNION ALL
    SELECT u.tenant_id, u.workspace_id, m.resource_id, NULL, NULL, NULL, 'ALLOWED_ONLY'
    FROM arte_ai_model_use_scope u JOIN arte_ai_model_resource m ON m.resource_key = u.resource_key
    WHERE (@arte_model_inventory_tenant IS NULL OR u.tenant_id = @arte_model_inventory_tenant)
      AND NOT EXISTS (SELECT 1 FROM selected s WHERE s.tenant_id = u.tenant_id AND s.workspace_id = u.workspace_id
                      AND s.resource_id = m.resource_id)
)
SELECT * FROM placements ORDER BY tenant_id, workspace_id, resource_id;

-- Preserve the inputs to application authorization, without treating a row count as an effective grant.
SELECT m.tenant_id, m.resource_id, a.acl_version, s.version AS sharing_version,
       JSON_LENGTH(s.payload, '$.consumers') AS listed_consumers,
       JSON_EXTRACT(s.payload, '$.credentialVersion') AS approved_credential_version,
       COUNT(g.id) AS grant_records
FROM arte_ai_model_resource m
JOIN arte_platform_resource_access a ON a.resource_key = m.resource_key AND a.resource_type = 'model'
LEFT JOIN arte_ai_model_sharing s ON s.resource_key = m.resource_key
LEFT JOIN arte_platform_resource_grant g ON g.resource_key = m.resource_key
WHERE @arte_model_inventory_tenant IS NULL OR m.tenant_id = @arte_model_inventory_tenant
GROUP BY m.tenant_id, m.resource_id, a.acl_version, s.version, s.payload
ORDER BY m.tenant_id, m.resource_id;

-- Budget definitions and account balances are separate authority. Compare each owner and exact rate.
SELECT b.tenant_id, b.workspace_id, b.subject_id, b.budget_ref, b.version AS definition_version,
       JSON_EXTRACT(b.payload, '$.rate') AS definition_rate,
       JSON_EXTRACT(a.workspace_snapshot, '$.body.rateVersion') AS account_rate,
       JSON_EXTRACT(a.workspace_snapshot, '$.body.limit') AS account_limit,
       JSON_EXTRACT(a.workspace_snapshot, '$.body.held') AS held,
       JSON_EXTRACT(a.workspace_snapshot, '$.body.charged') AS charged,
       a.id_key IS NULL AS missing_account
FROM arte_ai_budget_definition b
LEFT JOIN arte_ai_account a ON JSON_UNQUOTE(JSON_EXTRACT(a.workspace_snapshot, '$.body.budgetRef')) = b.budget_ref
WHERE @arte_model_inventory_tenant IS NULL OR b.tenant_id = @arte_model_inventory_tenant
ORDER BY b.tenant_id, b.workspace_id, b.subject_id, b.budget_ref;

-- Include unknown outcomes even if the dispatch queue no longer lists them as pending.
WITH invocations AS (
    SELECT j.tenant_id, j.workspace_id, j.binding_id, j.binding_version, j.budget_ref, j.invocation_state
    FROM arte_ai_invocation i
    JOIN JSON_TABLE(i.workspace_snapshot, '$.body' COLUMNS (
        tenant_id VARCHAR(256) PATH '$.request.context.authorization.tenantId',
        workspace_id VARCHAR(256) PATH '$.request.context.authorization.workspaceId',
        binding_id VARCHAR(256) PATH '$.request.binding.id',
        binding_version VARCHAR(256) PATH '$.request.binding.version',
        budget_ref VARCHAR(256) PATH '$.request.context.budgetRef',
        invocation_state VARCHAR(32) PATH '$.state' ERROR ON EMPTY ERROR ON ERROR
    )) j
    WHERE j.invocation_state IN ('ACCEPTED', 'WAITING_APPROVAL', 'QUEUED', 'RUNNING', 'UNKNOWN')
      AND (@arte_model_inventory_tenant IS NULL OR j.tenant_id = @arte_model_inventory_tenant)
)
SELECT tenant_id, workspace_id, binding_id, binding_version, budget_ref, invocation_state, COUNT(*) AS records
FROM invocations
GROUP BY tenant_id, workspace_id, binding_id, binding_version, budget_ref, invocation_state
ORDER BY tenant_id, workspace_id, binding_id, binding_version, budget_ref, invocation_state;

ROLLBACK;
