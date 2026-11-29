# 公共工作空间服务与宿主装配

> 状态：现行 · 适用范围：工作空间应用服务、权限、事务及命令恢复 · 最后核对：2026-11-29

`PlatformWorkspaceConfiguration` 按 `arte.platform.workspace.enabled`
装配响应式工作空间操作，复用稳定身份、公共授权、数据库事务和事件端口。[宿主配置](../../src/main/java/com/arte/app/platform/workspace/PlatformWorkspaceConfiguration.java) · [公共平台契约](../../../arte-core/PLATFORM_CONTRACTS.md)

## 服务与装配

| 能力                         | 当前分工                                                                                                     |
|------------------------------|--------------------------------------------------------------------------------------------------------------|
| 个人默认空间、访问目录和偏好 | 公共空间服务核对当前账户、成员及策略。显式初始化个人默认空间。可访问目录分页，偏好按本人身份和预期版本保存。 |
| 空间治理写入                 | R2DBC 写服务在公共可写门控内复核当前身份、范围、资格和预期版本，并保存命令回执。                             |
| 租户、邀请和成员             | 按当前租户与空间角色独立计算治理资格。HTTP 由租户治理和成员治理 Controller 承载。                            |
| 归档与关闭                   | 生命周期服务处理归档、取消归档、关闭预检、提交与进度。持久工作项在原关闭记录下协调领域证据。                 |
| 工作空间 AI                  | 新建公共空间只写公共数据。目标空间 AI 开通、版本启用、预算规则和本人账户准备由独立命令处理。                 |

源码见 [响应式写服务](../../src/main/java/com/arte/app/platform/workspace/R2dbcWorkspaceWriteService.java)、[成员治理](../../src/main/java/com/arte/app/web/controller/platform/MembershipGovernanceController.java)
及[生命周期接口](../../src/main/java/com/arte/app/web/controller/platform/WorkspaceLifecycleController.java)
。配置入口见 [ARTE 配置](../../../../docs/design/workspace/ARTE%20配置.md)及 [空间 AI 控制](platform-ai-control.md)。

## 事务与恢复

宿主在同一个物理 R2DBC 连接工厂和响应式事务管理器下装配存储、回执、审计和
Outbox。写组合在同一响应式事务链内完成，当前读按业务锁和版本约束取得已提交事实。只读快照拥有独立边界。详见 [公共持久化](platform-persistence.md)。

写操作按各自领域的作用域使用原操作键、目标和预期版本。结果待确认时，已知操作 ID
用于读取回执，只有原意图与原键完整时才重放原写请求。事务失败整体回滚，订阅取消后的业务事实按耐久回执核对。Redis
游标和通知不承担业务权限或提交权威。

## 部署与复验

全新部署按 [当前初始化清单](../../../../deploy/mysql/sql/arte-current-schema.sql)准备平台身份、空间、成员、生命周期及政策模板。HTTP
规则见 [公共空间接口](platform-workspace-http.md)
，运维入口见 [环境配置部署与排障](../operations/environment-configuration.md)。

[R2DBC MySQL 用例](../../src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)
覆盖空间治理、回执、事务及关闭。早期宿主实现和当期测试另见 [公共空间装配记录](../history/workspace/workspace-service-assembly.md)。
