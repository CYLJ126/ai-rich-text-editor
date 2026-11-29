# 公共空间 HTTP 接口

> 状态：现行 · 适用范围：基础工作空间、偏好、授权查询及命令回执 · 最后核对：2026-11-29

[WorkspaceController](../../src/main/java/com/arte/app/web/controller/platform/WorkspaceController.java)
和 [WorkspaceAccessController](../../src/main/java/com/arte/app/web/controller/platform/WorkspaceAccessController.java)
通过响应式公共操作提供下列入口。租户、邀请／成员、资源治理和生命周期由各自 Controller
承接，部署和操作入口见 [ARTE 配置](../../../../docs/design/workspace/ARTE%20配置.md)。

## 启用和接口

按 [工作空间装配](platform-workspace.md)准备公共 DDL、身份和持久化。`arte.platform.workspace.enabled=true` 启用对应服务与
Controller。Controller 路径为
`/workspace`，部署 `context-path=/arte` 时完整地址如下。

所有操作为 POST，使用现有登录 Bearer Token。类级 `@PreAuthorize("isAuthenticated()")` 满足现有入口安全扫描；公共服务通过当前认证身份和
R2DBC 数据核对账号、空间及业务资格。

| 完整 URL                                         | 请求体                                                        | 响应                                                   |
|--------------------------------------------------|---------------------------------------------------------------|--------------------------------------------------------|
| /arte/workspace/initializePersonalWorkspace      | 无                                                            | ResultContext<CommandReceipt<PersonalWorkspaceView>>   |
| /arte/workspace/listAccessibleWorkspaces         | current、size，缺省 1／20，size 最大 100                      | PageView<WorkspaceSummary>，total 仅包含当前可访问空间 |
| /arte/workspace/getWorkspace                     | scope                                                         | ResultContext<WorkspaceView>                           |
| /arte/workspace/createWorkspace                  | tenantId、name、description                                   | ResultContext<CommandReceipt<WorkspaceView>>           |
| /arte/workspace/renameWorkspace                  | scope、expectedVersion、name、description                     | ResultContext<CommandReceipt<WorkspaceView>>           |
| /arte/workspace/getWorkspacePreference           | 无                                                            | ResultContext<PreferenceView>                          |
| /arte/workspace/updateWorkspacePreference        | expectedPreferenceVersion、startupScope、lastScope、favorites | ResultContext<CommandReceipt<PreferenceView>>          |
| /arte/workspace/access/checkWorkspaceAccess      | scope、resourceType、action                                   | ResultContext<AccessResponse>                          |
| /arte/workspace/access/batchCheckWorkspaceAccess | requests，1～100 项 CheckRequest                              | ResultContext<List<AccessResponse>>，与输入逐项对应    |
| /arte/workspace/getWorkspaceCommandReceipt       | operationId                                                   | ResultContext<CommandReceipt<?>>，原操作的公开结果     |

政策治理新增 `/getTenantPolicy`、`/getWorkspacePolicy`、`/updateTenantPolicy`、`/updateWorkspacePolicy` 四个端点，
查询视图提供政策及更新所需的父版本。完整请求、治理资格和事务语义见 [政策治理与个人租户模板](platform-workspace-policy.md)。

页面选择器使用下列目录浏览和计数接口。

| 完整 URL                                   | 请求体                                                          | ResultContext.data                       |
|--------------------------------------------|-----------------------------------------------------------------|------------------------------------------|
| /arte/workspace/browseAccessibleWorkspaces | cursor 可空，size 默认 20／最大 100，search 可空／最大 100 字符 | records、nextCursor、exhausted；无 total |
| /arte/workspace/countAccessibleWorkspaces  | 无                                                              | 本次扫描的可见数量；显式全量扫描         |

浏览允许预算耗尽后的不足一页／空页续扫。游标 v3 绑定主体、规范化搜索、页大小、UTC 微秒边界和有效期；旧 v2 游标失效后须重新加载。游标不授予权限。
过期为 410／PLATFORM_CURSOR_EXPIRED，绑定不匹配或畸形 token 为 400，Redis 故障为 503；这些错误保持 ResultContext 格式。
浏览不调用精确计数，后者不把候选数量当作可见总数。详见 [目录改造契约](../history/workspace/workspace-directory-redesign.md)。

初始化、创建、改名、偏好更新及政策更新必须携带 `Idempotency-Key` 请求头。其校验沿用公共 CommandMeta：非空、最长
256、不能包含控制字符或首尾空白。 操作键由客户端为一次用户意图生成，服务端不得替换；结果不确定时按原键和原业务字段重试。相同键不同业务字段返回
409，不自动换键重发。 本人初始化不接收 tenantId／workspaceId／subjectId／角色。初始化回执提供真实租户、默认空间和偏好，前端以这些
ID 或目录结果定位后续操作。

`scope` 为 `{tenantId, workspaceId}`，只是定位信息，不是授权声明。请求 DTO 不绑定 TrustedActor、owner、角色、默认空间关联或权限版本。
名称最长 100，描述最长 1000；公共命令继续校验标识、名称规范化和版本。修改空间同时指定名称和描述，description 缺省／null 表示空描述。
偏好更新为完整目标值，必填 expectedPreferenceVersion 和 favorites；startupScope／lastScope 缺省或 null 清空，空 favorites
清空收藏，最多 100 项。 系统 defaultScope 不属于更新字段。偏好不改变其他浏览器标签的当前空间，也不授予访问资格。

## 请求示例

```http
POST /arte/workspace/renameWorkspace
Authorization: Bearer <token>
Idempotency-Key: 8df35bf5-46c0-43e8-a07c-42c0f1774892
Content-Type: application/json
```

```json
{
  "scope": {
    "tenantId": "<初始化或目录返回的ID>",
    "workspaceId": "<目录返回的ID>"
  },
  "expectedVersion": 0,
  "name": "我的学习空间",
  "description": "用于整理文章和学习资料"
}
```

expectedVersion 取当前 WorkspaceView.version；偏好更新取 PreferenceView.version。成功回执保留
operationId、status、delivery、value、 resultVersion、acceptedAt 和 completedAt；重放返回原回执，delivery
表示返回原结果。枚举和时间使用项目现有序列化规则，不由前端推算 ID 或角色。

## 权限检查

以下请求可发送到 checkWorkspaceAccess；批量请求使用 `{"requests":[...上述请求...]}`，保留输入顺序和重复项。

```json
{
  "scope": {"tenantId": "<租户ID>", "workspaceId": "<空间ID>"},
  "resourceType": "workspace",
  "action": "workspace:update"
}
```

首批只接受 tenant／workspace 根目标，resourceId 和 purpose 由服务端构建，不接受客户端自报归属或授权凭据。 tenant 目标的
scope 必须只有 tenantId，例如检查 `tenant:workspace:create`；workspace 目标必须提供完整 scope。
`article:create` 等创建资格在 workspace 根目标上检查。已有文章、模型等业务资源资格使用各自的 ACL 接口。

返回 data 为 scope、resourceType、action、allowed、reason、checkedAt，不返回 Principal、AuthorizationVersions、VerifiedScope 或
VerifiedAccess。 普通拒绝仍为 HTTP 200／success=true／allowed=false；不可见或不存在均为 reason=NOT_FOUND，合法格式的未知动作返回
UNKNOWN_ACTION。 权威存储不可用为 HTTP 503；批量中任一权威失败使整个批次失败，不返回残缺允许结果。参数格式错误为 400。 reason
使用稳定字符串，时间／枚举延续项目序列化。前端以 allowed 控制按钮展示，执行命令仍由后端重新授权；checkedAt 不表示授权有效期。
允许检查成员或归档动作，不代表相应管理端点已经实现，前端还须按已交付功能开放入口。

## 命令回执查询

```json
{"operationId": "<原成功回执返回的operationId>"}
```

发送到 getWorkspaceCommandReceipt，无须 Idempotency-Key。operationId 是服务端返回的操作 ID，与客户端 operationKey 不同。
若整个响应丢失、还不知道 operationId，继续用原 Idempotency-Key 和原业务字段调用原命令，不能生成新键重复提交。

仅允许原操作主体查询，服务在同一事务内取得主体及结果范围门控，再重检当前身份和所有历史结果引用的空间读取资格。
支持个人初始化、空间创建、空间改名、偏好更新这 4 种已实现命令的成功回执；查询保留原 value、版本、时间和 operationId，delivery 为
REPLAYED， 不执行原命令、不新增回执、审计或事件。历史 currentRole 等字段是当时结果，不能当作当前权限；刷新当前信息应调用
getWorkspace／权限检查。 个人初始化另核验当前受保护的个人租户、默认空间关联及两级
OWNER；偏好结果的启动、最近访问和收藏引用均按当前资格重检，即使当前偏好已清空。 任一引用已不可见时整份回执返回
404，不泄露旧空间引用；他人回执及不存在回执也为 404。权威故障、未知结果 Schema、损坏关联或非成功状态为 503。 回执响应不返回
CommandIdentity、operationKey、请求摘要或存储信封。政策回执也要求当前治理资格；后续异步命令的
PENDING／失败结果需随相应功能另行接入，不能用本接口推断其完成。

## 错误与追踪

`PlatformExceptionHandler` 只处理 WorkspaceController 与 WorkspaceAccessController，优先于旧全局 Advice。同步绑定／命令错误和
Mono 异步错误均按 HTTP 语义返回， 目录错误仍为 PageView，其他错误为 ResultContext；不使用同步 ResultContext.wrap 捕获响应式错误。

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

错误响应 `success=false`，code 为上述稳定字符串；desc 不回传 SQL、请求内容或底层异常消息。所有 Advice 错误响应提供
X-Trace-Id。 非分页错误的 data 包含 traceId 与 retryableWithSameKey，后者仅在 AUTHORITY_UNAVAILABLE 时为
true，表示可按原键有限重试。安全过滤器在 Controller 之前拒绝时，由全站认证入口处理响应。

写命令使用服务端生成或解析的追踪标识，客户端自报身份和追踪字段不构成授权依据。服务端按业务错误返回安全摘要，排查时以回执和请求追踪信息关联。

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
