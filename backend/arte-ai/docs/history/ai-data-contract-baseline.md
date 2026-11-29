# AI 数据契约早期演进与验证

> 历史记录。下方版本、装配及测试命令对应各期实现。

现行数据类型与持久化边界见 [AI 数据契约](../contracts/data-contracts.md)
和 [R2DBC 存储及预算事务](../contracts/distributed-persistence.md)。

## 早期数据声明与工具增量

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
> TOOL 评审修订 V0.2：专项 `4.6 明确现有契约影响；受信子预算选择、Run C／H 费用占用、核对证据和带类型候选仍须按阶段扩展类型／codec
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
仅作格式校验；尚未接入目录、发布、执行或内部白名单存储编码。实际字段及验证范围见 [TOOL 实施记录](tools/tool-implementation.md)。
> S1-02 实施同步：application.tool.schema.ToolSchemaValidator 已实现 urn:arte:ai-tool:schema:v1
> 子集的固定引用编译、输入／配置对象根、嵌套值验证、default 声明校验、资源限额及错误定位。它接收 StructuredValue，不补值、不解析远端
> Schema；尚未接入公开入口、工具目录、发布或 Gateway，也未增加存储编码。ToolDefinition 构造器仍只保存 Schema 引用。
> S1-03 实施同步：ResolvedBinding 使用唯一 ExecutionTarget.Local／Remote；本地仅 TOOL，原六参数生成构造／固定配置及远端访问器兼容。新
> resolved-binding 根别名写 v2，旧远端字段形状可读；其他执行快照保持 v1。平台生成目录继续写旧六字段格式，不接受本地目标写入。TOOL
> 目录／执行尚未接线，格式与验证范围见 [实施记录](tools/tool-implementation.md)。
> S1-04 实施同步：新增 ToolProviderDefinition、ToolSchemaDefinition、ToolDefinitionRevision，内部别名
> tool-provider／tool-schema／tool-definition-revision 使用 v1；后者嵌套的封闭目标别名为 target-local／target-remote，不改变
> resolved-binding v2 的 kind 格式。ToolCatalogStore 原子保存固定版本，存储边界校验真实
> checksum、Schema、默认配置及依赖；提供者当前启停、发现／发布、绑定及权限入口仍未实现。

日期：2026-10-04。适用于 `com.arte.ai` 的首批数据声明；存储和预算方法及 MyBatis
事务实现见 [分布式存储与预算契约](../contracts/distributed-persistence.md)
，调用方法声明见 [AI 调用接口契约](../api/invocation-api-contracts.md)，模型调用及 HTTP API 尚未接入。

S2-03 实施同步：新增 `ToolAdmissionInput` 和耐久 `ToolExecutionSnapshot`，新增根别名
`tool-execution-snapshot`（严格整数 schemaVersion=1），不改变旧执行／生成快照的编码。 v1
仅表达独立本地免费只读调用：原始意图、实际请求、固定绑定方案、完整收紧策略、最多三份去重 Schema 原文及接收时刻；无运行资源／Secret
值。 快照按 Invocation ID 一对一保存，不使用生成专属 `Invocation.contextSnapshotId`。完整载荷摘要保护原期限与身份；
意图摘要排除当前配置及随机身份，执行摘要固定实际版本／配置／Schema／权限上限／相对超时策略。 当前授权与治理仍须重验，快照不授予执行权。S2-03
完成时尚未接入
Worker；后续结果见下段。详见 [实施记录 `11](tools/tool-implementation.md#11-s2-03内部可靠受理与固定执行快照)。

S2-04 复用原 `InvocationResult.Tool`、`tool-result`、ResultRef、Attempt／Invocation、终态事件及 Outbox，未增加状态、字段或
codec 版本。 结果字节先保存，完成事务校验其真实类型／归属／尝试／callId／摘要及 outcome／error，再原子提交引用、终态与事件。
新派发器只接受独立本地免费只读快照，不根据缺少 budgetRef 自动推断任意工具免费；资格由显式宿主端口重验。 已接入内部
Worker，公开 HTTP 和分类调度仍待后续，见 [实施记录 `12](tools/tool-implementation.md#12-s2-04tool-worker-派发及完成)。

S2-07 编码同步：ToolBindingCommand 新增 ENSURE_DEFAULT；只有该动作的 tool-binding-receipt 写 schemaVersion=2。 原绑定定义／修订／解析及
SAVE、UPGRADE、SET_ENABLED 回执仍写 v1；新 codec 兼容原回执，并严格拒绝动作与版本不匹配。 不改变 Invocation／Attempt／Turn
或预算快照。先统一升级可读 v2 的管理节点再开放新命令，回退不能删除审计或伪改版本号。 HTTP 的 configurationJson／documentJson
是精确标准 JSON 展示字段，不是内部多态信封；详见 [tool-http-api.md](../api/tool-http-api.md)。

## 早期回归入口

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
