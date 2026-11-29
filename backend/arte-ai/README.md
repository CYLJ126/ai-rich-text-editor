# ARTE AI 后端

此模块负责会话、模型与工具执行、调用状态和恢复、预算及会话搜索。

业务交互与发布验证见 [ARTE 文档索引](../../docs/README.md#架构与设计)
和[AI 部署验收](../../docs/verification/ARTE%20AI%20部署验收.md)
。宿主装配与基础设施配置见 [arte-app 文档](../arte-app/docs/README.md)。

## HTTP 接口

- [AI 聊天配置发现接口](docs/api/configuration-http-api.md)
- [AI 会话 HTTP 接口](docs/api/conversation-http-api.md)
- [AI 消息提交 HTTP 接口](docs/api/chat-http-api.md)
- [AI 执行查询与停止 HTTP 接口](docs/api/invocation-http-api.md)
- [AI 调用接口契约](docs/api/invocation-api-contracts.md)
- [AI 预算账户查询 HTTP 接口](docs/api/budget-http-api.md)
- [AI TOOL HTTP API（管理与独立调用）](docs/api/tool-http-api.md)
- [AI 准入错误码](docs/api/admission-error-codes.md)

## 内部契约

- [ExecutionContext 接入说明](docs/contracts/execution-context.md)
- [AI 数据契约](docs/contracts/data-contracts.md)
- [AI 执行存储与预算事务契约](docs/contracts/distributed-persistence.md)

## 运维

- [会话搜索启动初始化](docs/runbooks/conversation-search-initialization.md)
- [AI 工具部署与首次使用](docs/runbooks/tool-deployment.md)

## 工具实现

- [AI TOOL：本人确认与独立审批（S3-01／S3-02）](docs/implementation/tools/tool-approval.md)
- [AI TOOL S3-03：当前工作空间信息写工具](docs/implementation/tools/tool-write.md)
- [AI TOOL S3-04：自动业务结果核对](docs/implementation/tools/tool-outcome.md)
- [AI TOOL S3-05：人工业务结果核对与界面](docs/implementation/tools/tool-reconciliation.md)
- [S4-01：允许工具集合与模型协议](docs/implementation/tools/tool-chat-protocol.md)
- [S4-02：ToolChatRun 存储与推进基础](docs/implementation/tools/tool-chat-run.md)
- [S4-03：Turn、Outbox、查询和历史兼容](docs/implementation/tools/tool-chat-history.md)
- [S4-04：Run 总预算与子账户选择](docs/implementation/tools/tool-chat-budget.md)
- [S4-05：工具聊天受理、循环与恢复](docs/implementation/tools/tool-chat-execution.md)
- [S4-06：Chat 工具聊天与显式再生成](docs/implementation/tools/tool-chat-frontend.md)
- [S5-01：首个受控免费 HTTP 工具](docs/implementation/tools/tool-http-remote.md)
- [S5-02：工具按次计费与预算](docs/implementation/tools/tool-billing.md)
- [S5-03：受管 MCP 只读工具](docs/implementation/tools/tool-mcp.md)
- [工作流消费 TOOL 契约（S6-01）](docs/implementation/tools/tool-workflow.md)
- [TOOL 执行记录与统计（S6-02）](docs/implementation/tools/tool-observation.md)

## 专项验收

### 会话目录

- [会话目录与诊断验收记录](acceptance/conversation-directory/2026-10-15-directory-acceptance.md)

### 会话搜索

- [会话搜索第一阶段交付与验证](acceptance/conversation-search/s01-acceptance.md)
- [会话搜索 S2 交付与复验](acceptance/conversation-search/s02-acceptance.md)
- [会话搜索 S3 后端交付与验收](acceptance/conversation-search/s03-acceptance.md)
- [会话搜索 S5 验收记录](acceptance/conversation-search/s05-acceptance.md)

### 会话恢复

- [ER-6 会话异常恢复验收记录](acceptance/er6/README.md)
- [ER-6 五人任务试用脚本与空白记录](acceptance/er6/user-trial.md)

### 工具

- [AI 工具 S2-09 集成验收与性能基线](acceptance/tools/tool-acceptance.md)
- [AI TOOL 分阶段观测与基线（P01）](acceptance/tools/tool-performance.md)

## 契约测试夹具

- [身份与归属契约 v1 样本](src/test/resources/identity-contract-v1/README.md)
- [公共契约 v1 样本](src/test/resources/public-contract-v1/README.md)

## 实施历史

- [AI 消息提交与执行查询早期验收](docs/history/chat-and-invocation-http-baseline.md)
- [AI 数据契约早期演进与验证](docs/history/ai-data-contract-baseline.md)
- [第一批公共契约迁移](docs/history/public-contracts-migration.md)
- [第二批迁移：执行主体对齐与公共归属键](docs/history/execution-identity-migration.md)
- [第 1～3 步：固定配置、字节存储与可靠受理](docs/history/admission-implementation.md)
- [第 4 步：单次 DeepSeek 文本交互](docs/history/generation-implementation.md)
- [第 5～6 步：异步派发与最小生成闭环](docs/history/execution-implementation.md)
- [AI 控制面读取端口：第 1 批](docs/history/control-read-ports.md)
- [AI 模型使用资格端口：第 2 批](docs/history/model-entitlements.md)
- [AI 执行政策与受理门控：第 3 批](docs/history/execution-policy-guards.md)
- [AI 控制面装配收口与兼容验收：第 4 批](docs/history/control-ports-compatibility.md)
- [AI TOOL 实施记录](docs/history/tools/tool-implementation.md)
- [开发期文本工具 v1 总期限调整](docs/history/tools/tool-timeout-incident.md)

工具性能原件以 P01–P06 批次命名，见 [专项验收目录](acceptance/)。ER-6
原件及试用进度见 [ER-6 验收索引](acceptance/er6/README.md)。
