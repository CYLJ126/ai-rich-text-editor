# AI 消息提交 HTTP 接口

> 2026-11-08：[会话异常恢复专项 V1.4](../../../../docs/design/ai/ARTE%20AI%20会话异常恢复.md) ER-1～ER-3 已实现。
> 合格普通文本 UNKNOWN 已在终态事务释放占用，并可作为最新轮次的重新生成来源，原费用独立保留。
> ER-3 已实现历史跳过与快照固定，后端可显式提交独立新问题；页面放行仍待 ER-4，工具及受理结果未知的恢复规则保持原限制。

> 当前界面已由 S4-06 接入，显式后续动作、新增 API
> 及验证边界见 [Chat 工具聊天说明](../implementation/tools/tool-chat-frontend.md)。下文按原批次记录后端能力。

> 2026-10-17 TOOL 设计关联：当前 turnsForChat／regenerate 保持本说明的纯文本行为，不接受工具绑定集合或 Run
> 参数。[AI TOOL 需求及设计](../../../../docs/design/ai/ARTE%20AI%20工具.md)第 10、12 章规划独立工具聊天 Run
> 入口、允许工具集合、带类型的回答候选、工具结果回传和恢复。该阶段需同时扩展上下文、历史、会话活跃执行、列表／搜索投影及前端。
> 2026-10-20 S4-01 已实现[内部固定集合与单轮模型协议](../implementation/tools/tool-chat-protocol.md)，S4-02
> 已实现 [Run 存储基础](../implementation/tools/tool-chat-run.md)，S4-03
> 已完成[类型化 Turn、最终回答投影及独立只读 Run 查询](../implementation/tools/tool-chat-history.md)。本文原提交继续为纯文本；S4-05
>
已另提供默认关闭的工具聊天提交／停止和后端循环，见 [工具聊天执行 API](../implementation/tools/tool-chat-execution.md#5-http)
。页面与工具聊天重新生成留
> S4-06。
> TOOL 评审修订 V0.2：工具聊天计划区分只重写回答、重新读取最新数据、重新执行操作；来源过期或版本变化需要显式选择，UNKNOWN
> 写操作禁止通过新键盲重做。Run 结果核对和累计预留按专项 §6.7、§8.8、§10.8 实施，现有纯文本 regenerate 不因此改变。

模型绑定、能力固定版本、兼容预算及服务器参数限制可通过
[聊天配置发现接口](configuration-http-api.md) 获取；提交时仍重新验证授权、配置和预算。

`AiChatController` 沿用会话 Controller 的 POST、`@Valid`、方法级认证声明、`Mono<ResultContext<...>>` 和按请求 Locale
包装的风格。启用条件为 `arte.ai.enabled=true`。

## 请求

```http
POST /ai/chat/turnsForChat
Authorization: Bearer <登录 Token>
Content-Type: application/json
Idempotency-Key: <本次提交操作的唯一键>
Accept-Language: zh-CN
```

应用部署的 context-path 若为 `/arte`，请求地址为 `/arte/ai/chat/turnsForChat`。以下引用对应 `examples/ai-admission.yml`
的示例定义，须替换为实际授权配置，`conversationId` 使用会话创建接口返回值。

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
- `scope`、绑定与预算只是选择参数，不授予权限。MVC 请求线程捕获真实登录身份，申请 `ai:invoke` 和 `ai:conversation`
  ；授权解析器及现有服务校验当前主体、空间、绑定与预算使用资格。预算账户须事先由管理入口初始化。
- `expectedVersion` 从会话创建或详情取得。新请求遇到旧版本或活跃调用返回冲突；重放原提交时须保留原版本、文本及全部生成／容量／超时选择。
- 服务端分配 USER 消息 ID、ExecutionContext、发布引用及绝对 deadline；仅构造单条 USER 文本，不接收客户端身份、角色、历史内容或模型凭据。
- `maxInputTokens` 是输入容量上限。输出预留等于 `generationOptions.maxOutputTokens`；二者之和不得超过实际授权绑定的上下文窗口。输入
  UTF-8 字节上限和输出 Token 上限仍由现有 Service 校验。当前 `utf8-estimate-v1` 为保守容量估算，不是计费用量。
- 输入上限、输出上限分别不能超过绑定窗口，合计超出窗口时明确返回 HTTP 400／`205010`（AI_CONTEXT_CAPACITY_EXCEEDED）；
  合计容量合法但输出超过服务器 `arte.ai.limits.max-output-tokens` 时返回 HTTP 400／`205004`
  （AI_EXECUTION_LIMIT_EXCEEDED）。 本地 profile 的窗口为 65536、输出上限为 4096，可使用输入 32768／输出
  512。不能把输入、输出都填成窗口值；这表示需要两倍容量。 拒绝发生在受理前，不创建 Invocation、Turn、快照或派发消息，不调用模型、不预留预算。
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

当前 `AcceptedExecution` 不包含轮次 ID；响应不伪造轮次 ID 或当前会话版本。可通过现有 `queryTurnsOfConversation` 查询轮次的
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

`ChatHttpIntegrationTest` 通过真实 MVC 参数绑定、隔离 H2 MySQL
模式和现有授权／服务／存储组件验证受理事务、相对超时重放、同键内容冲突、并发重复提交、会话版本与活跃调用冲突、跨主体／空间／预算隔离、缺少权限、容量与输出限制及异步身份捕获。测试不访问当前数据库、不调用外部模型。

```sh
mvn -o -f backend/pom.xml -pl arte-ai -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  -Dslf4j.provider=ch.qos.logback.classic.spi.LogbackServiceProvider \
  '-Dtest=ChatHttpIntegrationTest,ConversationHttpIntegrationTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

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
`RegenerationReconciliationIntegrationTest` 验证独立调用、双实例重放、来源隔离、上下文固定、停止后的原答案保留、费用隔离及超过十轮的序号／分页。

## 会话异常恢复分阶段契约（ER-1～ER-3 已实现）

- 只放开专项定义的直接普通文本调用，不能仅以 GENERATION 或 HTTP 500 认定适用；原终态和费用事实保留。
- `/chat/regenerate` 已允许最新轮次合格 UNKNOWN 为来源，仍沿用原实际输入、模型／能力版本、参数和预算，新调用独立预留；当前表单配置不改变它。
- “复制问题到输入框”只复制原用户问题到草稿，经显式发送走现有 `/chat/turnsForChat` 新轮次流程，不新增旧消息编辑接口，不自动提交。
- 按钮提示“发送时使用当前配置”，使用当前历史，可能包含来源问题之后的对话；重新生成仍使用原快照，两者不承诺相同模型输入。
- 未确认原受理时继续保留原请求原键；确认原提交与主动创建新调用分别处理。复制问题不清除未确认操作，不绕过会话忙或版本冲突。
- 新问题历史已跳过无完整成功候选的合格失败轮；仍采用的旧完整候选不因新候选失败被丢弃。页面标记实际未采用内容待 ER-4。
- 后端终态和占用释放、重新生成来源校验、历史加载及前端动作必须一起交付；ER-AC01～ER-AC38 验证前不宣称该目标已实现。
- 当前占用从新增只读 [getConversationExecutionState](conversation-http-api.md#conversation-execution-state) 获取，不以旧调用
  blocksConversation=false 推断空闲；提交仍核验会话版本和占用。
- 恢复信息损坏时按专项 §6.4 处理：已知 ID 恢复读取，原请求原键完整才可确认原提交，信息不足则可保存草稿并隔离离开，不自动新键重发或解除原会话限制。

ER-1～ER-3 已提供统一派生占用规则、状态字段、会话占用读取、原事务终态释放、合法 UNKNOWN 重新生成来源及失败历史跳过。页面动作仍待
ER-4，客户端仍须确认当前占用、配置及授权，不能仅用旧调用 false 放行。受理不修复旧停止门闩。验证证据见异常恢复专项 §9.2～§9.4。

## ER-3 历史及重新生成快照（2026-11-08）

后端先取最近最多十个 Turn，再按当前有效候选筛选完整成功的纯文本问答；合格普通文本
UNKNOWN、已知失败和部分输出整轮跳过，不补更早轮次。活动／不合格未知调用、权威记录缺失、归属错误及成功结果完整性错误明确拒绝。若重新生成失败而旧完整答案仍被选中，继续采用旧完整问答。
后续受理时固定实际输入，不因旧费用核对或候选后续变化重算。重新生成使用原问题位置的实际快照和精确版本；快照缺失／不一致或原模型当前不可用时新操作拒绝，不换模型或重建当前历史。
已受理同键重放先核对原来源、版本及执行选项并检查当前读取权限，返回原
ID／时间；不读取源快照或再要求模型可执行，因此源快照删除、后续新增消息或模型停用不创建竞争调用。同键改变来源、版本或相对超时仍冲突，新操作的当前授权、模型资格、容量和原子预算预留限制继续生效。

## DeepSeek 无工具聊天的思考参数

公共聊天命令的 `preflight` 和 `send` 在 `intent.generation.thinkingEffort` 接收可选的 `off`、`low`、`high` 或 `max`
。具体可选值取模型发现响应中的 `thinking`，省略或 `off` 表示关闭。开启时必须选择经审核的 DeepSeek
文本绑定，且助手和工具设置解析后无工具调用。首期要求省略显式 `temperature` 和 `topP`。

选值随预检票据和执行输入固定。发送时更改选值需要重新预检，重新生成使用原调用中的值。供应商输出 token 总额沿用现有预算预留和计费，不再另加思考
token。思考内容通过[独立读取与订阅接口](invocation-http-api.md#思考内容读取和订阅)获取。
