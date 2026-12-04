-- Guard each ALTER independently so a partially applied migration can be replayed.
SET @ledger_v011_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_menu' AND COLUMN_NAME = 'module_key'
), 'DO 0', 'ALTER TABLE sys_menu ADD COLUMN module_key VARCHAR(64) NOT NULL DEFAULT ''core'' AFTER component_key');
PREPARE ledger_v011_stmt FROM @ledger_v011_ddl;
EXECUTE ledger_v011_stmt;
DEALLOCATE PREPARE ledger_v011_stmt;

SET @ledger_v011_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'sys_menu' AND INDEX_NAME = 'idx_sys_menu_module'
), 'DO 0', 'ALTER TABLE sys_menu ADD KEY idx_sys_menu_module (module_key, enabled, visible, sort, id)');
PREPARE ledger_v011_stmt FROM @ledger_v011_ddl;
EXECUTE ledger_v011_stmt;
DEALLOCATE PREPARE ledger_v011_stmt;

SET @ledger_center_id = (SELECT id FROM sys_menu WHERE route_name = 'LedgerCenter');
SET @ledger_admin_id = (SELECT id FROM sys_user WHERE username = 'admin');
SET @gw_dir_id = (SELECT id FROM sys_menu WHERE route_name = 'AiGateway');

UPDATE sys_menu
SET module_key = 'ledger'
WHERE id = @ledger_center_id OR parent_id = @ledger_center_id;

UPDATE sys_menu AS menu
LEFT JOIN sys_menu AS parent ON parent.id = menu.parent_id
SET menu.module_key = 'ai-gateway'
WHERE menu.id = @gw_dir_id
   OR menu.parent_id = @gw_dir_id
   OR (menu.type = 'BUTTON' AND parent.type = 'PAGE' AND parent.parent_id = @gw_dir_id);

INSERT INTO sys_menu (parent_id, type, title, permission, visible, enabled, sort, module_key, created_by, updated_by)
VALUES
    (@ledger_center_id, 'BUTTON', '查看记账模板', 'ledger:rule:read', 0, 1, 110, 'ledger', @ledger_admin_id, @ledger_admin_id),
    (@ledger_center_id, 'BUTTON', '管理记账模板', 'ledger:rule:write', 0, 1, 120, 'ledger', @ledger_admin_id, @ledger_admin_id),
    (@ledger_center_id, 'BUTTON', '执行记账模板', 'ledger:rule:execute', 0, 1, 130, 'ledger', @ledger_admin_id, @ledger_admin_id),
    (@ledger_center_id, 'BUTTON', '查看会计期间与试算平衡', 'ledger:period:read', 0, 1, 140, 'ledger', @ledger_admin_id, @ledger_admin_id),
    (@ledger_center_id, 'BUTTON', '管理会计期间封账', 'ledger:period:manage', 0, 1, 150, 'ledger', @ledger_admin_id, @ledger_admin_id)
ON DUPLICATE KEY UPDATE id = sys_menu.id;

INSERT IGNORE INTO sys_role_menu (role_id, menu_id)
SELECT role.id, menu.id
FROM sys_role AS role
JOIN sys_menu AS menu ON menu.parent_id = @ledger_center_id
WHERE role.code = 'SUPER_ADMIN' AND menu.permission IN (
    'ledger:rule:read', 'ledger:rule:write', 'ledger:rule:execute', 'ledger:period:read', 'ledger:period:manage'
);

CREATE TABLE IF NOT EXISTS ledger_posting_rule (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    ledger_code VARCHAR(64) NOT NULL,
    rule_code VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    asset_code VARCHAR(32) NOT NULL,
    tx_type VARCHAR(32) NOT NULL,
    description VARCHAR(512) NULL,
    enabled TINYINT(1) NOT NULL DEFAULT 1,
    version INT NOT NULL DEFAULT 1,
    created_by VARCHAR(64) NULL,
    updated_by VARCHAR(64) NULL,
    created_at DATETIME(3) NOT NULL,
    updated_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_ledger_posting_rule_code (ledger_code, rule_code),
    KEY idx_ledger_posting_rule_ledger (ledger_code, enabled, id),
    CHECK (tx_type IN ('GRANT', 'CONSUME', 'TRANSFER', 'COST_ACCRUAL', 'ADJUST')),
    CHECK (version >= 1)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS ledger_posting_rule_leg (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    rule_id BIGINT NOT NULL,
    leg_order INT NOT NULL,
    direction VARCHAR(8) NOT NULL,
    account_resolver VARCHAR(16) NOT NULL,
    account_ref VARCHAR(128) NOT NULL,
    calc_mode VARCHAR(16) NOT NULL,
    ratio_numerator BIGINT NULL,
    ratio_denominator BIGINT NULL,
    memo_template VARCHAR(255) NULL,
    UNIQUE KEY uk_ledger_rule_leg_order (rule_id, leg_order),
    KEY idx_ledger_rule_leg_rule (rule_id),
    CONSTRAINT fk_ledger_rule_leg_rule FOREIGN KEY (rule_id) REFERENCES ledger_posting_rule(id) ON DELETE CASCADE,
    CHECK (leg_order >= 1),
    CHECK (direction IN ('DEBIT', 'CREDIT')),
    CHECK (account_resolver IN ('FIXED', 'PARAM')),
    CHECK (calc_mode IN ('FULL', 'RATIO', 'REMAINDER')),
    CHECK (
        (calc_mode = 'RATIO'
            AND ratio_numerator IS NOT NULL AND ratio_denominator IS NOT NULL
            AND ratio_numerator > 0 AND ratio_denominator > 0 AND ratio_numerator <= ratio_denominator)
        OR (calc_mode <> 'RATIO' AND ratio_numerator IS NULL AND ratio_denominator IS NULL)
    )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS ledger_period (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    ledger_code VARCHAR(64) NOT NULL,
    period_type VARCHAR(16) NOT NULL,
    period_key VARCHAR(16) NOT NULL,
    period_start DATETIME(3) NOT NULL,
    period_end DATETIME(3) NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'CLOSED',
    account_count INT NOT NULL DEFAULT 0,
    entry_count BIGINT NOT NULL DEFAULT 0,
    balanced TINYINT(1) NOT NULL DEFAULT 1,
    memo VARCHAR(512) NULL,
    closed_by VARCHAR(64) NULL,
    closed_at DATETIME(3) NOT NULL,
    UNIQUE KEY uk_ledger_period_key (ledger_code, period_type, period_key),
    KEY idx_ledger_period_range (ledger_code, status, period_start, period_end),
    CHECK (period_type IN ('DAILY', 'MONTHLY')),
    CHECK (status IN ('OPEN', 'CLOSED')),
    CHECK (period_end > period_start)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS ledger_period_balance (
    id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY,
    period_id BIGINT NOT NULL,
    ledger_code VARCHAR(64) NOT NULL,
    account_id BIGINT NOT NULL,
    account_code VARCHAR(128) NOT NULL,
    account_name VARCHAR(128) NOT NULL,
    asset_code VARCHAR(32) NOT NULL,
    account_type VARCHAR(16) NOT NULL,
    normal_side VARCHAR(8) NOT NULL,
    opening_balance DECIMAL(65,0) NOT NULL DEFAULT 0,
    period_debit DECIMAL(65,0) NOT NULL DEFAULT 0,
    period_credit DECIMAL(65,0) NOT NULL DEFAULT 0,
    closing_balance DECIMAL(65,0) NOT NULL DEFAULT 0,
    UNIQUE KEY uk_ledger_period_balance_acct (period_id, account_id),
    KEY idx_ledger_period_balance_asset (period_id, asset_code, account_code),
    CONSTRAINT fk_ledger_period_balance_period FOREIGN KEY (period_id) REFERENCES ledger_period(id) ON DELETE CASCADE,
    CHECK (period_debit >= 0 AND period_credit >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

SET @ledger_v011_ddl = IF(EXISTS (
    SELECT 1 FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'ledger_entry' AND INDEX_NAME = 'idx_ledger_entry_ledger_time'
), 'DO 0', 'ALTER TABLE ledger_entry ADD INDEX idx_ledger_entry_ledger_time (ledger_code, created_at, account_id, direction, amount)');
PREPARE ledger_v011_stmt FROM @ledger_v011_ddl;
EXECUTE ledger_v011_stmt;
DEALLOCATE PREPARE ledger_v011_stmt;
