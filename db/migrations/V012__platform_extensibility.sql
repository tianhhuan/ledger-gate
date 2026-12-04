-- Phase 0 extensibility: relax menu permission namespace constraint and modularize schema_migrations.
ALTER TABLE sys_menu
    DROP CHECK ck_menu_permission_format,
    ADD CONSTRAINT ck_menu_permission_format CHECK (
        permission IS NULL OR REGEXP_LIKE(permission, '^[a-z][a-z0-9-]*:[a-z][a-z0-9-]*:[a-z][a-z0-9-]*$', 'c')
    );

ALTER TABLE schema_migrations
    ADD COLUMN module VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'legacy' FIRST,
    DROP PRIMARY KEY,
    ADD PRIMARY KEY (module, version);
