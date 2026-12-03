ALTER TABLE gw_virtual_key
    MODIFY rpm_limit INT NULL DEFAULT 0,
    MODIFY tpm_limit INT NULL DEFAULT 0,
    MODIFY max_concurrent_jobs INT NULL DEFAULT 2;

ALTER TABLE gw_route_target MODIFY upstream_model VARCHAR(256) NOT NULL;

ALTER TABLE gw_model_route MODIFY default_max_tokens INT NULL DEFAULT 4096;
