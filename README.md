# Java 模型网关的 Token 计费

一个可以在 IntelliJ IDEA 里逐行调试的预付费模型网关计费项目。用一笔余额为 1 元的账户，观察并发预扣、模型调用、缓存计价、断流、重复结算和差额流水。

[整体流程](#二整体业务流程) · [表与字段](#三数据库表与字段) · [并发预扣](#六第三阶段如何保证并发预扣不会超扣) · [实际结算](#九第六阶段实际费用结算) · [加锁与幂等](#十如何保证不会重复扣费) · [并发实验](#十三java-并发测试怎么验证真的只扣一次) · [计费审查问题清单](docs/billing-review.md)

**先看结果。** A、B 各冻结 0.40 元，C 只能看到 0.20 元可用额度。A 最终只花了 0.128 元。为什么账户里没有一笔 0.272 元的退款？运行下面的命令，然后看第九节的账本变化。

```bash
# JDK 17+。只用本机，无需模型密钥、数据库或 Maven
bash run.sh demo
bash run.sh test
```

Windows 或 IDEA 用户可按 Maven 项目打开，选择 JDK 17，直接运行 [BillingDemo.main](src/main/java/io/github/xhjiang/billing/demo/BillingDemo.java) 和 [BillingChecks.main](src/test/java/io/github/xhjiang/billing/scenario/BillingChecks.java)。安装 Maven 后也可以用 `mvn test`。第十三节提供独立的 PostgreSQL 并发实验。

本项目按 [ai-panel 0.9.0](https://github.com/ai-dashboad/ai-panel/tree/4d6ffd415f00504352133b5a89a7168929a90bbf) 的聊天计费模块移植，参考[博客原文](https://www.cnblogs.com/fengqingyangNo1/p/24022897)。保留了原项目的计价、预扣、延期结算等规则，在 Java 版中增加业务幂等、价格快照和状态冲突回滚。上游协议解析、鉴权、限流、管理后台与模型部署留在模块外。所有示例价格、请求与用量均为模拟值。原项目许可见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。

## 从哪里开始读代码

计费是一个独立的业务域。项目使用单个 Maven 模块，根包为 `io.github.xhjiang.billing`。从 [BillingDemo](src/main/java/io/github/xhjiang/billing/demo/BillingDemo.java) 的一笔请求入手，先跟踪额度变化，再切换到账本实现查看锁与事务。

| 包 | 职责 | 关键入口 |
|---|---|---|
| `domain.model` | 确认账户可用额度、冻结状态和结算金额 | [BillingAccount](src/main/java/io/github/xhjiang/billing/domain/model/BillingAccount.java)、[BalanceHold](src/main/java/io/github/xhjiang/billing/domain/model/BalanceHold.java)、[Settlement](src/main/java/io/github/xhjiang/billing/domain/model/Settlement.java) |
| `domain.pricing` | 拆分用量、估算预扣和计算峰谷价 | [TokenUsage](src/main/java/io/github/xhjiang/billing/domain/pricing/TokenUsage.java)、[PricingPlan](src/main/java/io/github/xhjiang/billing/domain/pricing/PricingPlan.java)、[PeakSchedule](src/main/java/io/github/xhjiang/billing/domain/pricing/PeakSchedule.java) |
| `application.service` | 编排模型调用和两个独立的账户事务 | [ModelGateway](src/main/java/io/github/xhjiang/billing/application/service/ModelGateway.java)、[BillingService](src/main/java/io/github/xhjiang/billing/application/service/BillingService.java) |
| `application.command`、`application.result` | 定义一次结算的输入、实际生效标记和网关回执 | [SettlementCommand](src/main/java/io/github/xhjiang/billing/application/command/SettlementCommand.java)、[BillingOperationResult](src/main/java/io/github/xhjiang/billing/application/result/BillingOperationResult.java)、[BillingReceipt](src/main/java/io/github/xhjiang/billing/application/result/BillingReceipt.java) |
| `application.port` | 定义模型调用与账本的操作契约 | [ModelProvider](src/main/java/io/github/xhjiang/billing/application/port/ModelProvider.java)、[Ledger](src/main/java/io/github/xhjiang/billing/application/port/Ledger.java)、[LedgerTransaction](src/main/java/io/github/xhjiang/billing/application/port/LedgerTransaction.java) |
| `infrastructure.memory`、`infrastructure.postgres` | 通过副本提交或数据库事务实现相同的账户操作 | [MemoryLedger](src/main/java/io/github/xhjiang/billing/infrastructure/memory/MemoryLedger.java)、[PostgresLedger](src/main/java/io/github/xhjiang/billing/infrastructure/postgres/PostgresLedger.java) |

账户是写操作的一致性边界。每次 `Ledger.withAccount` 先锁定一个用户，按需加载冻结记录和在途冻结合计。领域对象只处理传入的业务数据。一次结算生成 `Settlement`，其中包含更新后的冻结和账单，账本将两者和账户变更一起提交。

**从旧版迁移**　原先的 `Ledger.Request`、`Ledger.Hold`、`Pricing.Plan`、`Pricing.Usage` 已拆成独立类型。调用方需要更新 import，并把原先的五个结算参数封装成 `SettlementCommand`。数据库表结构和原有计价规则保持不变。

## 一、先明确业务场景

假设企业内部的智能客服要查询一笔申请的状态。Agent 第一轮调用模型选择工具，在本地执行查询，第二轮带着结果请求模型生成回答。若第一轮遇到 429，网关又尝试了一次上游，如何记账？

| 层级 | 数量 | 标识及作用 |
| --- | ---: | --- |
| 业务任务 | 1 | 一次用户提问，可由 Agent 用 runId 汇总 |
| 逻辑模型调用 | 2 | 每一轮使用独立 callId，同轮重试复用 |
| 网关内部请求 | 2 | Java 网关为每轮分配 requestId，关联冻结和账单 |
| 供应商尝试 | 3 | 第一轮两次，第二轮一次 |
| 模型账单 | 2 | 假定两轮均有用量且结算成功。本地工具费用另计 |

先聚焦其中一次请求 A。业务应用可能发出如下请求，Java 示例从其解析后的计费参数开始。这里的 HTTP 片段只说明接口契约。

```http
POST /v1/chat/completions
Authorization: Bearer <panel-key>
Idempotency-Key: task-42-turn-1
Content-Type: application/json

{
  "model": "chat-demo",
  "messages": [{"role": "user", "content": "查询我的申请状态"}],
  "max_tokens": 1000,
  "stream": true
}
```

| 参数 | 实验设置 |
| --- | --- |
| 账户 | userId = 1001，余额 1.00 元，累计消费 0 |
| 价格 | 每千 Token 输入 0.10 元，输出 0.30 元，缓存读取 0.02 元 |
| 倍率 | 模型组 1，账户 1 |
| 请求长度 | BillingDemo 通过填充模拟历史上下文，固定为 2997 UTF-8 字节。上面的简化 JSON 只是示意 |
| 最大输出 | 1000 Token，假设已经通过模型能力检查 |

## 二、整体业务流程

核心约束是**两段短事务之间的模型推理不持有数据库锁**。同一账户可以并行推理，预扣与结算各自在写账时串行。

```mermaid
sequenceDiagram
    participant A as Agent
    participant G as Java 网关
    participant DB as 计费库
    participant M as 模型供应商
    A->>G: 发起一次逻辑调用
    G->>DB: 事务一 锁账户并检查幂等键
    alt 已经处理过
        DB-->>G: 返回原冻结记录或结算结果
        G-->>A: 返回计费回执
    else 余额不足
        DB-->>G: 拒绝预扣
        G-->>A: 入口可映射为 HTTP 402
    else 允许调用
        G->>DB: 写入 open 并提交
        G->>M: 事务外推理
        M-->>G: 响应与用量
        alt 已产生用量
            G->>DB: 事务二 锁账户并按用量结算
            DB-->>G: 账单与 settled 一起提交
        else 明确没有用量
            G->>DB: 将预扣改为 released
        end
        G-->>A: 返回本次处理结果
    end
```

推荐沿下面的顺序下断点。

| Go 源码 | Java 实现 | 观察点 |
| --- | --- | --- |
| [serveLLM 与 run](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/dispatch/service/llm.go#L176) | [ModelGateway.execute](src/main/java/io/github/xhjiang/billing/application/service/ModelGateway.java) | 多次尝试是否复用同一个 requestId |
| [placeHold](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/dispatch/service/limits.go#L174) · [HoldAmount](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/billing/service/hold.go#L169) | [PricingPlan.estimate](src/main/java/io/github/xhjiang/billing/domain/pricing/PricingPlan.java) | 价格单位、预估字节数、最大输出 |
| [HoldBalance](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/billing/service/hold.go#L230) | [BillingService.reserve](src/main/java/io/github/xhjiang/billing/application/service/BillingService.java) | 锁内先查重，再算可用余额 |
| [finishStream](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/dispatch/service/stream.go#L145) · [finalUsage](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/dispatch/service/llm.go#L724) | [TokenUsage.finish](src/main/java/io/github/xhjiang/billing/domain/pricing/TokenUsage.java) | 提交响应后遇到中断，是否能拿到完整用量 |
| [EstimateCostDetailed](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/billing/service/billing.go#L335) | [PricingPlan.basis](src/main/java/io/github/xhjiang/billing/domain/pricing/PricingPlan.java) | 不同 Token 的价格 |
| [SettleHold](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/billing/service/hold.go#L314) | [BillingService.settle](src/main/java/io/github/xhjiang/billing/application/service/BillingService.java) · [PostgresLedger](src/main/java/io/github/xhjiang/billing/infrastructure/postgres/PostgresLedger.java) | 应收、实扣、成本和未收差额 |

## 三、数据库表与字段

先区分原项目的数据模型和本项目可执行的表结构。[Go 实体](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/internal/data/models.go#L28) 覆盖整个网关，本项目的 [db/schema.sql](db/schema.sql) 聚焦五张账务表。模型目录、用户鉴权与供应商管理由调用方提供。所有账户都使用同一计费币种。

| 原项目表 | 关键字段 | 在流程中的用途 |
| --- | --- | --- |
| t_api_key | key_hash、user_id、key_id、allowed_models、status、expires_at | 鉴权并定位账户 |
| t_model | model_id、provider_code、input_price、output_price、cache_read_price、cache_write_price、peak_enabled、off_peak_input_price、off_peak_output_price、max_output_tokens | 公开模型价格和上限 |
| t_model_group_member | model_id、group_id | 找出模型所属分组 |
| t_model_group | id、price_multiplier、sort_order、enabled、deleted | 原实现从可用组中按 sort_order 升序取首个倍率 |
| **t_billing_account** | user_id、balance、total_spent、total_granted、billing_rate、currency | 账户账面余额和用户倍率 |
| **t_balance_hold** | request_id、user_id、api_key_id、model_id、amount、status、charged、overage、created_at、settled_at | 记录在途冻结金额与最终处理结果 |
| **t_billing_record** | request_id、user_id、api_key_id、model_id、provider_code、input_tokens、output_tokens、cost_basis、cost、billing_rate | 每笔模型消费的账单 |
| **t_pool_account** | id、total_budget、allocated、consumed | 共享成本池，consumed 按基础费用累加 |
| **t_quota_ledger** | user_id、kind、amount、balance_after、note | 额度变化与 overage 差额流水 |
| t_request_log | request_id、provider_key_id、upstream_model、status_code、success、error_message | 排查故障切换、断流和估算用量 |
| t_provider_api_key | id、provider_id、total_tokens、used_quota_today、total_requests | 统计真正提供服务的上游密钥用量 |

### 账户、冻结、账单分别解决什么问题

账户行维护 `balance` 和 `total_spent`。每次预扣插入一行冻结记录，账户表没有多维护一份冻结合计。账单中的 `cost_basis` 是公开模型配置推导出的基础成本，`cost` 是用户实际支付的金额。两者可以不同，供应商最终发票还要独立对账。

例如，用户余额为 1.00 元，三条历史记录如下。

| request_id | amount | status | charged | 是否仍冻结 |
| --- | ---: | --- | ---: | --- |
| R001 | 0.40 | open | 0 | 是 |
| R002 | 0.30 | open | 0 | 是 |
| R003 | 0.50 | settled | 0.20 | 否 |

```sql
SELECT COALESCE(SUM(amount), 0) AS frozen
FROM t_balance_hold
WHERE user_id = 1001 AND status = 'open';
```

查询得到 0.70，账户可用余额为 0.30。原项目[冻结表](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/internal/data/balance_hold.go#L16) 有唯一的 request_id 和 (user_id, status) 联合索引。Java 版为冻结表再加 (user_id, call_id) 唯一约束，并以 request_id 作为账单主键。

```mermaid
stateDiagram-v2
    [*] --> OPEN
    OPEN --> SETTLED : 产生用量并结算
    OPEN --> RELEASED : 确认无用量
    OPEN --> EXPIRED : 超时解除占用
    EXPIRED --> SETTLED : 迟到结算
    EXPIRED --> RELEASED : 确认无用量
    SETTLED --> [*]
    RELEASED --> [*]
```

## 四、第一阶段，接收请求并确定计费对象

[原入口](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/dispatch/service/llm.go#L200) 从 API Key 得到用户和内部 Key ID，随后申请 RPM、TPM 和并发资源，检查余额是否大于 0，获取模型、权限和上游候选。初筛能快速拒绝空账户，但多个并发请求可以同时看到相同的正余额。最终是否放行由锁内预扣决定。

Java 入口接收已经验证过的身份和已裁剪的输出上限。调用方只能从可信配置生成价格，不能直接接受请求方指定的余额、用户号或单价。

```java
BillingRequest request = BillingRequest.fromBody(
        1001L, "key001", "task-42-turn-1", "chat-demo", body, 1000);
BillingReceipt result = gateway.execute(request, plan, providers);
```

[BillingRequest.fromBody](src/main/java/io/github/xhjiang/billing/domain/model/BillingRequest.java) 计算原始 UTF-8 长度和摘要，账本不保留请求正文。若相同 callId 对应不同请求体、模型、Key 或输出上限，Java 版会拒绝。即使仅改变 JSON 字段顺序，摘要也会变化，所以客户端重试时应复用原请求体。

## 五、第二阶段，预估本次请求费用

输入用完整请求体长度估计。原项目预扣使用 `bytes / 3 + 1`，这里的除法是整数除法。限流的 TPM 预估则采用字节数除以 4 向上取整，再加输出预算。这两种估算都存在误差。

原项目依次读取 max_tokens、max_completion_tokens、max_output_tokens，缺省预估值为 4096。随后结合目录上限、供应商上限和上下文剩余空间裁剪。Java 调用方传入最终上限。

```java
long prompt = requestBytes / 3L + 1;
BigDecimal inPrice = input.max(read).max(write);
BigDecimal outPrice = output;
if (peakEnabled) {
    inPrice = inPrice.max(offInput);
    outPrice = outPrice.max(offOutput);
}
BigDecimal basis = price(inPrice, prompt).add(price(outPrice, maxOutput));
```

[PricingPlan.estimate](src/main/java/io/github/xhjiang/billing/domain/pricing/PricingPlan.java) 对估算费用再乘以分组倍率和用户倍率，保留原项目的最低预扣值 0.000001。示例中 `2997 / 3 + 1 = 1000`，普通输入价最高，输出预算为 1000。

| 项目 | 计算 | 金额 |
| --- | --- | ---: |
| 输入 | 1000 × 0.10 ÷ 1000 | 0.10 |
| 输出 | 1000 × 0.30 ÷ 1000 | 0.30 |
| 冻结 | (0.10 + 0.30) × 1 × 1 | **0.40** |

供应商若按每百万 Token 报价，先除以 1000 转成每千单价。金额使用 BigDecimal，单价与倍率要求可用 12 位小数精确表示，基础费用与应收在金额边界按 HALF_UP 保留 12 位小数。

## 六、第三阶段，如何保证并发预扣不会超扣

如果 A、B、C 都在写入前读到余额 1.00、在途冻结 0，分别预扣 0.40，三次检查都能通过，合计就冻结了 1.20。三个请求的 ID 各不相同，唯一索引也拦不住。

要让同一账户的所有写入方遵守相同的顺序。以下 SQL 来自 [JdbcLedgerTransaction](src/main/java/io/github/xhjiang/billing/infrastructure/postgres/JdbcLedgerTransaction.java)，问号是 JDBC 占位符。三条查询和新增冻结记录使用同一连接、同一事务。

```sql
-- 1. 先锁住稳定存在的账户行，即使该用户从来没有冻结记录，也有一行可锁。
SELECT balance, total_spent, billing_rate
FROM t_billing_account WHERE user_id=? FOR UPDATE;

-- 2. 同一业务调用的重试直接返回原结果。
SELECT * FROM t_balance_hold
WHERE user_id=? AND call_id=? FOR UPDATE;

-- 3. 拿到锁后，另起一条 SQL 统计所有未完成的冻结。
SELECT COALESCE(SUM(amount),0) FROM t_balance_hold
WHERE user_id=? AND status='open';
```

[BillingService.reserve](src/main/java/io/github/xhjiang/billing/application/service/BillingService.java) 在事务中调用 [BillingAccount.reserve](src/main/java/io/github/xhjiang/billing/domain/model/BillingAccount.java) 校验额度并创建冻结。已有 callId 的分支在这段代码之前返回。

```java
BalanceHold hold = tx.account().reserve(
        requestId, request, plan, tx.totalOpenHolds(), clock.instant());
tx.insertHold(hold);
```

假设获得账户锁的顺序是 A、B、C。锁只覆盖预扣事务，A 开始推理之后 B 就可以申请预扣。

| 拿到锁的事务 | 账面余额 | 已有冻结 | 可用余额 | 本次处理 | 提交后总冻结 |
| --- | ---: | ---: | ---: | --- | ---: |
| A | 1.00 | 0.00 | 1.00 | 新增 A，冻结 0.40 | 0.40 |
| B | 1.00 | 0.40 | 0.60 | 新增 B，冻结 0.40 | 0.80 |
| C | 1.00 | 0.80 | 0.20 | 抛出 InsufficientQuotaException | 0.80 |

**为什么锁账户后再单独查一次合计？** PostgreSQL 的 [READ COMMITTED](https://www.postgresql.org/docs/current/transaction-iso.html#XACT-READ-COMMITTED) 每条语句取得新的快照。B 等锁的那条语句可能在 A 提交前就开始了。等它得到锁，再发起的合计查询就能看见 A 已提交的冻结。把合计塞进最初那条等锁语句的子查询，会破坏这里依赖的可见性。使用其他数据库或隔离级别时，需要重新验证读到的版本。

### 进程锁、数据库锁和事务重试

[Go 的 lockUser](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/billing/service/hold.go#L108) 使用 64 把分段互斥锁。用 Java 表示，对正数用户 ID 可以写成 `locks[(int) (userId % 64)]`。同一进程里两个用户恰好落在同一段也会互相等待。它可以减少 SQLite 写锁冲突，另有 [RetryTx](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/internal/data/dialect.go#L76) 对可重试错误重跑事务。

本项目提供两种账本。

| 实现 | 互斥方式 | 能保护的范围 |
| --- | --- | --- |
| [MemoryLedger](src/main/java/io/github/xhjiang/billing/infrastructure/memory/MemoryLedger.java) | 每个用户对象一把 synchronized 锁，写副本后再替换 | 同一 JVM 内共享同一个账本实例的线程 |
| [PostgresLedger](src/main/java/io/github/xhjiang/billing/infrastructure/postgres/PostgresLedger.java) | 先锁账户行，再锁指定冻结行 | 连接同一主库并遵循相同锁顺序的服务实例 |

JDBC 版本仅对序列化失败 `40001` 和死锁 `40P01` 做有限退避，包含首次在内最多尝试 8 次。若网络中断导致提交结果未知，先按原幂等键查询。事务重试中绝不能夹带模型调用。

## 七、第四阶段，调用上游大模型

预扣事务提交后，才进入 [ModelGateway.execute](src/main/java/io/github/xhjiang/billing/application/service/ModelGateway.java) 的供应商循环。假设模型用了 30 秒生成答案，其他请求在这段时间里仍能读到该笔冻结，并继续使用剩余额度。

```java
List<ModelProvider> providers = List.of(
        id -> new ProviderAttempt("mock-a", ProviderOutcome.RETRY_BEFORE_COMMIT, EMPTY, 0),
        id -> new ProviderAttempt("mock-b", ProviderOutcome.COMPLETE, ACTUAL, 800));
BillingReceipt result = gateway.execute(sample(1002, "turn-1"), PLAN, providers);
```

示例中的两次尝试共享同一个 requestId。第一个供应商在交付内容前限流，适配器确认无用量。第二个供应商成功，账单的 provider_code 记录 mock-b。重发 turn-1 时，网关返回上次的计费回执，新增的供应商调用次数为 0。

| 场景 | 适配器结果 | 网关动作 |
| --- | --- | --- |
| 尚未输出，明确无用量，可重试 | RETRY_BEFORE_COMMIT | 保留冻结，尝试下一个供应商 |
| 明确无用量，终止请求 | NO_USAGE | 释放冻结 |
| 正常结束 | COMPLETE | 按用量结算，必要时补估缺失字段 |
| 已交付部分内容后断开 | INTERRUPTED | 用已有数据结算，停止切换 |
| 超时且供应商是否执行不明 | 抛出异常 | 保留冻结，等待核对 |

流式响应里已经交付的函数调用可能触发下单或发送通知。即使部分输出还没有最终 usage，也不能直接从头重放。可对照原项目的 [候选切换](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/dispatch/service/llm.go#L309) 和 [流式收尾](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/dispatch/service/stream.go#L145)。Java 版用 ModelProvider 接口模拟这些结果，接入真实模型时由协议适配器解析 JSON 和 SSE 事件。

## 八、第五阶段，获取实际 Token 并计费

假设供应商返回了下面的 OpenAI Chat 用量。

```json
{
  "usage": {
    "prompt_tokens": 1000,
    "prompt_tokens_details": { "cached_tokens": 400 },
    "completion_tokens": 200
  }
}
```

这里 1000 个输入 Token 已经包含缓存命中的 400 个。[原项目的 OpenAI 解析](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/dispatch/service/openai_chat.go#L264) 和 [TokenUsage.chat](src/main/java/io/github/xhjiang/billing/domain/pricing/TokenUsage.java) 都要先拆出普通输入。

```java
TokenUsage usage = TokenUsage.chat(1000, 400, 200);
// input=600, output=200, cacheRead=400, cacheWrite=0
BigDecimal basis = plan.basis(usage, completedAt);
BigDecimal target = plan.target(basis, account.rate());
```

| 计费项 | Token 数 | 每千单价 | 金额 |
| --- | ---: | ---: | ---: |
| 普通输入 | 600 | 0.10 | 0.060 |
| 缓存读取 | 400 | 0.02 | 0.008 |
| 输出 | 200 | 0.30 | 0.060 |
| 合计 | 1200 | | **0.128** |

如果直接把 1000 个输入全按普通价收，再加缓存费，结果会变成 0.168，多收 0.040。账单仍保留 `input_tokens = 1000`、`cache_read_tokens = 400` 和 `output_tokens = 200`，方便还原供应商统计口径。

### 多种模型如何共用一套价格计算

当供应商分别给出普通输入、缓存读、缓存写，例如 Anthropic 的分列口径，适配器将互不重叠的四类用量直接传给 `new TokenUsage(普通输入, 输出, 缓存读, 缓存写, false)`。重复减去缓存会低估用量。

Java 版在创建冻结时保存价格表、分组倍率和账户倍率。启用峰谷价后，按调用完成时间选择价格，上海时间周一至周五 09:00–12:00 和 14:00–18:00 为高峰，结束时刻不包含在内。低峰价为 0 时回退到普通价，缓存价为 0 时按对应时段的输入价计费。有用量且所有分项合计为零时，基础费用取 0.000001。

`cost_basis` 汇总四类 Token 的费用。`target = cost_basis × group_rate × billing_rate`。如果分组倍率为 1.5、用户倍率为 0.8，0.128 的基础费用对应 0.1536 的应收。能否收足取决于下一步的账户状态。

## 九、第六阶段，实际费用结算

[BillingService.settle](src/main/java/io/github/xhjiang/billing/application/service/BillingService.java) 在第二个短事务里先锁账户，通过 userId 和 requestId 读取冻结行。已经 settled 或 released 的请求直接返回。对于 open 或 expired 的请求，需要计算**本次最多能动用多少钱**。

```sql
-- 当前请求自己的冻结也可以用于结算，只保护其他请求的在途额度。
SELECT COALESCE(SUM(amount),0)
FROM t_balance_hold
WHERE user_id=? AND status='open' AND request_id<>?;
```

```java
BigDecimal otherHolds = tx.sumOpenHoldsExcluding(hold.requestId());
Settlement settlement = hold.settle(
        command.provider(), command.usage(), command.completedAt(),
        tx.account(), otherHolds, clock.instant());
tx.recordSettlement(hold, settlement);
```

[BalanceHold.settle](src/main/java/io/github/xhjiang/billing/domain/model/BalanceHold.java) 使用冻结时的价格与倍率，再由账户扣除其他冻结得到可动用额度。如果一个账户正好只有 0.40 元，唯一一笔冻结也是 0.40 元，直接减去全部冻结会得到可动用额度 0。排除本次请求后，可动用额度才是 0.40。实际费用高于原预估时，还可以使用未冻结的余额。

### 五张表在一个事务里如何变化

以 A 的结算为例，B 尚有 0.40 的冻结。A 能动用 0.60，应收 0.128，可以收足。

| 顺序 | 表 | 事务中的变更 |
| --- | --- | --- |
| 1 | t_billing_account | balance 减实扣 0.128，total_spent 加 0.128，更新条件含 balance >= charged |
| 2 | t_pool_account | consumed 按基础费用原子累加 0.128，防止不同用户互相覆盖 |
| 3 | t_billing_record | 插入 request_id、模型、供应商、各类 Token、cost_basis 和 cost |
| 4 | t_quota_ledger | 仅在差额大于 0 时插入 overage，本例无新增 |
| 5 | t_balance_hold | 校验旧状态并更新为 settled，写入 charged、overage、settled_at |

最后的条件更新如下。每条预期写一行的语句都由 [updateOne](src/main/java/io/github/xhjiang/billing/infrastructure/postgres/JdbcLedgerTransaction.java) 检查影响行数，失败将回滚整笔事务。

```sql
UPDATE t_balance_hold
SET status=?, charged=?, overage=?, settled_at=?
WHERE user_id=? AND request_id=? AND status=?;
```

### 跟着 BillingDemo 算余额

| 用户 1001 的事件 | 账面余额 | 在途冻结 | 可用余额 | 已有账单 |
| --- | ---: | ---: | ---: | ---: |
| 初始 | 1.000 | 0.000 | 1.000 | 0 |
| A 预扣 | 1.000 | 0.400 | 0.600 | 0 |
| B 预扣 | 1.000 | 0.800 | 0.200 | 0 |
| C 拒绝 | 1.000 | 0.800 | 0.200 | 0 |
| A 结算 | 0.872 | 0.400 | 0.472 | 1 |
| A 重复结算 | 0.872 | 0.400 | 0.472 | 1 |
| B 确认无用量并释放 | 0.872 | 0.000 | 0.872 | 1 |

**那 0.272 元去哪了？** 预扣阶段仅占用可用额度。结算时 A 退出 open 集合，冻结减少 0.40，账面余额只减少 0.128，可用余额自然增加 0.272。此时如果再发起一笔退款，就会给用户多加钱。

## 十、如何保证不会重复扣费

先分清两类并发。A 和 B 是两个不同的请求，共用一个账户，靠第六节的额度检查防止透支。A 的结算通知被投递两次，对应同一条冻结，靠下面的状态判断防止重复入账。

### 悲观锁之后，冻结记录还要再查一遍吗

**如果一开始就有可信的 userId，第一次普通查询完全可以省掉。** 只要按照统一顺序先锁账户，再查询目标冻结行一次，就能得到用于判断的状态。如果已经用一条 `SELECT ... FOR UPDATE` 取得了目标冻结行，直接使用这条语句的返回值即可。

原版 [SettleHold](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/billing/service/hold.go#L314) 的入参只给了 requestId 来定位冻结。它第一次读取冻结记录是为了找到 userId，随后才能确定进程锁和账户行。进入事务取得账户锁后，原版重新查询冻结记录并检查状态。这两次读取解决的问题不同。

| 比较 | 原版 Go | Java 版 |
| --- | --- | --- |
| 结算入口 | 由 requestId 查出 userId | 从可信调用上下文拿到 userId 和 requestId |
| 等待账户锁前 | 读取冻结，定位账户 | 可省略 |
| 事务内 | 锁账户，重新读取冻结并判断状态 | 锁账户，按用户与请求号加锁读取冻结一次 |
| 写入结束 | 条件更新冻结状态 | 检查条件更新影响行数，账单主键再防重 |

### 旧对象为什么会导致重复扣费

假设另一笔订单 R 的账户余额为 100，应收 10。以下是一个故意写错的实现。为了看清旧对象的影响，先去掉账单唯一约束，也忽略状态更新影响行数。

```java
// 反例。两个线程在这里都读到了 OPEN。
BalanceHold old = findByRequestId(id);
return ledger.withAccount(old.request().userId(), tx -> {
    // 线程可能已经等了很久。数据库加锁不会修改 Java 堆里的 old。
    if (old.status() == HoldStatus.OPEN) {
        chargeTen(tx, old);
    }
    return null;
});
```

| 时刻 | 线程 T1 | 线程 T2 | 已提交的数据库状态 |
| --- | --- | --- | --- |
| 1 | 读到 OPEN | 读到 OPEN | OPEN，100 |
| 2 | 获得账户锁，开始结算 | 等待账户锁 | OPEN，100 |
| 3 | 扣 10，改为 SETTLED，提交 | 获得账户锁 | SETTLED，90 |
| 4 | 已结束 | 拿着旧对象 OPEN，再扣 10 并提交 | SETTLED，80 |

问题在于两个事务虽然排队执行，第二个线程的判断依据仍然来自排队前。这个思路接近 Java 懒汉式单例的双重检查，锁内重新判断条件。饿汉式单例在类初始化时就创建实例，解决的是另一个问题。

本项目的正确路径如下，省略了锁前那次读取。

```mermaid
sequenceDiagram
    participant T1 as 结算线程一
    participant DB as PostgreSQL
    participant T2 as 结算线程二
    T1->>DB: 锁账户 1001
    T2->>DB: 申请同一账户锁
    Note over T2: 在数据库等待
    T1->>DB: 读取 R，状态为 open
    T1->>DB: 扣 10，插入账单，更新状态，提交
    DB-->>T2: 获得锁，账户余额为 90
    T2->>DB: 第一次读取 R 的状态
    DB-->>T2: 已经 settled，实扣 10
    T2->>DB: 直接提交，未新增任何扣款
```

[Java 代码](src/main/java/io/github/xhjiang/billing/application/service/BillingService.java) 中同一冻结的重复结算返回 `BillingOperationResult(hold, false)`。重复通知携带新用量时也不会改写首笔账单。若后续拿到了更可靠的用量，应单独核对和调账。

### 幂等边界到底在哪里

| 防线 | 能处理的问题 | 边界 |
| --- | --- | --- |
| Go 请求对象上的 [settled 标志](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/dispatch/service/llm.go#L746) | 同一执行路径多次进入收尾 | 内存标志只在当前请求有效 |
| 冻结表 request_id 唯一 | 一个内部请求只关联一条冻结 | 对新的内部 ID 无效 |
| 账户锁与状态判断 | 同一冻结的并发结算、结算后释放 | 所有写入方要遵循相同规则 |
| Java 版的账单主键与条件更新 | 意外重复插入或状态冲突 | 冲突必须让扣款一同回滚 |
| Java 版的 (user_id, call_id) 唯一 | 客户端超时重发同一轮推理 | 要求客户端复用同一业务键 |

[原项目中间件](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/pkg/middleware/middleware.go#L25) 接收 X-Request-ID，[计费入口](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/dispatch/service/llm.go#L237) 则单独生成 UUID。客户端重发两次 HTTP 请求，即便跟踪头相同，也可能出现两次模型调用和两笔费用。

Java 版让 Agent 为每一轮调用生成稳定的 callId。第一次请求返回途中断网，再次发送同一 callId 和请求体，入口会返回原冻结或结算回执，`attempts = 0`。如果原调用还在处理，返回的就是 open。调用方可稍后再查。该实现没有缓存模型输出，无法凭计费回执还原回答。真正的新一轮推理使用新的 callId。

## 十一、异常处理，断流、超额和超时该怎么办

### 流中断时，上游没有返回最终 usage

[TokenUsage.finish](src/main/java/io/github/xhjiang/billing/domain/pricing/TokenUsage.java) 使用请求体和已经输出的字节数补估缺失用量。断流时输出取已报告值和估算值中较大者。若估算改变了数字，账单会标记 `usage_estimated = true`。下面是测试 streamCut 里的实际计算。

| 项目 | 数值 |
| --- | ---: |
| 请求体 2997 字节 | 向上取整 2997 ÷ 4，估为 750 个输入 Token |
| 已输出 16 字节 | 估为 4 个输出 Token |
| 费用 | 750 × 0.10 ÷ 1000 + 4 × 0.30 ÷ 1000 = 0.0762 |

字节估算会受语言、工具参数和协议开销影响。生产环境应记录估算来源，并用供应商可核验的用量进行对账。

### 上游实际费用超过预扣

另开一个账户，余额仍为 1 元，A、B 各占用 0.40 元。测试 overage 故意让 A 的实际输入远超预估，使用 `TokenUsage.chat(6000, 0, 1000)`。

| 计算 | 结果 |
| --- | ---: |
| A 应收 | 6000 × 0.10 ÷ 1000 + 1000 × 0.30 ÷ 1000 = 0.90 |
| 可动用 | 1.00 − B 的 0.40 = 0.60 |
| 实际扣款 | min(0.90, 0.60) = 0.60 |
| 未收差额 overage | 0.90 − 0.60 = 0.30 |
| 结算后 | 余额 0.40，B 仍冻结 0.40，可用 0.00 |

这条规则保证用户不透支，也不挪用 B 的冻结。平台仍可能少收 0.30。差额流水只记录事实，后续是否追收要由业务决定。若产品承诺每次消费不能超过用户设置的硬上限，还需在推理前和流式输出期间执行额外的预算控制。

### 请求进程崩溃，冻结怎么办

[Go 清理任务](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/billing/service/hold.go#L455) 默认每分钟巡检，筛选超过 10 分钟的 open 记录，单次最多 1000 条，跳过本进程标记为活跃的请求。长时间推理和多实例部署需要额外考虑其他进程仍在运行的情况。

Java 版提供三个操作，由外部任务决定何时执行。模块没有内置后台清理线程。

| 操作 | 使用条件 | 后续是否还能结算 |
| --- | --- | --- |
| release | 已确认无用量，例如所有候选都明确拒绝 | 否，进入 released 终态 |
| expire | 超过时间边界，外部已确认没有活跃租约 | 可以，按迟到结算处理 |
| settle | 有可用的最终用量或允许使用估算 | 首次成功后重复调用返回原结果 |

例如旧请求冻结 0.40 后超时，余额 0.40 被新请求全部冻结。旧请求迟到应收 0.128，此时可动用为 0，实扣为 0，差额为 0.128。新请求的额度不受影响。

若调用超时且上游是否计费未知，保留 open，核对用量后再处理。若数据库结算时报错，已知回滚时用原 requestId、原用量、原完成时间重试结算。遇到提交结果不明确时先查询原状态，避免再次调用模型。

## 十二、企业级网关还要补哪些能力

### 先看两个容易漏掉的并发和异常分支

[原版 ReleaseHold](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/billing/service/hold.go#L418) 直接按状态更新冻结。[结算末尾](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/billing/service/hold.go#L388) 做了条件更新，但只检查数据库错误。若有独立释放方在结算读到 open 之后抢先改成 released，结算更新可能影响 0 行。Java 版让释放、过期和结算都先获取账户锁，并要求最终更新恰好一行。测试 closeRace 和 rollback 分别覆盖终态竞争与事务原子性。

原版 [结算失败记录 billing_failed](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/dispatch/service/llm.go#L769)，[收尾逻辑](https://github.com/ai-dashboad/ai-panel/blob/4d6ffd415f00504352133b5a89a7168929a90bbf/backend/app/dispatch/service/limits.go#L216) 可能继续释放未关闭的冻结。Java 版对未知结果保留冻结，方便事后核对。若进程在收到用量后、写库前崩溃，仍需要独立的用量凭证才能完整恢复。

### 从学习项目走向生产环境

| 问题 | 当前实现 | 上线时应补充的措施 |
| --- | --- | --- |
| 价格变化 | 预扣时快照，完成时选峰谷 | 保留价格版本、币种、合同折扣和调账审批依据 |
| 结算补偿 | 同一 requestId 可重复结算 | 持久化供应商请求号与用量事件，消费端幂等。账务事件和 outbox 在同一事务落库 |
| 长流与进程崩溃 | 允许超时和迟到结算 | 跨实例租约、心跳、过期扫描、对账队列和人工处置 |
| Agent 多轮推理 | 每个 callId 独立结算 | 以 runId 汇总预算，在并发分支启动前原子占用剩余额度 |
| 外部工具副作用 | 已经开始输出后禁止自动切换 | 工具执行端按业务操作号做幂等，单独处理退款、下单等操作 |
| 热点用户和共享成本池 | 账户行串行，池内单行原子累加 | 监控锁等待、活跃冻结数和事务时长。压测后再决定是否维护冻结合计、拆分成本池 |
| 成本核对 | [四条对账 SQL](db/reconcile.sql) | 核对供应商明细、估算比例、未收差额、持久化失败和异常重试次数 |

接入 Spring Boot 时，可以把 [PostgresLedger](src/main/java/io/github/xhjiang/billing/infrastructure/postgres/PostgresLedger.java) 的连接工厂替换为 `dataSource::getConnection`。当前实现自己控制提交与回滚。若改为 Spring 管理事务，将预扣和结算分别放入短事务方法，统一使用受 Spring 管理的连接。避免给整个网关入口加上覆盖模型推理的长事务。

## 十三、Java 并发测试，怎么验证真的只扣一次

先在项目根目录运行以下命令。测试使用 `CountDownLatch` 等待线程准备完成后统一放行，通过 `Future` 获取执行结果，并检查最终账本。任意断言失败都会以非零状态退出。

```bash
bash run.sh demo
bash run.sh test
```

[LedgerContractTest](src/test/java/io/github/xhjiang/billing/contract/LedgerContractTest.java) 在 JUnit 5 中逐例运行 12 组共享场景。未设置 `BILLING_TEST_URL` 时 Maven 运行 12 组内存测试和 6 项领域与重试测试，跳过 12 组 PostgreSQL 测试。配置专用测试库后会执行全部 30 项。报告在 `target/surefire-reports/`。

```bash
mvn clean test
mvn -Dtest=MemoryLedgerTest#repeatedDelivery test
```

纯 JDK 入口 [BillingChecks](src/test/java/io/github/xhjiang/billing/scenario/BillingChecks.java) 和 JUnit 共用[计价场景](src/test/java/io/github/xhjiang/billing/scenario/PricingScenarios.java)、[账本场景](src/test/java/io/github/xhjiang/billing/scenario/LedgerScenarios.java)与[网关场景](src/test/java/io/github/xhjiang/billing/scenario/GatewayScenarios.java)。`bash run.sh test` 默认运行 12 组内存场景。若设置了数据库变量，还需要在 `CLASSPATH` 中提供 PostgreSQL JDBC 驱动。

| 测试方法 | 场景 | 关键断言 |
| --- | --- | --- |
| prices | 缓存、峰谷价、倍率、字节换算 | 预扣 0.40，实收 0.128 |
| competingCalls | 余额 1.40，12 个不同请求并发预扣 0.40 | 3 个通过，9 个拒绝，剩余可用 0.20 |
| repeatedDelivery | 同一 callId 并发预扣 32 次，再并发结算 32 次 | 预扣与结算各生效 1 次，账单 1 条，余额 0.872 |
| overage | A 超额，B 仍在执行 | 实扣 0.60，差额 0.30，B 冻结保持 0.40 |
| lateSettlement | 冻结到期后迟到结算 | 不挪用新请求的额度 |
| closeRace | 释放与结算同时执行 | 恰好一个操作生效，余额、状态、账单一致 |
| rollback | 写账后故意抛异常 | 账户、账单、冻结和差额回滚，之后可以正常结算 |
| failover | 首次限流，第二次成功，客户端再重发 | 一笔账，重发不调用模型，全部失败时释放 |
| streamCut | 已经发出 16 字节后断流 | 费用 0.0762，不调用后备模型 |
| retriesAndIsolation | 同键换参数、跨用户、新一轮调用 | 冲突请求拒绝，用户隔离，每轮独立结算 |
| unknownFailure | 供应商结果未知 | 冻结保留，客户端重发不再推理 |
| parallelSettlement | 同账户两笔都超出预估 | 总实扣 0.80，余额 0，总差额 1.00 |

### 用真实 PostgreSQL 验证多连接并发

内存测试能验证 Java 分支和金额计算。数据库的行锁、提交可见性、约束和回滚需要在实际数据库执行。安装 Docker Compose 后运行下面两条命令。第一次运行需要拉取镜像和 Maven 依赖。

```bash
docker compose up --abort-on-container-exit --exit-code-from checks
docker compose down
```

[compose.yaml](compose.yaml) 启动临时 PostgreSQL 17 实验库，自动执行 [schema.sql](db/schema.sql)，通过 Maven 在 JDK 17 中运行测试。数据库不向宿主机发布端口，数据位于临时内存文件系统中，停止容器后清空。成功时应能看到“PostgreSQL 全库对账通过”，且 checks 容器以状态码 0 退出。

也可创建独立空白实验库，先执行建表脚本，设置 `BILLING_TEST_URL`、`BILLING_TEST_USER` 和 `BILLING_TEST_PASSWORD`，再运行 `mvn test`。测试会创建账户、冻结和消费记录并检查全库，请使用专用测试库。

### 如何读懂对账结果

[reconcile.sql](db/reconcile.sql) 中四条查询都应返回零行。第一条找出状态与账单、差额流水不匹配的请求。第二条检查在途冻结是否超过余额。第三条比较累计消费和用户账单之和。第四条核对共享成本池与全部账单基础成本之和。

建议在 IDEA 的 repeatedDelivery 里先观察 `applied`，再看 `tx.findByRequestId` 读取的状态，最后检查 `snapshot`。即使把调用次数从 32 改为更多次，真正需要保持的条件仍然是同一笔调用只产生一张账单，到账金额与账单相符，剩余余额可以解释每一笔在途冻结。
