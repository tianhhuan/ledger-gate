# 为 LedgerGate 新增一个全栈业务模块

LedgerGate 通过 Java SPI 装配模块。单机和部署示例默认启用 `ledger-extension`，`ai-gateway` 是按需启用的官方计量参考扩展。下面用默认关闭的只读便签演示如何注册 API、权限和工作台页面。

## 第 1 步 · 追加 SQL 迁移

按当前已提交的迁移版本选择下一个根迁移编号（如 `db/migrations/V014__demo_note_menu.sql`），或使用 `V012` 引入的模块化迁移目录 `db/migrations/modules/<module>/V001__init.sql` 并通过 `DB_MIGRATION_MODULES=<module>` 启用。示例读取固定内容，迁移创建页面入口和读权限。业务数据需要持久化时，在同版本追加相应 DDL 和索引。为目录、页面及按钮填写与扩展描述一致的 `module_key`，以便按启用模组过滤导航和权限。

```sql
INSERT INTO sys_menu (type, title, route_name, path, icon, module_key)
VALUES ('DIR', '业务示例', 'Demo', '/demo', 'book', 'demo-note')
ON DUPLICATE KEY UPDATE id = sys_menu.id;

INSERT INTO sys_menu (parent_id, type, title, route_name, path, component_key, module_key)
SELECT parent_menu.id, 'PAGE', '示例便签', 'DemoNote', '/demo/note', 'demo/note', 'demo-note'
FROM sys_menu AS parent_menu WHERE parent_menu.route_name = 'Demo'
ON DUPLICATE KEY UPDATE id = sys_menu.id;

INSERT INTO sys_menu (parent_id, type, title, permission, visible, module_key)
SELECT parent_menu.id, 'BUTTON', '读取示例便签', 'sys:demo-note:read', FALSE, 'demo-note'
FROM sys_menu AS parent_menu WHERE parent_menu.route_name = 'DemoNote'
ON DUPLICATE KEY UPDATE id = sys_menu.id;
```

配置 `MYSQL_HOST`、`MYSQL_PORT`、`MYSQL_DATABASE`、`MYSQL_USER` 和 `MYSQL_PASSWORD`，在仓库根目录执行 `scripts/db-migrate.sh`。超级管理员可直接访问。普通用户需要其角色勾选目录、页面及读取权限，再重新加载会话导航。

## 第 2 步 · 更新 OpenAPI

在 `contracts/openapi.yaml` 的 `paths` 中使用 `/api/v1/extensions/<module>` 前缀。定义稳定的 `operationId`、请求与响应结构、Bearer 鉴权和 `x-permission`。可参考现有的 `GET /api/v1/extensions/demo-note`。扩展默认关闭时，接口应返回 404。

扩展的 OpenAPI 路径用于接口文档和类型生成，SPI 注册实际路由。新增带请求体的接口时，在扩展自己的处理链中读取并限制请求体大小，执行结构和字段验证，按平台的错误结构返回失败。写入成功后发布审计。

## 第 3 步 · 实现并注册 AdminExtension

以 `backend/core-app/src/main/java/io/adminplatform/extension/demo/DemoNoteExtension.java` 为起点。

1. 用 `descriptor()` 声明模组键、名称、版本、描述及依赖。示例模组键为 `demo-note`，依赖 `core`。启用模组的依赖未启用时，`ModuleRegistry` 会拒绝启动。实现 `permissions()` 并返回业务权限码，如 `sys:demo-note:read`。在 `routes()` 的每条路由上声明所需的权限。
2. 从处理器上下文读取已验证的 `identity` 与 `requestId`。涉及业务数据时，使用 Vert.x MySQL 客户端的参数化查询，并在查询中应用实际的部门或所有者范围。
3. 需要审计时，通过 `new Events(ctx.vertx()).audit(entry)` 记录操作者、模块、动作、请求 ID、结果和耗时。事件类型的每一段只用小写字母和数字。通过 `listeners()` 监听所需事件，避免在事件循环执行阻塞操作。
4. 把 provider 的全限定类名追加到 `META-INF/services/io.adminplatform.api.AdminExtension`。需要按环境启用时，重写 `enableFlag()`，返回 `APP_<模块>_EXTENSION_ENABLED` 格式的变量名。重新构建并启动应用，设置相应变量为 `true`。示例使用 `APP_DEMO_EXTENSION_ENABLED=true`。

启动后用管理员访问示例 API，应收到 `title` 和 `content`。匿名访问应返回 401，未获授权的普通账号应返回 403。可在审计中心按请求 ID 查找记录。

## 第 4 步 · 生成类型并注册页面

先在 `frontend/` 执行 `npm run gen:api`。将下面的页面保存到 `src/views/demo/Note.vue`。

```vue
<script setup lang="ts">
import { http } from '@/api/http'
import type { Result } from '@/api/types'
import LoadError from '@/components/shared/LoadError.vue'
import PageHeader from '@/components/shared/PageHeader.vue'
import { useAdminData } from '@/composables/useAdminData'
import { usePermission } from '@/composables/usePermission'

defineProps<{ title: string }>()
const { can } = usePermission()
const { data, pending, error, refresh } = useAdminData(null, signal =>
  http<Result<'readDemoNote'>>({ url: '/api/v1/extensions/demo-note', signal }),
  () => can('sys:demo-note:read'),
)
</script>

<template>
  <section class="space-y-4" :aria-busy="pending">
    <PageHeader :title="title" />
    <p v-if="!can('sys:demo-note:read')">无权读取示例便签</p>
    <p v-else-if="pending">加载中…</p>
    <LoadError v-else-if="error" :message="error" :retry="refresh" />
    <article v-else-if="data">
      <h2 class="font-semibold">{{ data.title }}</h2>
      <p>{{ data.content }}</p>
    </article>
  </section>
</template>
```

再将组件注册到前端路由。

```ts
// src/router/viewRegistry.ts
'demo/note': () => import('@/views/demo/Note.vue').then(module => module.default),
```

注册键与 `sys_menu.component_key` 完全一致。登录后从「业务示例」打开「示例便签」，分别用有权限和无权限的角色验证页面可见性与 API 鉴权，再运行 `npm run type-check` 和 `npm run build`。
