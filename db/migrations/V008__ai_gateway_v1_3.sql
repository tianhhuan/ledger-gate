CREATE TABLE IF NOT EXISTS gw_provider_key (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    provider_id BIGINT NOT NULL,
    label VARCHAR(128) NOT NULL,
    api_key_ciphertext TEXT NOT NULL,
    api_key_iv VARCHAR(32) NOT NULL,
    api_key_key_version INT NOT NULL DEFAULT 1,
    api_key_masked VARCHAR(128) NOT NULL,
    weight INT NOT NULL DEFAULT 100,
    priority INT NOT NULL DEFAULT 10,
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    remark VARCHAR(256) NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    KEY idx_gw_provider_key_provider (provider_id, enabled),
    CONSTRAINT fk_gw_provider_key_provider FOREIGN KEY (provider_id) REFERENCES gw_provider(id) ON DELETE CASCADE,
    CONSTRAINT chk_gw_provider_key_weight CHECK (weight > 0),
    CONSTRAINT chk_gw_provider_key_priority CHECK (priority >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS gw_approval_request (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    request_no VARCHAR(40) NOT NULL,
    request_type VARCHAR(32) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    applicant_user_id BIGINT NOT NULL,
    dept_id BIGINT NOT NULL,
    target_key_id BIGINT NULL,
    payload_json JSON NOT NULL,
    reason VARCHAR(512) NOT NULL,
    reviewer_user_id BIGINT NULL,
    review_comment VARCHAR(512) NULL,
    reviewed_at DATETIME(3) NULL,
    execution_result_json JSON NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_gw_approval_no (request_no),
    KEY idx_gw_approval_dept_status (dept_id, status, created_at),
    KEY idx_gw_approval_applicant (applicant_user_id, created_at),
    CONSTRAINT chk_gw_approval_type CHECK (request_type IN ('DEPT_BUDGET_TOP_UP','KEY_QUOTA_ADJUST','SERVICE_KEY_ISSUE')),
    CONSTRAINT chk_gw_approval_status CHECK (status IN ('PENDING','APPROVED','REJECTED','CANCELED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

-- Each guard uses a column created or widened by the same atomic ALTER.
SET @gw_v008_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gw_provider' AND COLUMN_NAME = 'supports_responses_api'
), 'DO 0', 'ALTER TABLE gw_provider
    ADD COLUMN supports_responses_api TINYINT(1) NOT NULL DEFAULT 1');
PREPARE gw_v008_statement FROM @gw_v008_ddl;
EXECUTE gw_v008_statement;
DEALLOCATE PREPARE gw_v008_statement;

-- V005 creates the route type and pricing mode checks in this order on MySQL 8.4.
SET @gw_v008_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gw_model_route' AND COLUMN_NAME = 'routing_strategy'
), 'DO 0', 'ALTER TABLE gw_model_route
    DROP CHECK gw_model_route_chk_1,
    DROP CHECK gw_model_route_chk_2,
    ADD CONSTRAINT chk_gw_route_type CHECK (route_type IN (''CHAT'',''EMBEDDING'',''IMAGE'',''VIDEO'',''AUDIO_STT'',''AUDIO_TTS'')),
    ADD CONSTRAINT chk_gw_pricing_mode CHECK (pricing_mode IN (''TOKEN'',''PER_IMAGE'',''PER_VIDEO_SECOND'',''PER_JOB'',''PER_AUDIO_SECOND'',''PER_1K_CHARS'')),
    ADD COLUMN routing_strategy VARCHAR(24) NOT NULL DEFAULT ''PRIORITY_WEIGHT'',
    ADD CONSTRAINT chk_gw_routing_strategy CHECK (routing_strategy IN (''PRIORITY_WEIGHT'',''LEAST_LATENCY'',''CACHE_AFFINITY'')),
    ADD COLUMN sticky_ttl_sec INT NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_gw_sticky_ttl CHECK (sticky_ttl_sec >= 0 AND sticky_ttl_sec <= 3600),
    ADD COLUMN description VARCHAR(512) NULL,
    ADD COLUMN capabilities_json JSON NULL,
    ADD COLUMN context_window INT NULL,
    ADD COLUMN max_output_tokens INT NULL,
    ADD COLUMN catalog_visible TINYINT(1) NOT NULL DEFAULT 1');
PREPARE gw_v008_statement FROM @gw_v008_ddl;
EXECUTE gw_v008_statement;
DEALLOCATE PREPARE gw_v008_statement;

SET @gw_v008_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gw_usage_log' AND COLUMN_NAME = 'api_surface'
), 'DO 0', 'ALTER TABLE gw_usage_log
    MODIFY COLUMN upstream_model VARCHAR(256) NOT NULL,
    ADD COLUMN provider_key_id BIGINT NULL,
    ADD COLUMN api_surface VARCHAR(32) NOT NULL DEFAULT ''DEFAULT'',
    ADD COLUMN audio_duration_ms INT NULL,
    ADD COLUMN input_char_count INT NULL,
    ADD KEY idx_gw_usage_provider_key (provider_key_id, created_at)');
PREPARE gw_v008_statement FROM @gw_v008_ddl;
EXECUTE gw_v008_statement;
DEALLOCATE PREPARE gw_v008_statement;

SET @gw_v008_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'gw_media_job' AND COLUMN_NAME = 'upstream_model'
        AND CHARACTER_MAXIMUM_LENGTH = 256
), 'DO 0', 'ALTER TABLE gw_media_job MODIFY COLUMN upstream_model VARCHAR(256) NOT NULL');
PREPARE gw_v008_statement FROM @gw_v008_ddl;
EXECUTE gw_v008_statement;
DEALLOCATE PREPARE gw_v008_statement;

INSERT INTO gw_provider_key
    (provider_id, label, api_key_ciphertext, api_key_iv, api_key_key_version, api_key_masked,
     weight, priority, enabled, created_at, updated_at)
SELECT p.id, 'Default', p.api_key_ciphertext, p.api_key_iv, p.api_key_key_version, p.api_key_masked,
    100, 10, p.enabled, p.created_at, p.updated_at
FROM gw_provider p
WHERE NOT EXISTS (SELECT 1 FROM gw_provider_key k WHERE k.provider_id = p.id);

SET @gw_admin_id = (SELECT id FROM sys_user WHERE username = 'admin');
SET @gw_dir_id = (SELECT id FROM sys_menu WHERE route_name = 'AiGateway');

INSERT INTO sys_menu (parent_id, type, title, route_name, path, component_key, visible, sort, created_by, updated_by)
VALUES
    (@gw_dir_id, 'PAGE', '模型广场', 'GwCatalog', '/gw/catalog', 'gw/catalog', 1, 15, @gw_admin_id, @gw_admin_id),
    (@gw_dir_id, 'PAGE', '配额审批', 'GwApprovals', '/gw/approvals', 'gw/approvals', 1, 45, @gw_admin_id, @gw_admin_id)
ON DUPLICATE KEY UPDATE id = sys_menu.id;

INSERT INTO sys_menu (parent_id, type, title, permission, visible, sort, created_by, updated_by)
VALUES
    (@gw_dir_id, 'BUTTON', '浏览模型广场', 'gw:catalog:read', 0, 60, @gw_admin_id, @gw_admin_id),
    (@gw_dir_id, 'BUTTON', '读取配额审批', 'gw:approval:read', 0, 70, @gw_admin_id, @gw_admin_id),
    (@gw_dir_id, 'BUTTON', '提交配额审批', 'gw:approval:create', 0, 71, @gw_admin_id, @gw_admin_id),
    (@gw_dir_id, 'BUTTON', '审核配额审批', 'gw:approval:review', 0, 72, @gw_admin_id, @gw_admin_id)
ON DUPLICATE KEY UPDATE id = sys_menu.id;

INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
SELECT r.id, m.id
FROM sys_role r CROSS JOIN sys_menu m
WHERE r.code IN ('SUPER_ADMIN', 'OPERATOR') AND m.parent_id = @gw_dir_id
  AND (
    m.route_name IN ('GwCatalog', 'GwApprovals')
    OR m.permission IN ('gw:catalog:read', 'gw:approval:read', 'gw:approval:create')
    OR (r.code = 'SUPER_ADMIN' AND m.permission = 'gw:approval:review')
  );
