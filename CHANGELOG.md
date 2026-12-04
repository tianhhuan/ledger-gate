# Changelog

## [1.7.0] - 2026-12-04

- Extracted shared infrastructure primitives (`AesGcmCryptoService`, `BizIdGenerator`, `LocalFileStorage`, `LuaScriptLoader`, `RedisConcurrencyLimiter`, `RedisDistributedLock`, `TraceContext`) into the new `core-infra` module.
- Added extension assembly and multi-contract support (`AdminExtension.order()`, `contractResources()`, `registerServices()`, `stop()`, `ExtensionContext.requireService()` / `registerExclusiveService()`), plus pluggable `RealmAuthenticator`, `AuthPrincipal`, and `TenantScope` for multi-realm authentication.
- Relaxed menu permission namespaces from `(sys|ledger)` to any lowercase three-segment `module:resource:action` code across `V012`, OpenAPI/contract validation, and the admin UI, and added modular SQL migration support via `schema_migrations.module` and `DB_MIGRATION_MODULES`.
- Added `LedgerFacade.withConnection(SqlConnection)` so callers can compose ledger postings, holds, and account mutations inside an external MySQL transaction without nested connection deadlock.
- Added the `sys_outbox_event` transactional outbox (`V013`), `OutboxRepository`, and lease-based `OutboxDispatcher` with exponential backoff, dead-letter handling, and `OUTBOX_POLL_INTERVAL_MS` / `OUTBOX_BATCH_SIZE` / `OUTBOX_LEASE_MS` tuning.
- Fixed concurrent `FOR UPDATE SKIP LOCKED` lock amplification in `OutboxRepository.claimBatch` by aligning the composite index `idx_outbox_poll (status, available_at, id, locked_until)` with `FORCE INDEX (idx_outbox_poll)`.

## [1.6.0] - 2026-12-04

- Added L1 module discovery through `AdminExtension.descriptor()` and `GET /api/v1/system/modules`. `ModuleRegistry` fails startup when an enabled module has an unavailable dependency. The `sys_menu.module_key` backfill covers directories, pages and permission buttons. Navigation and permissions are filtered by enabled modules, and the frontend registers routes on demand and shows module badges in menu management.
- Added declarative Posting Rules backed by `ledger_posting_rule` and `ledger_posting_rule_leg`. The engine uses `BigInteger` throughout ratio splits, assigns residual amounts to remainder legs and skips zero-amount legs. The ledger workbench's Posting Rules tab supports previews and idempotent posting.
- Added immutable daily and monthly close snapshots with exact `DECIMAL(65,0)` amounts, including totals beyond 64 bits. Current-period close blocks writes with `409 LEDGER_PERIOD_CLOSED`. Historical vouchers can be reversed in an open period. The Periods and Trial Balance tab supports `LIVE` and `SNAPSHOT` views and streaming CSV export with a UTF-8 BOM and formula-injection protection.
- Added manual overdue hold release through `POST /api/v1/ledger/holds/expire-overdue` and the Holds tab. The background release job runs every 60 seconds by default and persists a system audit record when holds are released.
- Updated OpenAPI to `1.6.0` with 160 total operations, 159 runtime operations and 92 extension operations. The release adds `V011__ledger_v1_6.sql` and brings the ledger extension to 15 `ledger:*` permissions. `ledger-core` is unchanged.
- With `ledger-core` frozen, current-period close and posting are serialized within one application instance. For multi-instance deployments, close ended periods or schedule current-period close during a low-traffic maintenance window.

## [1.5.1] - 2026-12-03

- Redesigned the ledger workbench and navigation, including precise amount rendering, account summaries, statements, voucher workflows, holds and reconciliation views.
- Enabled the ledger extension by default in local and Compose examples, with the AI gateway and demo available as opt-in extensions.
- Unified the LedgerGate branding across the console, OpenAPI and documentation. Documented the embeddable reactive ledger kernel and modular metering gateway, and aligned the OpenAPI metadata version with this release.
- Removed internal frontend acceptance reports and standardized the example database and password placeholders.

## v1.5.0

- Added source CIDRs, route allowlists and dual-active grace periods for gateway key rotation.
- Added independent Redis-backed HTTP concurrency slots and configurable lease expiration.
- Added W3C trace propagation, authenticated OpenMetrics, and audit correlation.

## v1.4.0

- Added project-level costs, quotas and scoped analytics.
- Added streaming CSV billing exports, encrypted webhook settings and alert evaluation.
- Added scheduled ledger reconciliation.

## v1.3.0

- Added upstream key pools, cooldowns, prompt-cache affinity, adaptive routing and tiered long-context pricing.
- Added OpenAI Responses, speech and transcription, upstream model discovery, a model catalog and approval workflows.

## v1.2.0

- Added multimodal gateway capabilities and normalized usage billing across five token dimensions.

## v1.0.0

- Established the reactive admin platform with sessions, RBAC, organization scopes, dynamic menus, audit and live monitoring.
