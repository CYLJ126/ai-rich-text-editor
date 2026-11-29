# AI 执行查询与停止 HTTP 接口

> 2026-11-08：[会话异常恢复专项 V1.4](../../../../docs/design/ai/ARTE%20AI%20会话异常恢复.md) ER-1～ER-3 已实现。
> 合格普通文本 UNKNOWN 在原终态事务释放会话占用，原状态及费用事实保留；ER-3 已实现合格失败轮整轮跳过，页面放行仍待 ER-4。

> 2026-10-17 TOOL 评审设计关联：[AI TOOL 专项 V0.2](../../../../docs/design/ai/ARTE%20AI%20工具.md)计划复用本说明的单
> Invocation
> 查询与取消，新增工具业务结果检查／证据确认及独立 Run 查询。当前核对实现不能直接处理免费 TOOL
> 结果；业务成功、费用结算和取消确认分别表达。UNKNOWN
> 界面应展示已知／未知事实、核对时间与责任方，不能提供盲重试；相关新 API 尚未实现。

`AiInvocationController` 提供停止生成、执行状态、结果、单页耐久事件重放和 SSE 通知，沿用已有AI Controller 的 POST、
`@Valid`、
`Mono<ResultContext<...>>` 和请求 Locale。只有 `arte.ai.enabled=true` 与 `arte.ai-execution.enabled=true`
同时满足时才注册；生成、执行配置的前置依赖仍需完整启用。

状态、结果、重放与 SSE 接口只读取，不启动
Worker、不调用模型，也不触发重新生成。停止接口提交耐久取消命令；生成调用可通过 [预算管理员人工核对](budget-http-api.md)
收敛执行与费用。供应商自动查询适配器尚未接入。

## 认证与共同参数

所有请求携带 `Authorization: Bearer <登录 Token>` 和 `Content-Type: application/json`，可通过 `Accept-Language` 指定响应语言。应用
context-path 若为 `/arte`，以下路径均加上 `/arte` 前缀。

`scope` 是选择范围，不是授权凭据。服务器在 MVC 请求线程捕获当前 Authentication，申请 `ai:read`
，服务层再次检查当前授权及主体／空间归属；不接收客户端声明的 owner、权限或原执行上下文。每次读取使用新查询期限（30 秒与服务器
maximumTimeout 中较小值），允许读取已经超过原模型执行期限的记录。读取不需要 `Idempotency-Key` 或预算参数。

## TOOL 查询与停止（S2-05）

本地免费只读 TOOL 已复用本说明的状态、结果、批量快照、事件重放和 SSE。结果 kind 为 TOOL，使用已有 InvocationResult.Tool；
未关联终态引用的暂存字节不可见。无费用预留时 budgetState 为 NOT_RESERVED，不伪造 Token、费率或零金额预留。 查询只读取原
Invocation，刷新、重连和离开页面不会重发工具。UNKNOWN 保留不确定事实，不能通过换键或点击刷新重做。

除当前 `ai:read` 与本人 owner 校验外，TOOL 每次读取还需 ToolInvocationAccess：公共平台验证当前稳定主体、空间 READ 及
aiTool:list。 缺少端口拒绝访问；批量快照将无权项返回 missing，不泄露内容。SSE 建连、通知补读及每 10 秒的撤权检查均覆盖工具资格，权限撤回会终止订阅。
核对完结果字节后还会再次确认读取资格。历史读取不要求工具／绑定仍启用，不使用原执行 deadline 授权本次查询。

新增停止入口：

```http
POST /ai/tool/cancelToolInvocation
Idempotency-Key: <本次停止命令固定键>
Content-Type: application/json

{"scope":{"tenantId":"...","workspaceId":"..."},"invocationId":"..."}
```

本次申请 ai:read 上下文，再单独检查 aiTool:invoke 和当前本人控制资格，取消不要求 aiTool:list；不能用于停止生成。 当前空间 AI
已关闭或 TOOL 新调用开关关闭时，仍可按当前资格查询和停止已有记录。认证／执行基础开关必须开启。
原控制写事务在锁内再次检查资格，首次与重放均不能绕过撤权。回执及 HTTP 202／200 与下文控制契约一致。

TOOL Worker 每 200ms 串行读取耐久取消事实，支持 API／Worker 分处不同实例；此间隔不是生产端到端停止 SLA。 确定未进入业务时为
CANCELLED；进入适配器后，取消订阅不足以证明停止，通常为 UNKNOWN。完成竞争保持真实成功，ACCEPTED 不保证最终 CANCELLED。

重启恢复沿原 DISPATCH 工作项推进；已保存合法结果时只补交原 Attempt 的引用和终态，缺证据且可能执行时为
UNKNOWN，损坏结果明确报故障并保留未 ACK。 这不提供外部业务查询或人工证据核对，§8.8 的业务核对仍属后续 S3；公开 TOOL
调用提交、分类容量及前端不属于本批。

新调用开关关闭时仍须保持通用执行装配可用；本批未改变至少需要一种派发器的启动约束。

## 停止生成

```http
POST /ai/invocation/cancelInvocation
Idempotency-Key: <本次停止请求的固定键>
```

请求正文复用状态查询的 `{scope, invocationId}`，不接受客户端身份、状态或费用证据。 使用当前可信上下文申请 `ai:invoke`
，再检查目标调用的主体归属；不属于当前主体与不存在均返回 404。 缺少／空白／超过 256 字符的幂等键返回
400。停止操作使用独立查询期限，不复用可能已经到期的生成期限。

成功返回标准 `ResultContext`，data 为 `{commandId, executionId, command, outcome, receivedAt}`：

- `ACCEPTED`：HTTP 202，仅表示命令已耐久受理，继续读取权威执行状态。
- `ALREADY_TERMINAL`：HTTP 200，确定终态或 UNKNOWN 都不会被取消操作覆盖。
- 相同主体＋调用＋命令＋幂等键重放原回执，包括原 commandId、时间和 HTTP 状态，不重复生成事件。
- 暂停／继续只有内部契约，返回 `UNSUPPORTED`；HTTP 首版仅提供 CANCEL。

取消回执、CONTROL 事件／发布 Outbox 和固定取消标记在同一事务保存，复用 `arte_ai_operation`，无需新增 DDL。
标记独立于事件保留窗口，事件裁剪后仍可去重和恢复。未创建 Attempt 或确认 NOT_STARTED 时直接提交 CANCELLED／TERMINAL，释放会话门闩；有
Attempt 时推进 fencing，拒绝旧 Worker 的派发和输出。 预算不在控制事务隐式释放：原 DISPATCH Outbox
恢复结算，确认未派发的预留才释放，结算失败保持消息待重投。

运行中的 Worker 按 `min(pollInterval, 1 秒)` 读取共享数据库取消标记，支持不同实例和进程重启， 不依赖 Redis
通知送达。模型订阅被取消后保存已接收并成功提交的部分文字；供应商聚合未产生部分结果时，
部分快照以绑定的模型标识记录，complete=false。已经可能派发的请求按现有确定性契约收敛为 UNKNOWN／INVOCATION_CANCELLED，费用未知时为
PENDING_RECONCILIATION，保留预算预留。ER-2 已将占用释放统一为耐久普通文本资格判定；合法用户停止与其他合格文本 UNKNOWN
均在终态／过期 Worker 收尾事务正常释放。 ChatHistoryLoader 已按统一资格判定跳过合格普通文本 UNKNOWN 整轮，工具、编排子调用及不合格
UNKNOWN 仍拒绝组装。原提问与部分回复保留展示，工具及其他不适用调用仍遵守既有业务核对规则。 新受理不清理旧停止门闩，不新增旧记录迁移。关闭本地
HTTP/SSE 不证明供应商停止或零费用；不自动重发原消息或创建原调用的第二次 Attempt。

正常完成与停止竞争时，已经提交的终态优先；ACCEPTED 回执不保证最终为 CANCELLED。 浏览器断线／退出页面不提交停止请求。前端显示“正在停止”，持续观察原
invocationId； 停止请求网络失败时重试同一个键和目标，不重新提交聊天。

## 状态

```http
POST /ai/invocation/getInvocationStatus
```

```json
{
  "scope": {"tenantId": "example-tenant", "workspaceId": "example-workspace"},
  "invocationId": "<消息提交返回的 invocationId>"
}
```

成功返回 HTTP 200，外层为 `ResultContext` 的 `success`、`code`、`desc`、`data`。`data` 示例：

```json
{
  "invocationId": "<调用 ID>",
  "kind": "GENERATION",
  "conversation": {
    "conversationId": "<会话 ID>",
    "conversationVersion": 0,
    "turnId": "<轮次 ID>"
  },
  "state": "SUCCEEDED",
  "version": 2,
  "activeAttemptId": "<Attempt ID>",
  "budgetState": "SETTLED",
  "blocksConversation": false,
  "resultAvailable": true,
  "thinkingEnabled": false,
  "partial": false,
  "error": null,
  "acceptedAt": "2026-10-07T08:00:00Z",
  "updatedAt": "2026-10-07T08:00:01Z"
}
```

- `budgetState` 查询本次 Attempt 的预留状态：`NOT_RESERVED`（未预留）、`RESERVED`（等待结算）、`PENDING_RECONCILIATION`（待对账，保留
  held）、`SETTLED`（已扣费）、`RELEASED`（已释放）。它独立于 Invocation.version，不能用账户总 held 推断某次调用是否结算。
- `state` 读取耐久 Invocation 权威，不能根据 HTTP 200 或事件流结束判断生成成功。
- `conversation` 可为 null；其中 `conversationVersion` 是受理时的会话版本，不是当前会话版本。
- `resultAvailable` 表示已有耐久结果引用，不表示输出完整，也不代替读取结果时的字节完整性校验。没有引用时 `partial=null`。
- `thinkingEnabled` 表示该普通聊天调用的固定请求启用了思考，用于决定是否访问思考接口。思考内容是否存在及当前读取权限由思考接口单独确认。
- `FAILED` 或 `UNKNOWN` 可能仍有可读的部分结果。`UNKNOWN`
  表示远端结果尚不确定，禁止自动重发；专项确认的合格普通文本在本地终态事务释放会话占用，费用仍独立待对账。工具／编排子调用不因此解除父执行占用。
- `error` 只包含平台安全错误码、阶段、可重试事实、副作用确定性及关联 ID；`retryable` 不授予自动重发权限。
- 响应不返回原始 InvocationRequest、用户输入、授权快照、预算选择或存储摘要。

## 结果

```http
POST /ai/invocation/getInvocationResult
```

请求与状态接口相同。服务层先读取 Invocation 权威结果引用，再校验结果字节的归属、类型、版本及摘要；未提交引用的孤立结果不会返回。

HTTP 200 时 `data.invocationId` 为本次调用，`data.kind` 区分封闭结果类型，`data.result.value` 为对应类型的结果。当前文本生成使用
`GENERATION`，其 `value` 包含 `outputs`、`complete`、`finishReason`、`model`、`usage` 等字段。

- 文本位于 `data.result.value.outputs[*].content[*].text`，保持原有空白和换行。
- `complete=false` 的部分输出仍可读取，须结合状态接口显示失败或结果未知。
- `usage.basis=UNKNOWN` 时 Token 数保持 null；不补零或估算实际费用。已报告用量也不代表预算结算已经完成。
- 尚无结果引用时返回 HTTP 409／`AI_RESULT_NOT_AVAILABLE`，页面可继续查询状态；已确定失败且没有结果时，不应无限重试结果接口。
- 已提交引用但字节缺失或损坏属于 HTTP 500 基础设施错误，不伪装为“结果尚未生成”。

## 事件重放

```http
POST /ai/invocation/invocationEvent
```

```json
{
  "scope": {"tenantId": "example-tenant", "workspaceId": "example-workspace"},
  "invocationId": "<调用 ID>",
  "afterSequence": 0,
  "limit": 100
}
```

`afterSequence` 为必填非负整数、排他游标，0 从首个保留事件开始；`limit` 为必填整数，范围 1～256。HTTP 200 的 `data` 包含：

```json
{
  "invocationId": "<调用 ID>",
  "events": [],
  "nextCursor": {"executionId": "<调用 ID>", "afterSequence": 0},
  "retainedAfterSequence": 0
}
```

`events` 返回已持久化平台事件，包括 `sequence`、`kind`、负载类型／版本、时间和负载。生成输出在 `kind=OUTPUT` 的
`payload.events` 内；首批文本增量字段为 `text`。

下一页请求使用 `nextCursor.afterSequence`，按 `sequence` 去重。空页只表示本次没有新事件，不能证明调用结束。过期游标返回 HTTP
410／`AI_CURSOR_EXPIRED`，页面应读取权威状态／结果并明确处理历史缺口，不应静默重置游标假装事件完整。游标只选择读取位置，不授予访问权。

## 思考内容读取和订阅

思考展示接口只读取已有的普通聊天 Invocation。请求体沿用 `scope` 和 `invocationId`，要求当前 `ai:read`
、调用归属和候选可读资格。服务端复核固定输入快照中的受保护资料及助手资格，缺失证据或权限变化时停止返回思考内容。

| POST 路径                                | 返回                                                                                               |
|------------------------------------------|----------------------------------------------------------------------------------------------------|
| `/ai/invocation/getInvocationThinking`   | `ResultContext.data` 包含 `invocationId`、`attemptId`、`terminal`、`state` 和可为空的 `snapshot`。 |
| `/ai/invocation/watchInvocationThinking` | `text/event-stream`，从当前已保存快照补读，并跟随同一调用的后续快照。                              |

`state` 取 `DISABLED`、`WAITING`、`STREAMING`、`COMPLETE`、`TRUNCATED`、`INCOMPLETE` 或 `UNAVAILABLE`。只有 `terminal`
来自调用权威终态。已提交的空最终快照表示模型未返回可展示片段，终态后缺少思考快照返回 `UNAVAILABLE`。终态仅存有进行中的快照时，外层状态为
`INCOMPLETE`。

订阅的首个 `thinking-state` 帧带 `reset: true`。客户端清除当前 Invocation 的本地思考预览，然后将 `thinking-delta` 按
`executionId`、`attemptId`、`blockId` 和 UTF-16 `offset` 合并。尝试或已有文本前缀变化时再发送重置帧。随后 `thinking-state`
报告状态，最终状态帧在本次可读的文本片段之后。连接结束或断开时可重开订阅从已提交快照开始，或者先调用快照接口。思考流独立于正文
SSE 及其耐久 `afterSequence`。

Worker 通常每 400 毫秒合并一次思考展示快照，读取连接每 500 毫秒按当前授权补读，连接期限沿用 Invocation
观察期限。此阶段通过共享数据库跨节点恢复，无需在 Redis 广播思考文本。快照存储错误可使思考缺失，不单独改变正文终态、预算或重试判断。两个读取入口均不触发新的模型调用。

## SSE 通知

```http
POST /ai/invocation/watchInvocation
Accept: text/event-stream, application/json
Authorization: Bearer <登录 Token>
Content-Type: application/json
```

```json
{
  "scope": {
    "tenantId": "example-tenant",
    "workspaceId": "example-workspace"
  },
  "invocationId": "<调用 ID>",
  "afterSequence": 0
}
```

使用 fetch 流式读取，以便携带现有认证头。`afterSequence` 为必填排他游标，浏览器成功处理通知后保存 sequence，重连携带该值。
首次连接从 0 重放；通知可能重复，按调用 ID 和 sequence 去重后再追加文字。

```text
id:5
event:invocation
data:{"executionId":"<调用 ID>","sequence":5,"kind":"TERMINAL"}

```

OUTPUT 通知附带已落库的文本增量，同一个 OutputBatch 中的 TextDelta 按原顺序合并，保留空白与换行：

```text
id:4
event:invocation
data:{"executionId":"<调用 ID>","sequence":4,"kind":"OUTPUT","text":"你好\n"}

```

其他通知只包含调用 ID、序号和种类；不发送原请求、工具参数、供应商原始帧或预算金额。收到 STARTED/TERMINAL/BUDGET_CHANGED
时用原有状态接口读取权威状态；有已提交结果时读取结果。 TERMINAL 到达即可展示回答及历史；若
budgetState=RESERVED，继续观察直到预算通知到达并刷新账本。流关闭不代表调用或结算成功。

同一连接另外接收 `text-delta`，用于展示模型原始文字增量，不等待 OutputBatch、数据库提交或 EVENT Outbox。 该帧没有 SSE id 或
sequence，只包含调用、尝试、文字及起始 UTF-16 偏移：

```text
event:text-delta
data:{"executionId":"<调用 ID>","attemptId":"<尝试 ID>","offset":0,"text":"你好"}

```

这是非耐久预览，不证明成功、已保存或已扣费。服务端检查当前 READ 授权与完整归属，长连接每 10 秒重新授权；
结束、异常、过期或取消时注销预览监听。模型原始片段通常为一至几个字；最大 256 个 UTF-16 字符，大片段只做有界拆分， 保留代理对。SSE
采用紧凑 UTF-8 JSON，不受全局 pretty-print 或非 ASCII 转义影响；不人为增加逐字播放延时。 浏览器按 offset 合并预览，以独立的已提交文字偏移处理
OUTPUT。重叠部分不重复显示，未知缺口等待耐久事件补齐； 只有成功处理 invocation 通知才推进 afterSequence，不能用预览跳过重放。最终
HTTP 结果覆盖预览。

- Invocation/Event/EVENT Outbox 同事务提交。afterCommit 只异步唤醒发布器；回滚不通知。
- `ExecutionEventPublisher` 只消费 EVENT，每批最多 64 条，校验租约后发布并 ACK。无在线浏览器也可 ACK；之后建连仍从耐久
  EventStore 重放。
- 提交后唤醒是正常路径；统一 5 秒恢复扫描负责进程崩溃、遗漏唤醒和租约恢复，不为每个连接设置数据库轮询。
- watch 先注册通知再分批读取历史，每页最多 64 条；同一个连接提示合并，序号去重。已读过的旧提示不再查库。
- 每 15 秒发送注释心跳，不查询状态表。每 10 秒重新检查应用读取授权。连接期限为 60 秒与 maximumTimeout 的较小值； 到期重连重新通过
  HTTP Token 认证，不延长模型调用的执行期限。
- 建连前的参数、归属、权限和过期游标错误使用原 HTTP 错误响应。建连后的错误用 `event:error` 和安全的 `{httpStatus,code}`帧表示。
- 取得执行终态与预算处理结果后排空事件再关闭。没有预留的终态直接结束；RESERVED
  保持订阅，SETTLED/RELEASED/PENDING_RECONCILIATION 为本次预算处理结果。UNKNOWN 的后续核对可另行订阅；待对账仍保留 held。
- 慢连接采用有界提示、反压、连接期限和 MVC 有界写入线程池（4～16 线程、256 个待写任务），取消订阅释放监听器，不取消模型执行。
- 前端断线／连接不可用时每 10 秒查询一次并尝试重连，45 秒没有心跳则主动结束旧连接；401/403 停止自动请求。 410
  先读取权威状态、结果和历史，然后对该调用采用低频 HTTP，避免不断重连同一已过期游标。

运行开关仍是 `arte.ai-execution.worker-enabled=true`，同时启用 DISPATCH 和 EVENT 发布器，无新增 DDL 或凭据。 测试中关闭自动
Worker 时，可分别手动调用两个 Worker 的 pollOnce。

### 预算变更与 Redis 跨实例广播

`reserve` 和首次 `settle` 在账本事务内追加 `BUDGET_CHANGED` Event 和 EVENT Outbox，payload 为
`{state,reservationVersion,accountVersion}`。预算 SSE 通知只传指针。回滚不通知；幂等重放不重复写事件、不重复扣费。
终态提交和账本结算独立，通知序号也独立于 Invocation.version；历史读取无需等到扣费结束。

配置在 `backend/profile/app.properties`，构建过滤到 AI application.properties：

```properties
arte.ai-events.transport=redis
arte.ai-events.channel=arte:ai:events:v1
arte.ai-events.publish-timeout=3s
```

默认 `local` 为进程内通知；多实例选 `redis`，复用现有 `RedissonClient` 与 Redis 连接配置，无新增凭据或依赖。
共享数据库的所有节点必须使用相同 transport/channel；不同环境应隔离 channel。Redis 模式缺少客户端会明确启动失败。
publish-timeout 限制为 100ms～30s，且必须短于 Outbox 租约。 所有 Redis 模式实例都订阅，包括关闭执行 Worker 的 HTTP 节点；开启
Worker 的节点领取 EVENT，发布成功后才 ACK。 广播仅传 `{schemaVersion,owner,invocationId,sequence}`，显式
StringCodec，不发送正文、金额或凭据。

实时文字另外使用同一 Topic 的 `live-text-v2:` 格式，包含 senderId 和 delta（owner/executionId/attemptId/offset/text）。
接收端忽略自己的 senderId，避免本地直推后 Redis 再回送相同文字；兼容接收旧 `live-text-v1:`。
发布端本地立即分发，跨实例通过独立的有界预览队列异步发布，不等待 Outbox 领取或确认。 该队列最多 256
个片段；满队列／发布失败会丢弃预览，每个观看者最多缓存 1024 个片段，短暂突发保序，超限丢弃最旧预览，缺失片段由 OUTPUT 重放补齐。
预览不重试模型，不写入 Redis 持久列表，也不改变账本。各节点需同时升级；旧节点仍能处理原耐久事件指针，但忽略预览格式。

Redis Pub/Sub 提示不耐久（见 [Redis 官方说明](https://redis.io/docs/latest/develop/use-cases/pub-sub/)）；数据库 Event 与
Outbox 是权威。 发布失败、超时或 ACK 失败保留租约等待恢复扫描；发布成功但订阅端断开时，重新订阅会唤醒本节点所有连接按游标重读数据库。
重复提示通过 sequence 去重，按 owner 隔离；浏览器断线通过重放和 10 秒 HTTP 兜底恢复。 停机只移除本组件的监听器，不关闭共享
RedissonClient。

无新增 DDL、菜单或权限。应先重建后端、更新所有实例，再启用 Redis 广播；新增预算事件要求这些实例使用支持 budget-changed 的编码器。
文本输出支持流式上屏：首个 TextDelta 立即关闭当前批次，后续按最多 128 条信号或 500 毫秒成批提交。
时间阈值从当前批次第一条信号开始计时，数据库耗时、消费反压及通知传输仍会增加实际可见延迟。 每批先完成耐久事件与 EVENT
Outbox 事务，再唤醒发布器；耐久 Redis 通知只广播指针，HTTP 节点从数据库读取文字。 模型与耐久写入之间最多缓存 8192 条信号，累计文本受
100 万 UTF-16 单元及网关输出字节上限约束。 超限取消本次流并报告未知结果，不丢失输出后标记成功，也不自动重执行。 实时
text-delta 在模型回调中先独立分发，不等待这些阶段。前端有界暂存乱序片段，缺口补齐即上屏。前端合并 offset 与
sequence，断线重放不重复拼接， TERMINAL 后由 getInvocationResult 校准完整回复和用量。
断流且完整结果不可用时，已收到的文字仅作为部分输出展示，不代表调用成功，也不自动重发。

### 分段耗时日志

按调用 ID 筛选 `AI_TIMING` 日志，可区分模型首段等待、提交与通知延迟以及终态后的预算处理。 日志仅含调用
ID、traceId、attemptId、阶段、耗时和事件序号，不记录用户／模型正文或凭据。

| 阶段                                                                                    | 含义                                                                        |
|-----------------------------------------------------------------------------------------|-----------------------------------------------------------------------------|
| CHAT_ACCEPTED → DISPATCH_START                                                          | HTTP 受理后到 Worker 开始派发的等待                                         |
| DISPATCH_LOADED / PREFLIGHT_READY / ATTEMPT_CREATED / BUDGET_RESERVED / DISPATCH_MARKED | 加载、配置授权检查、创建尝试、预留及发送标记完成                            |
| GATEWAY_SUBSCRIBED → PROVIDER_REQUEST_SENT                                              | 进入模型网关至请求正文发送完成，含连接／凭据检查和网络建连                  |
| PROVIDER_HEADERS                                                                        | 收到响应头，此时未必已有模型文字                                            |
| PROVIDER_FIRST_DATA_FRAME                                                               | 第一条有效供应商 data 帧，可能是角色或用量帧                                |
| FIRST_TEXT_DELTA                                                                        | 适配器产出第一条文字；与 PROVIDER_REQUEST_SENT 的时间差用于观察首段文字等待 |
| FIRST_OUTPUT_COMMITTED                                                                  | 第一批文字耐久提交，phaseMs 含 Guard 读取、冲突重试与事务提交               |
| SSE_FIRST_LIVE_TEXT_ENQUEUED                                                            | 第一个非耐久文字预览进入 SSE，和 FIRST_TEXT_DELTA 对齐可观察实时通道延迟    |
| EVENT_PUBLISHED / EVENT_ACKED（DEBUG）                                                  | 对应 sequence 的通知发布与 Outbox 确认完成                                  |
| SSE_FIRST_TEXT_ENQUEUED（INFO） / SSE_EVENT_ENQUEUED（DEBUG）                           | 文字／事件进入 MVC SSE 响应流；并非浏览器已收到或完成绘制                   |
| PROVIDER_STREAM_END_* / GATEWAY_COMPLETED                                               | 协议正文停止消费／适配器信号流正常完成；不是执行成功证明                    |
| RESULT_STORED / RESULT_NOT_AVAILABLE / TERMINAL_COMMITTED                               | 保存结果或无可用结果、耐久终态提交完成                                      |
| BUDGET_PROCESSING_DONE / DISPATCH_END_* / SSE_END_*                                     | 预算处理流程、派发订阅与观看连接结束；需结合状态接口确认结果                |

INFO 记录关键阶段，逐批 OUTPUT_BATCH_COMMITTED、EVENT 发布／确认与 SSE 排队使用 DEBUG，诊断时单独打开
`com.arte.ai.application.support.InvocationTiming` 的 DEBUG 即可。`elapsedMs` 从当前组件流程开始，`phaseMs` 从指定阶段开始，
均使用单调时钟；跨组件用日志时间、invocationId 和 sequence 对齐，不相减不同组件的 elapsedMs。跨节点对齐需保证时钟同步。 正常收到
`[DONE]` 时，takeUntil 会取消上游正文，可能记录 PROVIDER_STREAM_END_CANCEL；它不等同于业务 CANCELLED。 SSE 请求在 DevTools
的“内容下载”时间包含连接持续时间，不能将它直接解释为模型耗时。

Spring MVC 使用响应式流适配
SSE，并根据写入需求消费事件，参见 [Spring 官方异步请求文档](https://docs.spring.io/spring-framework/reference/web/webmvc/mvc-ann-async.html)。

## 错误与测试

| HTTP 状态 | 含义                                                   |
|-----------|--------------------------------------------------------|
| 200       | 查询成功，不表示模型执行成功                           |
| 400       | 参数缺失、非法或超出单页上限                           |
| 401       | 未登录或认证无效                                       |
| 403       | 当前身份缺少 ai:read 或空间未授权                      |
| 404       | 调用不存在或不属于当前主体／空间，二者响应一致         |
| 409       | 权威结果尚未可用                                       |
| 410       | 事件游标已过期                                         |
| 500       | 数据库、结果字节或其他基础设施故障，响应不暴露原始异常 |

`InvocationHttpIntegrationTest` 使用真实 MVC 参数绑定、隔离 H2、现有授权／受理／派发／存储组件和测试网关信号，覆盖状态／结果、SSE
已完成重放和活动调用推送、提交后唤醒、事务回滚、空页与终态提交竞争、游标过期及身份隔离。不访问当前数据库或真实模型。

```sh
mvn -o -f backend/pom.xml -pl arte-ai -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  -Dslf4j.provider=ch.qos.logback.classic.spi.LogbackServiceProvider \
  '-Dtest=InvocationHttpIntegrationTest,ChatHttpIntegrationTest,ConversationHttpIntegrationTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

Redis 集成测试仅在显式传入 `-Darte.ai.test.redis-address=redis://127.0.0.1:<临时端口>` 时运行；不读取应用 Redis 连接或真实凭据。
使用可销毁的独立 Redis 实例，不接生产数据。覆盖双实例通知、订阅断开期间已 ACK 事件的恢复、归属隔离和 HTTP-only 节点自动订阅。
本地预算测试覆盖终态先于结算、慢订阅者收到最后结算事件、广播失败未 ACK、账本／事件同事务回滚及幂等重放。

### 停止功能回归验证

```sh
mvn -o -f backend/pom.xml -pl arte-ai -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  -Dlog4j2.loggerContextFactory=org.apache.logging.log4j.core.impl.Log4jContextFactory \
  -Dslf4j.provider=org.apache.logging.slf4j.SLF4JServiceProvider \
  '-Dtest=com.arte.ai.persistence.*Test,com.arte.ai.admission.*Test,com.arte.ai.execution.*Test,com.arte.ai.context.*Test,com.arte.ai.contract.*Test' \
  -Dsurefire.failIfNoSpecifiedTests=false test
npm --prefix frontend test -- src/pages/AI/Chat src/services/arte-ai
```

真实本机模拟 HTTP/SSE 与 H2 验证跨实例停止、部分回复保存、UNKNOWN／待对账、停止后同会话新问题实际派发、
停止轮次不进入模型上下文、旧预留不变，以及未派发额度释放失败重投。存储验证旧停止门闩恢复、迟到输出防护、 无取消标记及非生成
UNKNOWN 仍阻止继续，以及防重、裁剪、竞争、越权与事务回滚。前端验证停止及刷新后的输入恢复、
新问题独立提交、原调用不重发、重复点击、同键重试、订阅与卸载取消。测试不访问真实模型或生产数据库。

### S2-08 TOOL 页面与精确输出

独立工具新调用使用 `tool/previewInvocation` → `tool/invokeTool`
，契约见 [TOOL HTTP API](tool-http-api.md#s2-08-独立调用预览与提交)。 查询结果响应为 TOOL 时追加
`outputJson: string | null`，内容是标准 JSON 原文，保留大整数与精确小数；原 result 信封保持兼容。 本次是响应投影扩展，不修改持久化结果
codec 或 ToolExecutionSnapshot v1。状态、结果、事件读取仍按当前主体和 Scope 授权。

工具页面对当前 Invocation 做单飞轮询：正常每秒一次，读取失败指数退避、最长 15 秒；隐藏页面暂停，恢复可见时重查，
终态停止自动轮询。401／403／404 保留原编号并停止自动读取，由用户恢复资格后手动读取。 刷新只恢复原
ID，未拿到回执的提交由用户使用原请求／原幂等键确认；不自动创建新调用。 UNKNOWN 不解释为失败或可安全重试，明确结束查看仍保留原编号；本会话最多保留最近
20 个编号，非服务端历史列表。

## 会话异常恢复状态投影（ER-1 已实现）

`InvocationStatusResponse` 已增加必填派生字段 `blocksConversation: boolean`，所有返回此投影的入口与前端类型同步。
它只表示该调用是否要求保留其直接所属会话的占用，不代表当前用户可以发送、重新生成或读取。

| 调用事实                                 | blocksConversation         |
|------------------------------------------|----------------------------|
| 直接关联会话的活跃调用                   | true                       |
| 专项确认的普通文本终态，包含 UNKNOWN     | false                      |
| 直接关联会话且仍须业务核对的其他 UNKNOWN | true，继续遵守对应业务规则 |
| 普通已知终态                             | false                      |
| 没有直接会话关联的工具聊天等子调用       | false，不解除父 Run 占用   |

普通文本资格须根据耐久请求、直接会话／候选归属、无父编排和无工具声明／消息核验，不能仅用 kind 或错误码推断。
`state=UNKNOWN`、错误、结果完整性及 budgetState 均保留原事实；新字段不持久化、不接受客户端覆盖，也不返回原请求或凭据。
`getInvocationStatus` 与 `getInvocationSnapshots` 均返回此字段；前端 HTTP 封装缺字段时报契约错误。通知事件仍不带该字段，页面收到通知后的恢复读取与操作放开归
ER-4，不能猜测放行。

ER-2 已在完成、租约失效、取消及排队终止等原事务内提交终态、事件和本调用占用释放。UNKNOWN 只放开资格已确认的普通文本，条件 SQL
仅能清除原 Invocation 占用；旧 Worker／完成重放和费用收尾不能清空新调用或父 Run。 执行观察结束与费用观察分别处理，PENDING_RECONCILIATION
不单独构成普通文本会话占用；受理结果未知仍先确认原请求。
详细约束和验收见[会话异常恢复专项](../../../../docs/design/ai/ARTE%20AI%20会话异常恢复.md)第 2、5、6、8 节，ER-1～ER-3
已完成，ER-4～ER-6 待实施。

V1.1 明确当前会话占用从新增只读 [getConversationExecutionState](conversation-http-api.md#conversation-execution-state)
获取，按事务一致读取的会话业务版本和类型化活动引用观察。 旧 Invocation 的 blocksConversation=false
不能抵消另一个标签创建的新活动执行；同一业务版本也可能发生占用释放，前端须拒绝旧读取响应。 已知调用 ID
即可按授权恢复读取，不要求重造原写请求；只有原请求和键完整时才可确认原提交，信息不足按专项 §6.4 隔离，不能用空闲或相似文本证明原请求未受理。
自动恢复只进行有界读取：单次 10 秒上限，最多两次重试（1 秒、3 秒），错误分类及后台暂停按专项 §6.5；无自动新增模型调用。

ER-1～ER-3 验证与范围见专项 §9.2～§9.4。独立只读观察器已提供请求序号与取消保护，页面刷新时机、有限重试和发送资格尚待 ER-4 接入。
