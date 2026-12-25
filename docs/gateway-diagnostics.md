# 同步网关请求诊断

适用于内置直通与跨协议同步推理（含 SSE）。异步媒体提交与轮询仍查媒体任务。先按既有迁移流程应用 `V017__gateway_failure_location.sql`，再重启后端、更新前端及 Nginx。该迁移在 `gw_usage_log` 增加可空字段及过期索引；大表先评估 DDL 耗时。回滚应用时可保留新增字段。旧记录无法还原历史尝试。

## 从一次故障开始

1. 在「同步调用流水」按 Request ID 或 Trace ID 精确查询。默认查询最近 24 小时；勾选「仅失败（含断流）」会排除重试后成功的请求。若要调查慢请求，请取消勾选。
2. 看状态旁的失败位置，再展开该行。`gw:usage-log:read` 沿用现有数据范围；只有全部数据范围的管理账号会收到 `diagnostics`。实时监控只显示最终结果。没有有效虚拟密钥、归属用户及部门的请求不会进入消费流水，可查入口日志。
3. 每个尝试按执行顺序记录渠道、目标、密钥编号、处理动作、实际收到的上游 HTTP 状态、失败阶段和异常类名。没有收到响应头时省略上游状态。网关对外返回的 502 并不能证明上游返回了 502。连接或读超时也无法单独判断网络和供应商谁负责。
4. 「首次尝试前」包含鉴权、读入请求、限额检查和调度；鉴权和额度检查是其中的分项。获取连接包含等待连接池和可能的新建连接；复用连接时不虚构 DNS/TCP/TLS 数据。发送至响应头包括请求发送；响应头至首数据统计首个非空正文块；接收与转发包括解析、转码及下游写入。未完成阶段可能仅记录已耗时间。耗时用单调时钟，以毫秒取整。首数据不一定包含可见 Token。
5. `STREAM_INCOMPLETE` 表示缺少协议结束信号、数据截断或无法验证帧；`STREAM_ERROR` 表示错误事件。OpenAI Chat 要求 `[DONE]`，Responses 要求 `response.completed`，Anthropic 要求 `message_stop`，Gemini 识别 `finishReason`，JSON 数组还需闭合。非标准供应商需要逐个确认。HTTP 200 也可能失败；指标 `eladmin_gw_inference_outcomes_total{result="success"}` 除以同一时间窗的全部结果衡量推理成功率。`eladmin_gw_requests_total` 仍然统计 HTTP 状态。逻辑结果不改变既有计费判断。

一个请求沿用一条异步消费事件；尝试数组与流水同写，不单独扣费。进程崩溃或消费队列溢出可能导致未落库的记录丢失。默认每分钟最多清理 5000 条超过 14 天的详细诊断，保留流水和最终失败阶段。JVM 参数 `-Dgw.diagnostics.retentionDays=30` 可调整，`0` 禁用清理。应监控队列、数据库增长和清理吞吐量。

## 入口与追踪

`/v1/` 和 `/v1beta/` 在 Nginx 使用 `gw_safe` JSON 访问日志。路由只输出固定标签。`edgeId` 是 Nginx 本地 ID，`requestId`、`traceId` 来自后端响应头；后端不可达时可能缺失。`backendStatus` 是网关状态，供应商状态查管理端。请求 ID 可能由客户端设置，禁止将凭证放入关联 ID。不要启用包含完整 URI 的访问日志或请求调试日志。另行限制 Nginx 错误日志读取权限和保留时间。

OpenTelemetry 默认关闭。配置 `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT=http://collector:4318/v1/traces` 指向可信的 OTLP/HTTP 接收器；生产跨网络使用 HTTPS。根采样率 `OTEL_TRACES_SAMPLER_ARG=0.1`，有效父上下文沿用其采样决定；`OTEL_SDK_DISABLED=true` 可关闭。使用有界批量导出，队列满或接收器不可用时可丢弃追踪。无需将采集器暴露给客户端。

按 `service.name=ledger-gate` 和 Trace ID 查询。`gateway.inference` 下包含 Redis 限额检查及各次 `gateway.upstream` 客户端 Span；每次尝试传播独立 `traceparent`，实际跨服务关联取决于接收方是否支持 W3C。`mysql.gateway.usage.insert` 为异步批次，通过 Span Link 关联采样的请求。这里只追踪上述操作，不做全库 SQL 或 Redis 命令采集。禁止记录业务正文、原始异常消息及密钥。
