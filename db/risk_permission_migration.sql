-- Integrate risk assessment into the existing A05 RBAC menu without resetting users.
BEGIN;
INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, route_path, sort_order, is_delete)
VALUES ('menu:risk', '管网风险评估', 1, '/risk/overview', 2, false)
ON CONFLICT (permission_code) DO UPDATE SET
    permission_name = EXCLUDED.permission_name,
    route_path = EXCLUDED.route_path,
    sort_order = EXCLUDED.sort_order,
    is_delete = false;

INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, api_path, sort_order, is_delete)
VALUES ('api:risk:read', '查看管网风险数据', 3, '/api/risk/*', 140, false)
ON CONFLICT (permission_code) DO UPDATE SET
    permission_name = EXCLUDED.permission_name,
    api_path = EXCLUDED.api_path,
    is_delete = false;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.role_id, p.permission_id
FROM sys_role r CROSS JOIN sys_permission p
WHERE r.role_id IN (0, 1)
  AND p.permission_code IN ('menu:risk', 'api:risk:read')
ON CONFLICT DO NOTHING;
COMMIT;
