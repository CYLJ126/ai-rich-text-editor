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
