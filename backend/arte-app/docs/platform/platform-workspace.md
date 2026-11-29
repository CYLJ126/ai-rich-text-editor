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

## 撤权、关闭与后台收尾

### 已实现

**撤权一致性。** 撤权以数据库提交为准，失效通知用于触发刷新。新的读取、写入和执行受理按当前权限判断，最终写入在原事务内复核。AI
在外发前复核调用资格。已经发出的请求按实际执行证据处理停止、结果和费用。 [公共资源 ACL](platform-resource-acl.md) · [模型派发授权](../ai/model-acl-execution.md)

**关闭协调。** 关闭受理在同一事务内将空间置为 `CLOSING`
、撤销待接受邀请，并登记关闭操作、工作项、回执、审计和待发布事件。后台按原关闭记录推进，通过版本校验和租约防止失效的工作实例覆盖进度。必需检查均通过后才转为
`DELETED`
，保留正文、历史执行、账本和审计。关闭进度由具备当前治理资格的人员查询。 [关闭协调实现](../../src/main/java/com/arte/app/platform/workspace/R2dbcWorkspaceClosureService.java) · [公共空间 HTTP 接口](platform-workspace-http.md#命令回执查询)

**后台收尾。** 后台协调独立于原发起人的登录状态。文章保留检查启用时，协调器可退役未完成的本地上传，并取消部分未完成的导出、共享和索引任务。AI
仍在执行、结果未知或费用未结时，空间保持关闭中。费用由具备具体账户权限的人员凭证据核对，提交时还须通过独立费用操作授权。 [领域保留检查与文章收尾](../../src/main/java/com/arte/app/platform/workspace/R2dbcWorkspaceRetentionChecks.java) · [费用核对权限](../operations/budget-reconciliation-er5.md#装配与权限)

**已有端口与后续设计。** core 定义了保留检查、关闭参与和内部收尾授权端口。生产协调器执行宿主内置的资源、AI
和按配置启用的文章检查。仅注册检查器可登记新领域标识，实际执行仍需宿主接入。供应商自动取消、服务身份费用核对、取消关闭、软删除恢复及自动物理清理留待独立设计。 [公共平台契约](../../../arte-core/PLATFORM_CONTRACTS.md#关闭协调与收尾端口)

**已有验证与待验收。** 隔离 MySQL
用例覆盖关闭原子提交、等待费用证据和过期租约保护。目标环境的多实例接续和真实费用核对待联验。 [关闭集成用例](../../src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)

## 工作空间级公共标签管理

**目录与治理。**
公共标签树按工作空间维护。具备空间读取资格的用户可查看目录，改动目录须具备标签管理权限。支持创建、改名、排序、调整父级、归档和恢复。规范化名称在空间内唯一，归档后仍保留该名称。移动须核验同空间的有效父级、落点及相关版本，并防止形成环路。仍有活跃子标签时须先处理子标签，再归档父标签。 [标签 HTTP 入口](../../src/main/java/com/arte/app/web/controller/platform/ResourceTagController.java) · [标签存储约束](../../scripts/arte-platform-tag-ddl-mysql.sql)

**绑定与筛选。**
当前生产接入文章。查看绑定须有文章读取权限，变更还须有编辑权限。按标签反查只对当前可读文章计数和分页。父子标签独立绑定，筛选匹配直接关联。改名、移动和归档保留标签标识及原绑定。归档标签可继续用于筛选，已有绑定可保留或移除，恢复后可重新添加。 [文章标签绑定](../../src/main/java/com/arte/app/platform/article/R2dbcArticleTagBindings.java) · [文章侧栏与筛选](../../../../docs/design/article/ARTE%20文章.md#77-接入工作空间公共标签)

**提交与检索。**
绑定提交携带完整目标标签集合和预期文章版本。实际变更在同一事务写入绑定、推进文章版本并记录回执。启用文章检索时，绑定变更和标签改名各自在原事务登记所需的检索刷新任务。结果交付按当前绑定和资源权限核验。 [标签写入](../../src/main/java/com/arte/app/platform/tag/R2dbcResourceTagCommands.java)

**已有端口。** core
已定义通用资源标签服务和资源适配端口。生产公共绑定入口当前接入文章。 [公共标签 API](../../../arte-core/src/main/java/com/arte/core/api/tag/ResourceTagService.java) · [资源标签适配](../../../arte-core/src/main/java/com/arte/core/spi/tag/ResourceTagAdapter.java)

**已有验证与待验收。**
三角色浏览器联验及隔离数据库回归已有记录，覆盖归档、并发、回滚和撤权后的结果过滤。真实登录链路和目标环境部署仍待验收。 [公共标签验收](../../../arte-article/acceptance/PUBLIC_TAGS.md) · [R2DBC 实库用例](../../src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)

## 部署与复验

全新部署按 [当前初始化清单](../../../../deploy/mysql/sql/arte-current-schema.sql)准备平台身份、空间、成员、生命周期及政策模板。HTTP
规则见 [公共空间接口](platform-workspace-http.md)
，运维入口见 [环境配置部署与排障](../operations/environment-configuration.md)。

[R2DBC MySQL 用例](../../src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)
覆盖空间治理、回执、事务及关闭。早期宿主实现和当期测试另见 [公共空间装配记录](../history/workspace/workspace-service-assembly.md)。
