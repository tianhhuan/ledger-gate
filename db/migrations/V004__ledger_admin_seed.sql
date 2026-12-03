-- Broaden the permission namespace while preserving the existing format check.
ALTER TABLE sys_menu
    DROP CHECK ck_menu_permission_format,
    ADD CONSTRAINT ck_menu_permission_format CHECK (
        permission IS NULL OR REGEXP_LIKE(permission, '^(sys|ledger):[a-z][a-z0-9-]*:[a-z][a-z0-9-]*$', 'c')
    );

INSERT INTO ledger_asset (asset_code, name, scale, symbol, created_at, updated_at)
VALUES
    ('USD_NANO', '美元', 9, '$', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3)),
    ('CNY_CENT', '人民币', 2, '¥', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3)),
    ('POINT', '积分', 0, 'pts', UTC_TIMESTAMP(3), UTC_TIMESTAMP(3))
ON DUPLICATE KEY UPDATE asset_code = ledger_asset.asset_code;

SET @ledger_admin_id = (SELECT id FROM sys_user WHERE username = 'admin');

INSERT INTO sys_menu (type, title, route_name, path, component_key, icon, sort, created_by, updated_by)
VALUES ('PAGE', '账本中心', 'LedgerCenter', '/ledger/center', 'ledger/center', 'book', 100,
        @ledger_admin_id, @ledger_admin_id)
ON DUPLICATE KEY UPDATE id = sys_menu.id;

SET @ledger_center_id = (SELECT id FROM sys_menu WHERE route_name = 'LedgerCenter');

INSERT INTO sys_menu (parent_id, type, title, permission, visible, sort, created_by, updated_by)
VALUES
    (@ledger_center_id, 'BUTTON', '读取资产', 'ledger:asset:read', 0, 10, @ledger_admin_id, @ledger_admin_id),
    (@ledger_center_id, 'BUTTON', '管理资产', 'ledger:asset:write', 0, 20, @ledger_admin_id, @ledger_admin_id),
    (@ledger_center_id, 'BUTTON', '读取账户', 'ledger:account:read', 0, 30, @ledger_admin_id, @ledger_admin_id),
    (@ledger_center_id, 'BUTTON', '管理账户', 'ledger:account:write', 0, 40, @ledger_admin_id, @ledger_admin_id),
    (@ledger_center_id, 'BUTTON', '读取凭证', 'ledger:tx:read', 0, 50, @ledger_admin_id, @ledger_admin_id),
    (@ledger_center_id, 'BUTTON', '登记凭证', 'ledger:tx:post', 0, 60, @ledger_admin_id, @ledger_admin_id),
    (@ledger_center_id, 'BUTTON', '红冲凭证', 'ledger:tx:reverse', 0, 70, @ledger_admin_id, @ledger_admin_id),
    (@ledger_center_id, 'BUTTON', '读取预占', 'ledger:hold:read', 0, 80, @ledger_admin_id, @ledger_admin_id),
    (@ledger_center_id, 'BUTTON', '管理预占', 'ledger:hold:manage', 0, 90, @ledger_admin_id, @ledger_admin_id),
    (@ledger_center_id, 'BUTTON', '运行对账', 'ledger:reconcile:run', 0, 100, @ledger_admin_id, @ledger_admin_id)
ON DUPLICATE KEY UPDATE id = sys_menu.id;

INSERT INTO sys_role_menu (role_id, menu_id)
SELECT role.id, menu.id
FROM sys_role AS role
JOIN sys_menu AS menu ON menu.id = @ledger_center_id OR menu.parent_id = @ledger_center_id
WHERE role.code = 'SUPER_ADMIN'
ON DUPLICATE KEY UPDATE menu_id = sys_role_menu.menu_id;
