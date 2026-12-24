ALTER TABLE gw_usage_log
    ADD INDEX idx_gw_usage_key_created_billed (virtual_key_id, created_at, billed_nano_usd);

ALTER TABLE gw_media_job
    ADD INDEX idx_gw_job_key_created_billed (virtual_key_id, created_at, billed_nano_usd);
