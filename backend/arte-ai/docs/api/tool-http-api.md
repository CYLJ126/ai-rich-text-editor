# AI TOOL HTTP API（管理与独立调用）

> S6-02 新增 `listExecutions`／`getStatistics` 及工具页“执行记录与统计”，范围为本人当前空间；
> 需要先部署受理查询投影及索引的增量
> SQL。窗口、扫描截断、费用未知及升级步骤见 [执行记录与统计](../implementation/tools/tool-observation.md)。

> S6-01 提供内部 Java 工作流消费契约，不新增 HTTP 路由或可视化工作流页面。步骤身份、恢复和现有执行／预算边界见
> [工作流消费说明](../implementation/tools/tool-workflow.md)。

> S5-03：新增默认关闭的受管 MCP 只读工具，沿用原管理／调用／Run
> 链路；当前协议、会话、结果子集与部署要求见 [MCP 说明](../implementation/tools/tool-mcp.md)。

> S5-02 增量：工具按次价格、可信费用证据、独立／Run
> 账户、费用核对及升级要求见 [工具计费说明](../implementation/tools/tool-billing.md)
> 。下文保留原批次边界，当前收费能力以该说明为准。

S5-01 更新：新增 `arte.http.health` 受控免费 HTTP 只读工具，复用本文发布、默认绑定、预览、提交、查询和停止接口；
`refreshLocalCatalog` 现在也刷新部署代码登记的 HTTP 元数据，不发起远端发现或探测。认证、网络、快照 v5、部署清单和预算边界见
[受控 HTTP 工具说明](../implementation/tools/tool-http-remote.md)。下文按原批次保留历史范围。

S3-02：已新增当前资格下的本人确认／独立审批与待办，WAITING_APPROVAL 为非终态。仅本地免费只读，正式文本 v1
期限不足，不能直接启用人工模式。详见 [审批说明](../implementation/tools/tool-approval.md)。

更新：2026-10-20，S3-02。本接口提供本地目录、发布、当前空间内本人绑定管理及独立免费只读调用。需求见
[需求及设计](../../../../docs/design/ai/ARTE%20AI%20工具.md)
，实现与验证见 [实施记录 §8](../history/tools/tool-implementation.md#8-s1-08管理-api-与现有当前授权)。

S2-02 提供内部本地只读网关；S2-08 新增独立调用预览与可靠提交，详见本文末节。没有绕过耐久受理的同步执行路由。
网关装配及后续接线边界见 [实施记录 §10](../history/tools/tool-implementation.md#10-s2-02本地只读-tool-网关)。

仅当 `arte.ai.enabled=true` 和 `arte.ai-tool.enabled=true` 时注册。复用现有认证、语言和 `ResultContext`； 外部路径前缀为
`/arte/ai/tool`，Controller 路径不包含应用上下文 `/arte`。 启用前须具备现有公共身份／持久化／空间基础、同一物理
`appDataSource` 及相应表，缺少管理授权时装配失败，缺少显式执行授权时新调用不可用。 本次未连接或部署业务数据库，TOOL
共享默认仍关闭；arte-app
已显式登记正式文本计数工具和执行授权，前端提供目录、配置和调用页面。首次发布和配置见 [AI 工具部署与首次使用](../runbooks/tool-deployment.md)
，历史验证见 [S2-09 集成验收](../../acceptance/tools/tool-acceptance.md)。

S2-03 的内部 `ToolAdmissionService` 已由 S2-04 接入 TOOL Worker 链路：同库可靠受理 → 原固定快照／当前资格 → FREE
原子准备 → ToolGateway → 结果字节 → 终态／事件 → Worker ACK。通用协调器按权威 kind 路由，原生成 submit 语义不扩展为 TOOL。
`arte.ai.enabled`、`arte.ai-tool.enabled`、`arte.ai-execution.enabled` 三开关及显式宿主 `ToolAdmissionAccess`、
`ToolExecutionAccess` 齐备时才装配；只启用 TOOL 不需要模型网关／费率／预算配置。worker-enabled 仍独立控制自动消费。 公开 TOOL
预览／提交已由 S2-08 提供；S2-05 查询／快照／事件复用通用 Invocation HTTP，新增 `/ai/tool/cancelToolInvocation`。
ToolInvocationAccess 复核当前读取／控制资格，公共平台已有稳定身份／空间／RBAC 适配；缺端口时拒绝工具访问。
新调用的真实受理／资源权限及领域适配仍须由组合模块提供，不能直接绑定客户端 ExecutionContext。 本批不部署数据库或开启
TOOL。范围与验证见 [TOOL 实施记录 §13](../history/tools/tool-implementation.md#13-s2-05查询取消与本地恢复)。

S2-06 实施同步：分类调度默认关闭。显式部署 `scripts/arte-ai-dispatch-scheduling-migration.sql`，停止旧受理／消费者并排空旧
DISPATCH 后， 统一启用 `arte.ai-execution.scheduling.enabled`，并使 concurrency 与类别槽位总数一致。生产新增 TOOL 受理要求该门槛，
Worker 按类别／空间轮转领取，并在数据库仲裁类别、空间和提供者许可；原生成预算／模型限流保持。
队列准入、原排队期限、取消／终态释放及同构清单门控已接入，OUTCOME_CHECK 仅保留槽位，不冒充已有业务核对。
详见 [TOOL 实施记录 §14](../history/tools/tool-implementation.md#14-s2-06分类容量与排队)。未执行业务数据库部署、真实多节点或生产性能验收。

## 当前权限

请求都必须带 `scope: {tenantId, workspaceId}`。Scope 是待验证选择，真实 owner、actor 和权限由服务端解析；白名单请求拒绝未知字段。
每次读取重新授权；变更及幂等重放在持久化原事务内再次授权。过期 token 中的角色／操作缓存不能作为当前资格。

| 本文标记 | 菜单操作                                | 公共空间／AI 资格                                              |
|----------|-----------------------------------------|----------------------------------------------------------------|
| LIST     | aiTool:list                             | WORKSPACE_READ、当前 AI READ；绑定仅限本人                     |
| WRITE    | aiTool:invoke                           | WORKSPACE_AI_USE、当前 AI INVOKE；工具 requiredScopes 必须满足 |
| DISABLE  | aiTool:invoke                           | WORKSPACE_READ；DATABASE 模式下关闭空间 AI 后仍可停用本人绑定  |
| MANAGE   | aiTool:manage 与 aiConfiguration:manage | WORKSPACE_READ；全局目录治理，空间所有者不自动获得             |

DATABASE 模式读取现有空间 AI enabled 与公共 AI 使用资格，派生 `ai:read`／`ai:invoke`，不查询模型、费率或预算。 FIXED
模式使用与稳定主体、账户、类别、Scope 匹配的启用 grant，其 scopes 决定资格，现有启动校验保持不变。 既有 `admin`
操作标记不绕过账户、租户或空间规则；业务资源权限仍须在实际执行边界检查。

## S2-07 目录与默认配置

已新增 `/AI/Tools` 目录与本人配置页，管理入口总数为 17；S2-08 已接入调用预览／提交／结果，S2-09
已完成正式文本工具、本机集成及性能基线，正式参考环境性能仍待验。

`listTools` 新增可选 `query`（名称／ID／用途，最多 200 字符）、`tag`（精确标签，100）、`providerId`（精确提供者 ID，256）、`state`。
筛选在服务器有界候选页执行，并与主体、Scope、managed 和 provider 一起绑定游标；records 为空仍可能有 nextCursor，条件变化须重启分页。

新增 `POST /ai/tool/prepareDefaultBinding`，需 LIST 和 WRITE 资格及 `Idempotency-Key`，正文
`{scope, tool, configuration}`。 不接受客户端 owner、默认身份、版本策略、绑定 ID 或执行上下文；返回与 saveBinding 相同的
BindingCommand 包装。 默认身份由真实 owner＋稳定 toolId 派生；缺失才创建 PINNED 修订。配置 `{}` 继承工具非敏感默认值；缺必填项返回
422，填写业务字段并用新键提交修正意图。 已有默认绑定直接返回当前指针，不覆盖改名／配置／升级或恢复启用；同键返回原始回执，页面随后
getBinding 读取当前内容。 命令、防重、指针、修订和审计使用原同库事务；没有新增表、工具执行、预算初始化或隐式默认授权。

Schema 响应追加 `documentJson`，绑定 settings 和升级 proposed 追加 `configurationJson`。这是对应标准 JSON
值的精确字符串，不是另一层业务配置。 保留原 document／configuration 字段兼容已有客户端；浏览器编辑／展示精确数值使用原文，提交仍是标准
JSON configuration 对象，禁止 double 归一化。 配置字段应与 Schema 类型保持一致，secret 引用仍只按现有协议处理。

`previewBindingUpgrade` 现允许未修改内容的只读预览，返回当前有效交集；相同基准按已有绑定生命周期校验，变更基准按新绑定校验。
实际 saveBinding／upgradeBinding 仍拒绝 NO_CHANGE；预览不写库、不执行工具、不授予调用资格。新 ENSURE_DEFAULT 命令审计写
tool-binding-receipt v2，部署兼容见实施记录 §15。

## S2-05 查询与停止

状态、结果、批量快照、单页事件和 SSE 使用 `/ai/invocation`
既有接口，详见 [执行查询与停止](invocation-http-api.md#tool-查询与停止s2-05)。 TOOL 当前读取额外要求 `aiTool:list`；停止要求
`aiTool:invoke`，两者均受本人归属及当前空间 READ 约束，不读取模型或预算目录。 新增 `POST /ai/tool/cancelToolInvocation`
，正文 `{scope, invocationId}`，必须提供独立 `Idempotency-Key`。 该入口使用 `ai:read` 上下文及独立控制资格，空间 AI
已关闭时仍可停止已有工具；不需要 aiTool:list，不能以此停止生成。 与通用查询相同，该收尾入口不依赖 TOOL
新调用开关；当前授权端口缺失时拒绝，不提供默认放行。受理与真实执行端口由 arte-app 的 PlatformToolExecutionAccess
显式提供，当前免费策略仅覆盖受信文本计数工具。

返回 ACCEPTED／202 只表示取消命令已保存，同键重放返回原回执；终态只以调用查询为准。未执行取消没有 ToolResult，运行中取消可能为
UNKNOWN。 默认绑定、公开调用提交及试用页面已由 S2-07／08 提供；停止入口仅接收控制命令。管理接口现共 17 个。

新调用开关关闭时仍须保持通用执行装配可用；本批未改变至少需要一种派发器的启动约束。

## 请求与分页约定

- 全部 JSON POST。以下“额外字段”之外均须包含 scope；引用采用 `{type,id,version}`，不接受任意类型名或执行器定位。
- 七个写入口必须提供 `Idempotency-Key`
  ：refreshLocalCatalog、publishTool、setToolState、saveBinding、prepareDefaultBinding、setBindingState、upgradeBinding；最长
  256 字符。原因 reason 必填，最长 1024 字符，不写日志。
- expectedVersion 是十进制字符串。初次发布／新建绑定使用 `"0"`；已有对象必须使用当前版本，不能使用 JSON 数值或 latest。
- 分页参数 cursor 可空、size 默认 20、范围 1—100；响应 data 为 `{records,nextCursor,scanned,exhausted}`。 scanned
  是本次候选扫描量；可见性过滤后 records 可空但仍有 nextCursor。按 nextCursor 继续，不能由空列表推断结束。
- 游标绑定主体、Scope、操作和筛选条件；切换条件后重新查询。游标不授予权限，不提供跨页快照或 total。
- 配置与 Schema 是标准 JSON；保留精确十进制和显式 null，禁止重复键、深度超限或过大值。客户端仍须使用合适的 JSON 数值处理方式。
  读取上限为深度 24、节点 8192、单对象字段／单数组元素 256、字符串读取累计 1,000,000 字符、数字有效位／scale 绝对值 128；配置另限
  1,000,000 UTF-8 字节，并受工具 Schema 和服务器更低上限约束。

## 接口清单

| POST 后缀             | 权限                                    | 额外字段与返回                                                                                                     |
|-----------------------|-----------------------------------------|--------------------------------------------------------------------------------------------------------------------|
| listTools             | LIST；managed=true 时 MANAGE            | provider 固定引用可选、managed 默认 false、cursor／size；返回版本目录页                                            |
| getTool               | LIST；managed=true 时 MANAGE            | tool 固定引用、managed；返回工具及 input／output／configuration Schema，只有管理详情含默认配置                     |
| listProviders         | MANAGE                                  | cursor／size；返回提供者固定引用及 kind，无内部适配器／连接地址                                                    |
| refreshLocalCatalog   | MANAGE                                  | reason；完整刷新全部本地来源，返回原始命令与当前节点状态                                                           |
| validateTool          | MANAGE                                  | tool、review；只读预检，返回 valid、issues、contractDigest、discoveryChecksum、checkedAt                           |
| publishTool           | MANAGE                                  | tool、expectedVersion、reason、review；返回发布命令回执                                                            |
| setToolState          | MANAGE                                  | tool、action、expectedVersion、reason、existingBindingsUntil 可选；返回状态命令回执                                |
| getToolHistory        | MANAGE                                  | tool、cursor／size；返回治理审计页，不返回审核示例原文                                                             |
| listBindings          | LIST                                    | cursor／size；返回本人在该空间的绑定页                                                                             |
| getBinding            | LIST                                    | bindingId；返回当前指针及完整修订                                                                                  |
| getBindingRevision    | LIST                                    | revision 固定 binding/rN 引用；返回本人不可变修订                                                                  |
| saveBinding           | WRITE                                   | bindingId 新建时省略、expectedVersion、reason、settings；返回创建／保存回执                                        |
| prepareDefaultBinding | LIST 与 WRITE                           | tool、configuration；缺失才创建当前本人默认配置，不覆盖既有选择                                                    |
| setBindingState       | enabled=true 为 WRITE，false 为 DISABLE | bindingId、expectedVersion、reason、enabled；返回新修订命令回执                                                    |
| previewBindingUpgrade | WRITE                                   | bindingId、expectedVersion、settings；返回 valid、changes、compatible、proposed、digest，不写库                    |
| upgradeBinding        | WRITE                                   | bindingId、expectedVersion、reason、settings、expectedPreviewDigest、acceptIncompatible 默认 false；重算后确认升级 |
| getBindingHistory     | LIST                                    | bindingId、cursor／size；返回本人管理审计页                                                                        |

普通目录展示已发布过且当前 requiredScopes 满足的版本，包括废弃／停用的生命周期提示，不展示草稿。
`permitsNewBinding` 是生命周期判断，不代表已具备实际调用资格；执行还须满足独立受理及实际资源授权。

`setToolState.action` 只支持 REENABLE／DEPRECATE／DISABLE；PUBLISH 必须使用独立审核入口。 DEPRECATE 可带 UTC Instant 格式的
existingBindingsUntil；其他约束按生命周期模型验证。 管理历史回执中的状态只是原始决定，不能当作当前状态或执行凭据。

`refreshLocalCatalog` 读取来源时不持有数据库事务，提交时重新授权并原子写入目录事实与审计。固定版本不覆写、新版本仍为草稿，不自动发布。
响应字段 delivery／commandId／result／checksum／providers／schemas／tools／recordedAt 表达原始命令，
nodeState／nodeDiscoveryHealthy／nodeChecksum 表达当前节点观察；重放不重新读取来源，也不恢复本节点健康。 来源失败可耐久保存拒绝；SQL
故障不会保存假拒绝，节点忙返回 409，可同键重试。失败保留旧视图并标记不健康。

## 审核与绑定输入

发布审核 `review` 结构：

```json
{
  "examples": [{"input": {}, "output": {}}],
  "riskEvidence": "风险审核记录说明",
  "minimumApproval": "NONE"
}
```

示例须匹配工具真实 Schema，1—8 对，每份 input／output 不超过 32 KiB 标准 JSON；这里的空对象仅演示形状，不是通用有效示例。
如声明业务／远端幂等能力须提供 idempotencyEvidence；如审核兼容边，提供 compatibleFrom 固定工具引用与 compatibilityEvidence。
minimumApproval 使用 NONE／REQUESTER_CONFIRMATION／INDEPENDENT_APPROVAL，不能低于工具风险要求。 预检不调用业务
invoke、不探测远端，不替代实际发布事务再次检查。

绑定 `settings` 完整表达一份修订，不是字段 patch：

```json
{
  "tool": {"type": "tool", "id": "text.countCodePoints", "version": "v1"},
  "versionPolicy": "PINNED",
  "name": "我的文本统计",
  "enabled": true,
  "configuration": {},
  "secrets": {}
}
```

示例中的工具须先由本地来源登记并发布。versionPolicy 为 PINNED／FOLLOW_COMPATIBLE；FOLLOW_COMPATIBLE 只沿已审核兼容链选择。
省略 policy／networkOrigins 时沿用工具默认限制；若传 policy，需完整提供
timeoutMillis、maxAttempts、retryBackoffMillis、maxInputBytes、maxOutputBytes、approvalMode。
服务器／工具限制与绑定约束求交集，不能扩大权限或网络范围。配置按既有完整配置层规则与默认值合并，对象递归合并、数组／标量／null
替换。 当前本地工具拒绝非空 secrets；常见凭据字段也会拒绝，此辅助检查不代表能够识别所有秘密。

新建 saveBinding 省略 bindingId、expectedVersion=`"0"`；服务端分配稳定 ID。保存不得改变工具基线，基线变化必须走升级流程。 升级先
previewBindingUpgrade，展示差异后将 digest 作为 expectedPreviewDigest 原样提交，settings 保持相同；不兼容需明确
acceptIncompatible=true。 如果版本、实际方案或服务器限制改变，返回冲突，重新预览。预览方案是管理提示，不是调用授权。

## 回执、错误与联调顺序

成功返回 HTTP 200 和 ResultContext。命令 data 中 delivery 为 APPLIED／REPLAYED，分别表示首次回执／重放；
outcome／rejection（刷新为 result）表示首次实际决定。首次保存拒绝也可能 delivery=APPLIED，必须同时判断 HTTP 状态和原始决定。
重放前仍先验证当前权限，撤权后不能凭旧幂等键读取成功。

| HTTP 状态 | 典型含义                                                 |
|-----------|----------------------------------------------------------|
| 400       | 请求／引用／版本格式错误、未知字段、缺幂等键、JSON 越界  |
| 401／403  | 未认证／当前资格不足                                     |
| 404       | 不存在或越过本人绑定归属，避免泄露他人版本               |
| 409       | 版本／幂等冲突、计划变化、无变化、当前状态不允许或刷新忙 |
| 422       | 配置不合 Schema、策略／网络约束冲突、本地不支持 Secret   |
| 503／504  | 依赖／数据库不可用或管理期限耗尽；不返回原始 SQL／异常   |

validateTool 与 previewBindingUpgrade 的领域预检失败使用 HTTP 200 + valid=false；传输、当前授权或基础设施错误仍使用相应错误状态。
命令领域拒绝的 data 保留安全原始回执；数据库错误不伪造回执。消息遵循现有语言设置，错误码使用现有体系及 AI_TOOL_* 扩展。

必填请求头由 Spring MVC 根据 Controller 的 `@RequestHeader` 声明校验，缺失时在进入业务方法前抛出
MissingRequestHeaderException。TOOL 管理／独立提交入口将其明确返回为 HTTP 400、code=205055，data 保持 null；例如：

```json
{
  "code": "205055",
  "desc": "缺少必填请求头：Idempotency-Key。请在请求头中补充后重试。",
  "success": false,
  "data": null,
  "statistics": null
}
```

提示按请求语言提供简体中文、繁体中文和英文；请求头转换后为空时提示该必填头无效。日志保留固定原因
`reason=MISSING_REQUEST_HEADER`（转换后为空为 `INVALID_REQUEST_HEADER`）及服务端声明的 `header=Idempotency-Key`，
不记录请求头值、请求正文或原始异常消息。校验不改变幂等语义：同次重试复用原键，新操作使用新键。

请求体的 `@Valid` 字段校验失败同样保留 HTTP 400、code=205055、data=null，desc 按请求语言列出字段路径及固定约束原因； 例如
publishTool 只提交 scope／reason 时，返回
`请求参数校验失败：expectedVersion (必填), review (必填), tool (必填)。请检查必填项及字段约束。`。 日志增加
`reason=INVALID_REQUEST_FIELDS fields=[expectedVersion:REQUIRED, review:REQUIRED, tool:REQUIRED]`。 字段去重排序，最多显示
16 项，区分必填、格式、数值范围、长度／数量及一般非法值；不输出提交值、原始校验消息或动态 Map 键。 这只细化 Bean Validation
失败的提示，JSON 无法解析、业务资格与领域拒绝仍按各自既有规则处理。

建议本地联调顺序：登记真实来源／适配器 → 管理刷新 → managed 目录读取草稿 → 审核预检 → 发布 → 普通目录读取 → 新建本人绑定 →
修订／历史读取 → 升级预览／确认 → 停用。

管理阶段未提供的 invokeTool 与审批入口现已在后续章节实现；ensureDefaultBinding、resolveToolSet、工具聊天仍未提供。 提供者单独
syncProvider／setProviderState 须配合后续可变治理及远端接入实现；当前完整刷新不提供任意 URL 或客户端注册适配器的入口。

## 分类调度拒绝（S2-06）

受理队列满：HTTP 429，code=205056（AI_DISPATCH_QUEUE_FULL），Retry-After: 5。尚未受理，不产生 Invocation／Attempt 或费用预留；
查询原幂等身份后使用同一业务键重试，不靠换键规避配额。相同请求已经受理时返回原回执，不重复占用队列。 调度权威、清单或配置不满足执行条件时：HTTP
503，code=305003（AI_DISPATCH_UNAVAILABLE），不降级为无限并发。 当前仍没有公开 TOOL 提交 API；以上是内部受理错误及现有 HTTP
错误适配的契约，后续提交入口复用它，不新增隐式调用路径。

## S2-08 独立调用预览与提交

路径前缀 `/arte/ai/tool`，两个新入口均要求真实登录、当前空间 AI INVOKE／READ，以及宿主 ToolAdmissionAccess 明确批准 aiTool:
invoke、当前免费只读和实际资源资格；该端口在真实受理事务内再次复核。缺少受理／执行授权端口时返回 503。
仅三个功能开关同时开启才注册新入口；停止／历史查询的注册条件独立，不随新调用开关一起关闭。

| POST 后缀         | 正文                                                     | 结果                                                    |
|-------------------|----------------------------------------------------------|---------------------------------------------------------|
| previewInvocation | `{scope,input}`                                          | HTTP 200，`ToolInvocationPreviewResponse`，不执行或写入 |
| invokeTool        | `{scope,input,expectedPlanDigest}`，必填 Idempotency-Key | HTTP 202，AcceptedExecution；受理后异步执行             |

`input={bindingId,arguments,timeoutSeconds?,maxAttempts?,maxOutputBytes?,budgetRef?}`。arguments 为标准 JSON 对象，保留精确数值，
拒绝重复键／过深／过大输入；业务参数仍由固定输入 Schema 独立校验。timeoutSeconds 为 1～3600 整数，maxAttempts 为 1～10，
maxOutputBytes 为 1～33554432，实际值取工具／绑定／服务端上限交集。次数上限不授权自动重试。 白名单拒绝
owner、actor、scopes、target、余额／费率／费用事实等额外字段。S5-02 仅增加已授权账户选择 budgetRef：收费必填，免费禁止。

预览返回 planDigest、binding（p1）、revision（rN）、tool、title、inputSchema、argumentsJson、configurationJson、
timeoutMillis／maxAttempts／maxInputBytes／maxOutputBytes、approvalMode（NONE／REQUESTER_CONFIRMATION／INDEPENDENT_APPROVAL）、billingMode（FREE／CHARGE）、costDescription，以及收费时的
budgetRef／price。 不暴露内部执行目标、临时授权或完整快照。预览只规划，不预占队列；正式提交仍需分类调度就绪。

摘要覆盖真实 owner、完整参数／限制意图、固定工具／配置／策略、权限上限和 Schema；忽略临时 ID、trace、绝对期限。 参数、有效版本或限制变化使新提交返回
409／205053，需重新预览。同键重放从原快照比较意图与摘要，返回原执行编号及受理时间， 不跟随新的兼容版本；异义冲突为
409／205027。提交事务对真正胜出的原／新快照再次门控，不能借并发重放绕过摘要校验。 当前受理免费工具无
budgetRef，不调用模型、不预留或扣减模型预算。S5-02
收费调用使用已批准工具费率账户及原账本，见 [计费说明](../implementation/tools/tool-billing.md)。

状态／结果沿用 invocation/getInvocationStatus、getInvocationResult；TOOL 结果追加 outputJson，页面按纯文本显示精确 JSON。 停止用
tool/cancelToolInvocation；停止回执只说明命令事实。人工审批入口见下节；写工具、远端与费用核对仍在后续阶段。

受理期限耗尽返回 HTTP 504／code=205005；调用总期限包含预检、当前授权、数据库持锁等待、排队和执行，不能通过前端传入更长时长
放宽工具策略。HTTP 超时、断开或回执丢失均不能推断受理事务已经结束。页面对提交明确显示“工具调用受理超时，提交结果尚待确认”，
保留原正文和 Idempotency-Key，使用“确认原调用”取得原回执或明确拒绝；刷新不自动重发。
用户可明确确认后暂存完整原提交，再预览并确认新的独立调用；暂存不表示原调用失败或被取消，恢复仍使用原正文／原键。
该页面行为仅增加浏览器会话内的恢复记录，不新增 HTTP 接口，也不改变原调用期限。 预览／查询超时仅提示请求超时，不声称已有提交。兼容旧响应中
code=205005／HTTP 409 时，同样保留原提交身份。

## S2-09 正式文本工具与启动发现

开发期已将 `text.countCodePoints@v1` 总预算统一为 30 秒，只保留 v1。已登记旧 5 秒定义的开发库需清理关联测试数据、
更新清单后重新发现／发布／建绑，运行时不覆盖固定契约。见 [超时证据与开发期重建步骤](../history/tools/tool-timeout-incident.md)。

arte-app 提供 `text.countCodePoints@v1`（文本字符计数），参数 `{ "text": "A😀中\n" }`，成功 outputJson 为
`{ "codePoints": 4 }`。按 Unicode 码点计数，空格／换行计入，组合字符及组合表情可有多个码点；允许空文本。输入 Schema 最多 65536
码点，同时受有效输入 JSON 字节上限约束（共享默认 65536 字节），不是对任意 65536 字符的接收承诺。配置必须 `{}`；无
Secret、网络、文件、模型和费用账户。

发布仍须 MANAGE 和显式 review；使用仍须当前 aiTool:invoke／空间 AI 使用资格与个人绑定。FREE／NOT_RESERVED 是该固定实现经宿主认可的策略，不按
READ_ONLY 推断。

`arte.ai-tool.discovery.refresh-on-startup=true` 可使每个节点在 Worker 启动前完整发现（最多等待 30 秒）；默认
false，失败拒绝启动。它不构造管理用户或管理审计回执，不自动发布／建绑／授权。`refreshLocalCatalog` 继续是有当前 MANAGE
检查、命令审计及幂等回执的显式管理入口。工具清单和首次发布 JSON
见 [首次发现、发布和试用](../runbooks/tool-deployment.md#首次发现发布和试用)。

## S3-02 本人确认／独立审批

额外要求 `arte.ai-tool-approval.enabled=true` 和显式宿主 ToolApprovalAccess；其余
AI／TOOL／执行及当前平台基础沿用独立调用。不安装新表不开启人工受理。独立审批还需受信 Scope 名单及当前 aiTool:approve，admin
不自动具备该操作；本人确认需要当前 invoke 资格。具体部署见 [审批说明](../implementation/tools/tool-approval.md)。

三个接口均为 POST `/arte/ai/tool/...`，返回现有 ResultContext 包装，不接受 owner／actor／scopes／审批名单。以下 Scope 使用现有
tenantId／workspaceId。

| 路径                 | 请求正文                                                                                                                  | 返回 data                          |
|----------------------|---------------------------------------------------------------------------------------------------------------------------|------------------------------------|
| getApproval          | `{scope, approvalId}` 或 `{scope, invocationId}`，定位字段必须二选一                                                      | 详情白名单                         |
| listPendingApprovals | `{scope, cursor?, limit?}`，默认 10、上限 20                                                                              | `{records, nextCursor, exhausted}` |
| decideApproval       | `{scope, approvalId, expectedVersion:"0", subjectDigest, decision:"APPROVE"}`；decision 也可 REJECT；Idempotency-Key 必填 | HTTP 202 决定回执                  |

详情包含 approvalId、invocationId、字符串 version、subjectDigest、mode、state、requesterSubjectId、固定
approverSubjectIds、title、toolVersion、bindingVersion、argumentsJson、configurationJson、sideEffect、expiresAt、executeNotAfter、decidedBy、decidedAt、invocationState、mayDecide、requester、serverTime。JSON
原文保持精确数值；不返回内部授权、Secret 或执行器。mayDecide 是读取时提示，决定仍重新授权并在事务内检查数据库期限。

列表仅返回编号、工具标题、模式、expiresAt 和 mayDecide；按 actor／Scope
的参与者索引及稳定游标查询，当前权限过滤后可能空页且仍有下一游标。不得以列表为空推断所有记录已处理。历史按编号读取仍需当前资格。

回执包含 approvalId、invocationId、字符串 version、state、invocationState、decidedAt。version 是审批版本，与 Invocation
版本分开。客户端先保存完整命令与键，结果不明时使用同键同正文确认；旧版本、摘要变更或相反决定不能覆盖已生效决定。批准只表示原调用进入排队，执行结果继续走原查询／事件流。

预览增加 approvalWindowMillis、executionMarginMillis、approverSubjectIds。窗口覆盖在原调用总期限内，不额外增加执行时间；独立审批必须完整容纳
15 分钟及至少 30 秒执行余量。错误 `205057 AI_TOOL_APPROVAL_WINDOW_INVALID` 表示期限不足，
`205058 AI_TOOL_APPROVAL_UNAVAILABLE` 表示未开启或缺可信审批政策／名单；按现有 AdmissionException 映射返回错误，不静默降级。正式
text.countCodePoints@v1 30 秒契约仍不能承担人工模式。

## S3-03 受控业务写工具

沿用 previewInvocation、invokeTool 和审批接口，不新增绕过可靠受理的写入路由。`workspace.updateDetails@v1` 输入为字符串
expectedVersion、name、description，目标固定为当前已验证 Scope；不接收另一个目标范围。额外要求当前
WORKSPACE_UPDATE、人工决定及显式宿主写授权，默认 `arte.ai-tool-write.enabled=false`。只有隔离开发验收显式开启才登记写来源／适配器，完整节点清单随之变化。

预览费用文案明确业务写风险；审批详情显示目标 Scope、版本及完整参数。成功结果 sideEffect=CONFIRMED，outputJson 含
workspaceId、name、字符串 version、领域 operationId。`TOOL_RESOURCE_VERSION_CONFLICT` 表示当前版本已变且本次未修改，
`TOOL_RESOURCE_ACCESS_DENIED` 表示领域当前权限拒绝；原调用 UNKNOWN 时保留编号，不更换键重发。参数、部署、领域事务与 S3-04／05
边界见 [写工具说明](../implementation/tools/tool-write.md)。

## S3-04 自动业务结果核对

本批新增后台工作项，不新增 HTTP 路由、权限操作或页面。已受理的 UNKNOWN 可以由受限后台按原领域回执确认， 原
getInvocationStatus／getInvocationResult／事件接口返回新的事实，读取继续校验当前 aiTool:list 及归属。 撤销 invoke
不自动撤销历史读取；读取无权与不存在沿用同样的 404，不因后台收尾恢复权限。 S3-05 已补 requestOutcomeCheck、人工领域证据
confirmOutcome 及核对列表接口，见下一节。
自动查询默认关闭，部署及边界见 [自动核对说明](../implementation/tools/tool-outcome.md)。

## S3-05 人工业务结果核对

已新增 `getReconciliation`、`listReconciliations`、`claimReconciliation`、`requestOutcomeCheck`、`getOutcomeEvidence`、
`confirmOutcome`、`markOutcomeUnresolvable`，均位于原 `/ai/tool` POST 路径。本人进度按 LIST 及原 owner 授权，
managed=true、列表与写命令要求当前显式 `aiTool:reconcile` + 原空间 WORKSPACE_UPDATE；原调用者不能自审。 写命令以原
Invocation／Attempt／operationKey、字符串双版本、原因、下一步及幂等键定位，拒绝客户端自报角色或预算。 当前仅开放数据库可复验的
DOMAIN_RECEIPT，不凭手填来源或浏览器结论提交成功；无法判定保留 UNKNOWN。
详细请求、响应、额度、超期提醒及部署见 [人工核对说明](../implementation/tools/tool-reconciliation.md)。

## S5-02 账户选择与预览

新增 `POST /ai/tool/availableToolBudgets`，输入 `{scope,bindingId}`；要求当前 READ／INVOKE，返回 `{price,accounts}`。 免费合同
price=null，accounts=[]；收费只列当前批准、已初始化、owner／rate／currency／limit 相符的账户。
模型账户不自动继承，查询失败不能解释为免费。preview／submit 的 budgetRef 纳入确认及幂等摘要，账户或报价变化须重新预览。 Run
提交在 toolBindingIds 外增加 toolBudgetRefs，币种限额涵盖模型和收费工具的共同累计费用。
完整收费边界、费用核对及部署顺序见 [计费说明](../implementation/tools/tool-billing.md)。
