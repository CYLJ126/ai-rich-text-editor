# AI 消息提交 HTTP 接口

> 状态：现行 · 适用范围：共享聊天命令、纯文本直接受理、重新生成与恢复 · 最后核对：2026-11-29

`/AI/Chat` 和文章侧边栏使用共享的会话与执行契约。会话响应提供 `publicSend`，页面据此使用共享发送命令。共享命令由
`arte.ai.enabled` 和 `arte.ai-chat-command.gate-enabled` 装配。纯文本直接受理和重新生成使用独立
Controller。工具执行见 [工具聊天执行](../implementation/tools/tool-chat-execution.md)。

## 共享聊天命令

下表列出 `POST /ai/chat/commands/…`。部署使用 `/arte` 前缀时相应加上该前缀。服务端按登录身份、作用域、会话归属及操作权限核验请求。

| 路径                                      | 请求或结果                                                                                             |
|-------------------------------------------|--------------------------------------------------------------------------------------------------------|
| `defaults/get`、`defaults/apply`          | 读取或保存会话助手及工具默认项。保存使用预期默认配置版本与操作键。                                     |
| `confirmation/get`、`confirmation/revoke` | 查询或撤销会话中记住的确认范围。撤销提交确认范围版本。                                                 |
| `preflight`                               | 传 `scope` 和 `intent`。返回确认凭据、有效选择、执行类别、费用与账户提示、额度、有效期及资料覆盖证据。 |
| `send`                                    | 传 `scope`、同一 `intent`、`confirmation`、`mode` 及 `Idempotency-Key`。返回耐久操作状态。             |
| `status`、`recent`                        | 按作用域、会话及原操作键查单次状态，或读取近期操作。单次状态无可读记录时返回 `data:null`。             |
| `continue`、`withdraw`、`reconcile`       | 按当前权限和原操作键继续或收尾已登记命令。结果以原记录为准。                                           |
| `result-evidence`                         | 按会话、轮次及类型化候选读取受权结果证据，供提案或采纳使用。                                           |

`intent` 固定会话与默认配置版本、文本、模型与能力引用、模型预算、生成参数、助手与工具选择及历史和资料范围。改动影响确认的参数后重新预检。确认模式为
`ONCE`、`REMEMBER`、`REUSE`，缺省为 `ONCE`，其余由服务端核对适用条件。

`send` 的成功响应为 HTTP 200，`ResultContext.data` 状态为 `PENDING`、`ACCEPTED` 或 `NOT_ACCEPTED`。`ACCEPTED` 提供
`executionId`、`turnId`、`acceptedAt` 及执行类别 `INVOCATION` 或 `RUN`。执行与费用状态另行读取。超时或刷新时按原键查询状态并按原意图处理。

字段见 [ChatCommands](../../src/main/java/com/arte/ai/pojo/entry/ChatCommands.java)、[AiChatCommandController](../../src/main/java/com/arte/ai/web/controller/AiChatCommandController.java)
和[前端客户端](../../../../frontend/src/services/arte-ai/chatCommands.ts)。

## 请求

本节为 `/ai/chat/turnsForChat` 的纯文本直接受理契约。

```http
POST /ai/chat/turnsForChat
Authorization: Bearer <登录 Token>
Content-Type: application/json
Idempotency-Key: <本次提交操作的唯一键>
Accept-Language: zh-CN
```

应用部署的 context-path 若为 `/arte`，请求地址为 `/arte/ai/chat/turnsForChat`
。模型、能力和预算引用使用 [配置发现](configuration-http-api.md)返回的实际值，会话 ID 使用创建回执。

```json
{
  "scope": {
    "tenantId": "example-tenant",
    "workspaceId": "example-workspace"
  },
  "conversationId": "<已创建的会话 ID>",
  "expectedVersion": 0,
  "text": "请只回复：AI 链路测试成功。",
  "capability": {"type": "capability", "id": "text-generation", "version": "v1"},
  "binding": {"type": "binding", "id": "default-text", "version": "v1"},
  "budgetRef": "example-budget",
  "maxInputTokens": 1024,
  "generationOptions": {
    "maxOutputTokens": 128,
    "temperature": null,
    "topP": null,
    "stopSequences": []
  },
  "timeoutSeconds": 60
}
```

- 顶层字段均为必填；生成选项中 `temperature`、`topP` 可不指定，`stopSequences` 使用空数组表示无停止词。
- `scope`、绑定与预算只是选择参数，不授予权限。WebFlux 边界从登录身份建立可信上下文，申请 `ai:invoke`、`ai:conversation` 和
  `ai:read`
  ；授权解析器及现有服务校验当前主体、空间、绑定与预算使用资格。预算账户按当前模型使用准备流程建立。
- `expectedVersion` 从会话创建或详情取得。新请求遇到旧版本或活跃调用返回冲突；重放原提交时须保留原版本、文本及全部生成／容量／超时选择。
- 服务端分配 USER 消息 ID、ExecutionContext、发布引用及绝对 deadline；仅构造单条 USER 文本，不接收客户端身份、角色、历史内容或模型凭据。
- `maxInputTokens` 是输入容量上限。输出预留等于 `generationOptions.maxOutputTokens`；二者之和不得超过实际授权绑定的上下文窗口。输入
  UTF-8 字节上限和输出 Token 上限仍由现有 Service 校验。当前 `utf8-estimate-v1` 为保守容量估算，不是计费用量。
- 输入上限、输出上限分别不能超过绑定窗口，合计超出窗口时明确返回 HTTP 400／`205010`（AI_CONTEXT_CAPACITY_EXCEEDED）；
  合计容量合法但输出超过服务器 `arte.ai.limits.max-output-tokens` 时返回 HTTP 400／`205004`
  （AI_EXECUTION_LIMIT_EXCEEDED）。 实际窗口和单项限制以发现结果为准。 拒绝发生在受理前，不创建
  Invocation、Turn、快照或派发消息，不调用模型、不预留预算。
- `timeoutSeconds` 是整数秒，范围为 1 秒到服务器配置 `maximumTimeout`，不静默截断。相对超时也写入
  `ExecutionOptions.requestedTimeout`，同键重放不会因重新分配绝对期限而冲突，也不能延长原调用。
- 尝试次数由服务端 `arte.ai-execution.retry.max-attempts` 固定（默认 3，包含首次），工具步骤和并发固定为
  0，输出字节上限来自服务端配置；仅已证明未执行的瞬时失败自动重试。

## 响应及执行

成功返回 **HTTP 202**，响应外层沿用 `ResultContext` 的 `success`、`code`、`desc` 和 `data`。`data` 结构为：

```json
{
  "invocationId": "<已耐久受理的调用 ID>",
  "conversationId": "<会话 ID>",
  "kind": "INVOCATION",
  "acceptedAt": "2026-10-07T08:00:00Z"
}
```

回执只在 Invocation、Turn、会话版本和 DISPATCH Outbox 的受理事务成功后返回。返回 202 不表示模型已完成或预算已结算；Controller
不调用 Gateway、不主动派发、不等待模型结果。执行需要另外启用生成与执行配置，以及 Worker 自动轮询或显式手动消费。

直接受理回执提供调用 ID 与受理时间，可能附带 `titleMetadata`。轮次 ID 与当前会话版本通过权威会话及执行查询取得。可通过现有
`queryTurnsOfConversation` 查询轮次的
`invocationIds` 与本次调用对应。页面通过 [执行查询接口](invocation-http-api.md) 的 `invocationId`
查询进度、回答和已持久化事件；状态响应也包含受理关联的轮次 ID。

同键同内容返回原受理回执及原受理时间；新操作须使用新幂等键。不要因网络超时自动生成新键重发。

| HTTP 状态 | 含义                                             |
|-----------|--------------------------------------------------|
| 202       | 新提交或原提交重放已受理                         |
| 400       | 请求缺失／非法、超限、配置不可用、预算未初始化等 |
| 401       | 未登录或认证无效                                 |
| 403       | 当前身份缺少所需权限，或空间未授权               |
| 404       | 会话不存在或不属于当前主体                       |
| 409       | 幂等键内容冲突、会话版本冲突或会话忙             |
| 500       | 基础设施错误                                     |

预算不足是在 Worker 预留时确定的执行失败，不能将 202 解释为余额足够。客户端仅提交本轮文本，服务端按会话版本加载最近最多十轮的完整成功回复；历史和本轮文本共同占用输入额度。
参数及业务拒绝使用 WARN 日志记录 method、path、HTTP 状态、业务 code 和异常类型；不记录请求正文、认证头或异常原文。

页面可通过 [预算查询接口](budget-http-api.md) 展示账户限额、held、charged 和 available。正余额不代替 Worker
的原子预留；结果已生成也不代表预算已完成结算。

## 验证

当前受理、回执、预算及并发复验见 [R2DBC MySQL 用例](../../../arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)
和 [ARTE AI 部署验收](../../../../docs/verification/ARTE%20AI%20部署验收.md)
。早期验证范围见 [HTTP 阶段验证记录](../history/chat-and-invocation-http-baseline.md)。

## 重新生成最新一轮

```http
POST /ai/chat/regenerate
Idempotency-Key: <本次重新生成的新键>
Content-Type: application/json
```

```json
{
  "scope": {"tenantId": "example-tenant", "workspaceId": "example-workspace"},
  "originalInvocationId": "<最新一轮的来源调用 ID>",
  "expectedConversationVersion": 3,
  "timeoutSeconds": 60
}
```

返回 HTTP 202／ResultContext，data 为 `{"executionId":"<新调用 ID>","kind":"INVOCATION","acceptedAt":"..."}`。
源调用须归属当前主体及最新 Turn，并已进入已知终态或专项确认的合格普通文本 UNKNOWN。未知来源须同时核验耐久文本请求、直接会话、owner、INVOCATION
候选及无父编排／工具声明／工具消息，不凭错误码或取消标记放宽。原 UNKNOWN 和待核对预留保留，不要求先做费用核对。活跃调用、旧轮次、旧会话版本、跨主体请求会明确拒绝。
受理事务在会话锁下再次验证条件，不能靠先查后写绕过门闩。

新调用复用来源调用保存的实际输入快照、模型及能力固定版本、生成参数、预算账户和发布引用；仍重新校验当前权限、配置、容量及预算资格。
不向原上下文追加来源回复，不重读最新历史替代原输入，不覆盖原 Invocation，也不自动重发原调用。 输入快照分配新 ID
和有效期；新的截止时间属于新的独立执行。每次主动重新生成使用新键，网络重试必须保持原来源、版本、超时及键。
同键重放在会话版本及门闩检查之前返回原回执，后续消息不会改变重放语义。

同一个 Turn 的 invocationIds 追加新候选（最多 256 个，达到上限仍可重放已有操作），不新增或重写用户问题。受理时保留原答案选择；新候选完整成功后才选择它，失败／停止时保留此前完整答案。
选择成功候选同时推进会话版本，防止并发提交使用切换答案前的历史。会话版本、Turn.sequence 和 Turn.version 各自独立： 新问题才增加
sequence；重新生成受理与成功答案选择会推进会话版本。历史分页及最近十轮选择以实际 Turn 数量为准。

新调用通过相同 Dispatcher/SSE/取消链路运行，独立预留与结算费用；旧调用待对账金额不会转移或清零。
页面只在最新轮次显示“重新生成”，可查看各候选回复，标出用于后续聊天的完整答案。

## 会话异常恢复

- 受理结果未知时保留原请求和原键。已有执行 ID 时按当前权限读取原执行。信息不全时保留草稿，并按恢复规则隔离本地损坏记录。
- [会话占用读取](conversation-http-api.md#conversation-execution-state)
  以当前业务版本和类型化活动执行为准。页面在终态及恢复时重读必要历史和占用，受理事务仍校验当前版本及占用。
- 符合条件的普通文本 UNKNOWN 可以释放本次占用，同时保留原终态及费用待核对事实。最新轮次的重新生成使用原输入快照并产生独立调用。复制问题只写入草稿，用户显式发送才形成新轮次。
-
页面标记未纳入模型上下文的结果。合格失败轮和成功候选按权威历史筛选。[会话异常恢复设计](../../../../docs/design/ai/ARTE%20AI%20会话异常恢复.md)
- ER-4 页面恢复交互已实现。ER-6 的隔离技术验证已执行，五人任务试用仍待完成。[ER-6 验收](../../acceptance/er6/README.md)

## 历史选择与重新生成快照

后端先取最近最多十个 Turn，再按当前有效候选筛选完整成功的纯文本问答；合格普通文本
UNKNOWN、已知失败和部分输出整轮跳过，不补更早轮次。活动／不合格未知调用、权威记录缺失、归属错误及成功结果完整性错误明确拒绝。若重新生成失败而旧完整答案仍被选中，继续采用旧完整问答。
后续受理时固定实际输入，不因旧费用核对或候选后续变化重算。重新生成使用原问题位置的实际快照和精确版本；快照缺失／不一致或原模型当前不可用时新操作拒绝，不换模型或重建当前历史。
已受理同键重放先核对原来源、版本及执行选项并检查当前读取权限，返回原
ID／时间；不读取源快照或再要求模型可执行，因此源快照删除、后续新增消息或模型停用不创建竞争调用。同键改变来源、版本或相对超时仍冲突，新操作的当前授权、模型资格、容量和原子预算预留限制继续生效。

## 思考参数

共享命令的 `intent.generation.thinkingEffort`
采用当前模型发现返回的可选值。开启思考、与工具组合及支持的参数取决于精确绑定和适配器。[思考内容设计](../../../../docs/design/ai/ARTE%20AI%20思考内容.md)

选值进入确认与执行材料，变更后重新预检。重新生成沿用来源调用保存的参数。输出额度和计费以实际调用及用量证据为准。思考内容通过 [独立读取与订阅接口](invocation-http-api.md#思考内容读取和订阅)
获取。
