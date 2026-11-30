-- Existing installations: grant full delegation to the designated bootstrap account only.
-- Review the account name and existing grants before running. Refresh RBAC caches afterwards.
INSERT INTO arte_rbac_menu_operation (menu_code, operation_code, operation_name, status, description, create_by, create_time)
SELECT 'rbac', 'grant', '管理授权', 1, '可分配任意角色和操作权限，仅供受信管理员使用', 'system', CURRENT_TIMESTAMP
WHERE NOT EXISTS (SELECT 1 FROM arte_rbac_menu_operation WHERE menu_code = 'rbac' AND operation_code = 'grant');

INSERT INTO arte_rbac_relation (source, target, binding_type, create_by, create_time)
SELECT 'admin', 'rbac:grant', 'user_to_operation', 'system', CURRENT_TIMESTAMP
WHERE EXISTS (SELECT 1 FROM arte_rbac_user WHERE user_name = 'admin' AND status = '1')
  AND NOT EXISTS (SELECT 1 FROM arte_rbac_relation WHERE source = 'admin' AND target = 'rbac:grant' AND binding_type = 'user_to_operation');
