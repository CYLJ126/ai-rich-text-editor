# AI 聊天配置发现接口

> 状态：现行 · 适用范围：当前工作空间的模型选项、兼容预算与参数限制 · 最后核对：2026-11-29

`discoverChatOptions`
读取登录主体及作用域的数据库控制快照，按空间启用项、精确模型版本、资源使用资格、连接及当前策略返回模型选项。部署配置提供资源和执行上限。发布、空间启用、本人预算准备和实际执行分别办理。[数据库控制面](../../../arte-app/docs/ai/ai-database-only.md) · [模型配置设计](../../../../docs/design/ai/ARTE%20AI%20模型配置.md)

## 请求与权限

```http
POST /arte/ai/configuration/discoverChatOptions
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

`/arte` 是现有应用上下文路径，控制器映射为 `/ai/configuration/discoverChatOptions`。 请求包含 `scope`，可选
`includeUnpreparedModels`。范围由当前登录身份的授权解析器验证。不能通过请求声明主体或权限。 需要 `ai:invoke`，不要求
`ai:read`、
`ai:conversation` 或 `ai:budget:admin`，也不要求
`Idempotency-Key`、会话或 budgetRef。当前认证身份由响应式 HTTP 上下文解析。 查询期限取服务器最大超时与 30
秒中的较小值。

## 响应契约

模型条目可返回 `thinking`，内容由实际发布的模型、精确绑定与运行时适配器共同决定。`options`、`defaultValue`、`configurable`、
`visibility`、`streaming`、`tools`
和供应商输出上限描述可选范围。字段缺失时页面隐藏该模型的思考选项。[思考内容设计](../../../../docs/design/ai/ARTE%20AI%20思考内容.md)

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

| 字段                     | 含义                                                                                             |
|--------------------------|--------------------------------------------------------------------------------------------------|
| displayName              | 优先使用模型资源展示名，缺失时采用绑定的 remoteOperation                                         |
| binding / capability     | 用于会话命令或纯文本提交的精确固定版本引用                                                       |
| contextWindowTokens      | 当前绑定窗口，输入与输出的 Token 总额不得超过该值                                                |
| limits.maxInputTokens    | 绑定窗口减一，为输出至少保留一个 Token；这是单字段上限，不表示与任意输出额度都能同时使用         |
| limits.maxOutputTokens   | 当前策略与服务器上限、生成契约上限、绑定窗口减一及模型声明上限中的最小适用值                     |
| limits.maxInputBytes     | UTF-8 输入／合并上下文的字节上限，与 Token 上限分别检查                                          |
| limits.maxOutputBytes    | 执行输出字节上限，聊天入口由服务器构造，不要求客户端提交                                         |
| limits.maxTimeoutSeconds | 服务器最大执行超时的整秒部分，与 turnsForChat.timeoutSeconds 相同单位                            |
| defaults                 | 表单初始化推荐值，不替代生成参数默认值，也不保证预算足以支付                                     |
| budgetRefs               | 当前主体被授权、归属于当前主体、费率固定版本与此 binding 完全匹配的预算引用                      |
| toolCallsSupported       | 能力声明包含 TOOL_CALLS 且当前网关明确支持此绑定和连接的工具协议；不表示供应商健康或工具执行权限 |
| resourceId / source      | 可选的模型资源定位与来源标签                                                                     |

推荐输出为 `min(512, limits.maxOutputTokens)`；推荐输入为
`min(32768, contextWindowTokens - 推荐输出)`；推荐超时为
`min(60, limits.maxTimeoutSeconds)`。推荐额度不会改变已保存的前端配置，也不自动增大输出额度。 前端仍须满足
`maxInputTokens + maxOutputTokens <= contextWindowTokens`。 当前 Token 估算和完整历史加载规则继续沿用聊天接口，推荐额度不保证任意历史和文本都能装入。

结果以精确 binding 为单位。同一 capability 的不同绑定或固定版本分别返回，兼容预算引用按字符串排序。发现服务请求最多 256
个可选绑定，接口没有分页参数或隐式默认绑定。
整个响应白名单不包含 endpoint、connection、credential、SecretRef、环境变量名称／值、 Grant、owner、费率配置或其他用户的预算。

## 过滤与空结果

绑定进入选项列表前必须同时满足：

1. 当前授权允许该 binding ID；能力为可执行 GENERATION，连接启用。
2. 能力支持 TEXT_INPUT 和 STREAMING，窗口至少能分别容纳一个输入和输出 Token。
3. 实际注册的 ModelGateway 显式声明支持该绑定与连接的纯文本流式聊天。
4. 默认仅返回有兼容预算引用的模型。`includeUnpreparedModels=true` 时，可返回符合模型资格且 `budgetRefs=[]` 的选项，供显式使用准备。

授权有效但没有符合条件的配置时，返回 HTTP 200 和 `data.modelOptions=[]`，不是 404。 未注册模型网关时同样返回空列表；仅开启受理层不会把未支持的模型展示为可选项。
默认 DefaultModelGateway 根据供应商 ID、协议固定版本、适配器兼容的 Schema 与特性判断支持，不访问供应商。 DeepSeek 可以识别新发布的相同
Schema 能力版本，无需重建适配器，也不额外读取数据库。 自定义 ModelGateway 需覆盖 `supportsTextChat`；支持工具协议时还须覆盖
`supportsToolChat`，两者默认返回 false。 自定义 GenerationProviderAdapter 的工具支持同样默认关闭，不能只在能力上添加
TOOL_CALLS 就宣称适配器支持工具协议。

未初始化、余额为零或不足的预算仍会作为兼容引用返回，因为发现不读取账本。 选中预算后通过 [getBudget](budget-http-api.md)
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

功能默认关闭；控制器跟随 `arte.ai.enabled` 注册。 查询只读取受信配置及授权信息，不调用 generate、不保存上下文、不创建
Invocation／Turn／Outbox、 不读取账本、不预留预算、不解析凭据、不初始化数据源或探测远端。 前端 `/AI/Chat`
提供模型与兼容预算选择和使用准备。使用流程见
[前端聊天文档](../../../../frontend/src/pages/AI/Chat/README.md)。

## 验证

真实模型的发现、发布、空间启用与预算准备结果见 [ARTE AI 部署验收](../../../../docs/verification/ARTE%20AI%20部署验收.md)
。当前授权和持久化回归见 [R2DBC MySQL 用例](../../../arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)
。早期用例及运行条件见 [HTTP 阶段验证记录](../history/chat-and-invocation-http-baseline.md)。
