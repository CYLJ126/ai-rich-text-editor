# Arte 架构总览

> 状态：现行 · 适用范围：Arte 前端、后端、文章、AI 与公共平台 · 最后核对：2026-11-29

Arte 将文章写作、知识检索与 AI 聊天组织在租户和工作空间中。用户可以在独立聊天页选择可用模型与预算，也可以在文章侧边栏带着已授权的文章上下文使用
AI。文章编辑、版本与采纳由文章模块管理，模型执行、会话和费用由 AI 模块管理，身份和资源资格由公共平台统一核验。

服务如何启动、依赖哪些基础设施、状态保存在哪里，见 [运行架构](ARTE%20运行架构.md)。

## 使用入口

| 场景                     | 入口                                                                   | 后端职责                                                           |
|--------------------------|------------------------------------------------------------------------|--------------------------------------------------------------------|
| 登录与站点菜单           | 登录页、`/arte/auth/*`                                                 | 校验当前账号、维护在线状态，返回用户可见的菜单和操作               |
| 租户、工作空间与模型配置 | 环境配置及相关管理页，`/arte/workspace/*`、`/arte/ai/model-resource/*` | 管理成员、策略、模型连接和发布版本，准备空间启用项及预算规则       |
| 文章写作、分享和检索     | 文章列表、编辑器与文章侧边栏，`/arte/article/*`                        | 管理草稿、版本、附件和协作，核验资料读取及提案采纳                 |
| 独立 AI 聊天             | `/AI/Chat`，`/arte/ai/*`                                               | 管理会话，预检并受理发送，派发模型或工具，提供结果、事件和恢复入口 |
| 远程知识工具             | 文章 MCP                                                               | 暴露已登记的文章知识工具，按工具及实际请求核验账号、空间和资源     |

页面入口和菜单权限决定页面能否展示。模型使用、预算、文章访问等执行资格由后端在对应业务操作中检查。参见 [用户手册](../guides/ARTE%20用户手册.md)、[聊天页说明](../../frontend/src/pages/AI/Chat/README.md)
和[文章知识工具](../../backend/arte-article/src/main/java/com/arte/article/transport/ArticleKnowledgeMcpTools.java)。

## 模块与依赖

```mermaid
flowchart LR
    UI["frontend"] -->|HTTP / SSE| App["arte-app"]
    App --> Article["arte-article"]
    Article --> AI["arte-ai"]
    AI --> Core["arte-core"]
```

后端由一个 Spring Boot 应用装配。图中的后端箭头表示主要运行时模块依赖。宿主通过这些依赖在同一应用中组合公共平台、文章和 AI
能力。

| 模块           | 负责的内容                                                                                     | 查阅入口                                                                                                                                                                                                                                         |
|----------------|------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `frontend`     | Umi Max 与 React 页面、富文本编辑器、空间选择、聊天及其操作恢复                                | [前端工程说明](../../frontend/README.zh-CN.md) · [AI API 客户端说明](../../frontend/src/services/arte-ai/README.md)                                                                                                                              |
| `arte-app`     | 应用启动与 Web 安全，装配身份、RBAC、工作空间及公共资源授权，实现平台和 AI 所需的 R2DBC 适配   | [启动类](../../backend/arte-app/src/main/java/com/arte/app/AIRichTextEditorApplication.java) · [公共身份](../../backend/arte-app/docs/platform/platform-identity.md) · [资源 ACL](../../backend/arte-app/docs/platform/platform-resource-acl.md) |
| `arte-article` | 文章草稿和版本、组织和分享、协作、附件、检索、画布及文章 AI 操作。通过公开契约使用 AI 执行能力 | [文章设计](../design/article/ARTE%20文章.md) · [写作与版本](../../backend/arte-article/AC1.md) · [文章 AI 写作](../../backend/arte-article/AC6.md)                                                                                               |
| `arte-ai`      | 会话、上下文、模型与工具执行、预算及结算、调用事件与恢复、会话搜索                             | [数据契约](../../backend/arte-ai/docs/contracts/data-contracts.md) · [会话 HTTP 契约](../../backend/arte-ai/docs/api/conversation-http-api.md) · [调用 HTTP 契约](../../backend/arte-ai/docs/api/invocation-http-api.md)                         |
| `arte-core`    | 稳定身份、作用域、授权、事务等公共数据和 SPI，以及通用缓存和基础设施组件                       | [公共平台契约](../../backend/arte-core/PLATFORM_CONTRACTS.md)                                                                                                                                                                                    |

模块通用契约由共享端口表达，宿主在装配处连接各模块及实际存储。新增文章场景时，文章侧负责选择资料、表达编辑意图和采纳结果，AI
侧负责按已受理的上下文执行并记录费用。跨模块的详细业务需求见 [顶层需求及设计](ARTE%20顶层需求及设计.md)。

## 身份、范围和状态归属

- **账号与执行主体。**
  登录账号映射到稳定主体。请求指定租户和工作空间，服务端用当前认证主体、成员资格、策略和资源授权核验请求。消费缓存或读取索引后，受保护的业务操作仍按所属领域检查当前资格。参见 [公共平台契约](../../backend/arte-core/PLATFORM_CONTRACTS.md)
  与[工作空间政策](../../backend/arte-app/docs/platform/platform-workspace-policy.md)
  。环境配置的页面、权限和保存规则见 [ARTE 配置](../design/workspace/ARTE%20配置.md)。
- **模型和预算。** 模型管理发布固定版本，空间配置选择可用版本及费率规则，执行者准备适用的本人预算。AI
  控制面由数据库提供当前连接、授权和执行资格。服务端为已受理的调用记录所采用的版本和预算证据。参见 [数据库控制面](../../backend/arte-app/docs/ai/ai-database-only.md)
  与[工作空间 AI 配置](../../backend/arte-app/docs/platform/platform-ai-control.md)。
- **文章和执行结果。** 文章版本及采纳结果属于文章领域。会话、调用状态、事件和预算记录属于 AI
  领域。文章从受管结果获取候选，用户通过文章写入入口采纳后才形成新的文章状态。参见 [文章 AI 写作](../../backend/arte-article/AC6.md)
  与[执行存储及事务契约](../../backend/arte-ai/docs/contracts/distributed-persistence.md)。
- **搜索派生数据。** Elasticsearch
  保存检索投影，数据库保存源业务状态。会话搜索返回片段和定位结果时继续核验当前会话、轮次和消息候选的可见性。参见 [会话搜索设计](../design/ai/ARTE%20AI%20会话搜索.md)
  与[文章检索](../../backend/arte-article/AC4.md)。

## 典型链路

### 从发送聊天到读取结果

1. 前端在当前空间应用模型、预算及生成参数，提交发送预检并取得确认依据。
2. 发送请求携带操作键。后端在受理事务内校验当前资格，保存受理状态与执行所需的固定材料，并登记待派发工作。
3. 异步 Worker 领取工作，按当前资格和固定调用材料访问模型或工具。执行状态、结果、输出事件及费用证据通过对应存储记录。
4. 前端通过 SSE 接收更新，通过状态、结果和耐久事件接口恢复读取。请求结果待确认时，前端使用原操作键核对原操作，显式重新生成使用独立调用。

接口细节见 [聊天 HTTP 契约](../../backend/arte-ai/docs/api/chat-http-api.md)、[调用 HTTP 契约](../../backend/arte-ai/docs/api/invocation-http-api.md)
及[会话恢复设计](../design/ai/ARTE%20AI%20会话异常恢复.md)。

### 从文章侧边栏到文章写入

1. 文章入口按当前文章和工作空间提供有权限的资料范围。
2. 文章侧通过共享聊天或文章动作发起受管 AI 执行，保留文章来源和执行结果引用。
3.
用户确认采纳后，文章写入入口核验当前权限及目标版本，并按文章事务写入。详情见 [文章 AI 写作](../../backend/arte-article/AC6.md)。

### 从模型配置到可执行模型

平台人员维护供应商出口、连接版本和审核方案。模型维护者配置并发布实际模型版本。目标空间启用该版本后，使用者在当前空间检查模型资格和本人预算，完成准备后发起聊天。配置入口和复验结果见 [ARTE AI 部署验收](../verification/ARTE%20AI%20部署验收.md)。
