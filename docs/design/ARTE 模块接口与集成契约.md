# ARTE 模块接口与集成契约

本文说明公共平台、AI
和文章之间如何交接身份、资料、执行和写入结果。接口族按职责编排，具体路径、字段和错误码以本节引用的现行契约为准。模块拓扑及部署条件见[架构总览](../architecture/ARTE%20架构总览.md)
和[运行架构](../architecture/ARTE%20运行架构.md)
，产品范围及放行条件见[顶层需求及设计](../architecture/ARTE%20顶层需求及设计.md)。

| 状态         | 含义                                                                                   |
|--------------|----------------------------------------------------------------------------------------|
| **已实现**   | 有运行实现和适用入口。实际可用性取决于开关、装配、授权和部署，验收按对应发布范围确认。 |
| **已有端口** | 已有接口、类型或占位声明。接入所需的运行实现、装配或产品入口尚不完整。                 |
| **规划**     | 已提出的能力或设计方向，具体形态和接入条件待确定。                                     |

## 1. 公共及共用接口

### 1.1 模块依赖与组合边界

当前运行代码的 Maven 主依赖为 `arte-app → arte-article → arte-ai → arte-core`。宿主在同一 Spring Boot 进程装配各模块。文章场景调用
AI 会话与动作接口。AI 定义资料和工具 SPI，文章或宿主提供实现，使 AI 在运行时可以读取文章资料或委托受控工具。AI 对本项目模块的编译依赖止于
`arte-core`。[宿主 POM](../../backend/arte-app/pom.xml) · [文章 POM](../../backend/arte-article/pom.xml) · [AI POM](../../backend/arte-ai/pom.xml)

```mermaid
flowchart LR
    App["arte-app 宿主"] -->|"装配身份、存储、事务和扩展实现"| Ports["公共、文章及 AI 端口"]
    Article["文章场景"] -->|"会话与动作调用"| AI["AI 入口"]
    AI -->|"资料与工具 SPI"| Adapter["文章资料与宿主工具适配"]
    Adapter -->|"受控读取或领域操作"| ArticleDomain["文章领域"]
    ArticleDomain -->|"当前资源授权"| Core["公共平台 API"]
    AI -->|"执行授权解析"| Ports
```

`arte-core` 定义公共身份、空间与资源授权规则。业务模块和 HTTP 适配调用公共 API，宿主实现存储、事务与身份解析
SPI，相应领域负责提供可信的资源事实和扩展能力。文章负责正文、修订、附件引用和采纳规则。AI
负责上下文、会话、执行、结果及账本。宿主负责接线和持久化适配，各自的业务成功由所属领域确认。[公共 API 与 SPI](../../backend/arte-core/PLATFORM_CONTRACTS.md)

### 1.2 公共数据及跨模块引用

| 契约                                                                                                           | 归属       | 使用边界                                                                                                                         |
|----------------------------------------------------------------------------------------------------------------|------------|----------------------------------------------------------------------------------------------------------------------------------|
| `Principal`、`ExecutionOwner`                                                                                  | 公共平台   | `Principal` 表示当前稳定主体及状态。`ExecutionOwner` 固定执行租户、工作空间和主体，供执行和账本定位。                            |
| `Tenant`、`Workspace`、成员与邀请                                                                              | 公共平台   | 租户提供治理与隔离边界。工作空间、有效成员关系和目标动作共同决定可操作范围。启动偏好和最近访问只用于导航。                       |
| `ResourceOwnership`、`ResourceGrant`、`ResourceRef`                                                            | 公共平台   | 资源归工作空间或租户。授权按资源和动作判定。`ResourceRef` 是由租户、资源类型和资源 ID 组成的授权定位键。                         |
| `ResourceVersionRef`                                                                                           | 公共值类型 | 固定业务资料的版本，可携带草稿标识、选区及摘要。范围含义和内容校验由资源领域负责。                                               |
| `DefinitionRef`、`ArtifactRef`、`StructuredValue`                                                              | 公共值类型 | 分别表达固定定义、通用产物引用和结构化值。消费方继续校验业务 Schema、权限、版本与实际内容。                                      |
| `ExecutionPrincipal`、`ExecutionContext`、`SourceRef`、`AcceptedExecution`、`ExecutionEvent`、`ExecutionError` | AI         | 由 AI 定义，供接入模块使用。`SourceRef` 关联固定资源和实际摘录摘要。执行上下文、受理回执和事件分别描述执行范围、受理事实与进展。 |

当前主体状态、执行归属、资源归属与凭据责任分别维护。执行身份快照保留历史身份，当前资格从权威身份与授权读取。持有资源、版本或来源引用时，读取、外发和传播分别核验实际用途。[AI 数据契约](../../backend/arte-ai/docs/contracts/data-contracts.md) · [AI 执行上下文](../../backend/arte-ai/docs/contracts/execution-context.md)

公共引用、值对象、摘要算法和执行归属键的迁移已完成。原迁移的兼容结论、测试范围及阶段记录保留在[公共契约迁移记录](../../backend/arte-ai/docs/history/public-contracts-migration.md)
和[执行身份迁移记录](../../backend/arte-ai/docs/history/execution-identity-migration.md)。

### 1.3 公共机制与实现边界

| 接口族                                                                               | 状态     | 主要操作与边界                                                                                                                                                                                         |
|--------------------------------------------------------------------------------------|----------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `PersonalWorkspaceService`、`WorkspaceService`、`MembershipService`、`TenantService` | 已实现   | 个人空间初始化、空间查询及管理、邀请与成员治理。登录身份和目标范围由可信适配验证。                                                                                                                     |
| `AuthorizationService`、`ResourceAccessService`、`ResourceRegistrationService`       | 已实现   | 通用动作判断、授予与撤销、领域资源及初始授权登记。领域条件可收紧通用许可。                                                                                                                             |
| `WorkspacePreferenceService`、`WorkspacePolicyService`                               | 已实现   | 分别维护导航偏好与治理策略。策略变更按目标范围和治理资格办理。                                                                                                                                         |
| 空间归档与关闭                                                                       | 已实现   | 生产 HTTP 由宿主的 R2DBC 服务处理归档、取消归档、关闭预检、受理和进度。协调器执行资源、AI 及按配置启用的文章保留检查，必需检查通过后完成软删除。                                                       |
| 生命周期与关闭扩展端口                                                               | 已有端口 | core 提供 `WorkspaceLifecycleService` 及默认实现。生产入口使用宿主服务。通用保留检查与收尾端口的生产接入范围见[关闭协调与收尾端口](../../backend/arte-core/PLATFORM_CONTRACTS.md#关闭协调与收尾端口)。 |
| `CommandReceiptQueryService`、`PublicTransactionRunner`、审计与 Outbox               | 已实现   | 对支持独立回执查询的公共命令，原操作者凭操作 ID 按当前权限查询。公共事务、审计和事件按操作契约协调。AI 派发、租约和账本由 AI 管理。                                                                    |
| 跨领域变更路由、统一后台调度                                                         | 规划     | 原设计中的 `ChangeSetService`、`JobScheduler` 表达目标职责。现有文章采纳和后台工作使用各自的领域命令、持久工作项和执行契约。                                                                           |

缓存、实时通知和索引用于辅助发现及刷新。授权、写入和执行结果按对应权威记录核对。 [关闭协调与保留规则](../../backend/arte-app/docs/platform/platform-workspace.md#撤权关闭与后台收尾) · [工作空间 HTTP](../../backend/arte-app/docs/platform/platform-workspace-http.md) · [资源 ACL](../../backend/arte-app/docs/platform/platform-resource-acl.md)

### 1.4 共用协议约定

- **授权。** 登录态入口从当前认证解析主体，再验证目标范围和动作。公开发布和免登录链接按各自的交付策略、会话或链接资格检查。
- **版本与防重。** 写命令提交适用的基准版本及操作键。原键重放核对可信主体、范围、动作及请求摘要，输入变化时明确提交新操作。
- **回执。** AI 受理响应确认执行记录与可恢复派发依据已提交。调用终态、结果可用、费用结算和文章写入各有权威记录。停止命令受理、停止终态和远端结果未知分别交付。
- **查询与恢复。** 订阅、重放和结果读取继续核验权限。事件游标只定位已有记录。公共写操作响应丢失且操作 ID
  未知时，按原键和完整原请求重放。已知操作 ID
  时，可按接口覆盖范围查询回执。执行待核对时按原调用处理。 [公共空间回执](../../backend/arte-app/docs/platform/platform-workspace-http.md#命令回执查询)

[调用、事件与停止 HTTP](../../backend/arte-ai/docs/api/invocation-http-api.md) · [文章契约基线](../../backend/arte-article/AC0.md) · [公开与免登录交付](../../backend/arte-article/AC3.md)

### 1.5 公共 SPI 与事务

部分公共应用 API 保留同步签名。生产 HTTP、存储及事务按宿主的 WebFlux／R2DBC 适配装配。共享 MySQL
连接工厂支撑同源写事务。最终写入或受理在原可写事务中复核当前身份、成员关系、政策、资源事实和版本，再提交业务记录及该操作要求的回执、审计和工作项。

需要一致读的展示查询可使用独立只读快照。最终写入使用当前读及治理门控。宿主适配身份、数据库和消息等环境
SPI，并按领域规则装配关闭检查及其他业务扩展。远端网络等待在数据库写事务之外。涉及跨数据源时，需要独立的交付、重试和核对规则。[公共事务 SPI](../../backend/arte-core/src/main/java/com/arte/core/spi/platform/PublicTransactionRunner.java) · [宿主 R2DBC 契约](../../backend/arte-app/docs/platform/platform-persistence.md)

## 2. AI 层接口

### 2.1 接口层级与调用关系

AI 提供会话、动作、上下文、控制面、单次执行和有界编排。普通聊天可使用消息与会话历史。文章侧栏复用会话和结果契约，文章资料与业务工具按各自的适配实现接入。下图表示当前的单次调用派发支路。

```mermaid
flowchart LR
    Entry["会话／动作受理"] --> Context["上下文准备"]
    Context -->|"按需读取固定资料"| Sources["ResourceContextAdapter"]
    Entry -->|"提交执行记录和工作项"| Outbox["执行 Outbox"]
    Outbox -->|"Worker 领取"| Coordinator["InvocationCoordinator"]
    Coordinator -->|"生成"| Model["GenerationDispatcher → ModelGateway"]
    Coordinator -->|"工具"| Tool["ToolDispatcher → ToolGateway"]
```

Workflow 与 Agent
对多个步骤及人工确认进行协调，各步骤仍按其执行契约受理。受理、派发与网络外发按对应边界复核当前资格。[调用执行接口](../../backend/arte-ai/docs/api/invocation-api-contracts.md) · [现行派发实现](../../backend/arte-ai/src/main/java/com/arte/ai/application/execution/DefaultInvocationCoordinator.java)

### 2.2 AI 专有数据与身份规则

| 契约                                            | 主要信息与边界                                                                                                                         |
|-------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------|
| `ExecutionPrincipal`、`ExecutionContext`        | 保存执行时的主体快照、经验证的范围、权限上限、期限及关联标识。历史名称用于展示或追溯，执行归属按稳定身份关联。                         |
| `ContextRequest`、`ContextSnapshot`             | 请求描述历史、资料及范围选择，快照记录实际纳入的输入、来源与裁剪。文本上下文当前支持会话历史和固定资料，独立记忆字段尚无可用加载实现。 |
| `CapabilityDescriptor`、`InvocationRequest`     | 分别声明能力特性和描述一次类型化调用。调用使用精确的能力与绑定引用，凭据由运行时按用途解析。                                           |
| `Conversation`、`Turn`、`Invocation`、`Attempt` | 会话和轮次组织交流与候选，Invocation 表示一次逻辑调用，Attempt 记录实际尝试。回读执行状态以原调用为准。                                |
| 生成、工具及其他类型化结果                      | 生成携带内容与用量，工具结果保留操作的结果或证据。向量、媒体和远程应用分别定义自己的输入及结果，接通状态见 §2.5。                      |

用户主动重新生成形成独立调用，自动重试在原逻辑调用下登记
Attempt。供应商增量、耐久事件和最终结果分别交付。未知结果和未知费用留给原调用核对，游标恢复只读取已有记录。[AI 数据契约](../../backend/arte-ai/docs/contracts/data-contracts.md) · [执行身份与上下文](../../backend/arte-ai/docs/contracts/execution-context.md) · [执行与费用持久化](../../backend/arte-ai/docs/contracts/distributed-persistence.md)

### 2.3 场景入口、会话与上下文接口

| 接口族                                         | 状态     | 主要操作与边界                                                                     |
|------------------------------------------------|----------|------------------------------------------------------------------------------------|
| `ConversationService`                          | 已实现   | 创建、读取、改名、置顶、查询会话目录及历史，按会话归属、当前权限和版本办理。       |
| `ChatService`、共享聊天命令                    | 已实现   | 提交消息、在会话中继续对话、重新生成及原调用回读。新的发送仍按当前占用和权限受理。 |
| `AiActionService`                              | 已实现   | 独立受理已配置动作。结果经调用查询契约读取，文章动作由文章场景准备业务输入。       |
| `ContextService`、`ResourceContextAdapter`     | 已实现   | 组织实际消息和历史，向领域适配器读取并授权固定资料，形成来源与输入快照。           |
| `ConversationArchiveCommands`、`MemoryService` | 已有端口 | 归档写入当前装配不支持，独立记忆服务仍为占位接口。                                 |
| 编辑重发、会话删除与独立记忆管理               | 规划     | 按各自的版本、授权、保留和历史处理规则另行设计。                                   |

[会话 HTTP](../../backend/arte-ai/docs/api/conversation-http-api.md) · [聊天 HTTP](../../backend/arte-ai/docs/api/chat-http-api.md) · [动作 API](../../backend/arte-ai/src/main/java/com/arte/ai/api/entry/AiActionService.java)

### 2.4 AI 控制面接口

| 接口族                                                     | 状态     | 主要操作与边界                                                                                                 |
|------------------------------------------------------------|----------|----------------------------------------------------------------------------------------------------------------|
| `CapabilityCatalog`、`BindingManager`、`ConnectionManager` | 已实现   | 发现能力及解析获准的固定绑定和连接。连接、模型、发布及空间选型的管理写入分别走宿主数据库控制面。               |
| 模型管理与执行授权                                         | 已实现   | 宿主管理审核连接与方案、模型草稿、验证、发布、凭据和作用域。AI 经执行授权与控制面 SPI 读取当前资格及精确引用。 |
| `AssistantManager`、`SkillRegistry`                        | 已实现   | 管理已支持的助手与写作 Skill 版本。调用时核对适用版本与当前权限。                                              |
| `DefinitionRegistry`、`ReleaseManager`                     | 已有端口 | 通用定义登记与统一发布管理为占位声明。现有模型、助手、工具和 Skill 继续使用各自的发布契约。                    |

**空间启用模型 → 本人准备预算 → AI 受理**

1. **发布并启用。** 模型维护者验证草稿并发布固定版本。获授权的空间治理者在目标空间启用精确版本，并通过独立预算规则批准适用费率。配置者的选配资格与调用者的实际使用资格分别判断。
2. **发现并准备本人预算。**
   聊天发现按目标空间、固定模型版本和当前资格返回选项，可包含模型资源来源及兼容预算引用。按需展示「预算待准备」项。用户在已有批准规则下准备本人账户，同一执行租户、工作空间、主体和精确费率复用账户。准备结果以账户操作回执和当前状态为准。
3. **受理并派发。** 聊天提交精确的能力、绑定与预算引用，由 AI 固定实际使用的模型版本。AI
   在受理、派发及适用的外发边界复核当前资格。发现结果用于选择，实际可用额度由账本核对。AI 受理回执用于追踪原调用，生成与费用状态分别查询。

[数据库控制面](../../backend/arte-app/docs/ai/ai-database-only.md) · [模型发布与预算准备](ai/ARTE%20AI%20模型配置.md) · [配置发现 HTTP](../../backend/arte-ai/docs/api/configuration-http-api.md) · [预算 HTTP](../../backend/arte-ai/docs/api/budget-http-api.md)

### 2.5 执行协调与类型化能力接口

| 接口族                                  | 状态     | 专有契约与接入边界                                                                                                            |
|-----------------------------------------|----------|-------------------------------------------------------------------------------------------------------------------------------|
| `InvocationCoordinator`、`ModelGateway` | 已实现   | 协调执行受理、派发及核对。生成派发处理消息、模型参数、流式输出与用量。                                                        |
| `ToolGateway`                           | 已实现   | 工具派发按固定工具版本、输入 Schema、绑定、风险和当前资格校验，调用已登记的本地或远端适配器。审批及预算按所用工具的契约办理。 |
| `EmbeddingGateway`                      | 已有端口 | 定义通用向量请求与结果。现有文章语义检索走文章本地向量端口。                                                                  |
| `MediaGateway`                          | 已有端口 | 定义通用媒体生成、任务查询及控制。文章画布 AI 按自己的任务和产物契约交付。                                                    |
| `RemoteApplicationGateway`              | 已有端口 | 定义远程应用会话、任务、结果和控制。通用远程应用接入待规划能力落地。                                                          |

当前协调器派发生成和工具。通用媒体生成和远程应用任务属于规划。供应商托管工具或远程应用内部操作的观测、审批和取消能力，按可验证的接入范围确定。[AI 派发实现](../../backend/arte-ai/src/main/java/com/arte/ai/application/execution/DefaultInvocationCoordinator.java) · [AI 类型化数据契约](../../backend/arte-ai/docs/contracts/data-contracts.md) · [文章画布能力](../../backend/arte-article/AC11.md)

### 2.6 编排、任务控制与运行支撑

| 接口族                                                                   | 状态     | 主要操作与边界                                                                                                                                         |
|--------------------------------------------------------------------------|----------|--------------------------------------------------------------------------------------------------------------------------------------------------------|
| `WorkflowRuntime`、`AgentRuntime`                                        | 已实现   | 「资料起草」按固定步骤推进，在提纲节点等待确认。「证据审阅」使用模型的受限决策，仍由用户逐步推进。任务可读回原步骤及状态，调用和费用待核对时暂停推进。 |
| `ExecutionControl`、`ExecutionEventService`                              | 已实现   | 查询调用状态、请求停止、游标订阅和重放，按调用与预算事实提供结果。文章自动化任务另有任务推进及停止入口。                                               |
| 执行存储、`ExecutionEventStore`、`ExecutionOutboxStore`、`BudgetService` | 已实现   | 保存调用、尝试、事件、租约及预算事实。Worker 按版本和租约领取或提交，预算预留、结算及核对各自确认。                                                    |
| `EvaluationService`                                                      | 已有端口 | 场景质量评估的占位声明，现有验收使用各专项验证入口。                                                                                                   |
| 任务扩展                                                                 | 规划     | 用户自定义流程及试运行、文章 Agent 接入通用工具及审批、后台自动推进，以及团队 Skill 共享和脚本执行。                                                   |

有界自动化受相应开关和版本约束，实际发布按 AC10
验收。[有界自动化与放行边界](../../backend/arte-article/AC10.md) · [AI 存储与恢复](../../backend/arte-ai/docs/contracts/distributed-persistence.md)

### 2.7 供应商、协议与业务扩展

- **模型与远端工具。** 模型连接按实际协议和适配器能力解析。受管 HTTP 与 MCP 工具按已登记的契约接入。连接状态、适配器支持和本次使用授权分别核验。
- **资料与工具适配。** AI 定义 `ResourceContextAdapter` 与 `BusinessToolAdapter`
  。前者交付受权固定资料及来源，后者委托领域查询或命令。目标领域继续校验业务权限、范围与版本。
- **扩展边界。** 已支持的协议及认证组合可按契约配置。新增协议或业务语义需适配、装配和单独验收。正式内容修改和发布由目标领域的命令确认。

[工具设计](ai/ARTE%20AI%20工具.md) · [资料适配 SPI](../../backend/arte-ai/src/main/java/com/arte/ai/spi/adapter/ResourceContextAdapter.java) · [业务工具 SPI](../../backend/arte-ai/src/main/java/com/arte/ai/spi/adapter/BusinessToolAdapter.java)

### 2.8 现行 AI 对外接口

以下示例使用后端模块的路径，部署时按实际应用前缀访问。

| 用户任务         | 现行入口与契约                                                                                                                                                                                                 |
|------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 会话管理与历史   | [会话目录和历史 HTTP](../../backend/arte-ai/docs/api/conversation-http-api.md)                                                                                                                                 |
| 聊天预检与发送   | `POST /ai/chat/commands/preflight` 和 `POST /ai/chat/commands/send`。交付预检或受理状态，结果另行读取。 [聊天命令 HTTP](../../backend/arte-ai/docs/api/chat-http-api.md)                                       |
| 观察与重放       | `POST /ai/invocation/watchInvocation` 以 SSE 提供流式观察，`POST /ai/invocation/invocationEvent` 分页重放。两者使用 `afterSequence`。 [调用与事件 HTTP](../../backend/arte-ai/docs/api/invocation-http-api.md) |
| 查询与停止       | 通过调用状态、结果及停止入口处理原调用。停止受理后继续读取实际终态和费用状态。 [调用状态、结果与停止 HTTP](../../backend/arte-ai/docs/api/invocation-http-api.md)                                              |
| 配置、预算与工具 | [模型发现 HTTP](../../backend/arte-ai/docs/api/configuration-http-api.md) · [预算 HTTP](../../backend/arte-ai/docs/api/budget-http-api.md) · [工具 HTTP](../../backend/arte-ai/docs/api/tool-http-api.md)      |

## 3. 文章接口

### 3.1 接口层级与调用关系

文章 HTTP 层接收读写、历史、草稿和协作请求。常规查询通过 `ArticleWritingQueries`，正文及修订写入通过
`ArticleRevisionCommands`，宿主提供相应 R2DBC 实现。分享、审阅、附件和检索按所属操作进入各自接口。普通写作可独立于 AI 使用。文章
AI 组合入口准备领域数据，并调用 AI
的会话、动作和结果接口。[文章写作入口](../../backend/arte-article/src/main/java/com/arte/article/transport/ArticleWritingController.java) · [文章修订端口](../../backend/arte-article/src/main/java/com/arte/article/spi/ArticleRevisionCommands.java) · [文章契约](../../backend/arte-article/AC0.md)

### 3.2 文章专有数据契约

| 对象或接口族             | 状态   | 主要信息与边界                                                                                                             |
|--------------------------|--------|----------------------------------------------------------------------------------------------------------------------------|
| 正式正文与修订           | 已实现 | 文章 Schema 约束结构化正文。正式修订保存正文和元数据。保存与恢复使用领域版本规则。                                         |
| 私有草稿、正文节点与选区 | 已实现 | 草稿有独立身份和版本，关联基准正式修订。批注、提案与资料选区按适用的节点和范围定位，基准变化时重新核对。                   |
| 提案与采纳回执           | 已实现 | 固定结果、目标、基准、应用方式及来源。写入后由文章回执确认落点及实际版本。来源供追溯，原文读取继续按当前权限判定。         |
| 附件与公开交付快照       | 已实现 | 附件字节默认分块存入文章数据库，可配置七牛私有桶。归属、权限、引用和版本关系由文章管理。公开交付使用受控快照和可交付附件。 |
| 独立摘录与实时协作状态   | 规划   | 分别定义摘录的来源及权限，以及实时协作中的操作同步、断线恢复和版本冲突。                                                   |

[写作、草稿与修订](../../backend/arte-article/AC1.md) · [协作与附件](../../backend/arte-article/AC3.md) · [提案与采纳](../../backend/arte-article/AC6.md)

### 3.3 核心读写、检索与协作接口

| 接口族                 | 状态   | 主要操作与边界                                                                                             |
|------------------------|--------|------------------------------------------------------------------------------------------------------------|
| 文章查询与修订命令     | 已实现 | 读取文章、历史修订和私有草稿，创建、按基准保存、恢复为新修订。保存与草稿同步分别确认。                     |
| 正文格式与文件交换     | 已实现 | 校验文章 Schema，按受支持格式导入、预览及导出。附件、格式保真与降级按相应契约处理。                        |
| 文章检索与来源定位     | 已实现 | 检索提供命中候选，交付时复核当前正文权限与版本。已启用的语义检索通过 `ArticleEmbeddingPort` 提供本地向量。 |
| 共享、批注、审阅和发布 | 已实现 | 按动作授权或撤销，批注绑定修订与范围。启用治理时可对固定修订审阅。公开发布与免登录交付按各自策略校验。     |
| 实时同步与共同编辑     | 规划   | 多人在线状态、选区同步、并发正文合并及恢复以独立契约交付。                                                 |

正式修订和对应投影工作项按持久化契约提交，索引随后更新。正文保存以文章回执为准，搜索交付继续校验当前可读版本。[搜索投影](../../backend/arte-article/AC4.md) · [向量检索](../../backend/arte-article/AC7.md) · [固定修订审阅](../../backend/arte-article/AC9.md)

### 3.4 AI 与文章组合接口

| 组合适配     | 状态   | 依赖与调用关系                                                                                                                                |
|--------------|--------|-----------------------------------------------------------------------------------------------------------------------------------------------|
| 文章资料     | 已实现 | AI 经 `ResourceContextAdapter` 访问 `ArticleAiContextAdapter`。文章及宿主适配读取固定资料并核验当前授权，AI 负责组装输入和记录实际使用范围。  |
| 文章工具预检 | 已实现 | 按条件启用的 `LocalArticleEditTool` 经 `BusinessToolAdapter` 调用文章编辑预检，返回确认摘要、候选摘要及受影响节点。应用修改另走文章确认入口。 |
| AI 成果采纳  | 已实现 | 文章采纳服务读取固定的 AI 结果与来源。聊天提案通过 `ChatResultEvidenceService` 读取候选证据，文章复核目标与传播条件后提交。                   |
| 文章向量     | 已实现 | 文章索引通过 `ArticleEmbeddingPort` 调用本地向量实现。                                                                                        |
| 通用变更路由 | 规划   | 新领域可按自己的读写契约接入资料、工具和结果应用。文章当前使用自己的提案和写入命令。                                                          |

**资料授权 → 固定来源 → AI 结果证据 → 文章确认写入**

1. **文章核验范围，AI 固定实际输入。** 文章按可信身份和资源真实归属确定操作空间，核验所选资料的读取及适用的外发资格。适配器提供正式修订、已同步草稿或选区的固定来源。AI
   组装上下文，并记录实际使用的资料及裁剪。
2. **AI 交付固定结果，文章准备可核对的提案。** AI 提供完整可读的结果及来源引用。文章核对目标修订、草稿或节点范围，并按操作方式提供预览。写入另须通过目标编辑资格和来源传播规则。
3. **用户授权本次写入，文章提交。**
   用户可在预览后确认写入，也可发起时选择快捷翻译的写入动作。文章在原写事务内复核权限、固定证据、来源及目标基准。快捷翻译通过校验后，写入当前私有草稿或提交正式修订。正式写入将正文、修订、采纳记录、回执和适用的投影工作项在同一事务提交。实际落点以文章回执为准，响应丢失时按原采纳操作键核对。

写作任务和聊天提案各自判断可采纳范围。写入另一篇已有文章的写作结果须无来源引用。聊天提案可写回关联文章或在同空间另存，带来源的候选限符合传播条件的同篇正式来源。实际写回或另存仍按目标权限核验。

[资料与来源契约](../../backend/arte-article/AC5.md) · [文章 AI 与采纳](../../backend/arte-article/AC6.md) · [聊天结果证据 API](../../backend/arte-ai/src/main/java/com/arte/ai/api/entry/ChatResultEvidenceService.java) · [文章采纳事务](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleAiOperations.java) · [显式编辑应用入口](../../backend/arte-article/src/main/java/com/arte/article/transport/ArticleKnowledgeController.java)

### 3.5 现行文章对外接口

| 用户任务             | 现行入口与契约                                                                                                                                                                                                             |
|----------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 读写文章及修订       | 正式保存使用 `POST /article/articles/save`，请求体携带 `expectedVersion`，请求头携带 `Idempotency-Key`。 [文章写作入口](../../backend/arte-article/src/main/java/com/arte/article/transport/ArticleWritingController.java) |
| 导入导出、附件与交付 | 按格式及附件授权读取，公开或免登录交付按对应通道和快照代次校验。 [协作与文件](../../backend/arte-article/AC3.md)                                                                                                           |
| 检索与阅读           | 按当前权限筛选候选，进入文章时复核实际工作空间及资源资格。 [文章检索](../../backend/arte-article/AC4.md) · [语义检索与来源](../../backend/arte-article/AC7.md)                                                             |
| 分享、批注与审阅     | 分别使用文章组织、协作和治理入口，按动作核验权限并绑定相应修订。 [组织与共享](../../backend/arte-article/AC2.md) · [审阅与治理](../../backend/arte-article/AC9.md)                                                         |
| 提案、采纳与原键核对 | 文章 AI 入口负责准备提案、确认应用及查询回执。 [文章 AI 入口](../../backend/arte-article/src/main/java/com/arte/article/transport/ArticleAiController.java) · [采纳与回执](../../backend/arte-article/AC6.md)              |
