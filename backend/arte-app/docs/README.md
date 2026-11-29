# ARTE 应用宿主文档

此模块负责应用启动、安全和平台装配，并提供工作空间、模型控制与持久化适配。

系统运行依赖见 [ARTE 运行架构](../../../docs/architecture/ARTE%20运行架构.md)
，部署操作见 [Docker 部署](../../../deploy/readme.md)
，跨模块部署结论见 [ARTE AI 部署验收](../../../docs/verification/ARTE%20AI%20部署验收.md)。

## 部署与排障

- [环境配置部署与排障](operations/environment-configuration.md)
- [AI HTTP 资源配置](operations/http-runtime-configuration.md)
- [ER-5 具体账户费用核对部署与操作](operations/budget-reconciliation-er5.md)

## 公共平台

- [公共身份与账户确认](platform/platform-identity.md)
- [公共平台持久化与事务](platform/platform-persistence.md)
- [公共资源 ACL：第 3 点第 1 批](platform/platform-resource-acl.md)
- [公共工作空间服务与宿主装配](platform/platform-workspace.md)
- [公共空间 HTTP 接口](platform/platform-workspace-http.md)
- [政策治理与个人租户模板](platform/platform-workspace-policy.md)
- [工作空间与平台 AI 数据库控制](platform/platform-ai-control.md)

## AI 控制与模型接入

- [AI 控制配置只使用数据库来源](ai/ai-database-only.md)
- [模型发现与执行接入公共 ACL：第 3 点第 3 批](ai/model-acl-execution.md)
- [模型管理资源与发布版本映射：第 3 点第 2 批](ai/model-resource-mapping.md)
- [模型与公共 ACL 管理 HTTP：第 3 点第 4 批](ai/model-resource-acl-http.md)
- [个人模型管理 4-01：配置草稿、凭据与连接验证](ai/model-personal-preparation.md)
- [个人模型管理 4-02：发布与执行闭环](ai/model-personal-publication.md)
- [个人模型管理 4-03：管理页面与场景验收](ai/model-personal-management-ui.md)
- [A1：模型使用准备与受信预算初始化](ai/model-usage-preparation-a1.md)

## 历史记录与证据

历史记录保留各阶段当时的交付范围、环境和结论。

### 模型配置

- [模型配置 M1：审核方案与运行定义分离](history/models/model-configuration-m1.md)
- [模型配置 M2：实际模型统一后端](history/models/model-configuration-m2.md)
- [模型配置 M3：目标空间、独立预算与执行贯通](history/models/model-configuration-m3.md)
- [模型配置 M0～M5 全新数据重置清单](history/models/model-configuration-m3-reset.md)
- [模型配置 M4：统一详情与工作空间 AI 入口](history/models/model-configuration-m4.md)
- [模型配置 M5 综合验收与交付](history/models/model-configuration-m5.md)
- [数据库模型管理第一批：唯一来源、空目录与审核连接页面](history/models/model-database-authority-batch1.md)
- [数据库模型管理第二批：租户与空间政策页面](history/models/model-database-authority-batch2.md)
- [数据库模型管理第三批：独立模型方案与费率发布](history/models/model-database-authority-batch3.md)
- [数据库模型管理第四批：租户模型、跨空间使用和凭据用途](history/models/model-database-authority-batch4.md)
- [A2：模型到聊天闭环](history/models/model-usage-chat-a2.md)

### 工作空间目录

- [公共身份早期适配记录](history/workspace/platform-identity-baseline.md)
- [公共持久化早期装配与目录测量](history/workspace/platform-persistence-baseline.md)
- [公共空间应用服务及 HTTP 早期装配](history/workspace/workspace-service-assembly.md)
- [工作空间 AI 控制面早期导入与验证](history/workspace/workspace-ai-control-baseline.md)
- [环境配置页面与菜单交付记录](history/workspace/environment-configuration-rollout.md)
- [工作空间目录改造契约与分批交付](history/workspace/workspace-directory-redesign.md)
- [工作空间目录第一批基线与验收（2026-10-14）](history/workspace/2026-10-14-workspace-directory-baseline.md)
- [工作空间目录第二批交付（2026-10-14）](history/workspace/2026-10-14-workspace-directory-batch2.md)
- [工作空间目录第三批交付（2026-10-14）](history/workspace/2026-10-14-workspace-directory-batch3.md)

### 聊天与性能

- [只读授权与写门控重构（2026-10-13）](history/chat/2026-10-13-ai-read-authorization.md)
- [结算表修复验证（2026-10-13）](history/chat/2026-10-13-ai-settlement-repair.md)
- [新 AI 请求合并、历史渐进展示与 SSE 协调](history/chat/2026-10-13-ai-frontend-batch-sse.md)
- [新 AI HTTP 端到端诊断与两组测量](history/chat/2026-10-13-ai-http-observability.md)
- [新 AI 页面性能排查（2026-10-13）](history/chat/2026-10-13-ai-performance-diagnosis.md)
- [本次聊天首字延迟分析与优化方案（2026-10-14）](history/chat/2026-10-14-ai-chat-ttft-diagnosis.md)
- [聊天首字优化第一批：准备快照与身份读取（2026-10-14）](history/chat/2026-10-14-ai-chat-preparation-batch1.md)
- [首字优化第二批：合并派发短事务与发送前复核](history/chat/2026-10-14-ai-chat-dispatch-batch2.md)
- [首字优化第三批：Worker 即时唤醒与持续补充槽位](history/chat/2026-10-14-ai-chat-worker-batch3.md)
- [首字优化第四批：本机部署、HTTP 热连接、SSE 与绘制](history/chat/2026-10-14-ai-chat-deployment-streaming-batch4.md)
- [同账号 HTTP 实测与剩余瓶颈（2026-10-14）](history/chat/2026-10-14-ai-http-measurements.md)
- [AI 页面加载性能排查与 Elasticsearch 适用范围](history/chat/2026-10-15-ai-page-load-performance-review.md)

### 原始证据

- [模型 M4／M5 浏览器验收证据](evidence/) · [模型到聊天 A2 联验原件](model-a2-acceptance/)
- [测量原件](measurements/) · [2026-10-15 会话目录性能证据与复跑命令](measurements/2026-10-15-directory/README.md)
