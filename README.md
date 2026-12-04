# LedgerGate

[简体中文](README.zh-CN.md)

LedgerGate is a lightweight, fully reactive, programmable double-entry ledger kernel and modular metering gateway for the JVM, built on Java 21 and Vert.x 5.

- **Embeddable ledger kernel.** The `ledger-core` domain has zero framework dependencies and can be embedded independently of the LedgerGate application. Its MySQL adapter uses Vert.x and Jackson. Postings, holds and settlements use exact integer amounts.
- **Reactive stack with zero ORM.** The application uses Vert.x for HTTP and asynchronous MySQL and Redis access, with parameterized SQL and versioned migrations.
- **Financial workbench out of the box.** The Apple-inspired minimalist Vue 3 console covers accounts, statements, vouchers, holds and reconciliation. RBAC and four `DataScope` levels (`ALL`, `DEPT`, `CUSTOM`, `SELF`) support scoped access.
- **Posting rules and period close.** The ledger workbench previews and posts declarative rules, closes daily and monthly periods, and exports live or snapshot trial balances. The Holds tab can release overdue holds on demand.
- **Official AI gateway reference extension.** The opt-in `ai-gateway` shows how to meter and bill model usage in production at nine decimal places. One `USD_NANO` is one billionth of a US dollar. The gateway supports cross-protocol routing for supported OpenAI, Anthropic and Gemini operations, plus budget controls, reconciliation, key policies and authenticated OpenMetrics.

## Quick start

Install Java 21, Maven 3.9+, Node.js 20.19+ or 22.12+ for the UI build, the MySQL 8 server and CLI, Redis 7+, OpenSSL, and Apache `htpasswd`. Use Node.js 22.18+ or 24 for the TypeScript unit tests. Start MySQL and Redis on loopback.

1. In a local MySQL administrator session, create the schema and application user. Replace `CHANGE_ME_MYSQL_PASSWORD` with a new password before running the SQL, and use the same password in `.env`.

   ```sql
   CREATE DATABASE ledger_gate CHARACTER SET utf8mb4;
   CREATE USER 'ledger_gate'@'127.0.0.1' IDENTIFIED BY 'CHANGE_ME_MYSQL_PASSWORD';
   GRANT ALL PRIVILEGES ON ledger_gate.* TO 'ledger_gate'@'127.0.0.1';
   ```

2. From the repository root, create the settings file with restricted permissions. Edit the database password and Redis URI as needed. Enter your chosen initial `admin` login password when prompted by `htpasswd`.

   ```bash
   (umask 077 && cp .env.example .env)
   printf '\nAPP_JWT_SECRET=%s\n' "$(openssl rand -hex 32)" >> .env
   printf "\nBOOTSTRAP_ADMIN_PASSWORD_HASH='%s'\n" \
     "$(htpasswd -nB -C 12 admin | cut -d: -f2-)" >> .env
   set -a
   . ./.env
   set +a
   MIGRATE_CLIENT=mysql ./scripts/db-migrate.sh
   unset BOOTSTRAP_ADMIN_PASSWORD_HASH
   ```

   Quote shell-sensitive values in `.env`. The migration script applies `V001` through `V013` in order and records their SHA-256 checksums. The bootstrap hash is only needed for `V002`. For existing `V001`–`V011` databases upgrading to `V012` and `V013`, `scripts/db-migrate.sh` automatically detects the legacy `schema_migrations` layout, backfills existing rows as `module = 'legacy'` via `V012` (which also relaxes `sys_menu.permission` namespaces), and creates the `sys_outbox_event` table via `V013` without replaying prior versions. Optional module migrations under `db/migrations/modules/<module>/` can then be enabled with `DB_MIGRATION_MODULES`.

3. In the same terminal, build and start the backend.

   ```bash
   mvn -B -f backend/pom.xml -pl core-app -am -DskipTests package
   java -jar backend/core-app/target/core-app-*-all.jar
   ```

4. In a second terminal, start the frontend.

   ```bash
   npm --prefix frontend ci
   npm --prefix frontend run dev
   ```

   Open `http://localhost:5173`, sign in as `admin`, and complete the on-screen CAPTCHA. Open the ledger workbench from the sidebar. Vite proxies admin API calls to that backend by default. The optional Nginx config in `deploy/nginx.conf` uses the same upstream for a built frontend.

## Optional AI gateway

The root and deployment examples enable `ledger-extension` and leave `ai-gateway` and the demo extension disabled. To enable the gateway for the local quick start, set `APP_AI_GATEWAY_EXTENSION_ENABLED=true` in `.env`, keep `APP_LEDGER_EXTENSION_ENABLED=true`, and set `GW_MASTER_KEY` to a separately generated secret (`openssl rand -base64 32`). Load and export the updated `.env` as in step 2, then restart the backend. For Compose, set the same variables in the deployment environment file and recreate the backend service. Configure upstream providers, routes and keys in the gateway console, then send model requests to `http://127.0.0.1:8080` when using the local quick start.

## v1.6.0 roadmap

Planned work includes declarative posting templates, improved automatic release of expired holds, accounting period closing, and dynamic extension capability discovery.

## Repository layout

| Directory | Responsibility |
| --- | --- |
| `backend/core-{api,runtime,security,persistence,http,app}` | Admin API, extension lifecycle, security, reactive persistence, HTTP and application entry point |
| `backend/core-infra` | Shared infrastructure utilities (AES-GCM crypto, Redis locks and concurrency limiters, local file storage, W3C trace context, business IDs) |
| `backend/ledger-core`, `backend/ledger-extension` | Ledger domain and MySQL adapter, plus admin integration |
| `backend/ai-gateway`, `backend/core-itests` | AI gateway runtime and contract, unit and integration tests |
| `frontend/` | Vue 3 console, generated API types and TypeScript tests |
| `contracts/`, `db/migrations/` | OpenAPI 3.1 contract and SQL migrations |
| `scripts/`, `deploy/`, `docs/` | Migration and smoke tools, deployment examples and extension guides |

## Environment

| Variable | Local example or behavior |
| --- | --- |
| `APP_ENV_FILE` | `.env` by default. Process environment overrides file values. |
| `MYSQL_HOST`, `MYSQL_PORT`, `MYSQL_DATABASE`, `MYSQL_USER`, `MYSQL_PASSWORD` | Sample uses `127.0.0.1:3306` and `ledger_gate`. Use a schema-scoped account. |
| `MYSQL_POOL_SIZE`, `MYSQL_SSL_MODE` | Default `12` and `PREFERRED`. |
| `REDIS_URL`, `REDIS_KEY_PREFIX` | Sample uses `redis://127.0.0.1:6379` and `ledger-gate:`. Use an encoded password in the URI when required. |
| `HTTP_HOST`, `HTTP_PORT`, `VITE_BACKEND_URL` | Local sample binds `127.0.0.1:8080`. Update the Vite proxy target when moving the backend. |
| `APP_JWT_SECRET`, `BOOTSTRAP_ADMIN_PASSWORD_HASH` | Independent JWT secret of at least 32 bytes and a BCrypt hash for initial admin setup. |
| `APP_LEDGER_EXTENSION_ENABLED`, `APP_AI_GATEWAY_EXTENSION_ENABLED` | Both samples enable the ledger and disable the gateway. The gateway requires the ledger extension. |
| `APP_DEMO_EXTENSION_ENABLED` | Disabled in both samples. |
| `GW_MASTER_KEY` | Required when enabling the gateway. Base64 encoding of exactly 32 random bytes. Export it for the backend. |
| `APP_AI_GATEWAY_EXTENSION_TRUSTED_PROXIES` | New in v1.5.0. Comma-separated CIDRs of trusted proxy peers. Empty uses the direct peer. |
| `APP_AI_GATEWAY_EXTENSION_CONCURRENCY_LEASE_MS` | New in v1.5.0. Default `600000` ms, accepted range 1000–3600000. |
| `APP_AI_GATEWAY_EXTENSION_METRICS_TOKEN` | New in v1.5.0. Empty disables `/metrics`. Set a random bearer token for scraping. |
| `APP_AI_GATEWAY_EXTENSION_ALERT_EVAL_INTERVAL_MS`, `APP_AI_GATEWAY_EXTENSION_RECONCILE_INTERVAL_MS` | Default `60000` and `3600000`. Use zero to disable the corresponding schedule. |
| `DB_MIGRATION_MODULES` | Optional comma-separated migration module names under `db/migrations/modules/` (requires `V012`; `legacy` is reserved). Empty by default. |
| `OUTBOX_POLL_INTERVAL_MS`, `OUTBOX_BATCH_SIZE`, `OUTBOX_LEASE_MS` | Transactional outbox poller settings. Defaults: `1000` ms, `20`, and `30000` ms (active only when at least one `OutboxHandler` is registered). |

The local and Compose examples both use `ledger_gate` as the database and database user. For an existing Compose database, keep its current `MYSQL_DATABASE` and `MYSQL_USER` values in the deployment environment. To update a seeded display name, set `site.name` to `LedgerGate` in the console’s system configuration.

## Security and development

Persistence uses parameterized SQL and versioned migrations without an ORM or Flyway. Gateway audit and billing store metrics and routing metadata without raw prompts or responses. Provider and webhook secrets are encrypted at rest. Gateway-issued keys are stored as verifiers. The optional local media cache stores generated media files under a separate TTL.

See the release history, test commands, private disclosure guidance and license. [Changelog](CHANGELOG.md) · [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md) · [Apache-2.0](LICENSE)
