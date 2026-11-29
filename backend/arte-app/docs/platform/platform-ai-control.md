# 工作空间与平台 AI 数据库控制

> 状态：现行 · 适用范围：数据库模型控制、空间启用、预算及执行授权 · 最后核对：2026-11-29

AI 控制配置来自数据库。宿主以 R2DBC
装配平台目录与空间治理。应用配置提供连接、运行能力、资源和执行上限。完整对象及权限见 [数据库来源](../ai/ai-database-only.md)
及 [模型配置设计](../../../../docs/design/ai/ARTE%20AI%20模型配置.md)。

## 平台模型出口策略

全新部署用 [当前初始化清单](../../../../deploy/mysql/sql/arte-current-schema.sql)创建策略表并登记操作权限。为治理者显式授予
`aiSecurity:manageEgress` 及「环境配置」「模型配置」菜单。到「环境配置 → 模型配置 → 平台出口策略」维护模型供应商的 origin。

名单按协议、主机及端口匹配，最多 64 项。填写 origin，例如 `https://api.deepseek.com`。HTTPS origin 省略业务路径，HTTP
只允许显式登记的受支持回环地址。初始空名单阻止新的模型发送及受该策略约束的连接操作。策略变更后尚未外发的请求照常复核。HTTP
与 MCP 工具各自使用所属的出口规则。

`getConfigurationCapabilities` 返回页签资格。`getEgressPolicy` 和 `updateEgressPolicy` 分别读取和全量保存名单。保存提交
`expectedVersion`、`origins` 及
`Idempotency-Key`。[工作空间 AI 配置控制器](../../src/main/java/com/arte/app/web/controller/platform/WorkspaceAiConfigurationController.java)

## 发布、空间与本人账户

1. 平台人员维护供应商连接、精确版本、审核方案与费率。实际模型维护者创建草稿、验证连接并发布固定模型版本。
2. 目标空间按资格显式准备 AI 配置，再分别保存开关、启用的实际模型版本与精确费率对应的预算规则。首次采用平台默认配置，后续操作按空间当前规则处理。
3. 使用者通过模型使用准备接口核对资格与预算条件，并显式准备或维护本人账户。账户按当前主体、执行空间及费率定义隔离。空间预算规则变更保留已预留和已计费用。
4. 受理、派发及真正外发按当前身份、空间政策、模型版本、凭据用途和预算分别核验。写入以预期版本、原键回执、审计和 Outbox
   的对应事务约束为准。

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
