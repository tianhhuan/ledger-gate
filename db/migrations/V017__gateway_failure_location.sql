ALTER TABLE gw_usage_log
    ADD COLUMN failure_stage VARCHAR(32) NULL,
    ADD COLUMN upstream_status SMALLINT UNSIGNED NULL,
    ADD COLUMN diagnostics_json JSON NULL,
    ADD COLUMN diagnostics_created_at DATETIME(3) NULL,
    ADD INDEX idx_gw_diagnostics_expiry (diagnostics_created_at);
