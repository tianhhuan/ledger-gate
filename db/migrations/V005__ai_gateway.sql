CREATE TABLE IF NOT EXISTS gw_provider (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, name VARCHAR(128) NOT NULL,
 protocol VARCHAR(16) NOT NULL, base_url VARCHAR(2048) NOT NULL,
 api_key_ciphertext TEXT NOT NULL, api_key_iv VARCHAR(32) NOT NULL, api_key_key_version INT NOT NULL DEFAULT 1,
 api_key_masked VARCHAR(128) NOT NULL, default_headers_json JSON NOT NULL,
 inject_stream_usage TINYINT(1) NOT NULL DEFAULT 1, charge_on_safety_block TINYINT(1) NOT NULL DEFAULT 0,
 timeout_ms INT NOT NULL DEFAULT 60000, enabled TINYINT(1) NOT NULL DEFAULT 1,
 remark VARCHAR(512) NULL, created_by BIGINT NULL, created_at DATETIME(3) NOT NULL, updated_at DATETIME(3) NOT NULL,
 KEY idx_gw_provider_enabled (enabled), CHECK (protocol IN ('OPENAI','ANTHROPIC','GEMINI'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS gw_model_route (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, model_code VARCHAR(128) NOT NULL, display_name VARCHAR(128) NOT NULL,
 route_type VARCHAR(16) NOT NULL, pricing_mode VARCHAR(24) NOT NULL, default_max_tokens INT NOT NULL DEFAULT 4096,
 input_price_nano_usd BIGINT NOT NULL DEFAULT 0, output_price_nano_usd BIGINT NOT NULL DEFAULT 0,
 reasoning_price_nano_usd BIGINT NULL, cache_read_price_nano_usd BIGINT NOT NULL DEFAULT 0,
 cache_write_price_nano_usd BIGINT NOT NULL DEFAULT 0, pricing_config_json JSON NULL,
 enabled TINYINT(1) NOT NULL DEFAULT 1, created_at DATETIME(3) NOT NULL, updated_at DATETIME(3) NOT NULL,
 UNIQUE KEY uk_gw_model_route_code (model_code), CHECK (route_type IN ('CHAT','EMBEDDING','IMAGE','VIDEO')),
 CHECK (pricing_mode IN ('TOKEN','PER_IMAGE','PER_VIDEO_SECOND','PER_JOB'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS gw_route_target (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, route_id BIGINT NOT NULL, provider_id BIGINT NOT NULL,
 upstream_model VARCHAR(128) NOT NULL, weight INT NOT NULL DEFAULT 100, priority INT NOT NULL DEFAULT 10,
 upstream_pricing_override_json JSON NULL, enabled TINYINT(1) NOT NULL DEFAULT 1,
 created_at DATETIME(3) NOT NULL, updated_at DATETIME(3) NOT NULL,
 KEY idx_gw_route_target_route (route_id), KEY idx_gw_route_target_provider (provider_id),
 CONSTRAINT fk_gw_target_route FOREIGN KEY (route_id) REFERENCES gw_model_route(id) ON DELETE CASCADE,
 CONSTRAINT fk_gw_target_provider FOREIGN KEY (provider_id) REFERENCES gw_provider(id), CHECK (weight > 0), CHECK (priority >= 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS gw_virtual_key (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, name VARCHAR(128) NOT NULL, key_type VARCHAR(16) NOT NULL,
 key_hash CHAR(64) NOT NULL, key_prefix VARCHAR(32) NOT NULL, owner_user_id BIGINT NOT NULL, dept_id BIGINT NOT NULL,
 allowed_models_json JSON NOT NULL, rpm_limit INT NOT NULL DEFAULT 0, tpm_limit INT NOT NULL DEFAULT 0,
 max_concurrent_jobs INT NOT NULL DEFAULT 2, monthly_quota_nano_usd BIGINT NULL, total_quota_nano_usd BIGINT NULL,
 expires_at DATETIME(3) NULL, status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE', last_used_at DATETIME(3) NULL,
 created_by BIGINT NULL, created_at DATETIME(3) NOT NULL, updated_at DATETIME(3) NOT NULL,
 UNIQUE KEY uk_gw_virtual_key_hash (key_hash), KEY idx_gw_key_owner (owner_user_id), KEY idx_gw_key_dept (dept_id),
 KEY idx_gw_key_status_expiry (status,expires_at), CHECK (key_type IN ('PERSONAL','SERVICE')),
 CHECK (status IN ('ACTIVE','DISABLED','REVOKED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS gw_dept_quota_policy (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, dept_id BIGINT NOT NULL, monthly_budget_nano_usd BIGINT NOT NULL DEFAULT 0,
 warn_threshold_pct INT NOT NULL DEFAULT 80, self_key_max_monthly_quota_nano_usd BIGINT NULL,
 self_key_max_rpm INT NULL, self_key_max_tpm INT NULL, self_key_max_concurrent_jobs INT NULL,
 enabled TINYINT(1) NOT NULL DEFAULT 1, updated_by BIGINT NULL, created_at DATETIME(3) NOT NULL, updated_at DATETIME(3) NOT NULL,
 UNIQUE KEY uk_gw_dept_quota_dept (dept_id), CHECK (monthly_budget_nano_usd >= 0), CHECK (warn_threshold_pct BETWEEN 0 AND 100)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS gw_usage_log (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, request_id VARCHAR(64) NOT NULL,
 virtual_key_id BIGINT NOT NULL, owner_user_id BIGINT NOT NULL, dept_id BIGINT NOT NULL, route_id BIGINT NULL, provider_id BIGINT NULL,
 route_type VARCHAR(16) NOT NULL, inbound_protocol VARCHAR(16) NOT NULL, upstream_protocol VARCHAR(16) NOT NULL,
 transcoded TINYINT(1) NOT NULL DEFAULT 0, model_code VARCHAR(128) NOT NULL, upstream_model VARCHAR(128) NOT NULL,
 is_stream TINYINT(1) NOT NULL DEFAULT 0, status_code INT NOT NULL, error_code VARCHAR(64) NULL,
 input_tokens INT NOT NULL DEFAULT 0, output_tokens INT NOT NULL DEFAULT 0, reasoning_tokens INT NOT NULL DEFAULT 0,
 cache_read_tokens INT NOT NULL DEFAULT 0, cache_write_tokens INT NOT NULL DEFAULT 0, usage_estimated TINYINT(1) NOT NULL DEFAULT 0,
 billed_nano_usd BIGINT NOT NULL DEFAULT 0, upstream_cost_nano_usd BIGINT NOT NULL DEFAULT 0,
 ttft_ms INT NULL, latency_ms INT NOT NULL DEFAULT 0, client_ip VARCHAR(64) NULL, ledger_batch_id BIGINT NULL,
 created_at DATETIME(3) NOT NULL, UNIQUE KEY uk_gw_usage_request (request_id),
 KEY idx_gw_usage_created_dept (created_at,dept_id), KEY idx_gw_usage_created_owner (created_at,owner_user_id),
 KEY idx_gw_usage_created_key (created_at,virtual_key_id), KEY idx_gw_usage_route_model (created_at,route_type,model_code),
 KEY idx_gw_usage_ledger_batch (ledger_batch_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS gw_media_job (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, job_id VARCHAR(64) NOT NULL, virtual_key_id BIGINT NOT NULL,
 owner_user_id BIGINT NOT NULL, dept_id BIGINT NOT NULL, route_id BIGINT NOT NULL, provider_id BIGINT NOT NULL,
 route_type VARCHAR(16) NOT NULL, inbound_protocol VARCHAR(16) NOT NULL, upstream_protocol VARCHAR(16) NOT NULL,
 model_code VARCHAR(128) NOT NULL, upstream_model VARCHAR(128) NOT NULL, upstream_task_id VARCHAR(128) NULL,
 status VARCHAR(16) NOT NULL, progress_pct INT NOT NULL DEFAULT 0, spec_json JSON NOT NULL, output_count INT NOT NULL DEFAULT 0,
 output_duration_sec INT NOT NULL DEFAULT 0, failure_category VARCHAR(32) NULL, error_message VARCHAR(512) NULL,
 estimated_cost_nano_usd BIGINT NOT NULL DEFAULT 0, billed_nano_usd BIGINT NOT NULL DEFAULT 0,
 upstream_cost_nano_usd BIGINT NOT NULL DEFAULT 0, ledger_hold_id BIGINT NULL, ledger_settle_tx_id BIGINT NULL,
 content_storage_mode VARCHAR(16) NOT NULL, content_path VARCHAR(512) NULL, content_mime VARCHAR(128) NULL,
 content_size_bytes BIGINT NULL, upstream_content_url VARCHAR(1024) NULL, content_expires_at DATETIME(3) NULL,
 created_at DATETIME(3) NOT NULL, updated_at DATETIME(3) NOT NULL, completed_at DATETIME(3) NULL,
 UNIQUE KEY uk_gw_media_job_id (job_id), KEY idx_gw_job_status_updated (status,updated_at),
 KEY idx_gw_job_dept_created (dept_id,created_at), KEY idx_gw_job_owner_created (owner_user_id,created_at),
 KEY idx_gw_job_content_expiry (content_expires_at), CHECK (route_type IN ('IMAGE','VIDEO')),
 CHECK (status IN ('QUEUED','RUNNING','SUCCEEDED','FAILED','CANCELED')),
 CHECK (content_storage_mode IN ('LOCAL_CACHE','PROXY'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

CREATE TABLE IF NOT EXISTS gw_ledger_batch (
 id BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY, batch_key VARCHAR(128) NOT NULL, billing_cycle CHAR(7) NOT NULL,
 dept_id BIGINT NOT NULL, item_count INT NOT NULL, billed_nano_usd BIGINT NOT NULL,
 upstream_cost_nano_usd BIGINT NOT NULL, ledger_tx_id BIGINT NULL, status VARCHAR(16) NOT NULL,
 created_at DATETIME(3) NOT NULL, UNIQUE KEY uk_gw_ledger_batch_key (batch_key), CHECK (status IN ('POSTED','FAILED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
