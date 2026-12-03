# Ledger Gate

[简体中文](README.zh-CN.md)

Ledger Gate is a reactive AI gateway, double-entry ledger, and FinOps control plane. It includes a Vue 3 administration console with RBAC, organization scopes, sessions, audit, and live monitoring.

- **Gateway.** Java 21 and Vert.x 5 handle reactive HTTP, MySQL and Redis access. A canonical representation translates supported OpenAI, Anthropic and Gemini operations across client and upstream protocols. Streaming, Responses, audio and media support vary by model and endpoint.
- **Ledger.** The `ledger-core` domain has no framework dependencies. Its MySQL adapter uses Vert.x and Jackson. Double-entry postings, holds and settlements use exact integer amounts. One USD equals 1,000,000,000 `USD_NANO`; normalized usage supports input, output, cached, cache-write and reasoning token dimensions.
- **FinOps.** Projects attribute spend and enforce budgets. Billing exports stream CSV, alert webhook credentials are encrypted, and scheduled reconciliation compares gateway usage and ledger postings.
- **Key governance.** Gateway keys support source CIDRs, route allowlists and dual-active key rotation during a grace period. Redis Lua manages separate leased HTTP concurrency slots.
- **Observability.** The gateway propagates W3C `traceparent` for audit correlation and exposes an authenticated `/metrics` endpoint in OpenMetrics format without a metrics SDK.

## Quick start

Install Java 21, Maven 3.9+, Node.js 20.19+ or 22.12+ for the UI build, the MySQL 8 server and CLI, Redis 7+, OpenSSL, and Apache `htpasswd`. Use Node.js 22.18+ or 24 for the TypeScript unit tests. Start MySQL and Redis on loopback.

1. In a local MySQL administrator session, create the schema and application user. Use the same new password in `.env`.

   ```sql
   CREATE DATABASE ledger_gate CHARACTER SET utf8mb4;
   CREATE USER 'ledger_gate'@'127.0.0.1' IDENTIFIED BY 'replace-with-local-database-password';
   GRANT ALL PRIVILEGES ON ledger_gate.* TO 'ledger_gate'@'127.0.0.1';
   ```

2. From the repository root, create the settings file with restricted permissions. Edit the database password and Redis URI as needed. Enter your chosen initial `admin` login password when prompted by `htpasswd`.

   ```bash
   (umask 077 && cp .env.example .env)
   printf '\nAPP_JWT_SECRET=%s\nGW_MASTER_KEY=%s\n' \
     "$(openssl rand -hex 32)" "$(openssl rand -base64 32)" >> .env
   printf "\nBOOTSTRAP_ADMIN_PASSWORD_HASH='%s'\n" \
     "$(htpasswd -nB -C 12 admin | cut -d: -f2-)" >> .env
   set -a
   . ./.env
   set +a
   MIGRATE_CLIENT=mysql ./scripts/db-migrate.sh
   unset BOOTSTRAP_ADMIN_PASSWORD_HASH
   ```

   Quote shell-sensitive values in `.env`. The migration script applies `V001` through `V010` in order and records their SHA-256 checksums. The bootstrap hash is only needed for `V002`.

3. In the same terminal, build and start the backend. Exporting `GW_MASTER_KEY` makes it available directly to the gateway process.

   ```bash
   mvn -B -f backend/pom.xml -pl core-app -am -DskipTests package
   java -jar backend/core-app/target/core-app-*-all.jar
   ```

4. In a second terminal, start the frontend.

   ```bash
   npm --prefix frontend ci
   npm --prefix frontend run dev
   ```

   Open `http://localhost:5173`, sign in as `admin`, and complete the on-screen CAPTCHA. Configure upstream providers, routes and keys in the gateway console. Send model requests to `http://127.0.0.1:8080`. Vite proxies admin API calls to that backend by default. The optional Nginx config in `deploy/nginx.conf` uses the same upstream for a built frontend.

## Repository layout

| Directory | Responsibility |
| --- | --- |
| `backend/core-{api,runtime,security,persistence,http,app}` | Admin API, extension lifecycle, security, reactive persistence, HTTP and application entry point |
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
| `APP_LEDGER_EXTENSION_ENABLED`, `APP_AI_GATEWAY_EXTENSION_ENABLED` | Both enabled by the local sample. The gateway uses the ledger extension. |
| `GW_MASTER_KEY` | Separate secret, base64 encoding of exactly 32 random bytes. Export it for the backend. |
| `APP_AI_GATEWAY_EXTENSION_TRUSTED_PROXIES` | New in v1.5.0. Comma-separated CIDRs of trusted proxy peers. Empty uses the direct peer. |
| `APP_AI_GATEWAY_EXTENSION_CONCURRENCY_LEASE_MS` | New in v1.5.0. Default `600000` ms, accepted range 1000–3600000. |
| `APP_AI_GATEWAY_EXTENSION_METRICS_TOKEN` | New in v1.5.0. Empty disables `/metrics`. Set a random bearer token for scraping. |
| `APP_AI_GATEWAY_EXTENSION_ALERT_EVAL_INTERVAL_MS`, `APP_AI_GATEWAY_EXTENSION_RECONCILE_INTERVAL_MS` | Default `60000` and `3600000`. Use zero to disable the corresponding schedule. |

## Security and development

Persistence uses parameterized SQL and versioned migrations without an ORM or Flyway. Gateway audit and billing store metrics and routing metadata without raw prompts or responses. Provider and webhook secrets are encrypted at rest. Gateway-issued keys are stored as verifiers. The optional local media cache stores generated media files under a separate TTL.

See the release history, test commands, private disclosure guidance and license. [Changelog](CHANGELOG.md) · [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md) · [Apache-2.0](LICENSE)
