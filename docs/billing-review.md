# 模型网关计费审查问题清单

2026-12-21 更新 · [返回项目说明](../README.md)

本清单汇总 Codex、Antigravity 和 Cursor 对 `d15eb24` 的审查意见，并按 `refactor/billing-ddd` 重构后的源码核对。文中的“已复现”指上轮使用示例价格和模拟供应商验证过该行为。下列验收条件用于后续修复，不代表现有测试已经覆盖。

**建议优先处理 01、02、03、05。** 例如，模型已返回用量，但供应商编码过长导致结算回滚。此时既要能找回用量，又要保证重试按原时间计价，只入账一次。第 04、07、09 项需要先明确业务规则。

| 编号 | 问题 | 优先级 | 当前状态 |
|---|---|---|---|
| [01](#issue-01) | 结算失败后缺少可恢复的用量凭证 | P1 | 已有结算命令，缺持久化与补偿 |
| [02](#issue-02) | 同一请求收到不同结算凭证 | P1 | 已复现，未识别冲突 |
| [03](#issue-03) | 未保存计价使用的模型完成时间 | P1 | 缺审计字段 |
| [04](#issue-04) | 供应商明确报零与缺失用量混淆 | P1 | 已复现估算行为，待确认协议 |
| [05](#issue-05) | Java 与 PostgreSQL 字段长度限制不一致 | P1 | 已复现，两种账本结果不同 |
| [06](#issue-06) | 无可用上游时无法重放历史回执 | P2 | 已复现 |
| [07](#issue-07) | 过期、释放与迟到结算的状态冲突 | P2 | 状态转换已集中，规则待确认 |
| [08](#issue-08) | 回执无法区分处理中与待补账 | P2 | 缺少处理进度信息 |
| [09](#issue-09) | 极小金额舍入与最低计费边界 | P2 | 已复现归零行为，规则待确认 |
| [10](#issue-10) | 两种账本返回的金额小数位数可能不同 | P2 | 待补金额契约测试 |
| [11](#issue-11) | 共享成本池的单行锁竞争 | P2 | 待多账户压测 |
| [12](#issue-12) | 差额查询索引及 Token 字段约束 | P2 | 待评估执行计划和补充约束 |
| [13](#issue-13) | 缺少计价复算与供应商对账 | P2 | 现有 SQL 仅核对内部账务一致性 |

P1 优先处理计费正确性、用量恢复和审计问题。P2 按业务影响及验证结果安排。修复时保留预扣和结算两段短事务，禁止在账务重试时重新调用模型。

## 结算与用量

<a id="issue-01"></a>
### 01　结算失败后缺少可恢复的用量凭证

[ModelGateway.execute](../src/main/java/io/github/xhjiang/billing/application/service/ModelGateway.java) 在模型返回后构造 [SettlementCommand](../src/main/java/io/github/xhjiang/billing/application/command/SettlementCommand.java)。假设账户余额 1 元，冻结 0.40 元，应收 0.128 元。若写账回滚，冻结仍为 `OPEN`。进程重启后，原始用量和完成时间可能丢失。同一 `callId` 重发只能取回冻结记录。

**建议**　持久化网关请求号、供应商请求号、用量明细、用量来源、完成时间和处理状态。已知回滚时只重试结算。提交结果未知时先查原账单。凭证写入前若发生崩溃，仍需从供应商查询或独立事件源恢复，无法核实时转人工处理。

**验收**　分别模拟用量落库前崩溃、落库后结算回滚、提交成功后回执丢失。可恢复的请求最终只有一张账单、余额 0.872 元、冻结为零，模型仅调用一次。缺少证据的请求可查到待核对原因。

<a id="issue-02"></a>
### 02　同一请求收到不同结算凭证

[BillingService.settle](../src/main/java/io/github/xhjiang/billing/application/service/BillingService.java) 发现终态后返回 `applied=false`。上轮用同一 `requestId` 先传供应商 p1 和应收 0.128 元的用量，再传 p2 和应收 0.90 元的用量，第二次仍返回原金额。防重生效，但没有提示凭证冲突。

**建议与验收**　比对原供应商、用量、来源及计价完成时间。相同凭证重试返回原结果，不同凭证留下可查询的冲突记录。两者都不修改首笔账单。估算后收到真实用量时，单独核对差额。

<a id="issue-03"></a>
### 03　未保存模型实际完成时间

[BalanceHold.settle](../src/main/java/io/github/xhjiang/billing/domain/model/BalanceHold.java) 按 `completedAt` 选峰谷价，[JdbcLedgerTransaction](../src/main/java/io/github/xhjiang/billing/infrastructure/postgres/JdbcLedgerTransaction.java) 用 `closedAt` 写入账单时间。工作日上海时间 11:59 完成、12:05 补账时，单凭入账时间无法还原高峰计价依据。

**建议与验收**　在 [账单表](../db/schema.sql) 和领域账单中保留上游完成时间，区分冻结创建、模型完成和账务入账三个时刻。构造上述跨时段请求，读回价格快照和完成时间，复算结果应与原始基础费用一致。

<a id="issue-04"></a>
### 04　明确报零与缺失用量混淆

[TokenUsage.finish](../src/main/java/io/github/xhjiang/billing/domain/pricing/TokenUsage.java) 在输出为零时按字节补估。上轮完整响应报告输入 1000、输出 0，已发送 800 字节，程序补估了 200 个输出 Token，示例费用增加 0.06 元。只有当供应商的零值代表可信的最终用量时，才能判定多收。

**待确认**　各供应商如何表达缺失、占位零和最终零，哪些字节计入估算。建议在适配器保留输入及输出字段是否存在和用量来源。

**验收**　分别测试明确报零、字段缺失、部分用量后断流和完全未知。断言实际收费、估算标记、冻结状态及是否允许切换上游。

<a id="issue-05"></a>
### 05　Java 与 PostgreSQL 字段长度限制不一致

[ProviderAttempt](../src/main/java/io/github/xhjiang/billing/application/port/ProviderAttempt.java) 和 [BillingRecord](../src/main/java/io/github/xhjiang/billing/domain/model/BillingRecord.java) 检查供应商编码是否空白，[数据库](../db/schema.sql) 还限制为 128 个字符。上轮传入 129 个 ASCII 字符，结果如下。

| 实现 | 余额 | 冻结 | 账单数 | 结果 |
|---|---:|---:|---:|---|
| MemoryLedger | 0.872 元 | 0 元 | 1 | 结算成功 |
| PostgresLedger | 1.00 元 | 0.40 元 | 0 | SQLState `22001`，结算回滚 |

**建议与验收**　对可提前获取的供应商编码，在配置加载时校验。同步核对 [BillingRequest](../src/main/java/io/github/xhjiang/billing/domain/model/BillingRequest.java) 中的 Key、调用号和模型标识。两种账本覆盖 127、128、129 字符及非 ASCII 输入。若上游调用后才发现不合法，保留原用量待核对，避免按无用量释放。

## 重放与冻结状态

<a id="issue-06"></a>
### 06　无可用上游时无法重放历史回执

[ModelGateway.execute](../src/main/java/io/github/xhjiang/billing/application/service/ModelGateway.java) 先检查候选列表，再查幂等。上轮使用已结算的请求和空列表重放，收到“没有可用的上游”。

**建议与验收**　空列表时只读查找历史记录并复用请求一致性校验。同键同参返回原回执，尝试次数为零。同键异参报冲突。新请求无可用上游时拒绝且不产生冻结。正常预扣仍需在账户锁内查重。

<a id="issue-07"></a>
### 07　过期、释放与迟到结算的状态冲突

[BalanceHold](../src/main/java/io/github/xhjiang/billing/domain/model/BalanceHold.java) 允许 `EXPIRED → SETTLED`，也允许 `EXPIRED → RELEASED`。后一条路径会终止正常迟到结算。网关发现有用量却已释放时会抛异常，直接调用结算服务则得到未生效的结果。

**待确认**　过期后是否允许凭可信的无用量证明永久释放，谁有权执行。仅凭超时不能推断供应商未计费。

**验收**　覆盖过期后直接结算、过期后释放再收到用量、释放与结算并发。确保至多入账一次，不挪用其他冻结。无法正常结算的有效用量应有核对记录。

<a id="issue-08"></a>
### 08　回执无法区分处理中与待补账

[BillingReceipt](../src/main/java/io/github/xhjiang/billing/application/result/BillingReceipt.java) 可通过 `hold.status()` 识别冻结状态，`replayed` 只表示本次复用了历史记录。模型仍在推理和模型已完成但尚未入账，都可能表现为 `OPEN`。

**建议与验收**　结合第 01 项的凭证和处理状态，明确进行中、待结算、已完成、已释放和待核对的返回语义。同键查询各阶段时，应能判断下一步动作，且不触发第二次推理。

## 金额与精度

<a id="issue-09"></a>
### 09　极小金额舍入与最低计费边界

[PricingPlan.basis](../src/main/java/io/github/xhjiang/billing/domain/pricing/PricingPlan.java) 在舍入前判断合计是否为零。每千 Token 单价为 0.000000000001 元时，1 Token 的原始费用为 0.000000000000001 元，保留 12 位后归零。现有规则只对有用量且原始合计为零的基础费用应用保底。

**待确认与验收**　明确保底适用于原始零值、舍入后的零值，还是所有低于下限的金额。分别测试零单价、刚好低于和达到舍入临界值、倍率折扣以及最低预扣。预扣下限和实际收费下限需分别约定。

<a id="issue-10"></a>
### 10　内存与数据库的金额小数位数可能不同

[BillingAccount](../src/main/java/io/github/xhjiang/billing/domain/model/BillingAccount.java) 已规范余额、累计消费和倍率的小数位数，但冻结中的初始零值及最低预扣仍可能与数据库 `NUMERIC(32,12)` 返回值具有不同的 scale。数值相同的 `BigDecimal` 在 `equals()` 下可能不相等，进而影响 record 比较。

**建议与验收**　在金额写入领域对象时统一表示精度，保留计价过程的原始精度。用两种账本分别写入并读回零值、最低预扣和常规金额，验证金额值及约定的相等性。该风险尚无实际错扣证据。

## 数据库性能与对账

<a id="issue-11"></a>
### 11　共享成本池的单行锁竞争

[JdbcLedgerTransaction.recordSettlement](../src/main/java/io/github/xhjiang/billing/infrastructure/postgres/JdbcLedgerTransaction.java) 对所有用户更新同一条 `t_pool_account.id = 1` 记录。原子累加能避免覆盖，但不同账户的事务仍可能在此互相等待。

**验证计划**　固定每个账户的负载，逐步增加并发账户数，记录吞吐量、P99 延迟、数据库锁等待和账户锁持有时间。只有确认瓶颈后再比较单行与分桶方案。每轮核对成本池总额与账单基础费用合计。

<a id="issue-12"></a>
### 12　差额查询索引及 Token 字段约束

[表结构](../db/schema.sql) 中 `t_quota_ledger` 缺少以 `user_id` 开头的索引，快照查询按用户汇总差额。账单的四类 Token 字段缺少非负约束，数据库也未校验总输入能否覆盖缓存读写。

**建议与验收**　用接近实际分布的测试数据对比增加索引前后的执行计划和写入成本。按 [现有统计口径](../README.md) 保持总输入包含缓存，验证负数和缓存合计大于总输入时拒绝写入，合法的全缓存输入可入库。

<a id="issue-13"></a>
### 13　缺少计价复算与供应商对账

[现有四条对账 SQL](../db/reconcile.sql) 检查冻结与账单、余额与冻结、累计消费与账单、成本池与基础费用。若应收 0.128 元的请求被错误计为 0.168 元，且所有内部账表同步写入同一错误结果，现有检查仍可能通过。

**建议与验收**　结合第 01、03 项，按原用量、价格快照、倍率和模型完成时间独立复算基础费用及应收金额，校验应收等于实扣加差额。再按供应商请求号匹配外部明细。测试应能识别内部一致但计价错误、供应商有用量却无账单、重复明细和估算偏差。
