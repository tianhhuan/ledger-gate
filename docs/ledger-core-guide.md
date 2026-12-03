# LedgerGate 账本内核复用指南

`ledger-core` 的领域逻辑零框架依赖，可独立嵌入 JVM 应用。它提供资产、账户、复式凭证、预占和账实对账。宿主持有 MySQL 连接池，负责认证、权限、业务单据和任务调度。`ledger-extension` 提供本仓库的管理 API 和预占超时任务，其账号权限与菜单种子在 V004。

## 三步移植

1. **建表**。将 `db/migrations/V003__ledger_core.sql` 放入目标项目的 MySQL 8 迁移目录，按目标项目的版本规则命名。它创建 `ledger_asset`、`ledger_account`、`ledger_tx`、`ledger_entry`、`ledger_hold`。由业务初始化调用 `registerAsset` 注册资产，账户编码在账套内唯一。
2. **接线**。拷贝 `backend/ledger-core` 为独立模块，配置 Java 21、Vert.x MySQL Client 5.1.2 与 Jackson Databind 3.1.4。脱离本仓库时，在目标父 POM 或该模块中显式管理依赖版本。向 `new LedgerFacade(pool)` 传入宿主的 Reactive MySQL `Pool`，随宿主关闭连接池。LedgerGate 的同进程扩展可在初始化阶段通过 `context.getService(LedgerFacade.class)` 取得同一实例。
3. **接入业务**。先注册资产并建立科目，再通过 `posting().postTransaction(...)` 或 `holds().createHold(...)` 记账。异步等待 `Future` 完成后推进业务单据。宿主可按 60 秒周期调度 `holds().expireOverdueHolds(100)` 并在关闭时取消任务。启用 LedgerGate 的控制面时，先应用 V003、V004，再确认 `APP_LEDGER_EXTENSION_ENABLED=true`，仓库的单机与部署示例均已开启。可用 `APP_LEDGER_EXTENSION_HOLD_EXPIRY_MS` 调整释放周期。

```java
var ledger = new LedgerFacade(pool);
var entries = List.of(
    new EntryCommand(debitAccountId, "POINT", Direction.DEBIT, 1_000L),
    new EntryCommand(creditAccountId, "POINT", Direction.CREDIT, 1_000L));
var posted = ledger.posting().postTransaction(new PostTxCommand(
    "wallet", "gift:campaign42:user17", TxType.GRANT, entries,
    "gift", "campaign42-user17", "活动赠送积分", null, "wallet-service"));
```

## 六条不变量与并发控制

| 不变量 | 实现约束 |
| --- | --- |
| 1. 复式凭证按资产平衡 | 每张凭证至少两条分录，借贷按资产分别核对。记账时同时校验分录账户的账套、资产和启用状态。 |
| 2. 金额与余额可精确重算 | 分录金额为正的最小单位 `long`。按账户余额方向逐条累加，记录 `balanceAfter`。溢出使本次事务回滚。JSON 使用十进制字符串，汇总用 `BigInteger` 或 `BigInt`。 |
| 3. 记账与红冲原子且可追溯 | 凭证头、分录、余额同事务提交。红冲反转方向并倒序登记，利用唯一索引保证原凭证最多红冲一次。 |
| 4. 同一业务写入可安全重试 | 以账套和幂等键做唯一索引。重试沿用同一键和载荷。同键异载荷会报冲突。并发写入触发 MySQL 1062 时回滚原事务，再开事务读取胜出的记录并比对载荷哈希。 |
| 5. 可用余额受账户透支策略约束 | `FORBID` 要求过账后的余额覆盖冻结额，也要求新预占有资金覆盖。 `SOFT_LIMIT` 允许过账后可用余额为负，新预占仍需资金覆盖。 `ALLOW` 允许过账与预占形成透支。关户要求账面余额、冻结额为零且无开放预占。 |
| 6. 冻结额对应开放预占 | 预占只增加冻结额。部分结算登记实际用量并释放整笔原冻结额。作废、零额结算或超时释放恢复可用额。对账以同一快照重算按资产借贷、账户余额和有效冻结总额。 |

同一凭证先将涉及的 `account_id` 去重并按升序执行 `FOR UPDATE`。结算或释放先锁预占单，再进入账户锁顺序。超时任务每批选取候选预占，逐单加锁后复查状态与到期时间，允许多实例并发运行。遇到事务死锁或连接中断时，调用方按同一幂等键和原载荷重试。

## 标准复式分录

以下示例以最小单位列示。同一凭证内每种资产分别平衡。账户名称后的「借余」或「贷余」是余额方向。

### AI 模型网关

`ai-gateway` 是 LedgerGate 默认关闭的官方参考扩展。启用方式见双语 README。采购成本以 `USD_NANO` 的整数记账，每单位为十亿分之一美元。

| 流程 | 借方 | 贷方 | 幂等键 |
| --- | --- | --- | --- |
| 部门月度预算授信 | 部门额度（借余）100,000 POINT | 预算授信来源（贷余）100,000 POINT | `budget:dept7:2026-12` |
| 高频文本按批扣费 | 模型消费（借余）2,400 POINT | 部门额度（借余）2,400 POINT | `text:dept7:batch184` |
| 上游采购成本 | 采购成本（借余）6,000 USD_NANO | 应付供应商（贷余）6,000 USD_NANO | `cost:vendor3:batch184` |
| 视频预占与部分结算 | 消费（借余）700 POINT | 部门额度（借余）700 POINT | `video:job42:settle` |

预算与采购分别使用 `ai-budget` 和 `ai-procurement` 账套，通过 `bizRefId=batch184` 关联。双账套分别提交，业务侧持久化两条子任务并独立重试。视频开始时以 `video:job42:reserve` 冻结部门额度 1,000 POINT。实际扣费 700，结算释放整笔冻结，未使用的 300 POINT 恢复可用。

### 交易或积分撮合系统

| 流程 | 借方 | 贷方 | 幂等键 |
| --- | --- | --- | --- |
| 充值入金 | 平台结算资金（借余）12,000 CNY_CENT | 买方钱包（贷余）12,000 CNY_CENT | `deposit:channelA:payment72` |
| 成交净额与手续费 | 买方钱包（贷余）10,000 CNY_CENT | 卖方钱包（贷余）9,800 + 手续费收入（贷余）200 CNY_CENT | `match:order51:fill4` |

买单挂单先以 `order:order51:reserve` 预占买方钱包 12,000 CNY_CENT。若订单以 10,000 完结，用成交分录结算该预占。剩余委托仍需保留保证金时，由撮合业务为剩余量建立新的预占或按分片建单。各成交腿使用同一成交号，手续费和卖方入账同事务提交。

### 通用 SaaS 钱包

| 流程 | 借方 | 贷方 | 幂等键 |
| --- | --- | --- | --- |
| 赠送额度 | 促销费用（借余）500 POINT | 用户钱包（贷余）500 POINT | `gift:campaign42:user17` |
| 按量扣费 | 用户钱包（贷余）80 POINT | 用量收入（贷余）80 POINT | `usage:tenant9:meter284` |
| 故障红冲退款 | 用量收入（贷余）80 POINT | 用户钱包（贷余）80 POINT | `refund:usage:tenant9:meter284` |

退款使用 `reverseTransaction` 指向原凭证 ID。业务请求键建议用「动作 + 稳定单据标识」，记录在业务单上供重试。控制面手动释放的键限定在该预占单，同键换理由返回 409。
