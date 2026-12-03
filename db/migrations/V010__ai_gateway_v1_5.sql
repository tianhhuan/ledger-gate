ALTER TABLE gw_virtual_key
    ADD COLUMN allowed_route_types_json JSON NULL,
    ADD COLUMN allowed_cidrs_json JSON NULL;

UPDATE gw_virtual_key SET allowed_route_types_json = JSON_ARRAY() WHERE allowed_route_types_json IS NULL;
UPDATE gw_virtual_key SET allowed_cidrs_json = JSON_ARRAY() WHERE allowed_cidrs_json IS NULL;

-- Keep existing key writers compatible when they omit the new columns.
ALTER TABLE gw_virtual_key
    MODIFY COLUMN allowed_route_types_json JSON NOT NULL DEFAULT (JSON_ARRAY()),
    MODIFY COLUMN allowed_cidrs_json JSON NOT NULL DEFAULT (JSON_ARRAY()),
    ADD COLUMN max_concurrent_requests INT NULL DEFAULT NULL,
    ADD COLUMN secondary_key_hash CHAR(64) NULL DEFAULT NULL,
    ADD COLUMN secondary_key_prefix VARCHAR(32) NULL DEFAULT NULL,
    ADD COLUMN secondary_key_expires_at DATETIME(3) NULL DEFAULT NULL,
    ADD UNIQUE KEY uk_gw_vk_secondary_key_hash (secondary_key_hash);

ALTER TABLE gw_project
    ADD COLUMN max_concurrent_requests INT NULL DEFAULT NULL;

ALTER TABLE gw_usage_log
    ADD COLUMN trace_id VARCHAR(32) NOT NULL DEFAULT '',
    ADD KEY idx_gw_usage_trace_created (trace_id, created_at);

ALTER TABLE gw_media_job
    ADD COLUMN request_id VARCHAR(64) NOT NULL DEFAULT '',
    ADD COLUMN trace_id VARCHAR(32) NOT NULL DEFAULT '';
