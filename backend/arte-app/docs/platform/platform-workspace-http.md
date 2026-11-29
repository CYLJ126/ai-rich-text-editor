# 公共空间 HTTP 接口

> 状态：现行 · 适用范围：基础工作空间、偏好、授权查询及命令回执 · 最后核对：2026-11-29

[WorkspaceController](../../src/main/java/com/arte/app/web/controller/platform/WorkspaceController.java)
和 [WorkspaceAccessController](../../src/main/java/com/arte/app/web/controller/platform/WorkspaceAccessController.java)
通过响应式公共操作提供下列入口。租户、邀请／成员、资源治理和生命周期由各自 Controller
承接，部署和操作入口见 [ARTE 配置](../../../../docs/design/workspace/ARTE%20配置.md)。

## 启用和接口

按[工作空间装配](platform-workspace.md)准备身份和持久化，启用 `arte.platform.workspace.enabled`。所有操作使用 POST 和现有登录
Bearer Token，下表路径以部署前缀 `/arte/workspace` 为基准。服务端按当前认证核验账号、范围和业务资格。

| 用途                 | 路径后缀                                                                                              |
|----------------------|-------------------------------------------------------------------------------------------------------|
| 初始化本人空间       | `/initializePersonalWorkspace`                                                                        |
| 浏览与统计可见空间   | `/browseAccessibleWorkspaces`、`/countAccessibleWorkspaces`。兼容分页使用 `/listAccessibleWorkspaces` |
| 读取、创建与改名     | `/getWorkspace`、`/createWorkspace`、`/renameWorkspace`                                               |
| 读取与更新本人偏好   | `/getWorkspacePreference`、`/updateWorkspacePreference`                                               |
| 单项与批量权限检查   | `/access/checkWorkspaceAccess`、`/access/batchCheckWorkspaceAccess`                                   |
| 查询已提交的命令回执 | `/getWorkspaceCommandReceipt`                                                                         |

政策读取、预览和更新见[政策治理与个人租户模板](platform-workspace-policy.md)。

## 空间目录

空间目录按游标分批浏览，当前页为空时仍可能返回后续游标。精确可见数量通过独立查询取得。游标绑定当前主体和原浏览条件，续页仍按当前权限过滤。过期返回
410 和 `PLATFORM_CURSOR_EXPIRED`，应重新浏览。游标无效返回 400，游标存储不可用返回
503。详见[目录改造契约](../history/workspace/workspace-directory-redesign.md)。

## 写入与版本

写操作使用 `Idempotency-Key` 标识一次用户意图。改名、偏好和政策更新须携带相应的当前版本。初始化从认证身份确定主体，后续操作使用初始化或目录返回的空间定位。偏好仅影响导航。

## 权限检查

空间权限检查面向租户或空间根。资源创建资格在所属空间检查，已有文章和模型等资源使用相应 ACL 接口。批量结果与输入逐项对应，权威读取失败时整批返回错误。

普通拒绝返回 HTTP 200 及判定原因，不可见和不存在采用相同原因。检查结果供页面展示，实际操作由服务端重新授权。

## 命令回执查询

写入响应丢失时，沿用原请求和原操作键重试。同键提交不同内容时返回冲突。取得操作标识后，原操作者可以按接口覆盖的命令类型及当前权限查询回执。查询返回原结果，保留原操作标识和版本。

生产入口按命令类型分派至空间写入、政策、租户、个人空间及偏好、邀请接受、成员治理和生命周期服务。各服务按原结果核验当前可见或治理资格。参见[回执分派](../../src/main/java/com/arte/app/platform/workspace/ReactiveWorkspaceOperations.java)。

关闭申请的回执确认申请已提交，关闭进度通过[空间关闭进度接口](../../src/main/java/com/arte/app/web/controller/platform/WorkspaceLifecycleController.java)
查询。

## 错误与追踪

公共空间与权限检查接口按现有 HTTP 语义返回业务错误。兼容分页沿用分页返回结构，游标浏览和其他入口使用通用响应结构。

| code                                                                                                        | HTTP 状态               |
|-------------------------------------------------------------------------------------------------------------|-------------------------|
| PLATFORM_INVALID_ARGUMENT／PLATFORM_UNKNOWN_ACTION                                                          | 400                     |
| PLATFORM_UNAUTHENTICATED                                                                                    | 401                     |
| PLATFORM_ACCESS_DENIED／PLATFORM_POLICY_DENIED                                                              | 403                     |
| PLATFORM_NOT_FOUND                                                                                          | 404，不存在与不可见一致 |
| PLATFORM_VERSION_CONFLICT／PLATFORM_IDEMPOTENCY_CONFLICT／PLATFORM_IDENTITY_CONFLICT                        | 409                     |
| PLATFORM_MEMBER_ROLE_CONFLICT／PLATFORM_OWNER_TRANSFER_REQUIRED                                             | 409                     |
| PLATFORM_SPACE_READ_ONLY／PLATFORM_SPACE_CLOSING／PLATFORM_TENANT_INACTIVE／PLATFORM_CAPABILITY_NOT_ENABLED | 409                     |
| PLATFORM_AUTHORITY_UNAVAILABLE                                                                              | 503                     |
| PLATFORM_INTERNAL_ERROR                                                                                     | 500                     |

错误响应提供稳定错误码、安全摘要和追踪标识。权威服务暂不可用时，可按回执或错误指引使用原操作键有限重试。认证过滤器提前拒绝时使用全站认证响应。

## 范围和验证

本页定义基础空间、偏好及回执接口。邀请、成员及生命周期详见 [成员治理接口](../../src/main/java/com/arte/app/web/controller/platform/MembershipGovernanceController.java)
和[生命周期接口](../../src/main/java/com/arte/app/web/controller/platform/WorkspaceLifecycleController.java)
。浏览器选择作用域后，其他请求携带当前 scope 并各自授权。

当前响应式 HTTP
契约见 [WorkspaceHttpIntegrationTest](../../src/test/java/com/arte/app/platform/persistence/WorkspaceHttpIntegrationTest.java)
。真实锁、事务、回执及生命周期使用隔离的 [R2DBC MySQL 用例](../../src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。

## 公共 ACL 第四批 HTTP 实施记录

以上阶段记录保留各批交付时点。第四批已开放模型与公共 ACL
管理、单项／批量资源检查及显式空间切换清单管理，复用原公共服务和执行门控；不自动迁移现有空间。接口、公开视图及验收边界见[模型与公共 ACL 管理 HTTP](../ai/model-resource-acl-http.md)。
