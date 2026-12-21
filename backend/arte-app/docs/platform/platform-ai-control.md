# 工作空间与平台 AI 数据库控制

> 状态：现行 · 适用范围：数据库模型控制、空间启用、预算及执行授权 · 最后核对：2026-11-29

宿主以 R2DBC
装配数据库控制面与空间治理。数据库管理业务授权、模型供应商连接和发布配置。应用部署配置提供数据库连接、功能开关和运行上限。完整对象及权限见 [数据库来源](../ai/ai-database-only.md)
及[模型配置设计](../../../../docs/design/ai/ARTE%20AI%20模型配置.md)。

## 平台模型出口策略

全新部署用 [当前初始化清单](../../../../deploy/mysql/sql/arte-current-schema.sql)创建策略表，并直接授予默认 `admin` 账号
`aiSecurity:manageEgress`。向其他账号委派策略维护时，分配该操作及「环境配置」「模型配置」菜单。到「环境配置 → 模型配置 → 平台出口策略」维护模型供应商的 origin。

全新数据库预置以下精确 API origin。已有策略保留原值。预置名单提供平台出口许可，其他供应商连接需通过配置页发布。

| 平台             | 默认 origin                                                             | 官方文档                                                                                                                                                 |
|------------------|-------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------|
| OpenAI           | `https://api.openai.com`                                                | [API Reference](https://developers.openai.com/api/reference/overview)                                                                                    |
| Claude           | `https://api.anthropic.com`                                             | [Claude API](https://platform.claude.com/docs/en/api/overview)                                                                                           |
| Mistral          | `https://api.mistral.ai`                                                | [Chat completions](https://docs.mistral.ai/api/endpoint/chat)                                                                                            |
| Google Gemini    | `https://generativelanguage.googleapis.com`                             | [Gemini OpenAI compatibility](https://ai.google.dev/gemini-api/docs/openai)                                                                              |
| DeepSeek         | `https://api.deepseek.com`                                              | [DeepSeek API](https://api-docs.deepseek.com/)                                                                                                           |
| 千问／阿里云百炼 | `https://dashscope.aliyuncs.com`、`https://dashscope-intl.aliyuncs.com` | [百炼 OpenAI 兼容接口](https://help.aliyun.com/zh/model-studio/compatibility-of-openai-with-dashscope)                                                   |
| 豆包／火山方舟   | `https://ark.cn-beijing.volces.com`                                     | [数据面 API](https://docs.volcengine.com/docs/ark/base-url-and-authentication?lang=zh)                                                                   |
| OpenRouter       | `https://openrouter.ai`                                                 | [OpenRouter API](https://openrouter.ai/developers)                                                                                                       |
| 七牛云 AI 推理   | `https://api.qnaigc.com`                                                | [实时推理 API](https://developer.qiniu.com/aitokenapi/13379/real-time-ai-interface-api)                                                                  |
| Kimi／月之暗面   | `https://api.moonshot.cn`                                               | [Kimi API](https://platform.kimi.com/docs/api/chat)                                                                                                      |
| 智谱 GLM         | `https://open.bigmodel.cn`                                              | [智谱 OpenAI 兼容接口](https://docs.bigmodel.cn/cn/guide/develop/openai/introduction)                                                                    |
| 硅基流动         | `https://api.siliconflow.cn`                                            | [硅基流动 API](https://docs.siliconflow.cn/docs/api/chat-completions-post)                                                                               |
| MiniMax          | `https://api.minimax.cn`、`https://api.minimax.io`                      | [国内站](https://platform.minimax.cn/docs/api-reference/text-openai-api.md)、[国际站](https://platform.minimax.io/docs/api-reference/text-openai-api.md) |
| xAI／Grok        | `https://api.x.ai`                                                      | [Grok API](https://docs.grok.com/developers/rest-api-reference/inference/responses)                                                                      |
| Groq             | `https://api.groq.com`                                                  | [Groq OpenAI 兼容接口](https://console.groq.com/docs/openai)                                                                                             |

阿里云百炼专属域名包含业务空间 ID，使用时按控制台显示的实际 origin 单独添加。七牛云默认项对应 AI 推理接口，对象存储使用独立配置。

新库的审核目录同时登记 `DeepSeek`、`qwen-chat`、`qwen-image`、`openai-chat` 和 `openai-image` 五条公开连接。每条连接从
`db-v1` 开始。OpenAI 的基础地址使用 `/v1`，千问聊天与生图分别使用 `/compatible-mode/v1` 和 `/api/v1`。预置目录的默认 AI
开关保持关闭，使用者仍需配置凭据、模型、费率和适用授权。已有目录保留原值。

名单按协议、主机及端口匹配，最多 64 项。填写 origin，例如 `https://api.deepseek.com`。HTTPS origin 省略业务路径，HTTP
只允许显式登记的受支持回环地址。空名单阻止新的模型发送及受该策略约束的连接操作。策略变更后尚未外发的请求照常复核。HTTP
与 MCP 工具各自使用所属的出口规则。

`getConfigurationCapabilities` 返回页签资格。`getEgressPolicy` 和 `updateEgressPolicy` 分别读取和全量保存名单。保存提交
`expectedVersion`、`origins` 及
`Idempotency-Key`。[工作空间 AI 配置控制器](../../src/main/java/com/arte/app/web/controller/platform/WorkspaceAiConfigurationController.java)

### 结果下载白名单与生图恢复

平台管理员在同一页签维护两张表。两份策略分别比较版本、保存命令回执并记录审计。下载名单变更不会推进模型 API 版本，也不会改变租户、空间、凭据或预算权限。只读操作 `aiSecurity:viewEgress` 可查看两份策略、待放行来源摘要和最近 20 次变更。写入要求 `aiSecurity:manageEgress`，重放原操作同样要重新鉴权。

| 名单 | 适用请求 | 填写方式 |
|---|---|---|
| 模型 API | 模型调用、连接验证、原任务状态查询 | 精确来源，例如 `https://dashscope.aliyuncs.com` |
| 结果下载 | DashScope 返回的图片地址 | 仅精确 HTTPS 来源，443 端口。例如 `https://dashscope-a717.oss-accelerate.aliyuncs.com` |

两份名单各限 64 项。下载默认拒绝，不从 API 名单复制。平台只允许适配器支持的 DashScope OSS 主机，即上表示例和符合 `dashscope-result(-区域标识)?.oss-区域.aliyuncs.com` 的主机。每个实际来源需单独批准。禁止路径、签名参数、通配符、用户信息及重定向。下载时重新验证来源和 DNS，连接固定到核验后的地址，仅 GET，不附带模型密钥，限制响应为 16 MiB，仍执行图片内容校验。直接返回图片数据的 OpenAI 接口无需下载权限。

接口位于 `/workspace/ai`，使用 POST。通过 `getDownloadEgressPolicy`、`updateDownloadEgressPolicy` 读写下载名单，写入沿用 API 名单的版本和幂等请求结构。`getWaitingDownloads` 只聚合未过期的等待任务，返回来源、数量和最早截止时间。`getEgressHistory` 返回用途、操作人 ID、时间与各版本名单。页面刷新只读取当前状态，未确认的保存操作须使用原键确认。

**发布顺序**

1. 已有生图库先执行[只读检查](../../scripts/arte-ai-media-recovery-check-mysql.sql)，记录未完成任务、远端状态、预留和结算。备份并暂停旧版派发，再执行[增量升级](../../scripts/arte-ai-result-egress-upgrade-mysql.sql)。脚本依赖已存在的 `arte_ai_media_remote_task`，可重复执行，保留旧策略和历史账务。全新安装直接使用当前初始化清单。
2. 先更新前端，再更新后端和所有派发实例。避免旧实例继续使用 API 名单下载，旧前端也不认识新阶段。无需调整应用属性。新表缺失时不要启动新代码。
3. 在「模型配置 → 平台出口策略」核实并添加需要的下载来源。待放行提示按来源分组，点击「审核并加入」确认影响所有租户。只放行实际核实的来源，不粘贴带签名的图片链接。已有 API 名单里如有旧下载域名，确认没有模型连接依赖后再移除。
4. 再次执行只读检查。结果最多 200 条，未收尾派发优先。`TERMINAL_PENDING_ACK` 表示业务已完成、派发确认待收尾。`DEFERRED` 可能在等待下载授权或临时重试。按调用 ID 核对预留状态与最新结算，后续账单修订也会产生结算记录，不能把记录数直接当成扣费次数。
5. 如需回退，先暂停派发并核对未完成的原任务，保留新增表与账务。旧版本不识别等待状态，且可能重新出现历史费率异常，禁止通过直接修改调用状态、删除预留或重发生成请求来解除占用。

**任务与费用**

- 已受理但从未外发的任务超时后释放占用，无供应商费用。已取得任务 ID 的生图只查询原任务。下载授权不足时保留会话生图占用、原尝试和预留，归还派发槽，允许其他会话继续生图。
- 首次提交生图时，模型 API 白名单版本必须与受理时一致。已有供应商任务 ID 后，只允许查询该任务。每次查询重新校验用户权限、原模型绑定、目标地址摘要、费率、凭据和当前 API 白名单。仅修改无关地址不会阻止恢复，移除原 API 来源仍会阻止查询。
- 查询授权或凭据校验未通过时，页面提示核查模型使用权限、连接凭据或 API 白名单。系统每 30 秒复查，沿用原任务的截止时间、尝试和预留。查询暂时失败、等待下载放行和重试下载分别显示。
- 远端成功后保存窗口最长 30 分钟，仍受原执行或核对截止限制。等待下载放行期间不持续查询供应商。放行只唤醒匹配来源且未过期的原任务，重新查询原任务获取下载地址，再验证当前下载策略。不会新建生成请求或预留。普通下载失败间隔 30 秒重试，禁止的地址、重定向和响应超限直接失败。
- `SAVE_EXPIRED` 表示原任务已过保存期限。新版派发接管后以 `MEDIA_RESULT_UNAVAILABLE` 结束并释放占用。已有终态不重开。已生成但未能交付的图片仍可能产生费用，按原租户精确历史费率和供应商证据结算，受原预留和支出上限约束。证据不足转 `PENDING_RECONCILIATION`，保留原预留待核对。禁止将未交付直接认定为零扣费。

## AI 动态授权、目录与预算资格

**授权来源。** 数据库控制面提供业务授权、发布版本、费率、预算规则和执行策略。`AiProperties`
提供功能开关、运行上限等部署参数。宿主从当前认证核验主体与目标空间，AI
分别核验模型使用、凭据用途和预算资格。 [数据库来源契约](../ai/ai-database-only.md)

**选配与发现。**
空间治理者按资格启用精确发布版本。聊天目录按当前用户、目标空间、已启用版本和适配能力过滤，可按需展示预算待准备的模型。目录返回兼容预算引用，账户状态和可用额度另行查询。 [配置发现契约](../../../arte-ai/docs/api/configuration-http-api.md)

**本人预算。**
模型启用和预算规则独立管理。使用者按目标空间批准的费率和额度显式准备本人账户。同一执行租户、工作空间、主体和精确费率复用账户，多个模型可因此使用同一个本人账户。共享模型仍按调用主体核验预算，共享预算池留待独立设计。 [预算准备实现](../../src/main/java/com/arte/app/platform/ai/R2dbcModelUsagePreparation.java)

**执行复核。**
调用使用选定的固定版本。在受理、派发和实际外发的相应边界分别复核当前资格，最终受理在原写事务内完成检查。预算按实际调用预留和结算，历史调用和费用保留原归属。 [执行准入](../../src/main/java/com/arte/app/platform/ai/R2dbcAiAdmissionPreparation.java) · [派发控制](../../src/main/java/com/arte/app/platform/ai/R2dbcModelDispatchControl.java)

**已有验证与待验收。** 隔离部署已验证 DeepSeek 和 Qwen
的发布、空间启用、本人预算准备、聊天及费用结算。目标部署仍需按实际权限分配，联验多账号下的模型发现、撤权和预算隔离。 [AI 部署验收](../../../../docs/verification/ARTE%20AI%20部署验收.md#业务验收结果)

## HTTP 与运行时

| 路径组                                                                                    | 职责                                                 |
|-------------------------------------------------------------------------------------------|------------------------------------------------------|
| `/workspace/ai/prepareConfiguration`、`getConfiguration`、`updateConfiguration`           | 首次准备、查询及更新目标空间的模型启用配置           |
| `/workspace/ai/getBudgetRules`、`listBudgetRateOptions`、`updateBudgetRules`              | 空间使用的费率与对应预算规则                         |
| `/workspace/ai/getCatalog`、`initializeCatalog`、`publishConnection`、`publishModelPlan`  | 查询／初始化平台目录及发布连接、方案等受管配置       |
| `/ai/model-resource/getModelUsagePreparation`、`getModelUsageChecks`、`prepareModelUsage` | 按实际模型、主体及目标空间读取条件及执行本人使用准备 |
| `/ai/configuration/discoverChatOptions`                                                   | 返回当前空间可见模型与兼容预算引用                   |

运行时查询通过 `AiHttpContext.read`
使用当前受信身份及请求范围。需要控制配置的读取在本次一致性快照中取得当前授权和发布定义。已验证的只读事实在同次订阅中使用，发送和治理写入重新核对当前资格。详见 [配置发现](../../../arte-ai/docs/api/configuration-http-api.md)
及 [公共持久化](platform-persistence.md)。

## 复验与阶段记录

当前宿主见 [R2DBC AI 配置服务](../../src/main/java/com/arte/app/platform/ai/R2dbcAiConfigurationService.java)
及 [空间 AI 治理适配](../../src/main/java/com/arte/app/platform/ai/R2dbcWorkspaceAiGovernance.java)
。隔离复验见 [R2DBC MySQL 用例](../../src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)
和 [AI 部署验收](../../../../docs/verification/ARTE%20AI%20部署验收.md)。

早期固定配置导入、SQL 次数和旧测试结果见 [空间 AI 控制面阶段记录](../history/workspace/workspace-ai-control-baseline.md)。
