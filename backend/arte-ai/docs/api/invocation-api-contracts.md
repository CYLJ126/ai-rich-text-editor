# AI 调用接口契约

> 2026-10-17 TOOL 设计关联：[AI TOOL 需求及设计](../../../../docs/design/ai/ARTE%20AI%20工具.md)作为本项目新增 TOOL
> 功能基线。现有
> ToolGateway.invoke (GatewayCall<ToolInvocation>) 和 BusinessToolAdapter 已有类型化方法，但目录、绑定管理、TOOL
> 受理／派发和聊天循环尚无完整实现。计划以统一协调链路接入单次工具，使用 ToolResult 保留最终副作用与错误事实；人工等待和多步
> Run 分别扩展对应状态与契约，不向 Gateway 增加模型继续决策职责。本说明现有接口不因文档更新自动获得新能力。
> TOOL 评审修订 V0.2：专项 §4.6 列出本地目标、免费派发、子预算、审批状态、Turn 与 Outbox
> 的契约变更。ToolOutcomeQueryAdapter／核对证据提交是计划端口，不能把当前 invoke 或生成账单核对用作工具结果确认；所有新状态、计划和证据须通过版本化白名单与当前授权。
> S1-03 已完成本地／远端目标契约及编码兼容：ResolvedBinding.target 为唯一执行位置，本地目标只用于 TOOL；GatewayCall 还要求
> ToolInvocation 和已有耐久派发身份。原生成路径、费用预留和状态机未放宽；本批不提供 TOOL 受理、免费派发或实际适配器执行。
> S2-02 实施同步：已实现内部 DefaultToolGateway，复用 S1 固定绑定及 Schema、S2-01 FREE 准备后的调用契约；当前只处理本地免收费只读工具。
> 通过 ToolExecutionAccess 重新授权后，向 BusinessToolAdapter.invoke (LocalToolCall) 传递固定配置及当前权限；旧执行方法只兼容空配置。
> 网关 Publisher 只允许一次订阅，不重试、不写执行／预算状态；进入适配器后的异常或无效结果保守为 UNKNOWN。宿主授权与真实领域工具尚未接线，
> 不代表已有 TOOL HTTP／Worker
> 闭环。验证及装配边界见 [TOOL 实施记录 §10](../history/tools/tool-implementation.md#10-s2-02本地只读-tool-网关)。

适用于 `com.arte.ai`。第 1～3
步的固定配置、字节存储及可靠受理已实现，详见 [受理实现与使用](../history/admission-implementation.md)
。第 4 步的 ModelGateway、DeepSeek 供应商适配及受控 HTTP／SSE
交互已实现，详见 [单次模型交互](../history/generation-implementation.md)
。第 5～6 步的
Worker、派发与终态协调、预算生命周期、状态／结果／事件重放及完整生成测试已实现，详见 [异步执行与测试入口](../history/execution-implementation.md)
。会话创建／列表／详情／轮次查询和单条用户文本提交 HTTP API 已接入；消息提交见 [HTTP 接口说明](chat-http-api.md)
，执行状态／结果及单页事件重放见 [执行查询接口](invocation-http-api.md)，账户汇总见 [预算查询接口](budget-http-api.md)。实时
watch、耐久控制及远端核对尚未实现。

S2-03 的内部 `ToolAdmissionService` 已由 S2-04 接入 TOOL Worker 链路：同库可靠受理 → 原固定快照／当前资格 → FREE
原子准备 → ToolGateway → 结果字节 → 终态／事件 → Worker ACK。通用协调器按权威 kind 路由，原生成 submit 语义不扩展为 TOOL。
`arte.ai.enabled`、`arte.ai-tool.enabled`、`arte.ai-execution.enabled` 三开关及显式宿主 `ToolAdmissionAccess`、
`ToolExecutionAccess` 齐备时才装配；只启用 TOOL 不需要模型网关／费率／预算配置。worker-enabled 仍独立控制自动消费。 公开 TOOL
提交仍未开放；S2-05 查询／快照／事件复用通用 Invocation HTTP，新增 `/ai/tool/cancelToolInvocation`。 ToolInvocationAccess
复核当前读取／控制资格，公共平台已有稳定身份／空间／RBAC 适配；缺端口时拒绝工具访问。 新调用的真实受理／资源权限及领域适配仍须由组合模块提供，不能直接绑定客户端
ExecutionContext。 本批不部署数据库或开启
TOOL。范围与验证见 [TOOL 实施记录 §13](../history/tools/tool-implementation.md#13-s2-05查询取消与本地恢复)。

S2-06 实施同步：分类调度默认关闭。显式部署 `scripts/arte-ai-dispatch-scheduling-migration.sql`，停止旧受理／消费者并排空旧
DISPATCH 后， 统一启用 `arte.ai-execution.scheduling.enabled`，并使 concurrency 与类别槽位总数一致。生产新增 TOOL 受理要求该门槛，
Worker 按类别／空间轮转领取，并在数据库仲裁类别、空间和提供者许可；原生成预算／模型限流保持。
队列准入、原排队期限、取消／终态释放及同构清单门控已接入，OUTCOME_CHECK 仅保留槽位，不冒充已有业务核对。
详见 [TOOL 实施记录 §14](../history/tools/tool-implementation.md#14-s2-06分类容量与排队)。未执行业务数据库部署、真实多节点或生产性能验收。

## 1. 最小生成链路

```text
ChatService → ContextService → InvocationCoordinator.submit
                                  ↓ 受理记录＋DISPATCH Outbox 提交
InvocationDispatchWorker.pollOnce → InvocationCoordinator.dispatch
          → 领取 Attempt／预算预留／发送标记耐久提交
          → ModelGateway.generate(GatewayCall<GenerationRequest>)
          → GenerationProviderAdapter／ProtocolAdapter／ConnectionRuntime
          → 输出保存／结果字节保存／终态与结果引用提交／预算结算

ExecutionControl.status／ExecutionEventService.result、replay → 当前授权下查询
```

```mermaid
flowchart TB
    subgraph Admission["可信入口与可靠受理"]
        Chat["ChatService"] --> Context["ContextService<br/>组装实际输入快照"]
        Context --> Submit["InvocationCoordinator.submit"]
        Direct["可信应用<br/>独立组装 InvocationSubmission"] --> Submit
        Submit --> Accept["受理记录＋DISPATCH Outbox<br/>原子提交"]
        Accept --> Receipt["返回 AcceptedExecution"]
    end

    subgraph Execution["异步 Worker 与单次模型交互"]
        Worker["InvocationDispatchWorker.pollOnce<br/>ExecutionOutboxStore.claim(DISPATCH)"] --> Dispatch["InvocationCoordinator.dispatch<br/>GenerationDispatcher"]
        Dispatch --> Guard["核验租约／fencing、领取 Attempt<br/>预算预留、发送标记耐久提交"]
        Guard --> Gateway["ModelGateway.generate"]
        Gateway --> Adapter["GenerationProviderAdapter<br/>请求及响应语义映射"]
        Adapter --> Protocol["ProtocolAdapter<br/>协议交换"]
        Protocol --> Connection["ConnectionRuntime<br/>连接、凭据及出口约束"]
        Connection --> Remote["外部模型"]
        Remote -. "同次交互的响应，经连接及协议返回" .-> Adapter
    end

    Accept -. "可恢复派发" .-> Worker
    Adapter -. "GenerationSignal，由 Coordinator 处理" .-> Signals{"增量或结束事实"}
    Signals -->|Delta| Events["ExecutionEventStore<br/>保存有界输出批次"]
    Signals -->|Result / Failure| Validate["校验输出及错误／用量事实"]
    Validate --> Results["ExecutionResultStore<br/>保存完整或部分结果字节（如有）"]
    Results --> Terminal["ExecutionStore<br/>终态＋结果引用＋事件／Outbox 原子提交"]
    Terminal --> Budget["BudgetService<br/>已知费用结算，未知费用待对账"]

    subgraph Access["当前授权下查询、控制与观看"]
        Control["ExecutionControl"] -. "状态查询" .-> Terminal
        Control -. "耐久控制命令（待实现）" .-> Command["InvocationCoordinator.control"]
        Command -. "跨实例通知／运行取消信号" .-> Dispatch
        Watching["ExecutionEventService"] -. "replay 游标重放<br/>watch 待实现" .-> Events
        Watching -. "权威状态及结果引用" .-> Terminal
        Watching -. "授权后的结果读取" .-> Results
    end
```

独立调用可由可信应用组装 InvocationSubmission，不必创建会话。入口不能绕过 Coordinator 调用 Gateway。

| 接口                                        | 方法契约                                                        |
|---------------------------------------------|-----------------------------------------------------------------|
| InvocationCoordinator                       | submit、dispatch、reconcile、control                            |
| ModelGateway                                | generate，同次订阅返回增量及结果／失败事实                      |
| ProviderAdapter                             | providerId、kind、capabilities、mapRequest、mapResult、mapError |
| GenerationProviderAdapter                   | mapStream，生成专用流映射                                       |
| ProtocolAdapter                             | definition、exchange，内部协议／SDK 类型保留泛型                |
| ConnectionRuntime                           | acquire、release、invalidate，以及实例内 Lease                  |
| CapabilityCatalog                           | resolve、discover、validate                                     |
| BindingManager／ConnectionManager           | 解析固定版本的运行配置                                          |
| ContextService                              | assemble、find                                                  |
| ChatService／AiActionService                | submit、regenerate／execute                                     |
| ConversationService                         | create、find、turn、history                                     |
| ExecutionControl                            | status、request，首批目标为 Invocation                          |
| ExecutionEventService                       | replay、watch、result                                           |
| ContextSnapshotStore／ExecutionResultStore  | 实际输入／结果字节的防重保存及隔离读取                          |
| 其他四类 Gateway                            | 已有专有输入对应的执行方法；媒体／远端应用补充 query、cancel    |
| BusinessToolAdapter／ResourceContextAdapter | 工具声明及领域调用／资源类型及授权解析                          |

已有预算、执行、事件、Outbox、准入目录和授权解析端口继续复用；派发补充 Outbox 核验／续租和失效 Attempt
原子停止契约，见 [存储与预算](../contracts/distributed-persistence.md)。

## 2. 受理、执行与控制

- InvocationSubmission 是内部参数。Coordinator 计算规范化请求摘要、构造初始 Invocation，不接收客户端自报状态。生成消息必须与实际
  ContextSnapshot 一致。
- 快照字节先可靠保存，再提交其引用；摘要覆盖实际内容，不以新分配 snapshotId 代替内容。未受理的孤立快照按保留策略回收。授权、来源、容量及快照有效期由应用边界核对。
- newTurn 表示本次新建轮次；重新生成时 Coordinator 加载原 Turn、追加候选引用，再按现有 Accept 契约提交，不改变原轮次身份、路径和输入。
- dispatch 只供内部 Worker 消费已领取的派发 Outbox，核验消息及 Attempt
  租约／fencing，内部协调准入、预留、续租、发送、输出和结算。派发在共享限流额度内执行；仅未执行且可重试的失败排队创建新
  Attempt，受原 maxAttempts／deadline 限制；失效且可能发送的 Attempt 收敛 UNKNOWN。不把每个内部步骤公开成入口可乱序调用的方法。
- GatewayCall 固定请求、绑定、已标记发送的 Attempt 和 runtime；允许刷新授权，不能更换
  owner、扩大原授权范围或延长期限。构造对象不是数据库提交或有效租约的证明。
- reconcile 只核对 UNKNOWN 的同一次远端操作及费用，有证据才更新，不重发原请求。不支持核对时明确报告无法确认，保留未知结果及待对账预算。
- control 必须耐久保存命令及幂等事实，再返回回执；跨实例取消不能只依赖本地 cancellation。当前存储尚无控制命令持久化实现，受理协调器明确拒绝
  control；方法声明不代表该保证已落地。
- 受理、创建会话需有效幂等键；控制命令使用 commandKey。会话创建防重已落地，历史版本查询仍需后续实现。重复订阅业务命令必须防重；订阅取消不能证明远端未执行。

## 3. 生成流与供应商边界

GenerationSignal 把同次远端交互的增量和结束事实放在一个 Flux：

```text
Delta* → Result(ModelResult) → onComplete
或
Delta* → Failure(ExecutionError, Usage, 可选部分结果) → onComplete
```

适配实现必须保证唯一结束信号及有界聚合。不能独立订阅事件 Flux 和结果 Mono 来启动两次请求。Gateway 不内部
subscribe／retry，不把 onComplete 或 GenerationEvent.Finished 当成 Invocation 成功。完整输出仍需 Schema、工具配对、来源及完整性校验。

供应商业务失败保留用量和可能的副作用；部分结果的用量必须与 Failure 一致。订阅前校验及基础设施异常可 onError；Coordinator
结合已提交的发送事实分类，不能默认认为未执行、零费用或允许重试。

ProviderAdapter 的 Q／S 为内部协议／SDK 类型，R 为已登记的平台结果 DTO。纯映射保持无阻塞 I/O；生成流由
GenerationProviderAdapter 映射。生成装配键为 providerId＋精确 protocol 引用＋kind，注册表拒绝重复键。当前已登记 DeepSeek 与
`chat-completions-sse@v1`，实际交换前按已解析的固定连接选择路由。装配、能力和 Spring AI
采用条件见[模型配置设计 §6.4–6.5](../../../../docs/design/ai/ARTE%20AI%20模型配置.md)。 适配器声明能力，应用层分别核验阶段授权并明确拒绝不支持的组合。内部
`ProviderContinuationRef` 绑定原路由、模型调用及 Attempt。DeepSeek
的内部续传路径在读取材料、认证解密并核对旧轮次与原助手消息后才领取供应商连接。完整工具提议在子调用标记成功前必须先提交原始续传材料。工具
Run 在检查点事务中绑定续传引用和稳定工具子执行
ID，派发前再次核验材料及审批期限。内部捕获信号在输出持久化和广播前过滤，公开结果和展示事件继续只承载各自获准的数据。恢复流程沿用原工具结果、核对操作和结算事实，组合开放条件见思考内容设计第
8.5 节。

启用思考的 Run 通过 `getRunStatus.thinkingSteps` 返回按轮次排序的 `invocationId` 与 `roundIndex`。未受理的模型计划不进入该列表。
`getInvocationThinking` 和 `watchInvocationThinking` 对每个子调用核对实际模型步骤、父 Run、会话候选和当前来源授权，再返回当前
Attempt 的展示快照。Run 与各子调用各自保有原游标，续传材料只在供应商协议链路内获取。

ConnectionDefinition 首批覆盖 HTTP (S) 配置，使用 SecretRef。结构合法不等于出口安全，发送时仍检查目标、重定向、停用及凭据权限。ResolvedBinding.rate
缺失表示费率尚未解析，不能据此宣称免费；当前固定受理实现要求绑定能解析已登记费率。受管进程、MCP 会话及协议恢复矩阵后续扩展专用契约。

## 4. 查询与字节存储

- 查询携带当前可信 ExecutionContext；owner、执行 ID 及游标不授予访问权。应用接口不存在／不可见明确失败；基础存储 find 不存在可返回
  empty。
- replay 有界单页；watch 以耐久事件为权威，通知仅唤醒回读。慢消费者缓冲有界，历史到实时切换不得遗漏，断线以排他游标恢复，取消观看不取消任务。游标过期读取
  status 及权威结果，不静默丢弃历史。
- ExecutionResultStore 使用封闭 InvocationResult；Pending 媒体／远端任务不是已完成结果。先保存字节，再提交终态引用；查询核对
  owner、权威引用、类型白名单、Schema 及摘要。
- 两个字节存储端口均由 R2DBC 实现。上下文和结果按 `ExecutionRecordCodec` 注册的白名单编码。数据表见完整 DDL
  及受理增量脚本，部署时显式执行。
- 持久化操作通过 `Mono`／`Flux` 组合，纯映射、注册元数据和句柄访问保持同步。有阻塞调用的外部 SDK 使用有界调度器。

## 5. 后置接口

本次固定默认绑定和最小文本生成链路；其他 Gateway 的声明只固定已有专有类型，不承诺当前启用。

AssistantManager、SkillRegistry、DefinitionRegistry、ReleaseManager、MemoryService、ResourceRetrievalProvider、EvaluationService、WorkflowRuntime、AgentRuntime，以及控制面完整
CRUD、会话改名／删除／资料修改、动作转追问，保留后续阶段。它们需要专有版本定义、补丁、分页或 Run 契约，不用 Object／任意 Map
提前填满接口。动作执行入口先固定方法；动作定义、发布解析及运行仍需后续契约。

最小文本生成现已形成 Service 层闭环，并接入会话、消息提交、执行及预算账户查询 HTTP
API，开启配置并完成账户初始化后可测试。动态路由、独立限流、自动安全重试、实时观看及预算管理 HTTP API 按后续阶段实现；建表本身仍不等于功能启用。
