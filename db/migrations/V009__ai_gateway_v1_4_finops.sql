CREATE TABLE IF NOT EXISTS gw_project (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    project_code VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    dept_id BIGINT UNSIGNED NOT NULL,
    description VARCHAR(500) NULL,
    monthly_budget_nano_usd BIGINT NOT NULL DEFAULT 0,
    status ENUM('ACTIVE','ARCHIVED') NOT NULL DEFAULT 'ACTIVE',
    created_by BIGINT UNSIGNED NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_gw_project_code (project_code),
    KEY idx_gw_project_dept_status (dept_id, status)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS gw_alert_rule (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    rule_type ENUM('DEPT_BUDGET_RATIO','PROJECT_BUDGET_RATIO','KEY_QUOTA_RATIO','PROVIDER_HEALTH','RECONCILE_MISMATCH') NOT NULL,
    severity ENUM('INFO','WARNING','CRITICAL') NOT NULL DEFAULT 'WARNING',
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    dept_id BIGINT UNSIGNED NULL,
    project_code VARCHAR(64) NOT NULL DEFAULT '',
    virtual_key_id BIGINT UNSIGNED NULL,
    provider_id BIGINT UNSIGNED NULL,
    threshold_percent TINYINT UNSIGNED NULL,
    min_sample_count INT UNSIGNED NOT NULL DEFAULT 10,
    cooldown_sec INT UNSIGNED NOT NULL DEFAULT 3600,
    webhook_url_enc VARBINARY(1024) NULL,
    webhook_url_masked VARCHAR(255) NULL,
    webhook_secret_enc VARBINARY(512) NULL,
    webhook_key_version SMALLINT NULL,
    created_by BIGINT UNSIGNED NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
    KEY idx_gw_alert_rule_enabled_type (enabled, rule_type),
    KEY idx_gw_alert_rule_dept (dept_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS gw_alert_event (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    rule_id BIGINT UNSIGNED NOT NULL,
    rule_type VARCHAR(32) NOT NULL,
    severity ENUM('INFO','WARNING','CRITICAL') NOT NULL,
    status ENUM('OPEN','ACKNOWLEDGED','RESOLVED') NOT NULL DEFAULT 'OPEN',
    dept_id BIGINT UNSIGNED NULL,
    target_ref VARCHAR(128) NOT NULL,
    dedup_key VARCHAR(191) NOT NULL,
    title VARCHAR(200) NOT NULL,
    detail_json JSON NOT NULL,
    webhook_status ENUM('NONE','PENDING','DELIVERED','FAILED') NOT NULL DEFAULT 'NONE',
    webhook_http_status SMALLINT NULL,
    webhook_last_error VARCHAR(500) NULL,
    webhook_delivered_at DATETIME(3) NULL,
    acknowledged_by BIGINT UNSIGNED NULL,
    acknowledged_at DATETIME(3) NULL,
    resolved_by BIGINT UNSIGNED NULL,
    resolved_at DATETIME(3) NULL,
    resolution_note VARCHAR(500) NULL,
    triggered_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    KEY idx_gw_alert_event_status_triggered (status, triggered_at),
    KEY idx_gw_alert_event_dept_triggered (dept_id, triggered_at),
    KEY idx_gw_alert_event_rule_dedup (rule_id, dedup_key, triggered_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

CREATE TABLE IF NOT EXISTS gw_reconcile_run (
    id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
    ledger_code VARCHAR(64) NOT NULL DEFAULT 'AI_GATEWAY',
    trigger_type ENUM('SCHEDULED','MANUAL') NOT NULL,
    triggered_by BIGINT UNSIGNED NULL,
    status ENUM('RUNNING','BALANCED','MISMATCH','ERROR') NOT NULL,
    balanced TINYINT(1) NOT NULL DEFAULT 0,
    trial_mismatch_count INT NOT NULL DEFAULT 0,
    balance_mismatch_count INT NOT NULL DEFAULT 0,
    frozen_mismatch_count INT NOT NULL DEFAULT 0,
    report_json JSON NULL,
    error_message VARCHAR(500) NULL,
    started_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    finished_at DATETIME(3) NULL,
    duration_ms INT UNSIGNED NULL,
    KEY idx_gw_reconcile_started (started_at),
    KEY idx_gw_reconcile_status_started (status, started_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;

SET @gw_v009_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gw_virtual_key' AND COLUMN_NAME = 'project_code'
), 'DO 0', 'ALTER TABLE gw_virtual_key
    ADD COLUMN project_code VARCHAR(64) NOT NULL DEFAULT '''',
    ADD COLUMN allow_project_override TINYINT(1) NOT NULL DEFAULT 0,
    ADD KEY idx_gw_key_project (project_code)');
PREPARE gw_v009_statement FROM @gw_v009_ddl;
EXECUTE gw_v009_statement;
DEALLOCATE PREPARE gw_v009_statement;

SET @gw_v009_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gw_usage_log' AND COLUMN_NAME = 'project_code'
), 'DO 0', 'ALTER TABLE gw_usage_log
    ADD COLUMN project_code VARCHAR(64) NOT NULL DEFAULT '''',
    ADD KEY idx_gw_usage_created_project (created_at, project_code)');
PREPARE gw_v009_statement FROM @gw_v009_ddl;
EXECUTE gw_v009_statement;
DEALLOCATE PREPARE gw_v009_statement;

SET @gw_v009_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gw_media_job' AND COLUMN_NAME = 'project_code'
), 'DO 0', 'ALTER TABLE gw_media_job
    ADD COLUMN project_code VARCHAR(64) NOT NULL DEFAULT '''',
    ADD KEY idx_gw_job_created_project (created_at, project_code)');
PREPARE gw_v009_statement FROM @gw_v009_ddl;
EXECUTE gw_v009_statement;
DEALLOCATE PREPARE gw_v009_statement;

SET @gw_admin_id = (SELECT id FROM sys_user WHERE username = 'admin');
SET @gw_dir_id = (SELECT id FROM sys_menu WHERE route_name = 'AiGateway');

INSERT INTO sys_menu (parent_id, type, title, route_name, path, component_key, icon, visible, sort, created_by, updated_by)
VALUES
    (@gw_dir_id, 'PAGE', '成本与账单', 'GwFinOps', '/gw/finops', 'gw/finops', 'ReceiptText', 1, 60, @gw_admin_id, @gw_admin_id),
    (@gw_dir_id, 'PAGE', '告警与巡检', 'GwAlerts', '/gw/alerts', 'gw/alerts', 'BellRing', 1, 70, @gw_admin_id, @gw_admin_id)
ON DUPLICATE KEY UPDATE id = sys_menu.id;

SET @gw_finops_id = (SELECT id FROM sys_menu WHERE route_name = 'GwFinOps');
SET @gw_alerts_id = (SELECT id FROM sys_menu WHERE route_name = 'GwAlerts');

INSERT INTO sys_menu (parent_id, type, title, permission, visible, sort, created_by, updated_by)
VALUES
    (@gw_finops_id, 'BUTTON', '读取项目', 'gw:project:read', 0, 10, @gw_admin_id, @gw_admin_id),
    (@gw_finops_id, 'BUTTON', '创建项目', 'gw:project:create', 0, 11, @gw_admin_id, @gw_admin_id),
    (@gw_finops_id, 'BUTTON', '更新项目', 'gw:project:update', 0, 12, @gw_admin_id, @gw_admin_id),
    (@gw_finops_id, 'BUTTON', '删除项目', 'gw:project:delete', 0, 13, @gw_admin_id, @gw_admin_id),
    (@gw_finops_id, 'BUTTON', '读取成本分摊', 'gw:billing:read', 0, 20, @gw_admin_id, @gw_admin_id),
    (@gw_finops_id, 'BUTTON', '导出成本账单', 'gw:billing:export', 0, 21, @gw_admin_id, @gw_admin_id),
    (@gw_alerts_id, 'BUTTON', '读取告警', 'gw:alert:read', 0, 10, @gw_admin_id, @gw_admin_id),
    (@gw_alerts_id, 'BUTTON', '管理告警规则', 'gw:alert:manage', 0, 11, @gw_admin_id, @gw_admin_id),
    (@gw_alerts_id, 'BUTTON', '处置告警事件', 'gw:alert:resolve', 0, 12, @gw_admin_id, @gw_admin_id),
    (@gw_alerts_id, 'BUTTON', '读取对账巡检', 'gw:reconcile:read', 0, 20, @gw_admin_id, @gw_admin_id),
    (@gw_alerts_id, 'BUTTON', '触发对账巡检', 'gw:reconcile:run', 0, 21, @gw_admin_id, @gw_admin_id)
ON DUPLICATE KEY UPDATE id = sys_menu.id;

INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
SELECT r.id, m.id
FROM sys_role r CROSS JOIN sys_menu m
WHERE r.code = 'SUPER_ADMIN'
  AND (
    m.route_name IN ('GwFinOps', 'GwAlerts')
    OR m.permission IN (
        'gw:project:read', 'gw:project:create', 'gw:project:update', 'gw:project:delete',
        'gw:billing:read', 'gw:billing:export',
        'gw:alert:read', 'gw:alert:manage', 'gw:alert:resolve',
        'gw:reconcile:read', 'gw:reconcile:run'
    )
  );

INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
SELECT r.id, m.id
FROM sys_role r CROSS JOIN sys_menu m
WHERE r.code = 'OPERATOR'
  AND (
    m.route_name IN ('GwFinOps', 'GwAlerts')
    OR m.permission IN (
        'gw:project:read', 'gw:billing:read', 'gw:billing:export',
        'gw:alert:read', 'gw:alert:resolve'
    )
  );
