-- Phase 0 WP6 fix: remove locked_until from idx_outbox_poll to prevent InnoDB gap/insert-intention deadlocks under concurrent SKIP LOCKED polling.
ALTER TABLE sys_outbox_event
    DROP INDEX idx_outbox_poll,
    ADD KEY idx_outbox_poll (status, available_at, id);
