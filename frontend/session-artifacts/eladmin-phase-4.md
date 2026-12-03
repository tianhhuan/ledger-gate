# Eladmin Phase 4 页面实现与验收报告

## 页面实现清单

| 入口 | 视图 | 实现 |
| --- | --- | --- |
| `dashboard/summary` | `src/views/dashboard/Summary.vue` | 四张实时 KPI 卡、七日审计图、服务就绪状态、在线会话数、近期审计和授权模块快捷入口。支持深浅与主色重绘。无系统审计权限时使用个人审计数据。 |
| `users/list` | `src/views/users/List.vue` | 可搜索部门树、关键字与状态及日期筛选、分页、部门和角色选择、账号启停、密码重置、单项与批量删除。当前账号和超级管理员受保护。 |
| `depts/list` | `src/views/depts/List.vue` | 树表、展开与折叠、新增同级及下级、编辑、启停和关联冲突提示。 |
| `roles/list` | `src/views/roles/List.vue` | 分页与级别设置、四类数据范围、CUSTOM 部门树、独立菜单和按钮授权抽屉、父子联动与全选。 |
| `menus/list` | `src/views/menus/List.vue` | DIR、PAGE、BUTTON 树表与动态校验、注册组件选择、Lucide 图标、路由、可见性、缓存和删除。 |
| `dicts/list` | `src/views/dicts/List.vue`、`Items.vue` | 字典和明细两级增查改删、响应式主从布局、颜色预览、按编码刷新字典缓存。 |
| `audit/logs` | `src/views/audit/Logs.vue`、`AuditTable.vue` | 分页检索模块、动作、状态、操作人、关键字和日期。详情抽屉展示请求 ID、IP、UA、耗时及高亮 JSON。 |
| `monitor/sessions` | `src/views/monitor/Sessions.vue` | 在线会话检索、登录与活跃时间、当前会话保护、确认强制退出和列表刷新。 |
| `monitor/events` | `src/views/monitor/Events.vue` | 历史筛选与分页、过期时间为 30 秒的一次性 SSE 票据、命名事件、最多 100 条实时记录、暂停和离开时关闭。 |
| `configs/list` | `src/views/configs/List.vue` | 分组导航与卡片、桌面内联表单、移动端抽屉、四类值校验、保存后刷新公开配置。 |
| 顶栏头像菜单 | `src/views/profile/Index.vue` | 资料修改、头像预览和上传、顶栏同步、改密和注销、个人审计分页。 |

业务 API 均通过 Phase 3 HTTP 层调用。新增九个领域模块以生成的 OpenAPI operation 类型约束请求参数和响应体。页面复用共享表格、筛选、抽屉、确认对话框、Zod、VeeValidate 和主题变量。

## 35 项种子权限码绑定核对

| 权限码 | 前端绑定 |
| --- | --- |
| `sys:audit:read` | 审计页面列表与详情入口、工作台系统审计读取 |
| `sys:config:read` | 配置分组导航、列表与数据加载 |
| `sys:config:update` | 配置项编辑及表单提交 |
| `sys:dashboard:read` | 工作台汇总数据、KPI 和在线会话指标 |
| `sys:dept:create` | 新增根部门、同级、下级及新增表单 |
| `sys:dept:delete` | 删除部门 |
| `sys:dept:read` | 部门树表、用户部门树和角色 CUSTOM 部门树 |
| `sys:dept:update` | 编辑部门、启停及编辑表单 |
| `sys:dict-item:create` | 新增字典明细及新增表单 |
| `sys:dict-item:delete` | 删除字典明细 |
| `sys:dict-item:read` | 当前字典明细分页与检索 |
| `sys:dict-item:update` | 编辑字典明细及编辑表单 |
| `sys:dict:create` | 新增字典及新增表单 |
| `sys:dict:delete` | 删除字典 |
| `sys:dict:read` | 字典定义列表与检索 |
| `sys:dict:update` | 编辑字典及编辑表单 |
| `sys:event:read` | 监控历史列表、筛选与刷新 |
| `sys:event:stream` | 实时流开关、票据申请与实时列表 |
| `sys:menu:create` | 新增菜单根节点、下级节点及新增表单 |
| `sys:menu:delete` | 删除菜单节点 |
| `sys:menu:read` | 菜单树表及角色授权树 |
| `sys:menu:update` | 编辑菜单节点及编辑表单 |
| `sys:role:assign-menus` | 分配菜单、按钮权限及提交 |
| `sys:role:create` | 新增角色及新增表单 |
| `sys:role:delete` | 删除角色 |
| `sys:role:read` | 角色列表与用户表单可分配角色 |
| `sys:role:update` | 编辑角色及编辑表单 |
| `sys:session:read` | 在线会话列表、检索与刷新 |
| `sys:session:revoke` | 强制退出会话 |
| `sys:user:create` | 新增用户及新增表单 |
| `sys:user:delete` | 用户单删、批删与行选择 |
| `sys:user:read` | 用户列表与筛选 |
| `sys:user:reset-password` | 重置密码、密码表单与确认 |
| `sys:user:status` | 用户行内启停 |
| `sys:user:update` | 编辑用户及编辑表单 |

## 契约与边界

- 用户创建日期和审计动作走前端补充筛选。先用后端支持的参数缩小范围，再对候选记录筛选并分页。
- 系统配置契约公开查询、管理查询和更新操作。JSON 类型使用隔离库临时记录验证。用户、部门、角色、菜单与字典的增删改走对应契约接口。
- 用户软删除会保留部门外键。删除关联部门时可看到 409 冲突提示。可移动的有效用户可先解除部门关联，再执行删除。
- 角色权限树使用菜单读取权限，自定义部门树使用部门读取权限。这两个选项请求遵循各自的 OpenAPI 权限约束。

## 构建与静态验证

| 检查 | 结果 |
| --- | --- |
| `npm run gen:api` | 通过。`schema.d.ts` 重新生成后与 Phase 3 的文件哈希一致，契约覆盖 66 项操作。 |
| `npm run type-check` | 通过，0 错误。 |
| `npm run build` | 通过，0 错误。Rollup 提示两条 Zod 注解位置警告和工作台 ECharts 分块约 508 kB 的体积警告。 |
| 动态路由及权限扫描 | 10/10 个注册键与 V002 匹配，35/35 个权限码与契约及前端匹配，0 个占位视图。 |

## Chromium 端到端验证

使用 Vite 生产构建、Phase 2 Fat JAR 和 Chromium。MySQL 使用独立临时数据库与专用账号，显式执行 V001、V002 并登记校验和。Redis 使用独立键前缀。仅在隔离库中关闭验证码、开启事件页 KeepAlive，并插入 JSON 配置测试记录。并发刷新回归将隔离库的访问令牌有效期改为 5 秒。

| 场景 | 实测结果 |
| --- | --- |
| 登录与工作台 | 真实登录返回 201，汇总指标、七日图表和就绪探针正常。明暗切换和主色切换重绘图表。 |
| 认证单飞刷新 | 真实访问令牌到期后，工作台两项并发请求各返回一次 401。只发出一次刷新请求并返回 201，两项请求重放返回 200。访问令牌与刷新令牌均轮换。 |
| 用户 | 新增、编辑、部门树与角色选择、日期筛选、本人状态保护、启停、重置密码、批量删除通过。并发删除所选部门后，真实 400 响应的 `deptId` 错误回填至对应字段。 |
| 部门与角色 | 部门下级新增、编辑、启停与删除通过。验证关联冲突的 409 提示，解除关联后删除成功。角色增查改删、CUSTOM 部门选择、菜单树联动、全选与授权写入通过。 |
| 菜单 | PAGE 和 BUTTON 的新增、编辑与删除通过。注册组件选择和 Lucide 图标选择通过。 |
| 字典 | 字典及明细的增查改删、主从联动、颜色预览通过。 |
| 配置 | STRING、NUMBER、BOOL、JSON 更新通过。无效 JSON 的前端校验、长整数原文保留、移动端抽屉及站点标题即时更新通过。 |
| 个人中心 | 资料更新、头像上传与静态资源加载、顶栏同步和个人审计通过。发现密码确认不一致时给出字段提示。改密成功后清理会话，并使用新密码重新登录。 |
| 审计日志 | 检索到新产生的用户写操作。模块、动作、操作人、日期筛选与详情抽屉通过。 |
| 在线会话 | 当前会话保护通过。第二个真实登录会话可强制退出，成功后从列表移除。 |
| 实时事件 | 一次性票据成功连接，收到配置变更的真实命名帧。额外注入测试事件验证实时列表封顶 100 条。验证暂停、重新开启和 KeepAlive 路由离开时关闭。独立重复六轮连接，六个 EventSource 均显式关闭，Chromium 执行 GC 后均被回收。 |
| 非管理员 | 使用 V002 的运营角色登录字典深链接，刷新后恢复动态路由。字典定义新增和编辑动作隐藏，字典明细维护动作保留。工作台显示个人审计趋势，个人中心可进入。 |
| 错误与清理 | 全程 0 个未捕获异常、0 个 HTTP 404/5xx。验证用 400、401、409 符合预期。临时数据库和账号已删除，Redis 前缀清理后复查无剩余键，测试头像已清理。 |
