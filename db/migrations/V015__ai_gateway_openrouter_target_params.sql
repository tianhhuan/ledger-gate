ALTER TABLE gw_provider
    ADD COLUMN vendor VARCHAR(32) NOT NULL DEFAULT 'STANDARD';

ALTER TABLE gw_route_target
    ADD COLUMN upstream_params_json JSON NULL;
