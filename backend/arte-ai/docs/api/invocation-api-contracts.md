# AI 调用接口契约

> 状态：现行 · 适用范围：执行受理、派发、网关、查询及控制端口 · 最后核对：2026-11-29

`InvocationCoordinator` 受理、派发、控制和核对调用，`ExecutionControl` 读取状态及提交控制，`ExecutionEventService`
提供结果与耐久重放、响应式观察。对外路径和错误语义见 [执行查询与停止](invocation-http-api.md)。共享聊天命令通过可靠受理产生类型化
`INVOCATION` 或 `RUN`，并按原操作键提供恢复。[消息提交](chat-http-api.md)

单次工具受理、Run、审批及业务结果核对由各工具应用服务协调。网关执行当前固定绑定下的一次交互。业务执行、费用结算与工具副作用的核对以各自的耐久事实为准。[工具 HTTP](tool-http-api.md) · [工具聊天执行](../implementation/tools/tool-chat-execution.md) · [执行存储与预算](../contracts/distributed-persistence.md)

早期 S1／S2 的实现顺序和证据见 [工具实施记录](../history/tools/tool-implementation.md)
以及 [异步执行阶段记录](../history/execution-implementation.md)。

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
        Control -. "耐久控制命令" .-> Command["InvocationCoordinator.control"]
        Command -. "跨实例通知／运行取消信号" .-> Dispatch
        Watching["ExecutionEventService"] -. "replay 游标重放与 watch" .-> Events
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
- control 必须耐久保存命令及幂等事实，再返回回执；跨实例取消不能只依赖本地 cancellation。已受理的停止由耐久记录、运行信号与后台推进共同处理。
- 受理、创建会话需有效幂等键；控制命令使用 commandKey。会话创建和写命令分别校验幂等键。轮次查询核对会话业务版本。重复订阅业务命令必须防重；订阅取消不能证明远端未执行。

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
GenerationProviderAdapter 映射。生成装配键为 providerId＋精确 protocol 引用＋kind，注册表拒绝重复键。现有 DeepSeek 和 Qwen
适配器按发布配置、精确协议及能力选择路由。装配、能力和 Spring AI 采用条件见[模型配置设计 `6.4–6.5](../../../../docs/design/ai/ARTE%20AI%20模型配置.md)。 适配器声明能力，应用层分别核验阶段授权并明确拒绝不支持的组合。内部
`ProviderContinuationRef` 绑定原路由、模型调用及 Attempt。DeepSeek
的内部续传路径在读取材料、认证解密并核对旧轮次与原助手消息后才领取供应商连接。完整工具提议在子调用标记成功前必须先提交原始续传材料。工具
Run 在检查点事务中绑定续传引用和稳定工具子执行
ID，派发前再次核验材料及审批期限。内部捕获信号在输出持久化和广播前过滤，公开结果和展示事件继续只承载各自获准的数据。恢复流程沿用原工具结果、核对操作和结算事实，组合开放条件见思考内容设计第
8.5 节。

启用思考的 Run 通过 `getRunStatus.thinkingSteps` 返回按轮次排序的 `invocationId` 与 `roundIndex`。未受理的模型计划不进入该列表。
`getInvocationThinking` 和 `watchInvocationThinking` 对每个子调用核对实际模型步骤、父 Run、会话候选和当前来源授权，再返回当前
Attempt 的展示快照。Run 与各子调用各自保有原游标，续传材料只在供应商协议链路内获取。

ConnectionDefinition 首批覆盖 HTTP (S) 配置，使用 SecretRef。结构合法不等于出口安全，发送时仍检查目标、重定向、停用及凭据权限。ResolvedBinding.rate
缺失表示费率尚未解析。生成受理核对实际发布费率和预算资格。受管 MCP
工具的连接、会话与恢复条件见 [MCP 工具契约](../implementation/tools/tool-mcp.md)。

## 4. 查询与字节存储

- 查询携带当前可信 ExecutionContext；owner、执行 ID 及游标不授予访问权。应用接口不存在／不可见明确失败；基础存储 find 不存在可返回
  empty。
- replay 有界单页；watch 以耐久事件为权威，通知仅唤醒回读。慢消费者缓冲有界，历史到实时切换不得遗漏，断线以排他游标恢复，取消观看不取消任务。游标过期读取
  status 及权威结果，不静默丢弃历史。
- ExecutionResultStore 使用封闭 InvocationResult；Pending 媒体／远端任务不是已完成结果。先保存字节，再提交终态引用；查询核对
  owner、权威引用、类型白名单、Schema 及摘要。
- 两个字节存储端口均由 R2DBC 实现。上下文和结果按 `ExecutionRecordCodec`
  注册的白名单编码。数据表按 [当前初始化清单](../../../../deploy/mysql/sql/arte-current-schema.sql)安装。
- 持久化操作通过 `Mono`／`Flux` 组合，纯映射、注册元数据和句柄访问保持同步。有阻塞调用的外部 SDK 使用有界调度器。

## 5. 扩展边界

模型、工具、助手、文章动作和远端任务沿用各自的类型及授权契约。对外开放范围以对应
Controller、当前装配和已验收入口为准。公共部署的启用与验证见 [运行架构](../../../../docs/architecture/ARTE%20运行架构.md)
及 [ARTE AI 部署验收](../../../../docs/verification/ARTE%20AI%20部署验收.md)。
