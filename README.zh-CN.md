# LedgerGate

[English](README.md)

LedgerGate 是面向 JVM 的轻量级纯响应式可编程复式账本内核与模块化计量网关，基于 Java 25 和 Vert.x 5。

- **可独立嵌入的账本内核。** `ledger-core` 的领域逻辑零框架依赖，可脱离 LedgerGate 应用独立嵌入。MySQL 适配层使用 Vert.x 和 Jackson。复式记账、预占和结算使用精确整数。
- **零 ORM 的纯响应式技术栈。** 使用 Vert.x 处理 HTTP 和异步 MySQL、Redis 访问，结合参数化 SQL 和版本化迁移。
- **开箱即用的金融工作台。** Apple 风格的极简 Vue 3 工作台覆盖账户、对账单、凭证、预占与对账，提供 RBAC 及四级 `DataScope`（`ALL`、`DEPT`、`CUSTOM`、`SELF`）。
- **记账模板与期间封账。** 账本中心支持声明式记账模板试算及过账、日结与月结封账、实时或快照试算平衡导出。预占页支持手工释放过期预占。
- **官方旗舰 AI 网关参考扩展。** 默认关闭的 `ai-gateway` 展示模型用量如何在生产中以九位小数精度计量和结算。1 `USD_NANO` 等于十亿分之一美元，也就是 0.000000001 美元。网关支持 OpenAI、Anthropic 和 Gemini 部分操作的跨协议路由，并提供预算约束、对账、密钥治理和带认证的 OpenMetrics。

## 单机快速启动

安装 Java 25、Maven 3.9+、用于前端构建的 Node.js 20.19+ 或 22.12+、MySQL 8 服务端及命令行客户端、Redis 7+、OpenSSL 和 Apache `htpasswd`。运行 TypeScript 单测时使用 Node.js 22.18+ 或 24。在回环地址启动 MySQL 和 Redis。

1. 用本机 MySQL 管理员创建数据库和应用账号。执行 SQL 前，将 `CHANGE_ME_MYSQL_PASSWORD` 替换为自选密码，并在 `.env` 中使用相同密码。

   ```sql
   CREATE DATABASE ledger_gate CHARACTER SET utf8mb4;
   CREATE USER 'ledger_gate'@'127.0.0.1' IDENTIFIED BY 'CHANGE_ME_MYSQL_PASSWORD';
   GRANT ALL PRIVILEGES ON ledger_gate.* TO 'ledger_gate'@'127.0.0.1';
   ```

2. 在仓库根目录创建仅当前用户可读取的配置，根据本机环境修改数据库密码和 Redis URI。根据 `htpasswd` 提示输入初始 `admin` 登录密码。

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

   在 `.env` 中对包含 shell 特殊字符的值加引号。迁移脚本顺序执行 `V001` 至 `V013` 并记录各自的 SHA-256。初始管理员密码哈希仅用于 `V002`。对于已运行 `V001`–`V011` 的老库，直接执行 `scripts/db-migrate.sh` 即可平滑升级：`db-migrate.sh` 会兼容旧版 `schema_migrations` 表结构，`V012` 自动为既有记录补齐 `module = 'legacy'` 并放宽 `sys_menu` 权限命名空间约束，`V013` 创建 `sys_outbox_event` 事务发件箱表，不会重放历史版本。之后可通过 `DB_MIGRATION_MODULES` 按需启用 `db/migrations/modules/<module>/` 下的模块化迁移。

3. 在同一终端构建并启动后端。

   ```bash
   mvn -B -f backend/pom.xml -pl core-app -am -DskipTests package
   java -jar backend/core-app/target/core-app-*-all.jar
   ```

4. 在第二个终端启动前端。

   ```bash
   npm --prefix frontend ci
   npm --prefix frontend run dev
   ```

   打开 `http://localhost:5173`，使用 `admin` 登录并填写页面验证码。从侧栏进入账本工作台。Vite 默认将管理 API 转发到 `http://127.0.0.1:8080`。部署构建后的前端时，可选用 `deploy/nginx.conf`，其上游默认使用同一地址。

## 按需启用 AI 网关

[同步调用流水、流式中断、脱敏入口日志与 OpenTelemetry 配置](docs/gateway-diagnostics.md)

根目录与部署示例默认启用 `ledger-extension`，关闭 `ai-gateway` 和 demo 扩展。使用单机快速启动时，在 `.env` 中设置 `APP_AI_GATEWAY_EXTENSION_ENABLED=true`，保持 `APP_LEDGER_EXTENSION_ENABLED=true`，并为 `GW_MASTER_KEY` 独立生成密钥（`openssl rand -base64 32`）。按第 2 步重新加载并导出 `.env` 后重启后端。使用 Compose 时，在部署环境文件中设置相同变量并重建后端服务。启用后在网关控制台配置上游、路由及 Key，单机模式的模型请求发往 `http://127.0.0.1:8080`。

## v1.6.0 路线预告

计划提供声明式记账模板、完善过期 `Hold` 的自动释放、会计期间封账及动态模组能力探测。

## 模块目录

| 目录 | 职责 |
| --- | --- |
| `backend/core-{api,runtime,security,persistence,http,app}` | 管理接口、扩展运行时、鉴权、Reactive 持久层、HTTP 与应用入口 |
| `backend/core-infra` | 共享基础设施组件（AES-GCM 加解密、Redis 分布式锁与并发限流、本地文件存储、W3C TraceContext、业务 ID 生成） |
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
| `APP_LEDGER_EXTENSION_ENABLED`、`APP_AI_GATEWAY_EXTENSION_ENABLED` | 两个示例均启用账本并关闭网关。网关依赖账本扩展。 |
| `APP_DEMO_EXTENSION_ENABLED` | 两个示例均关闭。 |
| `GW_MASTER_KEY` | 启用网关时必填。将独立生成的 32 字节随机值按 Base64 编码，通过进程环境注入。 |
| `APP_AI_GATEWAY_EXTENSION_TRUSTED_PROXIES` | v1.5.0 新增，逗号分隔的可信代理 CIDR，留空时使用直连对端。 |
| `APP_AI_GATEWAY_EXTENSION_CONCURRENCY_LEASE_MS` | v1.5.0 新增，默认 `600000` 毫秒，范围 1000–3600000 毫秒。 |
| `APP_AI_GATEWAY_EXTENSION_METRICS_TOKEN` | v1.5.0 新增，留空禁用 `/metrics`，抓取需配置随机 Bearer Token。 |
| `APP_AI_GATEWAY_EXTENSION_ALERT_EVAL_INTERVAL_MS`、`APP_AI_GATEWAY_EXTENSION_RECONCILE_INTERVAL_MS` | 分别默认 `60000` 和 `3600000` 毫秒，填零关闭对应调度。 |
| `DB_MIGRATION_MODULES` | 可选的逗号分隔迁移模块列表，对应 `db/migrations/modules/<module>/`（需先应用 `V012`，`legacy` 为保留名），默认留空。 |
| `OUTBOX_POLL_INTERVAL_MS`、`OUTBOX_BATCH_SIZE`、`OUTBOX_LEASE_MS` | 事务发件箱轮询参数，分别默认 `1000` 毫秒、`20` 条和 `30000` 毫秒（仅当注册了至少一个 `OutboxHandler` 时启用轮询）。 |

单机与 Compose 示例均使用 `ledger_gate` 作为库名和数据库用户名。已有 Compose 数据库应在部署环境中继续使用原有的 `MYSQL_DATABASE` 和 `MYSQL_USER`。若要更新种子数据写入的站点名，在管理台的系统配置中将 `site.name` 设为 `LedgerGate`。

## 安全与开发

持久层使用参数化 SQL 和版本化迁移，无 ORM、无 Flyway。网关审计与计费保存度量及路由元数据，提示词和响应原文不入库。上游凭据及 Webhook 凭据加密存储，网关签发的 Key 以校验值保存。可选的本地媒体缓存按独立 TTL 保存生成的媒体文件。

版本记录、测试命令、私下披露流程和许可见相关文档。[变更日志](CHANGELOG.md) · [贡献指南](CONTRIBUTING.md) · [安全策略](SECURITY.md) · [Apache-2.0](LICENSE)
