# 最小 AI 数据契约 v1

> S5-03：ToolDefinitionRevision 增加可选固定 protocol；MCP 必须显式标记 mcp-streamable-http@2025-06-18。
> MCP tool-definition-revision／tool-binding-resolution 使用 v3，tool-execution-snapshot 使用 v7，含 MCP 的
> tool-chat-run-snapshot 使用 v4。
> 原本地／HTTP／收费编码与摘要保持原义，MCP 新材料禁止降级重标；发布／部署清单摘要包含协议标记。所有读者与 Worker 先升级，无新增
> DDL。
> 具体协议子集和运行规则见 [MCP 说明](../implementation/tools/tool-mcp.md)。

> S5-02 增量：工具按次价格、可信费用证据、独立／Run
> 账户、费用核对及升级要求见 [工具计费说明](../implementation/tools/tool-billing.md)
> 。下文保留原批次边界，当前收费能力以该说明为准。

> S5-01：受控 HTTP 独立／Run 子工具的 tool-execution-snapshot 使用 v5，按 Remote 目标严格区分；本地 v1—v4 保持原义，禁止降级重标。
> RemoteToolCall／ToolExecutionCall 仅为进程内授权材料，不增加持久化根别名。HTTP 合同包含固定连接摘要，不保存凭据或原远端响应；无新增
> DDL。
> 所有消费者先升级，再协调完整工具 manifest，详见 [HTTP 工具说明](../implementation/tools/tool-http-remote.md)。

> S4-05：Run 子工具的 tool-execution-snapshot 使用 v4，父 Run、模型 callId 和收紧政策经耐久步骤校验；旧独立 v1／v2／v3
> 不变。子模型使用独立受理摘要，普通文本摘要不变；Run 输入仍 v2、Run 状态及账本版本不变，无新增 DDL。Run 状态 HTTP 增加
> cancellationRequested；升级与命令命名空间见 [执行说明](../implementation/tools/tool-chat-execution.md)。

> S4-04：带预算计划的 tool-chat-run-snapshot 使用 v2，旧无计划保持 v1；新增 tool-chat-budget／tool-chat-budget-allocation
> v1。预算查询金额使用十进制字符串，既有 Invocation／Attempt
> 和账户编码不变，见 [预算说明](../implementation/tools/tool-chat-budget.md)。

> S4-03：Turn 新写 codec v2，兼容读取 v1 为 INVOCATION 类型；新增 AnswerCandidate 和 Run 独立事件 v1。Run 不放入
> invocationIds，Outbox RUN_EVENT 与原消费者隔离。数据、HTTP
> 与协调升级边界见 [S4-03 说明](../implementation/tools/tool-chat-history.md)
> 。下方各阶段说明保留原批次语境。

> S3-03：受控领域写工具的 tool-execution-snapshot 使用 v3；只读无审批 v1、只读人工模式 v2 保持原义，版本与副作用／政策严格匹配。旧只读受理
> SPI 默认拒绝写工具，不能自动获得写资格。详见 [写工具说明](../implementation/tools/tool-write.md)。

> S3-01：Invocation 新增非终态 WAITING_APPROVAL；无审批 tool-execution-snapshot 保持 v1，带审批政策使用 v2。
> 新增 tool-approval v1／tool-approval-receipt v1，审批版本独立于 Invocation，旧版本不支持新状态。
> S3-02 增加公开审批白名单与参与者索引，不更改上述编码版本；预览摘要包含固定人工政策，实际到期只由可靠受理固定。
> 固定摘要、模式／版本校验和兼容部署见 [审批事务说明](../implementation/tools/tool-approval.md)。

> 2026-10-17 TOOL 设计关联：[AI TOOL 需求及设计](../../../../docs/design/ai/ARTE%20AI%20工具.md)以现有
> ToolInvocation、ToolResult、DefinitionRef 和通用执行契约为基础规划新功能。工具目录／绑定修订、Invocation.WAITING_APPROVAL、ToolChatRun、带类型的
> Turn 回答候选及 Run 事件／工作项均为计划扩展，当前 v1 类型和存储编码尚未实现这些变化；实施时须同步状态校验、codec、事务、查询和前端类型。ToolResult
> 仍只表达 SUCCEEDED／FAILED／UNKNOWN，受理与审批等待不作为最终结果变体。
> TOOL 评审修订 V0.2：专项 §4.6 明确现有契约影响；受信子预算选择、Run C／H 费用占用、核对证据和带类型候选仍须按阶段扩展类型／codec
> 与历史解码。ExecutionContext.child () 当前仍继承单一 budgetRef，不具备账户切换能力；现有数据声明不因设计更新自动获得这些能力。
> S2-01 实施同步：DispatchPreparationStore 的内部命令增加 Free／Charge，结果显式携带 BillingMode；旧 Java 构造保持 CHARGE。
> FREE 仅用于无预算引用的 TOOL；计划和准备结果不持久化，无新增根别名或历史命令解码。Invocation／Attempt 仍用原快照，免费
> Attempt 不带 reservation。
> S2-02 实施同步：新增非持久化 LocalToolCall，将 GatewayCall 与已经复核的 ToolBindingResolution 关联，保留固定配置、目标、操作键及执行身份。
> BusinessToolAdapter 新增此类型的执行重载；旧方法只兼容空配置。当前授权通过显式 ToolExecutionAccess 再取，不能换 owner 或扩大
> scopes。
> 未新增快照别名、DDL 或受理类型；LocalToolCall 含进程内运行对象，不是 ToolExecutionSnapshot，不能作为 HTTP 或持久化数据使用。
> S1-01 实施同步：已新增 pojo.tool 下的 ToolDefinition、ToolRiskProfile、ToolCapabilities、ToolExecutionPolicy
> 不可变值对象及结构／跨字段契约测试。Schema 仍为固定引用，checksum
>
仅作格式校验；尚未接入目录、发布、执行或内部白名单存储编码。实际字段及验证范围见 [TOOL 实施记录](../history/tools/tool-implementation.md)。
> S1-02 实施同步：application.tool.schema.ToolSchemaValidator 已实现 urn:arte:ai-tool:schema:v1
> 子集的固定引用编译、输入／配置对象根、嵌套值验证、default 声明校验、资源限额及错误定位。它接收 StructuredValue，不补值、不解析远端
> Schema；尚未接入公开入口、工具目录、发布或 Gateway，也未增加存储编码。ToolDefinition 构造器仍只保存 Schema 引用。
> S1-03 实施同步：ResolvedBinding 使用唯一 ExecutionTarget.Local／Remote；本地仅 TOOL，原六参数生成构造／固定配置及远端访问器兼容。新
> resolved-binding 根别名写 v2，旧远端字段形状可读；其他执行快照保持 v1。平台生成目录继续写旧六字段格式，不接受本地目标写入。TOOL
> 目录／执行尚未接线，格式与验证范围见 [实施记录](../history/tools/tool-implementation.md)。
> S1-04 实施同步：新增 ToolProviderDefinition、ToolSchemaDefinition、ToolDefinitionRevision，内部别名
> tool-provider／tool-schema／tool-definition-revision 使用 v1；后者嵌套的封闭目标别名为 target-local／target-remote，不改变
> resolved-binding v2 的 kind 格式。ToolCatalogStore 原子保存固定版本，存储边界校验真实
> checksum、Schema、默认配置及依赖；提供者当前启停、发现／发布、绑定及权限入口仍未实现。

日期：2026-10-04。适用于 `com.arte.ai` 的首批数据声明；存储和预算方法及 MyBatis
事务实现见 [分布式存储与预算契约](distributed-persistence.md)
，调用方法声明见 [AI 调用接口契约](../api/invocation-api-contracts.md)，模型调用及 HTTP API 尚未接入。

S2-03 实施同步：新增 `ToolAdmissionInput` 和耐久 `ToolExecutionSnapshot`，新增根别名
`tool-execution-snapshot`（严格整数 schemaVersion=1），不改变旧执行／生成快照的编码。 v1
仅表达独立本地免费只读调用：原始意图、实际请求、固定绑定方案、完整收紧策略、最多三份去重 Schema 原文及接收时刻；无运行资源／Secret
值。 快照按 Invocation ID 一对一保存，不使用生成专属 `Invocation.contextSnapshotId`。完整载荷摘要保护原期限与身份；
意图摘要排除当前配置及随机身份，执行摘要固定实际版本／配置／Schema／权限上限／相对超时策略。 当前授权与治理仍须重验，快照不授予执行权。S2-03
完成时尚未接入
Worker；后续结果见下段。详见 [实施记录 §11](../history/tools/tool-implementation.md#11-s2-03内部可靠受理与固定执行快照)。

S2-04 复用原 `InvocationResult.Tool`、`tool-result`、ResultRef、Attempt／Invocation、终态事件及 Outbox，未增加状态、字段或
codec 版本。 结果字节先保存，完成事务校验其真实类型／归属／尝试／callId／摘要及 outcome／error，再原子提交引用、终态与事件。
新派发器只接受独立本地免费只读快照，不根据缺少 budgetRef 自动推断任意工具免费；资格由显式宿主端口重验。 已接入内部
Worker，公开 HTTP
和分类调度仍待后续，见 [实施记录 §12](../history/tools/tool-implementation.md#12-s2-04tool-worker-派发及完成)。

S2-07 编码同步：ToolBindingCommand 新增 ENSURE_DEFAULT；只有该动作的 tool-binding-receipt 写 schemaVersion=2。 原绑定定义／修订／解析及
SAVE、UPGRADE、SET_ENABLED 回执仍写 v1；新 codec 兼容原回执，并严格拒绝动作与版本不匹配。 不改变 Invocation／Attempt／Turn
或预算快照。先统一升级可读 v2 的管理节点再开放新命令，回退不能删除审计或伪改版本号。 HTTP 的 configurationJson／documentJson
是精确标准 JSON 展示字段，不是内部多态信封；详见 [tool-http-api.md](../api/tool-http-api.md)。

## 1. 所有权、关系与实现范围

```text
Conversation（归属、配置、版本、资料关联）
  └─ Turn（固定用户输入、历史路径、回答候选）
       └─ Invocation（一次逻辑能力操作的权威状态）
            ├─ Attempt（实际尝试、归属、发送／执行事实）
            ├─ ContextSnapshot（实际输入与来源）
            ├─ ExecutionEvent（保存后的批次与状态）
            └─ ResultRef → ModelResult／其他专有结果
```

Conversation 不保存执行状态的另一份权威副本；它通过执行引用展示状态。一个 Turn 可以关联多个 Invocation，例如用户重新生成回答。一次
Invocation 可以有多个 Attempt，例如允许的自动重试。

动作、向量或后台能力调用可以没有 Conversation／Turn。会话不持有另一份执行终态；关联资料不授予资源访问权。Conversation／Turn 的
version 与 Invocation／Attempt 的 version 分别用于所属对象的条件更新，不混用。

当前代码包含不可变值对象、结构校验、状态关系谓词，以及独立存储／预算方法契约和 MyBatis 事务实现；第 1～3
步受理协调、固定配置及字节存储已接入，派发与其余策略后续实现。上述实施进度保留原阶段口径，后续派发见执行实施说明。2026-10-28
第一批公共契约迁移：固定定义、资源版本、产物引用及结构化值已移入 `arte-core`；通用校验、规范化编码和摘要也由 core 提供，AI
保留兼容委托入口。第二批已将 `ExecutionOwner` 迁至 `core.pojo.platform`，AI 的 `ExecutionOwners` 保留上下文转换；
`ExecutionPrincipal` 与 core 当前主体显式对齐，详情见 [身份与归属迁移](../history/execution-identity-migration.md)
。执行身份快照、其他执行信封与
`SourceRef` 仍留在 `ai.common`
，详见 [第一批公共契约迁移](../history/public-contracts-migration.md)。复用现有 `ExecutionContext` 和运行上下文分离，不改变旧
`ai`
、公共认证链路或文章实现。

## 2. 提交、重试、重新生成与编辑重发

| 操作                                 | 身份与处理                                                                                               |
|--------------------------------------|----------------------------------------------------------------------------------------------------------|
| 相同作用域幂等键、相同规范化请求摘要 | 返回原 Invocation／AcceptedExecution，不再次派发                                                         |
| 相同作用域幂等键、不同规范化请求摘要 | 明确拒绝，不覆盖原输入                                                                                   |
| 系统允许的自动重试                   | 原 Invocation 下新增 Attempt；序号增加，仍受期限、总尝试数和预算限制                                     |
| 用户主动重新生成                     | 新 Invocation、新幂等键；保留原 Turn，通过 replacesInvocationId 关联原调用；原结果仍可查询               |
| 用户编辑输入后重发                   | 新 Turn、新 Invocation；supersedesTurnId 关联原轮次，parentTurnId 明确新历史路径；不修改已执行的用户输入 |
| 重放事件／查询结果                   | 只读取记录，不建立 Invocation 或 Attempt                                                                 |

当前存储的幂等作用域包括 tenant、workspace、subject 和稳定
capability.id；目标会话／动作身份进入请求摘要，同键换目标明确冲突。服务端计算请求摘要，覆盖固定能力／绑定版本、实际业务输入、资料／快照内容、执行选项、关联轮次等有效语义。排除新分配
executionId、traceId、授权解析时刻等临时数据；deadline
应使用可复现的请求期限策略参与摘要，不能把每次接收时重新计算的时间直接造成同键冲突。具体规范化编码仍由准入实现固定；当前耐久去重记录不自动过期，后续归档须保持约定的保留窗口。

已知终态不返回 RUNNING。UNKNOWN 停止新执行，可以依据同一次远端操作的核对证据收敛到
SUCCEEDED／FAILED／CANCELLED，不能重新排队或盲目派发。此处 terminal 表示已停止执行，UNKNOWN
的结果事实仍可经核对收敛，并追加更高序号的终态事件；其他确定终态不能被重新生成覆盖。状态图谓词只是必要条件，存储仍须检查版本、执行归属和核对证据，并记录审计。Attempt
超时或中断不表示未执行，也不证明没有费用；错误 certainty=UNKNOWN 时必须使用 UNKNOWN 状态，不能以普通失败隐藏不确定性。

## 3. 首批类型与字段约束

| 类型              | 关键字段及边界                                                                                                                                                         |
|-------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Conversation      | owner、title、version、固定 chatProfile、resources、ACTIVE／DELETED、创建／更新时间                                                                                    |
| Turn              | 固定 userMessage、parentTurnId、supersedesTurnId、invocationIds、selectedInvocationId、version；选中项必须属于候选列表，实际归属和成功／部分结果展示规则由会话服务校验 |
| InvocationRequest | capability、binding 的固定定义引用；Kind、受约束 CapabilityInput；ExecutionOptions、服务端 ExecutionContext；必须有幂等键且选项不得延长期限                            |
| Invocation        | requestDigest、可选会话关联／contextSnapshotId／原调用引用、state、version、activeAttemptId、结果／错误、时间；完整成功要求非 partial 结果且无错误                     |
| Attempt           | attemptNumber、workerId、fencingToken、租约期限、version、状态、Dispatch、远端请求标识、预留引用、Usage、ExecutionError；UNKNOWN 必须保留可能已执行事实                |
| ContextRequest    | 显式消息、历史选择、memoryIds、resources、target、ContextBudget；history=null／空记忆列表明确表示不加载                                                                |
| ContextSnapshot   | 实际历史轮次、固定模型绑定、最终规范化消息、来源片段、裁剪事实、Token 容量与计数依据、SHA-256 摘要、保留期限                                                           |
| GenerationRequest | messages、GenerationOptions、允许 ToolDefinition、TextOutput／StructuredOutput；只有描述，不持有执行回调                                                               |
| ModelResult       | 实际模型身份、助手输出、FinishReason、complete、结构化结果、Usage、来源；complete 不代替平台状态或领域保存                                                             |
| Usage             | UNKNOWN／ESTIMATED／PROVIDER_REPORTED；单项 null 为未知，0 为已知零；报告值也允许部分项缺失                                                                            |
| BudgetReservation | 绑定 Invocation／Attempt、Money、固定费率版本、状态、version、有效期；记录存在不表示事务已提交                                                                         |
| BudgetSettlement  | settlementKey、reservationId、Usage、charge、状态及时间；未知费用仅能待对账，RELEASED 要求已知零费用                                                                   |

身份、归属、错误事实及编码信封由服务端生成。外部 DTO 不直接反序列化
ExecutionContext、owner、租约、状态或已受理记录；客户端可以表达待验证的资源选择和执行要求。模型只能提出内容或工具请求，不能生成可信主体、工具权限、来源证明和发布版本。

nullable 仅用于注释说明的“未选择”“不存在”“尚未知”字段；必须存在的集合使用空不可变集合，集合及元素不允许 null。对象使用
record／封闭的嵌套结果族；List／Map／Set 防御性复制，向量使用不可变 Float 列表，避免数组通过访问器被修改。StructuredValue
是有界不可变 JSON 值树，禁止通过 Object 字段装入 SDK 实例、线程、连接或可变 POJO。

## 4. 上下文、生成与输出身份

ContextRequest.HistorySelection 是选择条件；快照中的 history.turnIds 必须是实际选入路径上的轮次，不保留“最近 N
轮”的模糊条件。ContextSnapshot.messages 已包含实际编入的资料，fragments 用于来源映射和范围展示，不能再拼接一次。maxInputTokens
加输出／工具预留不得超过固定模型窗口；计数同时记录 estimatedTokens 和 tokenizerVersion，不能把字符长度当作 Token。

Fragment.originalCharacters 及 Truncation 包含实际裁剪说明；全文未带入、被完全省略或不支持的内容均须准确呈现。服务端核对
citationId、固定资源版本、范围及摘录摘要，不能把模型产生的任意链接当作经过校验的来源。资源授权和目的地外发策略在读取／发送边界重新检查，过期快照禁止直接作为新输入；expiresAt
本身不删除文件或数据库字节。

GenerationEvent 只表达适配后的 TextDelta／ToolCallDelta／UsageReported／Finished，没有平台耐久游标。工具参数增量可能是不完整
JSON，必须聚合为 ToolCall 后再解析、Schema 校验和重新授权。助手消息可只含工具提议，工具响应需有 toolCallId；跨消息提议／响应配对由组装器校验。

ExecutionPayload.OutputBatch 将增量组成有界批次；ExecutionEvent 的 sequence 在单一 executionId 内跨 Attempt
单调递增，Cursor.afterSequence 是排他位置，0 表示从首个保留事件开始。事件类型与负载必须匹配，负载类型／版本在白名单编码注册表中解析；通知只能唤醒订阅者，遗漏通知从
EventStore 回读。游标不含凭据，订阅与结果查询重新授权。

ModelResult 的 LENGTH、CONTENT_FILTER、OTHER 不可声明 complete；完整输出可能仍未通过业务 Schema
校验。终态事件及结果引用在权威状态提交后发布；分离的事件库用 Outbox 补齐，不靠 Flux.onComplete
推断成功。用户取消观看不会生成取消任务命令；ControlReceipt.ACCEPTED 只是控制请求受理，取消与成功竞态由执行权威判断。

## 5. 其他能力输入与结果

| 能力     | 请求                                                                     | 结果与限制                                                                                                                                              |
|----------|--------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------|
| 向量     | EmbeddingRequest.Input 的稳定 inputId＋文本                              | EmbeddingResult 固定模型、spaceId、维度、有限数值向量与 Usage；validateAgainst 检查数量／顺序／身份。spaceId 的可信生成由模型、预处理及索引版本规则落实 |
| 工具     | ToolInvocation 的 callId、固定工具定义、StructuredValue.ObjectValue 参数 | ToolResult 保留结构化输出、来源、产物、实际副作用与错误；UNKNOWN 不作为安全重试证据                                                                     |
| 媒体     | MediaRequest 的类型、提示和产物参考                                      | MediaResult.Completed 必须有本系统产物；Pending 保留远端任务。未启用媒体执行时不注册可执行能力                                                          |
| 远程应用 | START／CONTINUE、结构化输入、可选隔离会话                                | RemoteApplicationResult.Completed／Pending；task 与 session 的 owner 和 connection 一致，执行前仍与当前主体／实际绑定核对                               |

ArtifactRef 只能代表已经校验并转存到本系统的固定产物；供应商临时 URL 的下载、校验、有效期和转存归连接／产物实现处理。引用不授予下载权。RemoteTaskRef
的远端状态和控制能力不等于本地 Invocation 状态，不承诺平台可以逐步拦截远端内部执行。

## 6. 校验、版本及序列化

构造器执行 SDK 无关的结构校验：非空、范围、唯一标识、必要字段、有限向量、时间顺序与状态内的一致性。当前绝对结构上限为标识 256
字符、文本合计 1,000,000 个 Java 字符、常规列表 256 项、消息部件／产物 64 项、工具 128 项、结构化树深度 32／节点
10,000。执行选项上限为尝试 10 次（含首次）、输出 32 MiB、工具步骤 100／并发 16；默认聊天应使用更低配额并可禁用工具。字符上限不等于字节、Token
或费用；同时限制请求总字节与运行缓冲。

数据布局初版为 v1。持久化／传输编码信封必须携带受信类型别名和 schemaVersion，引用的定义 version 与记录的乐观锁 version
是不同概念。ExecutionEvent、ResultRef 已显式包含相关编码版本；其他根记录由对应编码信封携带。以下约定区分内部耐久快照与尚待实现的
HTTP 传输编码；内部白名单实现见 [存储契约](distributed-persistence.md)：

- 使用受信别名（例如 `ai.invocation`、`ai.output-batch`），白名单映射到固定具体类型；不启用按任意 Java 类名的默认多态反序列化。
- HTTP 传输中 StructuredValue 映射为标准 JSON 值；内部快照使用显式类型包装。消息部件、输出格式、增量事件和异步结果使用显式
  discriminator。CapabilityInput 解码依据已登记能力／Schema，不能相信客户端提供的类名。
- Instant 使用 UTC ISO-8601；Money.amount 使用十进制字符串，currency 使用 ISO 币种代码；摘要使用小写 SHA-256
  十六进制。大序号在浏览器协议中使用十进制字符串，避免 JavaScript 数字精度损失。
- 增加可选字段须明确默认含义；移除／改义字段或增加不兼容枚举值升级 Schema，并为旧任务提供转换或旧版本
  Worker。未知版本明确拒绝，不用默认值冒充兼容。
- 不序列化 ExecutionRuntimeContext、进程内取消信号、Authentication、凭据或 SDK
  对象；引用再使用时重新授权。含全文的请求／结果不能直接写入普通日志，record.toString () 也不例外。

Java Serializable 用于测试数据不持有运行对象；测试仅对自身创建的可信对象做往返。生产存储与网络采用上述版本化显式编码，不使用
Java 原生反序列化接收不可信字节。已新增内部耐久快照的白名单 JSON 编码器；StructuredValue 内部使用显式类型包装，HTTP 标准
JSON DTO 仍由传输适配器落实。

## 7. 存储已落实的保证与应用边界

- 原子受理：当前授权、能力与绑定解析、Schema／角色／模态校验、摘要计算、会话版本及活跃轮次串行校验、幂等唯一约束，以及
  Invocation／Turn 关联与可恢复派发依据提交。
- 执行与恢复：租约和 fencing、Attempt 唯一序号、发出前持久化事实、显式重试策略、未知结果核对、期限与取消命令传播。构造记录不代表这些保证已经实现。
- 上下文与结果：匹配快照的绑定／所有权／输入摘要，检查容量及当前外发许可；验证输出 Schema、工具配对、来源、完整性及产物。
- 预算：预留／结算原子防重、币种与费率一致性、重复结算请求摘要、余额和待对账。预留过期、任务取消或费用缺失都不自动证明可以释放。
- 输出：分配连续持久化序号、保存后发布、历史到实时无遗漏切换、游标过期、慢消费者有界缓冲、终态与结果引用同事务提交。

模型路由、上下文选择和重试保留独立版本化策略边界；当前先固定默认绑定、显式资料选择与保守重试规则。策略方法签名随应用接口设计落实。Agent
决策／结果组合、Workflow／Run、复杂记忆及完整评估数据后置，不为高级场景提前建立持久化引擎。

原子受理、版本／租约／fencing、事件防重／序号／过期游标、终态／结果引用／Outbox
同库提交、预算预留／结算已由 [MyBatis 存储实现](distributed-persistence.md) 落实。固定授权、文本
Schema、规范化摘要、无历史文本组装、快照及结果字节存储和可靠受理由 [受理应用层](../history/admission-implementation.md)
实现；最小文本生成派发、供应商输出校验、终态协调与结果查询已由 [异步执行](../history/execution-implementation.md) 接入。EVENT
发布与实时订阅后续实现。

## 8. 验证

从 backend 运行存储、数据契约及现有执行上下文测试：

```bash
mvn -o -pl arte-ai -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  -Dslf4j.provider=ch.qos.logback.classic.spi.LogbackServiceProvider \
  '-Dtest=com.arte.ai.persistence.*Test,com.arte.ai.contract.*Test,com.arte.ai.context.*Test' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

覆盖不可变嵌套集合、有界结构、能力输入匹配、幂等必需字段、期限、重新生成关系、未知执行与费用、实际上下文、工具提议、向量对应、远端身份及可信序列化往返。现有上下文测试继续验证授权、跨线程身份隔离、Worker
重建与取消／期限。新增存储测试验证 H2 MySQL 模式下的事务回滚、跨实例竞争与恢复；仍须验证实际 MySQL 部署与供应商协议兼容性。
