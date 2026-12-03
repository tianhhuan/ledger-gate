# Ledger Gate

[English](README.md)

Ledger Gate 是 Reactive AI 模型网关、复式账本和 FinOps 控制面。项目包含 Vue 3 后台管理台，提供 RBAC、组织数据范围、会话、审计与实时监控。

- **模型网关。** Java 21 和 Vert.x 5 提供 Reactive HTTP、MySQL 和 Redis 访问。统一中间表示支持 OpenAI、Anthropic、Gemini 客户端协议与上游协议互译。流式响应、Responses、音频和媒体能力取决于具体模型和端点。
- **复式账本。** `ledger-core` 的领域逻辑无框架依赖，MySQL 适配层使用 Vert.x 和 Jackson。复式记账、预占和结算使用无损整数，1 美元等于 1,000,000,000 `USD_NANO`。计量支持输入、输出、缓存命中、缓存写入和推理 Token 五个维度。
- **FinOps。** 项目归集成本并执行预算约束，账单支持 CSV 流式导出，告警 Webhook 凭据加密保存，定时对账核对网关用量与账本分录。
- **密钥治理。** 网关 Key 支持来源 CIDR、路由白名单和轮换宽限期内的双活。Redis Lua 管理独立的 HTTP 并发槽及其租约。
- **可观测性。** 网关透传 W3C `traceparent`，实现审计关联，并提供无需指标 SDK、带认证的 OpenMetrics `/metrics`。

## 单机快速启动

安装 Java 21、Maven 3.9+、用于前端构建的 Node.js 20.19+ 或 22.12+、MySQL 8 服务端及命令行客户端、Redis 7+、OpenSSL 和 Apache `htpasswd`。运行 TypeScript 单测时使用 Node.js 22.18+ 或 24。在回环地址启动 MySQL 和 Redis。

1. 用本机 MySQL 管理员创建数据库和应用账号，将自选密码同步写入 `.env`。

   ```sql
   CREATE DATABASE ledger_gate CHARACTER SET utf8mb4;
   CREATE USER 'ledger_gate'@'127.0.0.1' IDENTIFIED BY 'replace-with-local-database-password';
   GRANT ALL PRIVILEGES ON ledger_gate.* TO 'ledger_gate'@'127.0.0.1';
   ```

2. 在仓库根目录创建仅当前用户可读取的配置，根据本机环境修改数据库密码和 Redis URI。根据 `htpasswd` 提示输入初始 `admin` 登录密码。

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

   在 `.env` 中对包含 shell 特殊字符的值加引号。迁移脚本顺序执行 `V001` 至 `V010` 并记录各自的 SHA-256。初始管理员密码哈希仅用于 `V002`。

3. 在同一终端构建并启动后端。网关进程从已导出的环境变量读取 `GW_MASTER_KEY`。

   ```bash
   mvn -B -f backend/pom.xml -pl core-app -am -DskipTests package
   java -jar backend/core-app/target/core-app-*-all.jar
   ```

4. 在第二个终端启动前端。

   ```bash
   npm --prefix frontend ci
   npm --prefix frontend run dev
   ```

   打开 `http://localhost:5173`，使用 `admin` 登录并填写页面验证码。在管理台设置上游、路由及 Key。模型请求发往 `http://127.0.0.1:8080`，Vite 默认也将管理 API 转发到该端口。部署构建后的前端时，可选用 `deploy/nginx.conf`，其上游默认使用同一地址。

## 模块目录

| 目录 | 职责 |
| --- | --- |
| `backend/core-{api,runtime,security,persistence,http,app}` | 管理接口、扩展运行时、鉴权、Reactive 持久层、HTTP 与应用入口 |
| `backend/ledger-core`、`backend/ledger-extension` | 复式账本领域及 MySQL 适配层、管理后台集成 |
| `backend/ai-gateway`、`backend/core-itests` | AI 网关运行时、契约测试、单测与集成测试 |
| `frontend/` | Vue 3 管理台、生成的 API 类型与 TypeScript 单测 |
| `contracts/`、`db/migrations/` | OpenAPI 3.1 契约和版本化 SQL |
| `scripts/`、`deploy/`、`docs/` | 迁移与冒烟脚本、部署示例与扩展指南 |

## 核心环境变量

| 变量 | 单机示例或行为 |
| --- | --- |
| `APP_ENV_FILE` | 默认 `.env`。进程环境变量优先。 |
| `MYSQL_HOST`、`MYSQL_PORT`、`MYSQL_DATABASE`、`MYSQL_USER`、`MYSQL_PASSWORD` | 示例连接 `127.0.0.1:3306` 的 `ledger_gate` 库。使用仅有目标库权限的账号。 |
| `MYSQL_POOL_SIZE`、`MYSQL_SSL_MODE` | 默认 `12` 和 `PREFERRED`。 |
| `REDIS_URL`、`REDIS_KEY_PREFIX` | 示例为 `redis://127.0.0.1:6379` 和 `ledger-gate:`。Redis 密码含 URI 保留字符时需编码。 |
| `HTTP_HOST`、`HTTP_PORT`、`VITE_BACKEND_URL` | 本机示例绑定 `127.0.0.1:8080`。变更后端地址后同步更新 Vite 代理。 |
| `APP_JWT_SECRET`、`BOOTSTRAP_ADMIN_PASSWORD_HASH` | 独立生成的至少 32 字节 JWT 密钥及初始化管理员用的 BCrypt 哈希。 |
| `APP_LEDGER_EXTENSION_ENABLED`、`APP_AI_GATEWAY_EXTENSION_ENABLED` | 单机范例同时启用，网关依赖账本扩展。 |
| `GW_MASTER_KEY` | 将独立生成的 32 字节随机值按 Base64 编码，通过进程环境注入。 |
| `APP_AI_GATEWAY_EXTENSION_TRUSTED_PROXIES` | v1.5.0 新增，逗号分隔的可信代理 CIDR，留空时使用直连对端。 |
| `APP_AI_GATEWAY_EXTENSION_CONCURRENCY_LEASE_MS` | v1.5.0 新增，默认 `600000` 毫秒，范围 1000–3600000 毫秒。 |
| `APP_AI_GATEWAY_EXTENSION_METRICS_TOKEN` | v1.5.0 新增，留空禁用 `/metrics`，抓取需配置随机 Bearer Token。 |
| `APP_AI_GATEWAY_EXTENSION_ALERT_EVAL_INTERVAL_MS`、`APP_AI_GATEWAY_EXTENSION_RECONCILE_INTERVAL_MS` | 分别默认 `60000` 和 `3600000` 毫秒，填零关闭对应调度。 |

## 安全与开发

持久层使用参数化 SQL 和版本化迁移，无 ORM、无 Flyway。网关审计与计费保存度量及路由元数据，提示词和响应原文不入库。上游凭据及 Webhook 凭据加密存储，网关签发的 Key 以校验值保存。可选的本地媒体缓存按独立 TTL 保存生成的媒体文件。

版本记录、测试命令、私下披露流程和许可见相关文档。[变更日志](CHANGELOG.md) · [贡献指南](CONTRIBUTING.md) · [安全策略](SECURITY.md) · [Apache-2.0](LICENSE)
