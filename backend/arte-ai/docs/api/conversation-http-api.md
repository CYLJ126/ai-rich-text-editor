# AI 会话 HTTP 接口

> 状态：现行 · 适用范围：会话创建、列表、元数据、轮次和执行占用 · 最后核对：2026-11-29

接口由 [AiConversationController](../../src/main/java/com/arte/ai/web/controller/AiConversationController.java) 提供，启用条件为
`arte.ai.enabled=true`。下文使用应用内路径，部署配置了 `/arte` 前缀时，请求须加上该前缀。

聊天页通过[会话级占用读取](#conversation-execution-state)
恢复发送条件。恢复操作、页面状态与生成历史规则见 [会话异常恢复设计](../../../../docs/design/ai/ARTE%20AI%20会话异常恢复.md)
，验收范围见 [ER-6 验收记录](../../acceptance/er6/README.md)。

## 认证与公共参数

控制器要求登录。响应式 HTTP 上下文使用当前认证身份核对 `ai:conversation` 及请求的 `scope.tenantId` 和 `scope.workspaceId`
。可信主体、权限和运行发布信息由服务端解析。会话请求期限取 30 秒与平台 `maximum-timeout` 中的较小值。

```json
{
  "scope": {
    "tenantId": "实际授权租户",
    "workspaceId": "实际授权空间"
  }
}
```

列表请求组合 core 的 `PageParam`，省略 `page` 时为 `{ "current": 1, "size": 20 }`。 显式 null、页码小于 1、页大小不在
1～100、偏移量溢出均拒绝；数据库查询不回填或修改请求对象。 当前只提供分页条件，不支持关键词、时间或状态筛选；因此未继承带有这些通用筛选条件的
`BaseParam`。

成功单值使用 `ResultContext<ConversationResponse>`；分页使用 `PageView<T>`，包含 `records/current/size/total`。 分页失败也保持
PageView 结构；返回文案按当前 HTTP 请求 Locale 构建，不依赖数据库线程语言。 请求仍需携带已有系统的登录凭据，并可通过
`Accept-Language` 选择语言。

## 创建会话

`POST /ai/conversation/createConversation`

请求头必须包含 `Idempotency-Key`（非空，最多 256 字符）；客户端为一次创建操作分配唯一键，网络重试沿用原键。

```json
{
  "scope": { "tenantId": "实际授权租户", "workspaceId": "实际授权空间" },
  "title": "最小链路联调"
}
```

title 为非空且最多 256 字符。可选 `chatProfile`、`resources` 委托已有服务校验；首版只支持 profile=null、无关联资料。 省略或传
null 的 resources 规范化为空列表。 同 owner、同键、同内容返回持久化的原会话；同键改变内容返回 409 /
`AI_IDEMPOTENCY_CONFLICT`。 创建不执行模型，不创建或清空预算账本。

## 会话列表

`POST /ai/conversation/listConversations`

```json
{
  "scope": { "tenantId": "实际授权租户", "workspaceId": "实际授权空间" },
  "page": { "current": 1, "size": 20 }
}
```

数据库只查询当前 owner 的记录，通过 COUNT 和 LIMIT/OFFSET 分页，不将全部会话加载到内存。 当前按数据库会话键升序稳定排序，
**不代表创建或更新时间顺序**；跨页并发创建时遵循普通 offset 分页语义。 超出末页返回空 records，并保留请求 current/size 和实际
total。

## 会话详情

`POST /ai/conversation/getConversation`

```json
{
  "scope": { "tenantId": "实际授权租户", "workspaceId": "实际授权空间" },
  "conversationId": "创建接口返回的 ID"
}
```

data 包含 conversationId、title、version、chatProfile、resources、state、createdAt、updatedAt， 不暴露内部 owner
或数据库哈希。不存在和其他用户的会话统一返回 404 / `AI_CONVERSATION_NOT_FOUND`。

## 会话轮次

`POST /ai/conversation/queryTurnsOfConversation`

```json
{
  "scope": { "tenantId": "实际授权租户", "workspaceId": "实际授权空间" },
  "conversationId": "创建接口返回的 ID",
  "expectedVersion": 1,
  "page": { "current": 1, "size": 20 }
}
```

expectedVersion 必填、非负，来自最新会话详情。存储在同一事务锁定会话、核对归属及版本、计数和查询该页轮次，
防止查询期间新轮次插入。多页之间版本变化返回 409 / `AI_VERSION_CONFLICT`；前端刷新详情后从第一页重新读取。 按 sequence
升序返回，空会话返回空分页；跨 owner 和不存在均返回相同的 404。

records 包含固定 userMessage、turnId、sequence、parentTurnId、supersedesTurnId、version、时间戳、 invocationIds 和
selectedInvocationId。回答文本、执行状态与用量需通过调用查询接口取得；轮次不复制第二份执行终态。
当前未自动选择回答候选，selectedInvocationId 可为 null，客户端应保留 invocationIds 用于后续查询。 本接口用于页面展示轮次；生成时由
`ChatHistoryLoader` 按固定业务版本和当前有效候选加载最近最多十轮。符合恢复条件的失败轮整体跳过，已受理的生成使用固定的上下文快照。任意旧轮编辑／历史分支仍不支持；
`ConversationService.history` 的显式选择接口仍不支持。

### 历史提问资料

`POST /arte/ai/chat/commands/turn-articles` 接收 `scope`、`conversationId` 和 `turnId`，读取该轮首次受理时的文章版本与范围。返回
`recorded`、`unavailable` 和已通过当前授权的 `articles`。旧轮次缺少受理记录时返回 `recorded=false`。这项查询与回答候选的切换无关。

`POST /arte/ai/chat/commands/result-evidence` 按指定候选返回回答来源。可选 `historySources` 标出由会话历史带入的已核验来源。资料裁剪仍由
`truncations` 提供。文章侧栏在展开「查看资料」时按需调用两个接口。

## 错误与验证

### 调试日志

会话查询的诊断上下文包含范围、目标、分页和版本，授权解析后补充 `traceId`、`executionId` 和稳定主体 ID。HTTP 异常处理器可从
WebFlux 请求属性读取诊断上下文。

- `AI conversation query started/completed`（DEBUG）：操作、范围、分页、版本、耗时、总数及本页记录数；失败摘要
  `AI conversation query failed` 为 WARN，含与 HTTP 一致的 trace ID。
- `AI HTTP failure`（ERROR）：HTTP 路径、请求诊断上下文、异常类型、根因类型和脱敏后的堆栈。预期 4xx 记录 `AI HTTP rejected`
  （WARN）摘要。

按 `traceId` 关联会话查询摘要与 `AI HTTP failure` 中的根因。可单独为
`com.arte.ai.application.conversation.DefaultConversationService`
启用 DEBUG 以查看完整的查询摘要。

日志保留异常类型和栈帧，省略异常消息、认证头、幂等键、聊天正文、内部 JSON 快照、绑定参数及结果正文。

### 响应与契约验证

- 400：请求格式、字段、分页、幂等键或当前不支持的会话配置。
- 401：没有有效登录身份。
- 403：当前登录身份无权使用请求空间或 ai:conversation。
- 404：会话不可见或不存在。
- 409：幂等内容冲突或会话版本冲突。
- 500：基础设施错误，仅返回 core 的安全错误文案。

现行持久化回归见 [R2DBC MySQL 用例](../../../arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)
，涵盖默认创建、原键回执、元数据游标、权限和置顶并发。完整验证范围见 [ARTE AI 部署验收](../../../../docs/verification/ARTE%20AI%20部署验收.md)
。阶段诊断和测量见 [会话目录验收记录](../../acceptance/conversation-directory/2026-10-15-directory-acceptance.md)。

## 会话目录与元数据接口

`/AI/Chat` 使用本节接口加载目录和更新元数据。路径以 `/ai/conversation/` 开头，响应使用 `ResultContext<T>`
，包括游标分页和失败结果。服务端核对当前认证、空间和会话归属，写入另核对当前写权限。

| POST 路径                 | 请求字段（均含 scope）                                                | data                 |
|---------------------------|-----------------------------------------------------------------------|----------------------|
| createDefaultConversation | scope、可选 localDate（yyyy-MM-dd）；Idempotency-Key 必填             | ConversationResponse |
| getConversationMetadata   | conversationId                                                        | Item                 |
| renameConversation        | conversationId、expectedMetadataVersion、title；Idempotency-Key 必填  | Receipt              |
| setConversationPinned     | conversationId、expectedMetadataVersion、pinned；Idempotency-Key 必填 | Receipt              |
| getMetadataCommandReceipt | commandId                                                             | CommandResult        |
| listConversationsCursor   | pinned、size（1～20）、可选 cursor/includeTotal                       | Page                 |
| queryConversationWindow   | normalSize（1～100）、可选 anchorConversationId                       | Window               |

`scope`、目标和写入版本不可省略。pinned 是明确目标状态，不能省略或用 toggle。 人工名称在提交前去首尾空格，服务端也执行同样规范化，并拒绝空白及超过
256 UTF-16 单元的人工输入。默认创建按上海日期生成 `新会话yyyyMMdd`，同一天允许多个同名会话。页面在点击创建时固定
`localDate`，随 scope 和幂等键保存。服务端校验真实日期并将其计入请求摘要。省略 `localDate` 时，首次创建使用服务端上海日期。

超时或恢复后按原请求字段和原键确认。跨午夜重放返回首次会话
ID，同键改变日期会产生幂等冲突。需要自定义初始名时使用 [createConversation](#创建会话)。

### 元数据与保存确认

Item 字段：`conversationId/title/metadataVersion/pinned/titleManuallyEdited/autoTitleResolved/previewText/`
`userMessageCount/lastMessageGeneratedAt/sortActivityAt/createdAt/statisticsReady`。 不返回 owner、完整消息、资料或执行快照。时间是
UTC Instant，投影和排序保留微秒精度。前端按上海时区显示最后消息时间，当天为 `HH:mm`，今年其他日期为 `MM-dd`，跨年为
`yy-MM-dd`。无消息时 `lastMessageGeneratedAt=null`，排序才回退
createdAt。尚未回填的消息数／时间可以是 null，不能显示成已知的 0。
`statisticsReady=false` 表示回填未完成或历史证据不完整，不得把未知日期伪装成创建日期。

Receipt 包含：`conversationId/commandId/conversation(Item)/pinnedCount/changed`。 成功写入才推进 metadataVersion；同值提交返回
changed=false，不推进版本。 人工改成不同名称同事务设置 titleManuallyEdited=true；改回日期名也不清除该标志。 命名／置顶不推进
Conversation.version，不改消息时间或活动排序。 后台聊天保存先锁定并读取最新会话快照，保留人工名称；元数据保存保留现有执行版本与活跃调用门闩。

```json
{
  "scope": {"tenantId": "tenant", "workspaceId": "workspace"},
  "conversationId": "会话 ID",
  "expectedMetadataVersion": 2,
  "pinned": true
}
```

置顶上限为同 tenant/workspace/subject 下 7 个。服务端使用 owner 名额锁和会话行锁，在 READ_COMMITTED 短事务内检查并提交，
跨进程争抢第 7 位也不能成为 8 个。取消置顶释放名额；重复目标不重复计数，不从 localStorage 导入旧置顶。

改名与置顶共用元数据命令键空间（与创建命令分开）。同键同语义重放原结果；同键不同目标、版本或参数返回 409 /
AI_IDEMPOTENCY_CONFLICT。 **成功及可预期业务拒绝均持久化**，原失败不能因后来名额变化变成一次新写入。 基础设施异常整笔回滚，不伪装成业务拒绝。

`getMetadataCommandReceipt` 在命令已落库时返回 200，data 为：

```json
{
  "commandId": "原 Idempotency-Key",
  "outcome": "VERSION_CONFLICT",
  "receipt": null
}
```

成功时 outcome=APPLIED、receipt 为原 Receipt；查询不再写入。 404 表示当前 owner 未查到已提交回执，
**不能证明原请求未在执行**；可继续查原键或原样重放原命令，不能换键竞争写入。 明确版本冲突后，读取目标最新元数据、由用户确认修订的保存意图，分配新命令键。超时／5xx
保留原请求与原键。 跨 owner 的会话读取／修改统一 404，不泄露其他主体的存在性。

错误：版本／幂等冲突均为 409；第 8 个置顶返回 409 / `AI_PIN_LIMIT_REACHED`（205043），文案为“最多可置顶7个会话，请先取消一个”。
无权限／只读为 403；输入和游标错误为 400；基础设施失败为 500。

### 命名和列表信息维护

- 首条受理的用户问题按扩展字素簇（Java 21 的 `\X`）计数；超过 20 字取前 20 字加“……”，恰好或不足 20 字保留原问题。
- 最新用户问题摘要同理，阈值 30。多个 Text 部分按换行连接；没有文本的附件消息不虚构标题，记录自动处理已跳过。
- titleManuallyEdited 为真时跳过自动覆盖。autoTitleResolved 持久化，只处理首条问题；重试、重新生成不再自动改名。
- HTTP 人工输入上限仍为 256 UTF-16 单元；内部自动标题容纳完整字素簇，避免 20 个带肤色 emoji 被该旧上限切坏。
- 用户消息以 conversationId+messageId 的唯一事实去重计数，不按 Turn 数、Invocation 数或助手数计数。
- 用户生成时间取持久化 Turn.createdAt；助手消息取对应 invocation/attempt 首条耐久 TextDelta 事件 occurredAt。
  同一助手消息后续批次只查去重事实，不重复写列表统计。部分输出也是真实可见消息；usage、工具参数增量和 SSE 到达时间不是消息生成时间。
- 用户投影在受理事务中维护，助手投影在输出事件落库事务中维护；失败整体回滚。后台维护不触发前端列表查询。
- `turnsForChat` 受理响应增加可选 `titleMetadata`：title、metadataVersion、titleManuallyEdited、autoTitleResolved。
  通过目标轻量读取取得，仅供更新名称；不携带摘要／轮数／日期来暗中刷新目录。辅助读取失败返回 null，不影响已受理回执。

### 分页、排序与窗口重读

两区均按 `(sortActivityAt DESC, conversationId DESC)` 排序。conversationId 使用数据库二进制字符排序打破并列。 排序索引覆盖
owner/pinned/active/sortMicros/conversationId。游标目录从元数据表读取，页码查询 `listConversations`
按会话键升序读取。两类接口各自使用其分页参数。

```json
{
  "scope": {"tenantId": "tenant", "workspaceId": "workspace"},
  "pinned": false,
  "size": 20,
  "includeTotal": true
}
```

Page 为 `records/nextCursor/hasMore/total`。服务器读取 size+1 判断 hasMore，未请求 includeTotal 时 total=null，续页默认不计数。
前端应只在初次／显式刷新需要时请求 total。末页 nextCursor=null、hasMore=false；达到前端 100 条保留上限不表示已到末页。 cursor
是不透明 Base64URL 位置，绑定当前 owner、pinned 和固定 V1 排序。它不是凭据或加密数据；客户端必须原样回传，
不能解析用于业务判断。服务端严格校验结构、范围与过滤条件，所有 SQL 始终再次带当前已授权 owner，游标不授予资源访问权。

`queryConversationWindow` 用同一次 REPEATABLE_READ 短事务读取完整置顶（最多 7 条）和连续普通窗口，返回：
`pinned(Page)/normal(Page)/anchorConversationId/anchorFallback`。 普通窗口最多 `min(normalSize,100-本次置顶数)` 条，返回新的
nextCursor，避免先追回已经释放的前部页面。 传可见首个普通会话 ID 时按其 **当前**排序位置从该行开始读取；锚点不存在、越权或已经置顶则
fallback 到第一页。 置顶迁走当前锚点时，客户端应优先传下一可见普通行 ID，以保留位置；像素偏移由前端保留并恢复。 无锚点即数据库第
1 页，供初次、手动刷新和返回顶部使用。

多个请求之间不是冻结的数据库全量快照。消息改变活动排序时，移到续页游标之前的会话可能在本轮浏览未出现；
手动刷新第一页恢复当前顺序。前端每次窗口重读独立批次、丢弃迟到响应、按 ID 去重；这些保护已接入 `/AI/Chat`，
实现范围及隔离验证见 [前端列表验收记录](../../../../frontend/src/pages/AI/Chat/acceptance/conversation-directory-acceptance.md)。

### 元数据表与历史会话

全新部署按 [当前初始化清单](../../../../deploy/mysql/sql/arte-current-schema.sql)
安装 [AI 完整 DDL](../../scripts/arte-ai-ddl-mysql.sql)。创建会话与列表元数据在同一事务内完成。已具备列表元数据的会话持续维护摘要、统计和活动排序。

目录以已保存的元数据为准。缺少元数据的会话可按 ID
读取和继续聊天，目录改名和置顶按目标不存在处理。以往的迁移、回填验证和性能基线见 [会话目录验收记录](../../acceptance/conversation-directory/2026-10-15-directory-acceptance.md)。

<a id="conversation-execution-state"></a>

## 会话级占用读取契约

`POST /ai/conversation/getConversationExecutionState` 请求含 `scope` 和 `conversationId`，使用会话读取授权、ResultContext
及不存在／跨主体统一拒绝规则。 在同一事务／一致性读取中取得权威会话业务版本和当前活动执行，不扫描历史，不创建调用或释放占用。

```json
{
  "conversationId": "<会话 ID>",
  "version": 3,
  "activeExecution": {
    "kind": "INVOCATION",
    "executionId": "<调用 ID>"
  },
  "observedAt": "2026-11-08T00:00:00Z"
}
```

- `activeMediaInvocationId` 与文字执行占用分开。`activeMediaStage` 可能为 `QUEUED`、`GENERATING`、`REMOTE_PENDING`、`REMOTE_RUNNING`、`REMOTE_RECONCILING`、`WAITING_QUERY_AUTHORIZATION`、`WAITING_QUERY_CREDENTIAL`、`RETRYING_QUERY`、`SAVING`、`WAITING_DOWNLOAD_POLICY` 或 `RETRYING_DOWNLOAD`。空闲时清空当前媒体状态。
- 原任务查询资格未通过时返回 `WAITING_QUERY_AUTHORIZATION`。凭据不可用或供应商拒绝查询（401、403）时返回 `WAITING_QUERY_CREDENTIAL`。其他可重试的查询失败返回 `RETRYING_QUERY`。三者均沿用原任务和截止时间。
- 活动媒体的 `mediaProgress` 包含受理时间 `acceptedAt`、可空的保存截止 `saveUntil`（均为 UTC Unix 毫秒）与仅等待下载放行时提供的 `blockedOrigin`。不得传输完整下载链接。使用 `observedAt` 计算排队时长。等待放行时提示联系平台管理员，禁用重复提交，允许刷新原任务。
- 数据位于 ResultContext.data；activeExecution 必填，空闲为 null，非空为 INVOCATION 或 RUN 的类型化引用。缺字段不是空闲。
- version 使用会话行的 version_no，对应提交的 expectedVersion，不是 metadataVersion 或 Invocation.version；占用释放可能不推进该版本。
- observedAt 仅标记观察时间，不是可比较的事务版本、持续有效的授权或占用租约；前端单飞并按本地请求序号忽略旧响应，允许同版本占用变化更新。
- 在进入、恢复、收到终态、重新可见及冲突后读取；活动引用按 kind 观察。旧调用 blocksConversation=false 不意味着当前会话无人占用。
- 必要历史按该会话版本读取，遇到版本冲突废弃组合结果并重读。最终提交仍由会话事务核验版本和占用，409 后保留草稿，由用户决定再次提交。
- 使用现有会话行 gate 字段，不增加表，也不在普通列表每行额外查询活动状态。范围、恢复时效和验收见专项
  §5.2.1、§6.5、ER-AC35～ER-AC37。

存储在同一只读 REPEATABLE_READ 事务内读取会话快照与 gate，再按类型读取并校验活动执行及候选归属。数据库内部
`TOOL_CHAT_RUN` 映射为公开 `RUN`，返回真实 ID，不返回存储哈希。活动记录缺失、归属／版本不一致或未知占用类型明确报错，不猜测空闲；查询不修复、释放或推进会话。
沿用 `ai:conversation` 读取权限与归档可见性；未认证 401，无权 403，不存在／跨主体／归档不可见 404。 前端 API 校验
conversationId、业务版本、必填 activeExecution、引用类型和 observedAt。页面只采纳当前作用域最近一次读取的有效结果，并结合会话版本、必要历史和本地状态判断是否开放发送。

页面保留失败轮、候选、部分结果和费用。生成只采用经核验的完整成功问答，当前有效候选为符合恢复条件的 UNKNOWN
时整轮跳过。已受理请求沿用当时固定的输入。参见 [会话异常恢复设计](../../../../docs/design/ai/ARTE%20AI%20会话异常恢复.md)。
