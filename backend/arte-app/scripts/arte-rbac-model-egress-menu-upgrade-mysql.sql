-- Move existing menu assignments to 模型配置 before retiring the separate platform egress menu.
-- Existing aiSecurity operation grants are independent of these menu assignments.
START TRANSACTION;

SET
@arte_retire_egress_menu = EXISTS (
    SELECT 1
    FROM arte_rbac_menu legacy
    JOIN arte_rbac_menu models ON models.father_id = legacy.father_id
        AND models.menu_code = 'EnvironmentModels' AND models.menu_url = '/Environment/Models' AND models.status = 1
    WHERE legacy.menu_code = 'EnvironmentPlatformAi' AND legacy.menu_url = '/Environment/PlatformAi'
        AND NOT EXISTS (SELECT 1 FROM arte_rbac_menu child WHERE child.father_id = legacy.id)
);

INSERT INTO arte_rbac_relation (source, target, binding_type, create_by, create_time)
SELECT legacy.source, 'EnvironmentModels', legacy.binding_type, 'system', CURRENT_TIMESTAMP
FROM arte_rbac_relation legacy
WHERE @arte_retire_egress_menu
  AND legacy.target = 'EnvironmentPlatformAi'
  AND legacy.binding_type IN ('user_to_menu', 'role_to_menu')
  AND NOT EXISTS (SELECT 1
                  FROM arte_rbac_relation assigned
                  WHERE assigned.source = legacy.source
                    AND assigned.binding_type = legacy.binding_type
                    AND assigned.target = 'EnvironmentModels');

DELETE
FROM arte_rbac_relation
WHERE @arte_retire_egress_menu
  AND target = 'EnvironmentPlatformAi'
  AND binding_type IN ('user_to_menu', 'role_to_menu');

DELETE
FROM arte_rbac_menu
WHERE @arte_retire_egress_menu
  AND menu_code = 'EnvironmentPlatformAi'
  AND menu_url = '/Environment/PlatformAi';

COMMIT;
