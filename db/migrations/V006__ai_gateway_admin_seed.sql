ALTER TABLE sys_menu
    DROP CHECK ck_menu_permission_format,
    ADD CONSTRAINT ck_menu_permission_format CHECK (
        permission IS NULL OR REGEXP_LIKE(permission, '^(sys|ledger|gw):[a-z][a-z0-9-]*:[a-z][a-z0-9-]*$', 'c')
    );

SET @gw_admin_id = (SELECT id FROM sys_user WHERE username = 'admin');
INSERT INTO sys_menu (type,title,route_name,path,icon,sort,created_by,updated_by)
VALUES ('DIR','AI 网关','AiGateway','/gw','hub',110,@gw_admin_id,@gw_admin_id)
ON DUPLICATE KEY UPDATE id = sys_menu.id;
SET @gw_dir_id = (SELECT id FROM sys_menu WHERE route_name='AiGateway');

INSERT INTO sys_menu (parent_id,type,title,route_name,path,component_key,icon,sort,created_by,updated_by)
VALUES
 (@gw_dir_id,'PAGE','网关仪表盘','GwDashboard','/gw/dashboard','gw/dashboard','dashboard',10,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'PAGE','我的密钥','GwMyKeys','/gw/my-keys','gw/my-keys','key',20,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'PAGE','上游渠道','GwProviders','/gw/providers','gw/providers','cloud',30,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'PAGE','部门预算','GwBudgets','/gw/budgets','gw/budgets','wallet',40,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'PAGE','用量与 Playground','GwLogsPlayground','/gw/logs-playground','gw/logs-playground','terminal',50,@gw_admin_id,@gw_admin_id)
ON DUPLICATE KEY UPDATE id=sys_menu.id;

INSERT INTO sys_menu (parent_id,type,title,permission,visible,sort,created_by,updated_by)
VALUES
 (@gw_dir_id,'BUTTON','读取渠道','gw:provider:read',0,10,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','创建渠道','gw:provider:create',0,11,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','更新渠道','gw:provider:update',0,12,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','删除渠道','gw:provider:delete',0,13,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','测试渠道','gw:provider:test',0,14,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','读取路由','gw:route:read',0,20,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','创建路由','gw:route:create',0,21,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','更新路由','gw:route:update',0,22,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','删除路由','gw:route:delete',0,23,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','读取密钥','gw:key:read',0,30,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','创建密钥','gw:key:create',0,31,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','更新密钥','gw:key:update',0,32,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','删除密钥','gw:key:delete',0,33,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','轮换密钥','gw:key:rotate',0,34,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','撤销密钥','gw:key:revoke',0,35,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','移交密钥','gw:key:transfer',0,36,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','读取预算','gw:budget:read',0,40,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','更新预算','gw:budget:update',0,41,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','追加预算','gw:budget:top-up',0,42,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','读取自助模板','gw:budget:self-template',0,43,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','读取分析','gw:analytics:read',0,50,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','读取用量日志','gw:usage-log:read',0,51,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','读取媒体任务','gw:media-job:read',0,52,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','取消媒体任务','gw:media-job:cancel',0,53,@gw_admin_id,@gw_admin_id),
 (@gw_dir_id,'BUTTON','实时监控','gw:monitor:stream',0,54,@gw_admin_id,@gw_admin_id)
ON DUPLICATE KEY UPDATE id=sys_menu.id;

INSERT INTO sys_role_menu (role_id,menu_id)
SELECT r.id,m.id FROM sys_role r JOIN sys_menu m
WHERE r.code='SUPER_ADMIN' AND (m.id=@gw_dir_id OR m.parent_id=@gw_dir_id)
ON DUPLICATE KEY UPDATE menu_id=sys_role_menu.menu_id;

INSERT INTO sys_role_menu (role_id,menu_id)
SELECT r.id,m.id FROM sys_role r JOIN sys_menu m
WHERE r.code='OPERATOR' AND m.permission IN
 ('gw:key:read','gw:key:create','gw:key:update','gw:key:rotate','gw:key:revoke',
  'gw:budget:self-template','gw:analytics:read','gw:usage-log:read','gw:monitor:stream')
ON DUPLICATE KEY UPDATE menu_id=sys_role_menu.menu_id;

INSERT INTO gw_dept_quota_policy
 (dept_id,monthly_budget_nano_usd,warn_threshold_pct,self_key_max_monthly_quota_nano_usd,
  self_key_max_rpm,self_key_max_tpm,self_key_max_concurrent_jobs,enabled,created_at,updated_at)
VALUES (0,0,80,20000000000,30,60000,2,1,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3))
ON DUPLICATE KEY UPDATE dept_id=gw_dept_quota_policy.dept_id;
