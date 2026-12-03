# Eladmin Phase 3 前端底座与验收报告

## 工程入口

在 `frontend` 执行 `npm ci`、`npm run gen:api` 和 `npm run dev`。开发代理默认指向 `http://127.0.0.1:8080`，通过 `VITE_BACKEND_URL` 覆盖。生产部署需要将 SPA 路径回退至 `index.html`，并将 `/api`、`/health`、`/avatars` 交给后端。监控 SSE 的生产反向代理需要关闭响应缓冲。

`src/api/schema.d.ts` 由 OpenAPI 生成，覆盖 66 项操作。`src/styles/tokens.css` 提供浅色、深色以及 Apple 蓝、紫色、青色、玫红主题。主色和焦点环共用同一语义变量。设置持久化在 `eladmin.settings`。

## 组件清单

| 组件 | 接入方式 |
| --- | --- |
| DataTable | `data`、TanStack `columns`、`getRowId`、`getSubRows`。可双向绑定 `sorting`、`rowSelection`、`expanded`、`columnVisibility`。`manualSorting` 将排序交给服务端，`loading` 显示骨架。提供 `toolbar`、`empty`、`footer` 插槽。 |
| FilterBar | 默认插槽放置单行筛选，`more` 放置折叠项。`apply`、`reset` 由父组件处理。 |
| FormDrawer | `v-model:open`、`title`、`onSubmit`。提交成功关抽屉，失败保留表单并发出 `error`。默认操作栏固定在底部，可用 `actions` 插槽覆盖。 |
| TreeSelect | `v-model` 为 `string` 或 `null`，`options` 接收带 `value`、`label`、可选 `children` 与 `disabled` 的树节点。支持键盘展开、导航和清除。 |
| DateRangePicker | `v-model` 为 `{ from?: string, to?: string }`，使用 `YYYY-MM-DD`，可指定 `min`、`max`。 |
| NumberInput | 数值 `v-model`，支持 `min`、`max`、`step`，使用 Reka NumberField。 |
| StatusBadge | `label`、`colorTag`。映射 `success`、`warning`、`danger`、`info`，缺失或未知值显示中性样式。 |
| ConfirmDialog | 在 `App.vue` 全局挂载。由 `confirm.ts` 导入 `confirm(titleOrOptions)`，返回 `Promise<boolean>`。并发确认按顺序展示。 |
| CommandPalette | `v-model:open`，`items` 配置 `id`、`label`、`group`、可选 `keywords`、`run`。支持菜单、快捷操作、方向键与回车。 |
| Permission | `require` 支持单个权限码或数组。`mode` 默认为 `all`，可选 `any`，可提供 `fallback`。`v-permission` 与 `v-permission.any` 提供对应显隐控制。 |

UI 基元包括 Button、Badge、Input、Textarea、Checkbox、Switch、Card、Table、Dialog、Popover、Select、Tabs、SegmentedControl 和 Sonner。壳层提供桌面折叠侧栏、移动端侧栏抽屉、面包屑、主题设置、个人菜单及默认关闭的 TagsView。开启页面标签后，仅缓存菜单声明 `keepAlive` 的页面实例。

## Composable 接口

| Composable | 接口与约定 |
| --- | --- |
| useTableQuery | `useTableQuery(codecs, defaultPageSize = 20)` 返回 `page`、`pageSize`、`sort`、`filters`、`params`、`refreshKey`。使用 `setPage`、`setPageSize`、`setSort`、`setFilters`、`resetFilters` 更新 URL。`refresh()` 递增 `refreshKey`。筛选项通过 `FilterCodec` 编解码，基础字符串筛选可复用 `stringFilter`。 |
| useMutation | `useMutation(execute, { successMessage, errorMessage })` 返回 `mutate(input)`、`pending`、`error`、`fieldErrors`。仍可在调用方捕获异常并将字段错误交给表单。提示选项设为 `false` 可静音。 |
| usePermission | `can(requirement, mode = 'all')`。使用契约 `profile.isSuperAdmin` 及 `permissions` 精确匹配。 |
| useDict | `useDict(code)` 接受字符串、Ref 或 getter。返回 `items`、`pending`、`error`、`load()`、`label(value)`、`colorTag(value)`。按会话和字典 code 缓存并合并并发读取。 |

HTTP 层返回响应体并在 `ApiError` 中提供 `status`、`errorCode`、`requestId` 与 `fieldErrors`。401 刷新成功后携带新令牌重放。刷新失败清理会话、字典缓存和动态路由并返回登录页。

## viewRegistry 核对表

| V002 component_key | 路由 | Phase 3 视图 |
| --- | --- | --- |
| dashboard/summary | /dashboard/summary | 仪表盘，读取实际指标并渲染 ECharts |
| users/list | /users/list | 用户列表占位 |
| depts/list | /depts/list | 部门管理占位 |
| roles/list | /roles/list | 角色管理占位 |
| menus/list | /menus/list | 菜单管理占位 |
| dicts/list | /dicts/list | 字典管理占位 |
| audit/logs | /audit/logs | 审计日志占位 |
| monitor/sessions | /monitor/sessions | 在线会话占位 |
| monitor/events | /monitor/events | 实时事件占位 |
| configs/list | /configs/list | 配置管理占位 |

## 构建与静态检查

| 项目 | 结果 |
| --- | --- |
| `npm run gen:api` | 通过，生成 66 项操作的声明。 |
| `npm run type-check` | 通过，TypeScript 严格模式下 0 错误。 |
| `npm run build` | 通过，生成 `dist/`。Rollup 报告了 Zod 包内两条纯函数注释的位置警告。 |
| 契约及旧实现检查 | 10/10 页面键匹配。V002 的 35 项权限码与 OpenAPI 的权限声明一致。旧 UI 样式、旧状态管理、旧 CRUD 与 mixin 引用、旧业务目录引用均为零。 |

## 联调验收

使用 Phase 2 Fat JAR、Chromium 和内网测试 MySQL、Redis。手工执行 V001、V002 并登记迁移记录。仅在隔离库将访问令牌有效期设为 8 秒，并启用仪表盘的 `keepAlive` 用于测试。测试后删除临时数据库、临时账号及测试 Redis 前缀下剩余键。

| 场景 | 结果 |
| --- | --- |
| 公开配置、验证码及登录 | 配置请求成功，登录页加载真实验证码，使用种子管理员完成登录，返回 201。 |
| 动态菜单与命令面板 | 10 个页面均可访问，深链接刷新仍可恢复菜单。Ctrl+K 与 Meta+K 均打开搜索，验证搜索跳转及执行主题快捷操作。 |
| 自动刷新 | 三个并发请求获 401，仅发出一次 `POST /api/v1/auth/refresh`。访问和刷新令牌均轮换，三次重放全部返回 200。刷新请求超时时也验证了清理会话并返回登录。 |
| SSE | 使用真实一次性票据，代理返回 `text/event-stream` 和 `X-Accel-Buffering: no`，连接关闭前收到首帧。 |
| 主题、导航与标签 | 明暗和主色切换生效，主色与焦点环同步。刷新保持已保存设置。验证桌面折叠、移动端抽屉、默认关闭的 TagsView 及开启后的实例保留与移除。 |
| FormData 与登出 | 头像上传返回 201，代理读取头像返回 200。登出返回 201，清除本地会话并跳回登录。 |
| 共享组件冒烟 | 验证表格树展开、多选、排序、列显隐与骨架，权限组件和指令，树选择，抽屉提交，确认队列及筛选参数与 URL 同步。 |
