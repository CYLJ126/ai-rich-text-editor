# 新 AI 聊天配置发现接口

> 2026-10-31 更新：HTTP 响应中的模型列表字段由 `options` 改为 `modelOptions`，读取 `body.data.modelOptions`。
> 请求路径及参数不变；内部配置对象、执行选项和既有 v1 摘要仍使用原命名。

> 2026-10-21 更新：配置来源支持现有 FIXED／DATABASE 模式。发现选项新增 `toolCallsSupported`，同时依据固定能力的
> TOOL_CALLS 和实际网关的工具协议支持判断；不返回个人工具列表，不授予调用资格。以下较早的阶段说明以本更新为准。

> 2026-10-17 TOOL 设计关联：本接口继续表示当前纯文本聊天配置，不能把其模型绑定、窗口和 Token
> 费率规则直接用于本地工具。[AI TOOL 需求及设计](../../ARTE%20AI%20TOOL%20需求及设计.md)
> S1-08 已提供独立的 [TOOL 管理 API](TOOL_HTTP_API.md)，包括本地目录、发布和本人绑定；实际调用及允许工具集合查询仍待后续。
> discoverChatOptions 继续只返回现有聊天选项，不因此返回工具或工具聊天选项。
> TOOL 评审修订 V0.2：计划的工具调用预览应返回实际计划摘要、人工模式、费用和完整有效窗口；独立审批不能把建议 15
> 分钟静默截为当前较短服务器总期限。多账户由受信子能力映射选择并逐一授权，不能复用当前模型发现规则或由客户端覆盖
> budgetRef；现有接口本次不变。

当前阶段提供只读配置发现，配置来源仍为服务器的 `arte.ai-new` 固定发布配置。 不提供配置管理
CRUD、供应商模型列表探测或租户／空间列表发现；不需要新增表或执行 DDL。

## 请求与权限

```http
POST /arte/ai-new/configuration/discoverChatOptions
Authorization: Bearer <登录 Token>
Content-Type: application/json
Accept-Language: zh-CN
```

```json
{
  "scope": {
    "tenantId": "example-tenant",
    "workspaceId": "example-workspace"
  }
}
```

`/arte` 是现有应用上下文路径，控制器映射为 `/ai-new/configuration/discoverChatOptions`。 请求只选择
scope，必须由当前已登录身份的授权解析器验证。不能通过请求声明主体或权限。 需要 `ai:invoke`，不要求 `ai:read`、
`ai:conversation` 或 `ai:budget:admin`，也不要求
`Idempotency-Key`、会话或 budgetRef。MVC 请求线程捕获真实身份，异步执行不读取 ThreadLocal。 查询期限取服务器最大超时与 30
秒中的较小值。

## 响应契约

当精确发布的模型具备受审 `THINKING` 能力，且当前连接和网关支持该模型的思考协议时，模型条目返回 `thinking`。其中 `options`
是带 `value` 与 `label` 的选择项，`defaultValue` 是默认选择，`configurable`、`visibility`、`streaming`、`tools` 描述该绑定的能力，
`maxOutputTokens` 是思考模式的供应商输出上限，还需与现有调用限额取较小值。首期仅开放经过审核的 `deepseek-flash` 和
`deepseek-v4-pro` 文本绑定，默认 `off`，工具组合未开放。审核模型方案的请求可显式传入 `settings.thinking: true`
，并通过模型发布使用该方案版本。模型没有思考能力时该字段省略。

HTTP 200，沿用 `ResultContext` 包装，读取 `body.data.modelOptions`。以下为单个选项的数据示例， 数值对应 65536 Token 窗口、4096
最大输出和两分钟最大超时的服务器配置：

```json
{
  "modelOptions": [
    {
      "displayName": "deepseek-chat",
      "binding": {"type": "binding", "id": "default-text", "version": "v1"},
      "capability": {"type": "capability", "id": "text-generation", "version": "v1"},
      "contextWindowTokens": 65536,
      "limits": {
        "maxInputTokens": 65535,
        "maxOutputTokens": 4096,
        "maxInputBytes": 65536,
        "maxOutputBytes": 1048576,
        "maxTimeoutSeconds": 120
      },
      "defaults": {
        "maxInputTokens": 32768,
        "maxOutputTokens": 512,
        "timeoutSeconds": 60
      },
      "budgetRefs": ["example-budget"],
      "toolCallsSupported": false
    }
  ]
}
```

| 字段                     | 含义                                                                                                      |
|--------------------------|-----------------------------------------------------------------------------------------------------------|
| displayName              | 当前采用 binding.remoteOperation 作为模型显示名称，不新增配置字段；同名时可同时展示 binding.id 和 version |
| binding / capability     | 精确固定版本引用，供现有 turnsForChat 请求原样使用；不返回 latest 或可执行配置内容                        |
| contextWindowTokens      | 当前绑定窗口，输入与输出的 Token 总额不得超过该值                                                         |
| limits.maxInputTokens    | 绑定窗口减一，为输出至少保留一个 Token；这是单字段上限，不表示与任意输出额度都能同时使用                  |
| limits.maxOutputTokens   | 服务器输出上限、GenerationOptions 契约上限 1000000、绑定窗口减一三者的最小值                              |
| limits.maxInputBytes     | UTF-8 输入／合并上下文的字节上限，与 Token 上限分别检查                                                   |
| limits.maxOutputBytes    | 执行输出字节上限，聊天入口由服务器构造，不要求客户端提交                                                  |
| limits.maxTimeoutSeconds | 服务器最大执行超时的整秒部分，与 turnsForChat.timeoutSeconds 相同单位                                     |
| defaults                 | 表单初始化推荐值，不替代生成参数默认值，也不保证预算足以支付                                              |
| budgetRefs               | 当前主体被授权、归属于当前主体、费率固定版本与此 binding 完全匹配的预算引用                               |
| toolCallsSupported       | 能力声明包含 TOOL_CALLS 且当前网关明确支持此绑定和连接的工具协议；不表示供应商健康或工具执行权限          |

推荐输出为 `min(512, limits.maxOutputTokens)`；推荐输入为
`min(32768, contextWindowTokens - 推荐输出)`；推荐超时为
`min(60, limits.maxTimeoutSeconds)`。推荐额度不会改变已保存的前端配置，也不自动增大输出额度。 前端仍须满足
`maxInputTokens + maxOutputTokens <= contextWindowTokens`。 当前 Token 估算和完整历史加载规则继续沿用聊天接口，推荐额度不保证任意历史和文本都能装入。

结果以 binding 为单位，同一 capability 的不同 binding／不同固定版本分别保留。 按 binding.id、binding.version
的字符串顺序稳定排序，budgetRefs 同样排序。 配置规模由现有 NewAiProperties 限制，最多 256 个绑定，无分页、截断或隐式默认绑定。
整个响应白名单不包含 endpoint、connection、credential、SecretRef、环境变量名称／值、 Grant、owner、费率配置或其他用户的预算。

## 过滤与空结果

绑定进入选项列表前必须同时满足：

1. 当前授权允许该 binding ID；能力为可执行 GENERATION，连接启用。
2. 能力支持 TEXT_INPUT 和 STREAMING，窗口至少能分别容纳一个输入和输出 Token。
3. 实际注册的 ModelGateway 显式声明支持该绑定与连接的纯文本流式聊天。
4. 至少有一个当前主体授权、归属和费率版本均匹配的预算定义。

授权有效但没有符合条件的配置时，返回 HTTP 200 和 `data.modelOptions=[]`，不是 404。 未注册模型网关时同样返回空列表；仅开启受理层不会把未支持的模型展示为可选项。
默认 DefaultModelGateway 根据供应商 ID、协议固定版本、适配器兼容的 Schema 与特性判断支持，不访问供应商。 DeepSeek 可以识别新发布的相同
Schema 能力版本，无需重建适配器，也不额外读取数据库。 自定义 ModelGateway 需覆盖 `supportsTextChat`；支持工具协议时还须覆盖
`supportsToolChat`，两者默认返回 false。 自定义 GenerationProviderAdapter 的工具支持同样默认关闭，不能只在能力上添加
TOOL_CALLS 就宣称适配器支持工具协议。

未初始化、余额为零或不足的预算仍会作为兼容引用返回，因为发现不读取账本。 选中预算后通过 [getBudget](BUDGET_HTTP_API.md)
查询账户状态和精确余额；金额保持十进制字符串。 预算未初始化及配置与账本冲突继续由 getBudget 报告。发现不初始化、修复或重置账户。

发现结果不保证 Worker 已启动、凭据有效、出口可达、供应商在线或预算足额。 执行提交和发送阶段继续重新授权并验证当前配置、参数及预算，不接受发现结果作为授权凭证。
缓存恢复后应重新发现并验证固定引用；不能自动替换尚未确认是否受理的幂等提交参数。

## 错误

| HTTP | 含义                                                     |
|------|----------------------------------------------------------|
| 400  | scope 缺失、空白、过长或 JSON／参数无效                  |
| 401  | 未登录                                                   |
| 403  | 缺少 ai:invoke、租户／空间不可用、授权已撤销或主体不一致 |
| 500  | 非预期服务错误，使用现有统一异常包装，不暴露底层配置文本 |

功能默认关闭；控制器跟随 `arte.ai-new.enabled` 注册。 查询只读取受信配置及授权信息，不调用 generate、不保存上下文、不创建
Invocation／Turn／Outbox、 不读取账本、不预留预算、不解析凭据、不初始化数据源或探测远端。 前端 `/AI/Chat`
已接入模型与兼容预算选择，现有聊天提交请求结构保持不变。使用流程见
[前端聊天文档](../../frontend/src/pages/AI/Chat/README.md)。

## 验证

在 backend 目录使用 JDK 21：

```sh
mvn -o -pl arte-ai -am \
  -Dtest=ConfigurationHttpIntegrationTest,ConfigurationAssemblyTest,GenerationAssemblyTest,GenerationGatewayTest,ChatHttpIntegrationTest,BudgetHttpIntegrationTest \
  -Dlog4j2.loggerContextFactory=org.apache.logging.log4j.core.impl.Log4jContextFactory \
  -Dslf4j.provider=org.apache.logging.slf4j.SLF4JServiceProvider \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

当前测试依赖同时包含 Log4j2 和 Logback 桥接组件，上面的 JVM 属性显式选择 Log4j2 上下文及 SLF4J
Provider，避免已有日志依赖冲突并兼容现有日志断言，不修改应用日志配置。 GenerationGatewayTest 和 ChatHttpIntegrationTest
使用本机临时端口模拟 HTTP／SSE，运行环境需允许监听 loopback；不访问真实供应商。

测试覆盖登录与 scope、权限隔离、精确版本、绑定去重边界、稳定顺序、费率版本兼容、空列表、
停用能力／连接、未支持的供应商／协议、推荐值容量约束、未初始化预算、公开字段白名单、 异步身份捕获、撤权后重新解析和默认关闭。真实
Spring 装配使用禁止访问的数据源及凭据解析器， 验证实际网关声明被发现服务使用而不打开数据库或发送请求。

配置发现与提交组合验收还覆盖：发现有效选项后撤销调用权限、预算授权，停用能力或更改预算费率， 复用发现的精确引用发起聊天提交时仍被拒绝；不创建
Invocation、Turn、上下文快照或 Outbox，也不预留预算。 前端对明确配置拒绝清除缓存并要求显式重新加载、确认和应用，保留会话草稿；网络、408、5xx
的未确认提交仍复用原幂等请求。
具体状态和人工验收见 [前端验收说明](../../frontend/src/pages/AI/Chat/README.md#配置失效与验收)。
