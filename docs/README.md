# ARTE 文档索引

项目入口见 [中文 README](../README.md)和 [English README](../README.en.md)。

## 使用 ARTE

- [ARTE 简介](public/118-ARTE简介.md)、[全部特性](public/119-ARTE全部特性.md)和[如何开始](public/120-如何开始.md)
  介绍产品、功能与首次使用。
- [ARTE 用户手册](guides/ARTE%20用户手册.md)提供日常操作步骤、权限要求与常见问题。

## 部署与运维

- [Docker 部署](../deploy/readme.md) · [Docker Deployment](../deploy/DOCKER_DEPLOY.md)。查询启动、初始化、升级和外部服务配置。
- [ARTE 运行架构](architecture/ARTE%20运行架构.md)。查询运行依赖、状态存储和主要链路。

## 架构与设计

- [ARTE 架构总览](architecture/ARTE%20架构总览.md)概述系统职责、模块关系与主要业务链路。
- [ARTE 顶层需求及设计](architecture/ARTE%20顶层需求及设计.md)记录跨模块需求、领域边界和详细设计，包含分阶段规划。
- [ARTE 响应式持久层设计](architecture/ARTE%20响应式持久层设计.md)说明持久化接口、事务、跨存储同步、容量与迁移验收。

| 领域        | 专项设计                                                                                                                                                                                                                                              |
|-------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| AI 交互     | [聊天界面](design/ai/ARTE%20AI%20聊天界面.md) · [会话列表](design/ai/ARTE%20AI%20会话列表.md) · [会话搜索](design/ai/ARTE%20AI%20会话搜索.md) · [会话异常恢复](design/ai/ARTE%20AI%20会话异常恢复.md) · [思考内容](design/ai/ARTE%20AI%20思考内容.md) |
| AI 能力配置 | [模型配置](design/ai/ARTE%20AI%20模型配置.md) · [工具](design/ai/ARTE%20AI%20工具.md) · [助手](design/ai/ARTE%20AI%20助手.md)                                                                                                                         |
| 文章        | [ARTE 文章](design/article/ARTE%20文章.md)                                                                                                                                                                                                            |
| 工作空间    | [ARTE 配置](design/workspace/ARTE%20配置.md)，涵盖环境配置入口、角色权限、配置职责和生效方式                                                                                                                                                          |
| 安全        | [身份、访问控制与安全治理](design/security/ARTE%20身份、访问控制与安全治理设计.md) · [认证会话与撤销整改](design/security/ARTE%20认证会话与撤销整改设计.md) · [OAuth 与 MCP 授权专项](design/security/ARTE%20授权认证.md) |

## 模块实现与接口

- 后端入口与公共契约见 [后端工程](../backend/README.md)和 [arte-core](../backend/arte-core/PLATFORM_CONTRACTS.md)。
- 模块契约、运维和验收见 [arte-ai](../backend/arte-ai/README.md)、[arte-app](../backend/arte-app/docs/README.md)
  和 [arte-article](../backend/arte-article/README.md)。
- 前端启动、页面、API 客户端和测试复跑见 [前端工程](../frontend/README.md)。

## 验收与历史

- [ARTE AI 部署验收](verification/ARTE%20AI%20部署验收.md)记录验证步骤、环境、结果与待验证项。
- [ARTE 响应式持久层试点验收](verification/ARTE%20响应式持久层试点验收.md)记录工作空间试点与文章搜索投影的回归、回源成本及放行条件。
- [ARTE 响应式持久层改造任务清单](verification/ARTE%20响应式持久层改造任务清单.md)记录候选入口、逐项改造和单节点验收进度，以及待补的多实例场景。
- [ARTE 历史归档](archive/README.md)汇集已结束阶段的方案、实施和验收记录。
- [ARTE 文档管理约定](ARTE%20文档管理约定.md)说明文档存放、命名、更新与归档规则，并提供用户手册章节模板。
