-- Supply @bootstrap_admin_password_hash before running this migration.
-- Seed statements preserve existing records on rerun.
SET time_zone = '+00:00';

-- Reserve ID 1 for the root department on a fresh baseline.
INSERT INTO sys_dept (id, parent_id, name, sort, enabled)
VALUES (1, NULL, '总部', 0, TRUE)
ON DUPLICATE KEY UPDATE id = sys_dept.id;

INSERT INTO sys_user (dept_id, username, nickname, password_hash, enabled, is_super_admin)
VALUES (1, 'admin', '系统管理员', @bootstrap_admin_password_hash, TRUE, TRUE)
ON DUPLICATE KEY UPDATE id = sys_user.id;

SET @admin_id = (SELECT id FROM sys_user WHERE username = 'admin');

INSERT INTO sys_role (code, name, level, data_scope, description, created_by, updated_by)
VALUES
    ('SUPER_ADMIN', '超级管理员', 1, 'ALL', '管理整个平台', @admin_id, @admin_id),
    ('OPERATOR', '运营人员', 100, 'SELF', '查看仪表盘及维护字典数据', @admin_id, @admin_id)
ON DUPLICATE KEY UPDATE id = sys_role.id;

INSERT INTO sys_user_role (user_id, role_id)
SELECT @admin_id, role.id FROM sys_role AS role WHERE role.code = 'SUPER_ADMIN'
ON DUPLICATE KEY UPDATE role_id = sys_user_role.role_id;

INSERT INTO sys_menu (type, title, route_name, path, icon, sort, created_by, updated_by)
VALUES
    ('DIR', '概览', 'Dashboard', '/dashboard', 'dashboard', 10, @admin_id, @admin_id),
    ('DIR', '用户管理', 'Users', '/users', 'users', 20, @admin_id, @admin_id),
    ('DIR', '组织管理', 'Depts', '/depts', 'building', 30, @admin_id, @admin_id),
    ('DIR', '角色权限', 'Roles', '/roles', 'shield', 40, @admin_id, @admin_id),
    ('DIR', '菜单管理', 'Menus', '/menus', 'menu', 50, @admin_id, @admin_id),
    ('DIR', '数据字典', 'Dicts', '/dicts', 'book', 60, @admin_id, @admin_id),
    ('DIR', '审计中心', 'Audit', '/audit', 'clipboard', 70, @admin_id, @admin_id),
    ('DIR', '运行监控', 'Monitor', '/monitor', 'activity', 80, @admin_id, @admin_id),
    ('DIR', '系统配置', 'Configs', '/configs', 'settings', 90, @admin_id, @admin_id)
ON DUPLICATE KEY UPDATE id = sys_menu.id;

SET @dir_dashboard = (SELECT id FROM sys_menu WHERE route_name = 'Dashboard');
SET @dir_users = (SELECT id FROM sys_menu WHERE route_name = 'Users');
SET @dir_depts = (SELECT id FROM sys_menu WHERE route_name = 'Depts');
SET @dir_roles = (SELECT id FROM sys_menu WHERE route_name = 'Roles');
SET @dir_menus = (SELECT id FROM sys_menu WHERE route_name = 'Menus');
SET @dir_dicts = (SELECT id FROM sys_menu WHERE route_name = 'Dicts');
SET @dir_audit = (SELECT id FROM sys_menu WHERE route_name = 'Audit');
SET @dir_monitor = (SELECT id FROM sys_menu WHERE route_name = 'Monitor');
SET @dir_configs = (SELECT id FROM sys_menu WHERE route_name = 'Configs');

INSERT INTO sys_menu (
    parent_id, type, title, route_name, path, component_key, sort, created_by, updated_by
)
VALUES
    (@dir_dashboard, 'PAGE', '仪表盘', 'DashboardSummary', '/dashboard/summary', 'dashboard/summary', 10, @admin_id, @admin_id),
    (@dir_users, 'PAGE', '用户列表', 'UserList', '/users/list', 'users/list', 10, @admin_id, @admin_id),
    (@dir_depts, 'PAGE', '部门管理', 'DeptList', '/depts/list', 'depts/list', 10, @admin_id, @admin_id),
    (@dir_roles, 'PAGE', '角色管理', 'RoleList', '/roles/list', 'roles/list', 10, @admin_id, @admin_id),
    (@dir_menus, 'PAGE', '菜单管理', 'MenuList', '/menus/list', 'menus/list', 10, @admin_id, @admin_id),
    (@dir_dicts, 'PAGE', '字典管理', 'DictList', '/dicts/list', 'dicts/list', 10, @admin_id, @admin_id),
    (@dir_audit, 'PAGE', '审计日志', 'AuditLogs', '/audit/logs', 'audit/logs', 10, @admin_id, @admin_id),
    (@dir_monitor, 'PAGE', '在线会话', 'OnlineSessions', '/monitor/sessions', 'monitor/sessions', 10, @admin_id, @admin_id),
    (@dir_monitor, 'PAGE', '实时事件', 'MonitorEvents', '/monitor/events', 'monitor/events', 20, @admin_id, @admin_id),
    (@dir_configs, 'PAGE', '配置管理', 'ConfigList', '/configs/list', 'configs/list', 10, @admin_id, @admin_id)
ON DUPLICATE KEY UPDATE id = sys_menu.id;

SET @page_dashboard_summary = (SELECT id FROM sys_menu WHERE route_name = 'DashboardSummary');
SET @page_users_list = (SELECT id FROM sys_menu WHERE route_name = 'UserList');
SET @page_depts_list = (SELECT id FROM sys_menu WHERE route_name = 'DeptList');
SET @page_roles_list = (SELECT id FROM sys_menu WHERE route_name = 'RoleList');
SET @page_menus_list = (SELECT id FROM sys_menu WHERE route_name = 'MenuList');
SET @page_dicts_list = (SELECT id FROM sys_menu WHERE route_name = 'DictList');
SET @page_audit_logs = (SELECT id FROM sys_menu WHERE route_name = 'AuditLogs');
SET @page_monitor_sessions = (SELECT id FROM sys_menu WHERE route_name = 'OnlineSessions');
SET @page_monitor_events = (SELECT id FROM sys_menu WHERE route_name = 'MonitorEvents');
SET @page_configs_list = (SELECT id FROM sys_menu WHERE route_name = 'ConfigList');

INSERT INTO sys_menu (parent_id, type, title, permission, visible, sort, created_by, updated_by)
VALUES
    (@page_audit_logs, 'BUTTON', '分页查询审计日志', 'sys:audit:read', 0, 10, @admin_id, @admin_id),
    (@page_configs_list, 'BUTTON', '分页查询管理配置', 'sys:config:read', 0, 10, @admin_id, @admin_id),
    (@page_configs_list, 'BUTTON', '更新系统配置', 'sys:config:update', 0, 20, @admin_id, @admin_id),
    (@page_dashboard_summary, 'BUTTON', '获取仪表盘汇总', 'sys:dashboard:read', 0, 10, @admin_id, @admin_id),
    (@page_depts_list, 'BUTTON', '创建部门', 'sys:dept:create', 0, 10, @admin_id, @admin_id),
    (@page_depts_list, 'BUTTON', '删除部门', 'sys:dept:delete', 0, 20, @admin_id, @admin_id),
    (@page_depts_list, 'BUTTON', '获取部门树', 'sys:dept:read', 0, 30, @admin_id, @admin_id),
    (@page_depts_list, 'BUTTON', '替换部门', 'sys:dept:update', 0, 40, @admin_id, @admin_id),
    (@page_dicts_list, 'BUTTON', '创建字典项', 'sys:dict-item:create', 0, 10, @admin_id, @admin_id),
    (@page_dicts_list, 'BUTTON', '删除字典项', 'sys:dict-item:delete', 0, 20, @admin_id, @admin_id),
    (@page_dicts_list, 'BUTTON', '分页查询字典项', 'sys:dict-item:read', 0, 30, @admin_id, @admin_id),
    (@page_dicts_list, 'BUTTON', '替换字典项', 'sys:dict-item:update', 0, 40, @admin_id, @admin_id),
    (@page_dicts_list, 'BUTTON', '创建字典', 'sys:dict:create', 0, 50, @admin_id, @admin_id),
    (@page_dicts_list, 'BUTTON', '删除字典', 'sys:dict:delete', 0, 60, @admin_id, @admin_id),
    (@page_dicts_list, 'BUTTON', '分页查询字典', 'sys:dict:read', 0, 70, @admin_id, @admin_id),
    (@page_dicts_list, 'BUTTON', '替换字典', 'sys:dict:update', 0, 80, @admin_id, @admin_id),
    (@page_monitor_events, 'BUTTON', '分页查询监控事件', 'sys:event:read', 0, 10, @admin_id, @admin_id),
    (@page_monitor_events, 'BUTTON', '签发一次性 SSE 票据', 'sys:event:stream', 0, 20, @admin_id, @admin_id),
    (@page_menus_list, 'BUTTON', '创建菜单', 'sys:menu:create', 0, 10, @admin_id, @admin_id),
    (@page_menus_list, 'BUTTON', '删除菜单', 'sys:menu:delete', 0, 20, @admin_id, @admin_id),
    (@page_menus_list, 'BUTTON', '获取管理菜单树', 'sys:menu:read', 0, 30, @admin_id, @admin_id),
    (@page_menus_list, 'BUTTON', '替换菜单', 'sys:menu:update', 0, 40, @admin_id, @admin_id),
    (@page_roles_list, 'BUTTON', '替换角色菜单授权', 'sys:role:assign-menus', 0, 10, @admin_id, @admin_id),
    (@page_roles_list, 'BUTTON', '创建角色', 'sys:role:create', 0, 20, @admin_id, @admin_id),
    (@page_roles_list, 'BUTTON', '删除角色', 'sys:role:delete', 0, 30, @admin_id, @admin_id),
    (@page_roles_list, 'BUTTON', '获取可分配角色选项', 'sys:role:read', 0, 40, @admin_id, @admin_id),
    (@page_roles_list, 'BUTTON', '替换角色', 'sys:role:update', 0, 50, @admin_id, @admin_id),
    (@page_monitor_sessions, 'BUTTON', '分页查询在线会话', 'sys:session:read', 0, 10, @admin_id, @admin_id),
    (@page_monitor_sessions, 'BUTTON', '强制登出会话', 'sys:session:revoke', 0, 20, @admin_id, @admin_id),
    (@page_users_list, 'BUTTON', '创建用户', 'sys:user:create', 0, 10, @admin_id, @admin_id),
    (@page_users_list, 'BUTTON', '删除用户', 'sys:user:delete', 0, 20, @admin_id, @admin_id),
    (@page_users_list, 'BUTTON', '分页查询用户', 'sys:user:read', 0, 30, @admin_id, @admin_id),
    (@page_users_list, 'BUTTON', '重置用户密码', 'sys:user:reset-password', 0, 40, @admin_id, @admin_id),
    (@page_users_list, 'BUTTON', '启用或停用用户', 'sys:user:status', 0, 50, @admin_id, @admin_id),
    (@page_users_list, 'BUTTON', '替换用户', 'sys:user:update', 0, 60, @admin_id, @admin_id)
ON DUPLICATE KEY UPDATE id = sys_menu.id;

INSERT INTO sys_role_menu (role_id, menu_id)
SELECT role.id, menu.id
FROM sys_role AS role CROSS JOIN sys_menu AS menu
WHERE role.code = 'SUPER_ADMIN'
ON DUPLICATE KEY UPDATE menu_id = sys_role_menu.menu_id;

INSERT INTO sys_role_menu (role_id, menu_id)
SELECT role.id, menu.id
FROM sys_role AS role CROSS JOIN sys_menu AS menu
WHERE role.code = 'OPERATOR'
    AND (
        menu.route_name IN ('Dashboard', 'DashboardSummary', 'Dicts', 'DictList')
        OR menu.permission IN (
            'sys:dashboard:read', 'sys:dict:read',
            'sys:dict-item:read', 'sys:dict-item:create', 'sys:dict-item:update', 'sys:dict-item:delete'
        )
    )
ON DUPLICATE KEY UPDATE menu_id = sys_role_menu.menu_id;

INSERT INTO sys_dict (code, name, description, created_by, updated_by)
VALUES
    ('user_status', '用户状态', '账号启停状态', @admin_id, @admin_id),
    ('gender', '性别', '用户资料中的性别字典', @admin_id, @admin_id),
    ('audit_status', '审计状态', '操作执行结果', @admin_id, @admin_id)
ON DUPLICATE KEY UPDATE id = sys_dict.id;

SET @user_status_id = (SELECT id FROM sys_dict WHERE code = 'user_status');
SET @gender_id = (SELECT id FROM sys_dict WHERE code = 'gender');
SET @audit_status_id = (SELECT id FROM sys_dict WHERE code = 'audit_status');

INSERT INTO sys_dict_item (dict_id, label, value, color_tag, sort, created_by, updated_by)
VALUES
    (@user_status_id, '启用', 'ENABLED', 'success', 10, @admin_id, @admin_id),
    (@user_status_id, '禁用', 'DISABLED', 'neutral', 20, @admin_id, @admin_id),
    (@gender_id, '未知', 'UNKNOWN', 'neutral', 10, @admin_id, @admin_id),
    (@gender_id, '男', 'MALE', NULL, 20, @admin_id, @admin_id),
    (@gender_id, '女', 'FEMALE', NULL, 30, @admin_id, @admin_id),
    (@audit_status_id, '成功', 'SUCCESS', 'success', 10, @admin_id, @admin_id),
    (@audit_status_id, '失败', 'FAILED', 'danger', 20, @admin_id, @admin_id)
ON DUPLICATE KEY UPDATE id = sys_dict_item.id;

INSERT INTO sys_config (
    config_key, config_value, value_type, group_name, is_public, description, created_by, updated_by
)
VALUES
    ('site.name', 'Admin Platform', 'STRING', 'site', TRUE, '站点显示名称', @admin_id, @admin_id),
    ('auth.captcha.enabled', 'true', 'BOOL', 'auth', TRUE, '是否要求登录验证码', @admin_id, @admin_id),
    ('auth.session.ttl.seconds', '28800', 'NUMBER', 'auth', FALSE, '会话绝对有效期，单位秒', @admin_id, @admin_id),
    ('auth.access.ttl.seconds', '900', 'NUMBER', 'auth', FALSE, '访问令牌有效期，单位秒', @admin_id, @admin_id)
ON DUPLICATE KEY UPDATE id = sys_config.id;
