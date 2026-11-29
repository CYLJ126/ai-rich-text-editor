# 第 5～6 步：异步派发与最小生成闭环

> S3-03 已接一个默认关闭的真实领域写工具：批准及当前 Attempt／租约门控与领域写入同物理事务，领域防重和工具结果分层保存；结果丢失保持
> UNKNOWN，不重发。写快照 v3 需统一升级节点，自动／人工结果核对待
> S3-04／05，见 [写工具说明](../implementation/tools/tool-write.md)。

> S3-01 增补：内部 TOOL 审批等待与决定事务已实现，批准才产生原子 DISPATCH，通用取消同步关闭 PENDING。
> S3-02 已接入公开本人确认／独立审批、当前宿主权限及页面，网关在适配器前重验批准事实和当前 Attempt；S3-03
> 领域写扩展见前述增补。部署、开关及期限限制见
> [审批事务说明](../implementation/tools/tool-approval.md)。

> 2026-10-17 TOOL 设计关联：[AI TOOL 需求及设计](../../../../docs/design/ai/ARTE%20AI%20工具.md)规划在本执行基础上新增
> TOOL
> 准入与按能力派发。当前 AdmissionInvocationCoordinator／GenerationDispatcher 仍限制生成输入，不能直接受理工具。单次工具计划复用
> Invocation／Attempt、Outbox、结果、事件及 fencing，审批等待须新增非终态并在获批前不创建 Attempt；免费工具不产生虚构模型费用。工具聊天由独立
> ToolChatRun 协调子 Invocation，不把多次业务操作合并为单次模型 Attempt。本说明的已实现保证和测试记录仅适用于各自原验收范围，本次未实现
> TOOL。
> TOOL 评审修订 V0.2：专项 §6.7 将 Run 额度、账户预留、Attempt 和派发事实规定为同库短事务，免费派发使用明确 FREE 分支；§8.8
> 将业务结果核对与费用核对分离。首版同构执行节点，§13.7 要求按 workClass 和容量领取，当前 claim／Worker 仍须扩展；§14.5
> 的性能指标是待压测目标，当前实现和历史测试不证明达到。
> S2-01 实施同步：MybatisExecutionPersistence.prepareDispatch 已增加无预算引用 TOOL 的 FREE 分支，GenerationDispatcher 显式传
> Charge。
> FREE 同样原子创建 Attempt／派发事实并检查领取、取消和期限，不生成预算预留；旧收费命令及预算不足语义保持。尚无 TOOL
> 受理／网关执行入口，
> 分类领取／容量与 Run
> 预算仍待后续。当前实现及验证范围见 [TOOL 实施记录 §9](tools/tool-implementation.md#9-s2-01freecharge-原子派发准备)。
> S2-02 实施同步：内部 DefaultToolGateway 已完成本地只读固定调用、Schema、显式宿主授权、取消／期限及输出检查；不接管
> Worker、租约或终态事务。
> 双开关开启且宿主提供 ToolExecutionAccess 才装配网关和有界执行线程池；未提供端口时仍可只部署工具管理，不生成允许执行的授权器。
> 新网关没有接入当前生成派发器，TOOL 受理／快照及 Worker
> 闭环仍待后续；详见 [TOOL 实施记录 §10](tools/tool-implementation.md#10-s2-02本地只读-tool-网关)。

S2-04 实施同步：内部本地免费只读 TOOL 已接入 `InvocationDispatchWorker` 与通用协调器，按权威 Invocation.kind 路由到
`ToolDispatcher`；复用原快照、FREE 原子准备、ToolGateway、结果字节及终态事务，处理完成后才 ACK。 三个开关及显式
ToolAdmissionAccess／ToolExecutionAccess 齐备后装配，可独立于 ModelGateway／模型定义／费率／预算启用。 自动消费仍由
worker-enabled 控制，默认不启动；本批不开放公开 TOOL HTTP，不实现分类容量、自动重试或完整查询／取消及恢复产品。
已部署的生成限流／计费及受理行为保持，缺 TOOL 派发器不会把工具工作项落为生成失败。
完整范围及验证见 [TOOL 实施记录 §12](tools/tool-implementation.md#12-s2-04tool-worker-派发及完成)。

已实现 Service 层完整链路：创建会话 → ChatService.submit 可靠受理 → Worker 领取 DISPATCH Outbox →
Attempt／预算预留／发送标记 → ModelGateway 单次生成 → 输出事件／结果字节 → 耐久终态 → 预算结算 → 状态、结果及事件重放查询。新增运行实现均在
`com.arte.ai`，复用前 4 步的控制面、字节存储及受控连接。

**图 1：会话创建与可靠受理**

```mermaid
flowchart TB
    Create["ConversationService.create"] --> Chat["ChatService.submit"]
    Chat --> Context["ContextService.assemble<br/>组装实际输入快照"]
    Context --> Submit["InvocationCoordinator.submit<br/>授权、配置校验及幂等检查"]
    Submit --> Snapshot["ContextSnapshotStore.put<br/>保存快照字节"]
    Snapshot --> Accept["ExecutionStore.accept<br/>Invocation、Turn、会话版本、事件<br/>及 DISPATCH Outbox 原子提交"]
    Accept --> Receipt["返回 AcceptedExecution<br/>异步派发接图 2"]
```

**图 2：异步派发与单次模型交互**

Worker 为 `InvocationDispatchWorker`，协调器由 `InvocationCoordinator`／`GenerationDispatcher` 处理。仅首次派发进入模型；重复领取的恢复分支见图
4。处理期间分别调用 `renewClaim` 和 `renewLease` 续租。

```mermaid
sequenceDiagram
    participant W as Worker
    participant C as 协调器
    participant S as 执行／预算存储
    participant G as ModelGateway
    participant A as 供应商适配器
    participant H as 连接／协议
    participant M as 外部模型
    W->>S: claim(DISPATCH)
    W->>C: dispatch（已领取消息）
    C->>S: validateClaim，读取权威状态
    Note over C,S: 重新授权，复核绑定、快照及期限
    C->>S: createAttempt → reserve → markDispatch
    C->>G: generate（单次订阅）
    G->>A: mapRequest
    G->>H: acquire → exchange
    H->>M: HTTP／SSE 请求
    M-->>H: 同次交互的响应流
    H-->>A: 协议响应帧
    A-->>C: mapStream → GenerationSignal（接图 3）
    Note over G,H: 结束、异常或取消时 release
```

**图 3：输出、耐久终态与预算结算**

图 2 的增量顺序保存为事件；结束信号提交终态。预检失败使用 `CompleteBeforeAttempt`；预算不足则在已创建 Attempt
上提交已知失败，均不调用模型。

```mermaid
flowchart TB
    Signal{"GenerationSignal"} -->|"Delta"| Events["ExecutionEventStore.appendBatch<br/>保存有界输出批次"]
    Signal -->|"Result／Failure"| Validate["校验输出、用量及副作用事实"]
    Validate --> Results["ExecutionResultStore.put<br/>有结果时先保存完整／部分字节"]
    Results --> Commit["ExecutionStore.commitCompletion<br/>终态、结果引用、事件及 EVENT Outbox 原子提交"]
    Commit --> Cost{"预算预留与费用事实"}
    Cost -->|"结果已确认、用量完整"| Charged["settle(SETTLED)<br/>按固定费率结算"]
    Cost -->|"证明未发送"| Released["settle(RELEASED)<br/>释放预留"]
    Cost -->|"用量缺失或结果不确定"| Pending["settle(PENDING_RECONCILIATION)<br/>保留 held"]
    Charged --> Ack["acknowledge(DISPATCH)"]
    Released --> Ack
    Pending --> Ack
    Cost -->|"无预留"| Ack
```

**图 4：重投恢复与授权查询**

结算或基础设施故障时不 ACK，租约到期后重新领取。恢复只依据耐久记录，不重发结果不确定的模型请求；查询使用新的当前可信上下文。

```mermaid
flowchart TB
    subgraph Recovery["重投恢复"]
        Worker["pollOnce → dispatch<br/>读取权威 Invocation"] --> State{"已有执行状态"}
        State -->|"已结束"| Settle["仅恢复预算结算<br/>成功后 ACK；不再调用模型"]
        State -->|"Attempt 租约仍有效"| Wait["不 ACK，等待重领"]
        State -->|"Attempt 租约已失效"| Stop["ExecutionStore.stopExpired<br/>未发送为 INTERRUPTED<br/>可能发送为 UNKNOWN"]
        Stop --> Settle
        State -->|"未创建 Attempt"| First["进入图 2 的首次派发"]
    end
    subgraph Query["当前 ai:read 授权与 owner 隔离"]
        Auth["重新校验当前可信上下文"] --> Status["ExecutionControl.status<br/>读取权威 Invocation"]
        Auth --> Result["ExecutionEventService.result<br/>按权威 ResultRef 读取结果字节"]
        Auth --> Replay["ExecutionEventService.replay<br/>排他游标、单页有界重放"]
    end
    State -. "查询独立授权，读取同一耐久记录" .-> Auth
```

S2-05 在此基础上复用状态／结果／批量快照／事件及 SSE，并新增 TOOL 停止入口与当前读取／控制资格。 TOOL Worker
检查耐久取消标记并传播停止意图；进入业务后未确认停止时仍保留 UNKNOWN。 结果已保存但终态未提交时，重领只校验并关联同一
Attempt 的结果；无可信结果不重发，坏结果保留故障，不以 Publisher 完成当作已处理。 读取／停止不要求模型、预算或仍可新调用；公共平台提供相应当前身份／空间／RBAC
适配，缺端口拒绝工具访问。
范围、事务边界及验证见 [TOOL 实施记录 §13](tools/tool-implementation.md#13-s2-05查询取消与本地恢复)
；未实现公开 TOOL 提交、分类容量或 S3 外部业务核对。

S2-06 实施同步：分类调度默认关闭。显式部署 `scripts/arte-ai-dispatch-scheduling-migration.sql`，停止旧受理／消费者并排空旧
DISPATCH 后， 统一启用 `arte.ai-execution.scheduling.enabled`，并使 concurrency 与类别槽位总数一致。生产新增 TOOL 受理要求该门槛，
Worker 按类别／空间轮转领取，并在数据库仲裁类别、空间和提供者许可；原生成预算／模型限流保持。
队列准入、原排队期限、取消／终态释放及同构清单门控已接入，OUTCOME_CHECK 仅保留槽位，不冒充已有业务核对。
详见 [TOOL 实施记录 §14](tools/tool-implementation.md#14-s2-06分类容量与排队)。未执行业务数据库部署、真实多节点或生产性能验收。

## 实现分工

| 实现                           | 责任                                                                                             |
|--------------------------------|--------------------------------------------------------------------------------------------------|
| `DefaultInvocationCoordinator` | submit 仍委托生成受理；dispatch 按权威 kind 路由到已装配的生成／TOOL 派发器                      |
| `GenerationDispatcher`         | 核验领取、重新授权、复核固定绑定与快照，创建单次 Attempt，预留、发送、续租、保存输出、结束及结算 |
| `ToolDispatcher`               | 原 TOOL 快照、当前免费资格、FREE 原子准备、单次网关、有界结果及终态提交；重复领取不重发          |
| `InvocationDispatchWorker`     | pollOnce 领取并发容量以内的消息，续租、处理后 ACK；支持 Spring 生命周期和显式自动轮询            |
| `DefaultExecutionControl`      | status 在当前 ai:read 授权下读取权威 Invocation                                                  |
| `DefaultExecutionEventService` | result 按权威 ResultRef 读取完整／部分结果；replay 读取有界单页事件                              |
| `AiExecutionConfiguration`     | 独立开关、协调器替换、读取服务及 Worker 装配；缺少前置组件时启动失败                             |

## 开启及测试入口

先完成 [受理配置](admission-implementation.md) 和 [生成配置](generation-implementation.md)，手动执行建表脚本并通过
`BudgetAccountInitializer.initialize` 初始化账户。本步没有新增表，也不会在启动时执行 DDL 或初始化账户。预算初始化仍需要可信上下文及
ai:budget:admin 权限。

在已有配置上增加 [执行配置示例](../../examples/ai-execution.yml)。三个功能开关分别为 `arte.ai.enabled`、
`arte.ai-generation.enabled`、`arte.ai-execution.enabled`。执行开关默认关闭；开启后注册完整协调器和读取服务，替代仅受理的协调器。

本仓库已将完整参数接入 `backend/profile/app.properties`
，可复制的版本见 [app.properties.example](../../../profile/app.properties.example)。Maven dev profile 将参数过滤到
`classpath:ai/config/application.properties`，已有的 `application-ai.yml` 自动导入该运行时文件；修改参数后需要重新构建资源。不要仅在
Maven 参数文件中新增未被运行时模板引用的字段，也不要同时叠加两份不同的固定配置列表。

`ARTE_DEEPSEEK_API_KEY` 配置在实际 Java 进程的环境中。本机 zsh 可在 `~/.zshenv` 中配置并通过新终端或 `source ~/.zshenv`
加载；从该终端启动应用。已有 IDE 进程不会自动获取变量，需设置其 Run/Debug Configuration 的 Environment
variables，或从已加载变量的终端重启 IDE。部署时使用服务／容器环境注入。参数文件及构建资源仅保存环境变量名称／引用，旧 Spring
AI 的 DeepSeek Key 也改为该环境变量引用。

参数中的 `example-user`／主体与空间标识、费率均为测试示例。真实登录须将 subject-name 与 Authentication.getName ()
对应，主体／空间与预算 owner 保持一致；数据库预算账户仍需显式初始化。

`arte.ai-execution.worker-enabled=false` 默认保持手动消费，装配阶段不访问数据库或供应商。集成测试可在 submit 成功后调用
`InvocationDispatchWorker.pollOnce()`，然后用 **新建的当前可信上下文**调用 `ExecutionControl.status`、
`ExecutionEventService.result`、`replay`。不要为读取重用已经过期的原执行上下文。Mono 是冷执行，测试订阅后才运行；`block`
仅用于测试入口，HTTP 事件线程返回 Mono／Flux。

需要后台消费时设置 `worker-enabled=true`，Spring 启动 Worker 自动轮询。此时会访问数据库，且有已受理任务时会调用所配置的模型。Worker
停止会取消本次订阅并停止轮询；没有耐久取消命令就不会伪造 CANCELLED 终态，遗留任务在租约失效后恢复。

`pollOnce()` 返回本批尝试处理的消息数量；消息处理失败会记录安全错误分类并保留未 ACK 的记录，因此返回数量不表示成功生成数量。业务完成以
status 为准。

### 手动初始化、派发与真实模型联调

提供了 `AiManualIT`，从 `backend/profile/app.properties` 只读取 `spring.datasource.druid.app.*` 物理数据源参数，AI
参数使用过滤后的 `ai/config/application.properties`，只装配物理 appDataSource 与AI 组件。本地 profile 是 Maven 构建参数，不能直接作为
AI 运行配置覆盖列表；例如 bindings 的嵌套 capability 在资源过滤时补齐。修改 profile 中的 AI 参数后，先通过 Maven
`test-compile` 重新生成资源再运行 IDE 测试。它不使用 arte-app 默认的 H2 测试配置，不依赖先启动完整应用，不执行建表脚本。IT
后缀不被默认 Surefire 单元测试扫描，需明确选择方法运行。

在 IDE 中将 Working directory 设置为 `backend/arte-app`，配置进程环境变量 `ARTE_DEEPSEEK_API_KEY`，然后分别运行：

| 方法                    | 实际动作                                                                                                                                                                 |
|-------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| initializeExampleBudget | 使用当前配置的空间及 zhangsc 测试身份申请 ai:budget:admin，调用 BudgetAccountInitializer.initialize("example-budget", context)；重复执行不清空 held／charged，不调用模型 |
| dispatchOneBatch        | 调用 Worker.pollOnce 并等待完成；没有待派发消息返回 0。会消费该数据库中的一批 DISPATCH，可能包含其他主体的任务                                                           |
| submitTextAndDispatch   | 初始化预算 → 创建新会话 → 提交文本 → 手动领取，直到本次调用结束 → 查询状态和模型结果；会写入真实数据库并调用真实模型                                                     |

默认测试名称为 `zhangsc`；更换名称可设置 JVM 参数 `-Darte.ai.manual.subject=你的用户名`，仍须匹配固定
grants。这里构造已认证身份仅用于本地测试；生产入口必须从真实认证上下文取得身份，不能接受客户端自报用户名来创建已认证对象。

从项目根目录运行初始化方法：

```bash
mvn -o -f backend/pom.xml -pl arte-app -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  -Dslf4j.provider=ch.qos.logback.classic.spi.LogbackServiceProvider \
  '-Dtest=AiManualIT#initializeExampleBudget' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

需要手动派发时，将选择器改为 `AiManualIT#dispatchOneBatch`；完整联调改为 `AiManualIT#submitTextAndDispatch`。不要仅调用
Mono 方法而不订阅；本测试使用 block 等待实际执行完成，正式响应式入口应返回组合后的 Mono／Flux。

| 配置                        | 默认值／约束                                                      |
|-----------------------------|-------------------------------------------------------------------|
| concurrency                 | 4，范围 1～32；每实例最多领取可立即执行的数量                     |
| poll-interval               | 1s，范围 100ms～1m；每批结束后等待                                |
| outbox-lease／attempt-lease | 2m，范围 3s～5m；分别约每个租约的 1/3 续租                        |
| reservation-retention       | 1d，范围 1s～30d，且至少覆盖 maximum-timeout；到期不自动释放 held |

## 派发与恢复保证

Outbox 和 Attempt 使用不同的租约及 fencing token。新增 `ExecutionOutboxStore.validateClaim／renewClaim`
以数据库时钟检查完整身份，不允许已经失效的领取复活；Attempt 所有写入使用新读取的 Guard。只在存储明确返回 VERSION_CONFLICT
时有限次重新读取，模型交互不使用 Reactor retry；新的安全尝试由耐久队列分配。

每次创建 Worker 的身份唯一，不读取旧 ThreadLocal 用户或连接路由。多实例归属由数据库锁与版本仲裁；单实例也限制重复 pollOnce
重叠。生成信号只订阅一次，首个文本增量立即关闭当前窗口，后续按最多 128 条信号或 500
毫秒的一批顺序追加事件，遵守已有输出字节上限和反压。先耐久保存结果字节，再原子提交终态、引用、事件及 EVENT Outbox，最后独立结算并
ACK DISPATCH。

模型 TextDelta 另经 LiveTextNotifier 立即分发非耐久预览，独立的有界 LiveTextPublisher 负责 Redis 跨实例传输。
预览不等待上述批次提交，也不赋予事件游标；浏览器通过文字 offset 与耐久 OUTPUT 合并，最终沿 HTTP 权威结果校准。
不新增每字一次的事务、状态请求或预算处理；预览丢失时从原事件链路恢复，不重执行模型。

重投时先读现状：

- 已结束：只恢复未完成的结算，不再次调用模型。
- 已有有效 Attempt：拒绝接管发送，保留消息供后续重领。
- 已有失效 Attempt：未发送且还有尝试次数、未到截止时间、未取消时，`queueExpiredRetry` 保存 INTERRUPTED 证据并排队创建新
  Attempt；否则 `stopExpired` 收敛。可能发送的失效尝试始终 UNKNOWN。
- 未创建 Attempt 但权限、配置、快照或期限失效：耐久结束；队列中过期的调用成为 TIMED_OUT，不调用模型。

该链路提供至少一次消息处理与耐久防重。数据库无法与外部 HTTP 形成原子事务；在发送标记之后发生崩溃，即使无法判断是否实际发送，也保留
UNKNOWN，等待同次远端操作核对。普通 UNKNOWN 保留会话活跃门闩；有耐久用户停止标记的生成调用只解除聊天占用，原状态及费用仍待对账。

完整且有效的生成结果提交 SUCCEEDED。供应商明确结束但输出不完整（如 length）保存部分结果，提交
FAILED／MODEL_OUTPUT_INCOMPLETE；存储检查实际结果字节的归属、类型、完整性标志、Schema、摘要和用量，非空证据字符串不能单独证明失败。断流、超时和不确定响应提交
UNKNOWN；供应商提供部分结果时仍可通过 result 读取，并检查 result 的 partial／complete。

## 预算及读取语义

预留按实际快照 maxInputTokens 和请求 maxOutputTokens 的容量上界、固定每百万 Token 费率计算。预留成功且发送标记提交之后才订阅网关。预算不足提交已知
FAILED，不发送。

完整结果或已确认的不完整结果，且 inputTokens／outputTokens 均为供应商报告时，按固定费率结算。确定未发送的废弃 Attempt
释放预留；缺少用量或外部结果不确定时记录 PENDING_RECONCILIATION 并保留 held，不估算实际费用、不补零。终态提交后结算失败不
ACK；重投从耐久终态恢复同一个结算键，避免再次生成或重复扣费。

所有读取重新检查 ai:read、主体及空间；跨 owner 返回 AI_NOT_FOUND。尚无权威结果引用时 result 返回
AI_RESULT_NOT_AVAILABLE；已经提交引用但字节缺失属于基础设施错误。replay 保留底层排他游标、单页上限和 CURSOR_EXPIRED 语义。

## 验证及当前边界

新增完整链路测试采用 H2 MySQL 模式和真实 localhost HTTP／SSE，覆盖正常生成、重复提交／投递、多实例并发、自动轮询、慢响应续租、流中断、截断结果、缺失用量、预算不足、队列过期、失效
Attempt、防重结算恢复及读取隔离。装配测试验证默认关闭、开启后默认不轮询、缺少前置组件失败、参数及未知字段严格校验。

从项目根目录运行回归：

```bash
mvn -o -f backend/pom.xml -pl arte-ai -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  -Dslf4j.provider=ch.qos.logback.classic.spi.LogbackServiceProvider \
  '-Dtest=com.arte.ai.admission.*Test,com.arte.ai.persistence.*Test,com.arte.ai.contract.*Test,com.arte.ai.context.*Test,com.arte.core.interceptor.*Test' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

本次测试不访问当前数据库、不使用实际凭据、不调用真实供应商。实际 MySQL 锁竞争、驱动及隔离级别，以及真实供应商联调仍需部署验证。

本步新增 20 项测试（完整链路 14 项、装配 4 项、存储校验 2 项）；连同前 4 步、数据／上下文／持久化契约及拦截器回归，共 152
项通过；arte-app 编译通过。可参考 `完整链路测试` 中的实际组件装配、submit、pollOnce 和查询方式。

本阶段提供 Service 层测试入口。后续已接入会话创建／列表／详情／轮次查询及单条用户文本提交 HTTP
Controller，提交契约见 [HTTP 接口说明](../api/chat-http-api.md)
；执行状态／结果及单页耐久事件重放已接入，见 [执行查询接口](../api/invocation-http-api.md)
；授权预算账户汇总已接入，见 [预算查询接口](../api/budget-http-api.md)。耐久跨实例停止已接入，见本文末尾。 预算管理 HTTP
Controller、UNKNOWN 的远端核对、动态路由、工具仍待后续实现；reconcile 明确返回未启用错误。派发限流需要本文末尾的增量 DDL。

## 事件通知、预算结算与跨实例广播

EVENT Outbox 提交后唤醒、统一恢复扫描、耐久回放及 SSE
已接入，见 [执行 HTTP 与 SSE 接口](../api/invocation-http-api.md#sse-通知)。 预算预留与结算在各自事务中追加 BUDGET_CHANGED
和 EVENT Outbox；幂等重放不重复追加，事件失败会回滚账本。 Invocation 终态可先于结算，状态接口增加本次预留的
budgetState；RESERVED 时继续等待，取得预算处理结果后排空事件再结束。 未知费用仍待对账并保留预留。

广播可选 local/redis。Redis 复用已有 Redisson，所有节点订阅；EVENT 领取节点发布成功后 ACK，浏览器连接所在节点按耐久游标重读。
订阅恢复也触发重读，恢复 Pub/Sub 断线期间丢失的提示。Redis 不存正文或账本权威。 自动发布沿用
execution.worker-enabled；HTTP-only 节点仍订阅，订阅不会重新派发模型。 配置及迁移见接口文档；本步不新增表。

## 耐久停止生成

取消命令由 `AdmissionInvocationCoordinator.control` 授权后交给 `ExecutionStore.requestControl`。 复用操作防重表存回执与独立取消标记，和
CONTROL 事件／Outbox 同事务；未派发直接提交 CANCELLED 并 fencing。
`GenerationDispatcher` 每个活跃 Session 读取同库标记，取消模型订阅，保存部分结果，并沿用 UNKNOWN／待对账保证。 用户停止的
GENERATION／UNKNOWN／INVOCATION_CANCELLED 在完成或过期恢复时释放会话；旧版本遗留的门闩在新问题受理事务中核对并清理。
ChatHistoryLoader 验证耐久取消标记后跳过停止轮次；原部分回复保持可读，预算预留继续等待原调用的费用核对，新问题创建独立调用。
停止与完成竞争以数据库终态为准，恢复仍使用原 DISPATCH Outbox，费用故障不吞掉、不立即假报释放。
HTTP／客户端语义及当前远端核对限制见 [停止接口](../api/invocation-http-api.md#停止生成)。不需要新增 DDL。

## 派发限流与安全重试

升级已有AI 存储时，先显式执行 [限流增量脚本](../../scripts/arte-ai-dispatch-limits-migration.sql)
，再部署／重启应用。首次部署使用 [完整 DDL](../../scripts/arte-ai-ddl-mysql.sql)，不要同时执行两个脚本。应用及测试装配不会自动修改业务数据库。

`arte.ai-execution.dispatch-limits` 默认启用，所有连接同一数据库的 API／Worker 实例共享并发和频率额度；`concurrency`
仍是单实例批量执行上限。修改 `backend/profile/app.properties` 中同名 Maven 参数后重新生成资源；公共默认值位于
`profile/common.properties`，示例见 `profile/app.properties.example`，也可使用 Spring 环境属性覆盖。

| 维度   | 并发上限 | 每窗口请求数 | 作用域                                            |
|--------|---------:|-------------:|---------------------------------------------------|
| global |       16 |          120 | 同数据库的 AI 派发                                |
| tenant |        8 |           60 | tenantId，跨工作空间及主体                        |
| user   |        2 |           20 | tenantId + subjectId，跨工作空间                  |
| model  |        8 |           60 | connection.id + remoteOperation，跨绑定版本与租户 |

窗口默认为 `1m`；这是按数据库时钟记录起点的固定窗口，窗口边界可有突发。并发 Permit 在预留预算和 `markDispatch` 前获得，跟随
Outbox 同事务续租，结束／失败／取消释放；崩溃后过期回收。过期 Worker 无法释放新 token 的 Permit。排队不占并发和预算，拒绝不消耗频率额度，成功获
Permit 的每个 Attempt 计入频率。

超限时 Invocation 为 QUEUED，Outbox 清除当前 Worker 并设置下次可领取时间，不 ACK、不启动
Attempt。延迟不超过原截止时间；后续仍重新校验授权、绑定、输入快照及预算。当前前端已支持 QUEUED 状态和停止按钮。

重试参数位于 `arte.ai-execution.retry`：`max-attempts=3`（包含首次）、`initial-backoff=1s`、`max-backoff=10s`
。最大尝试次数取受理记录与当前服务配置的较小值；HTTP 聊天入口从服务端配置写入，不接受客户端自报。指数退避使用稳定的 80%～100%
jitter，以数据库时钟将 notBefore 和失败 Attempt／QUEUED 同事务保存在耐久 RetrySchedule 中；配置缩短退避、重启或消息重投不会提前旧重试，不延长原截止时间。

只有 `retryable=true + certainty=KNOWN + sideEffect=NONE` 且没有任何输出／部分结果、未取消、有剩余次数与时间的失败才重试。目前包括
HTTP 429 明确拒绝、本地连接容量不足，以及崩溃后能证明 NOT_STARTED 的尝试。401 等永久拒绝结束 FAILED 并释放预算；HTTP
5xx、发送后超时／断流、未知结果保留 UNKNOWN 及待核对预算，不自动重发。

同一个 Invocation 和 Turn 保持原身份，每次重试有独立 Attempt、fencing、remoteRequestId、预算预留及完成键。失败 Attempt 和
QUEUED 原子写入，预算以 `PROVEN_NO_EXECUTION`（存储再次检查持久失败证据）释放后才允许下一次
Attempt。崩溃发生在排队与释放之间时，重领先恢复释放再重试；有耐久取消标记的排队调用不会继续发送。

用隔离 H2 和本地 HTTP 服务测试：429→成功、耗尽、401／503、排队停止、限流恢复、发送前崩溃重试，及两个存储实例的四维限流竞争、拒绝不计数、Permit
续租与 fencing、旧 Outbox ACK 拒绝。测试不访问真实模型或业务数据库。
