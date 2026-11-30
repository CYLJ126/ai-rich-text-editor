# 公共空间应用服务早期装配记录

> 历史记录。保存该阶段的装配、测试和部署口径。现行说明见 [当前文档](../../platform/platform-workspace.md)。

本批把已完成的身份、MyBatis 存储和事务 SPI 装配到 core 默认服务；新增响应式会话适配。默认关闭，不执行 DDL、不在启动时初始化用户空间，不注册
HTTP；后续第 4 批已经增加首批接口，见 [公共空间 HTTP](../../platform/platform-workspace-http.md)。不迁移旧文章、标签、模型或账本，不切换
AI 的固定授权路径。

2026-10-30 空间独立创建：DATABASE AI 控制面不再注册为空间创建参与者；个人默认空间初始化和额外空间创建不准备模型配置或预算，也不要求已发布
AI 模板。AI 入口通过 `/workspace/ai/ensure`
按需准备，失败不回滚此前创建的公共空间，详见 [AI 数据库配置](../../platform/platform-ai-control.md)
。公共创建本身仍要求身份、公共政策模板及持久化有效。

## 服务与装配

`platform.workspace.PlatformWorkspaceConfiguration` 创建一个 `DefaultWorkspaceServices`，公共 Bean
直接返回该实例的服务，组合取锁、当前授权、幂等和政策规则仍由 core 实现。

| Bean                                | 接口／职责                                                                 |
|-------------------------------------|----------------------------------------------------------------------------|
| personalWorkspaceService            | PersonalWorkspaceService：本人个人租户与默认空间初始化                     |
| workspaceService                    | WorkspaceService：目录、读取、创建、改名                                   |
| workspacePreferenceService          | WorkspacePreferenceService：本人启动、最近访问和收藏偏好                   |
| workspacePolicyService              | WorkspacePolicyService：租户／空间政策治理与版本／权限代次更新             |
| workspaceScopeResolver              | ScopeResolver：真实身份、两级成员与政策校验                                |
| platformAuthorizationService        | core AuthorizationService：公共基础及资源 ACL 判断，不替代原 RBAC 功能权限 |
| workspaceWriteGuard                 | WorkspaceWriteGuard：原事务内门控、当前授权与业务写入                      |
| workspaceCommandReceiptQueryService | CommandReceiptQueryService：原主体按当前读取资格查询已交付命令成功回执     |
| reactiveWorkspaceOperations         | ReactiveWorkspaceOperations：已认证会话到公共 API 的 Mono 适配             |

各 Store 通过 core SPI 注入；事务使用限定 `platformTransactionRunner`，时钟使用限定 `platformWorkspaceClock`
（UTC，非默认候选，不干扰原时钟注入）。不增加默认事务管理器，不改旧 Mapper 扫描或 RBAC Bean。未实现的成员、邀请、组织与关闭服务不注册；公共
ACL 内部服务已在第 1 批装配，管理 HTTP 尚未开放。

## 启用与默认政策

本地开发配置统一维护在 `backend/profile/app.properties`，模板为 `app.properties.example`。Maven `dev` profile 将公共平台配置过滤到
`classpath:platform/config/application.properties`，由 app 的 `application.yml` 导入。身份、持久化、空间服务开关、线程池／超时、Redis
游标／Outbox 都在这两份 properties 中维护；个人政策模板在数据库中维护，不再在 YAML 写死空间开关。

两份 properties 当前已为本地测试库启用三个公共平台开关：旧账号上限为已核对的 `1798873089`，测试账号 `zhangsc` 的真实 ID 为
`1`。 2026-10-12 只读检查确认该库的 11 张公共平台表已存在，测试账号有效且没有冲突的主体映射；本次不执行 DDL 或身份回填。
用于其他数据库前必须重新核对 `arte.platform.identity.legacy-user-id-ceiling` 及
`arte.platform.identity.bindings[0].user-id`；两项留空会在启用身份时拒绝启动。首个绑定的 subject-id 引用现有
`arte.ai.grants[0].subject-id`，保持 FIXED AI 的历史与预算主体一致，不能把用户名填成 user-id。额外账户绑定需同时在 profile
与运行时过滤模板中增加对应索引字段。

修改后在 `backend` 执行 `mvn -Pdev -pl arte-app -am process-resources` 并重启实际运行的应用。资源构建不执行
DDL、身份迁移或预算初始化。 公共空间 CRUD 不依赖 Outbox 投递；`outbox-enabled` 默认关闭，测试 Redis Streams 消费链路时另行启用。

先完成身份核对及两批 DDL；沿用第一、二批的配置，然后增加：

```yaml
arte:
  platform:
    identity:
      enabled: true
      # 保留已核对的 legacy-user-id-ceiling 与 bindings
    persistence:
      enabled: true
      # 沿用有界 workers、queue-capacity、超时、Redis 和 Outbox 配置
    workspace:
      enabled: true
```

配置 `workspace.enabled=true` 时必须同时启用身份和持久化，缺少
SPI／基础设施会启动失败，不以空服务或内存存储降级。开启身份仍要求明确核对旧账号边界，不能复制示例后省略旧身份迁移。

新个人租户政策采用数据库中的版本化模板；既有政策通过已授权治理命令修改，政策版本、父记录版本、权限代次、
审计及回执同事务提交。迁移顺序、模板发布流程及治理 HTTP
见 [政策治理与个人租户模板](../../platform/platform-workspace-policy.md)。 旧
`personal-policy.*` 配置必须移除，模板缺失时新租户初始化拒绝执行。

## 同步与响应式调用

同步调用通过 `RbacIdentityProvider.actor(authentication)` 核验可信登录会话后调用 core API。旧同步 SQL
为阻塞实现，必须在允许阻塞的线程执行；写命令由
core 开启／加入本地事务。HTTP 请求不能绑定 TrustedActor、subjectId 或权限声明。

响应式调用注入 `ReactiveWorkspaceOperations`：

```java
return workspace.initializePersonal(authentication, new CommandMeta(operationKey, traceId));

        return workspace.

create(authentication,
        new WorkspaceCommands.CreateWorkspace(meta, tenantId, name, description));
```

该适配支持初始化、目录、读取、创建、改名、偏好及政策读写、Scope 验证、单项／批量授权及命令回执查询。调用时复制账户
ID、名称和账户创建时间，拒绝未认证或不完整会话；不保留 Token、密码、原可变在线用户对象或菜单角色。订阅后在已有
`platformPersistenceScheduler` 上进行身份数据库核验和完整公共调用；不在入口线程访问 旧同步 SQL，不读取切线程后的
UserContext。

Mono 惰性执行，每次订阅重新核验当前数据库身份与授权，不 cache 允许结果，不自动 retry，不新建 operationKey。普通读不外包长事务；普通写由
core 控制事务。队列饱和返回 AUTHORITY_UNAVAILABLE，后续 HTTP 适配为 503。线程和队列上限、查询和事务超时沿用持久化配置，并按连接池余量设置；响应式调度不把
旧同步 SQL 变成非阻塞驱动。

订阅取消不能证明 旧同步 SQL 命令已经回滚，也不能替代业务取消。提交结果不确定时使用原 operationKey 和原字段幂等重试；已知
operationId 时可查询回执。 第 4 批已增加 HTTP 回执查询，只支持首批 4 种命令的成功结果，且重检原主体及历史结果范围的当前读取资格；不重复执行命令。

## 组合写入与分布式边界

业务需要在同一物理 app 库事务中执行公共门控和自身写入时：

```java
return workspace.inWorkspaceTransaction(authentication, requests, () ->{
        // 同步本地 Mapper 写入；领域自身资格和版本仍须校验。
        return businessMapper.

update(...);
});
```

整个回调在同线程事务内执行，先核验主体、按 core 规则获取数据库门控，再当前授权并执行业务写入。回调失败整体回滚；返回
Publisher 或 CompletionStage 明确拒绝并回滚，不能把尚未执行的异步工作视为已提交。回调不能切线程、block 或等待外部网络。基础
WriteGuard 当前仅支持已实现的租户／空间目标，不能借此宣称文章正文或模型 ACL 已接入。

响应式入口不会传播调用线程上已有的 旧同步 SQL 事务。已有同步业务事务应直接调用 core API／WriteGuard，并确保是物理
appDataSource
的同一事务；不能在旧路由事务中订阅 Mono 并声称原子提交。

跨实例唯一性、版本和授权线性化由既有数据库门控、联合约束、CAS 及回执保证，不新增 JVM 锁或 Redis 锁代替数据库提交。Redis
继续承担跨实例短期游标及可靠投递协调；事件、审计、回执与业务同事务写入，消费者和 Inbox 在后续批次接入。

目录和 batchCheck 复用批量授权事实读取与 keyset 候选扫描，不逐项查库、不跨请求缓存。精确可见 total
仍需扫描全部候选；这批验证查询结构和并发正确性，不承诺无限规模目录的恒定延迟，也不替代生产压测。

## 验证与后续

新增测试：

- PlatformWorkspaceConfigurationTest：启用条件、唯一服务图、RBAC／时钟／事务 Bean 兼容、政策绑定和非法配置拒绝。
- ReactiveWorkspaceOperationsTest：惰性执行、最小身份快照、工作线程核验、认证拒绝和有界队列过载。
- PlatformWorkspaceAssemblyIntegrationTest：真实生产配置／组件扫描／Mapper，完整初始化、目录、创建、改名、偏好和授权流程；独立
  Spring 实例并发、账号停用、越权、原事务业务回滚及政策重启保护。

H2 快速验证可将上述三项加入已有公共身份与持久化回归。真实 MySQL／Redis
沿用 [platform-persistence.md](../../platform/platform-persistence.md) 的隔离测试参数；不得传业务数据库。测试中的 H2 DDL
预处理支持格式化后的多行 SET，不修改生产 DDL。

第 4 批已开放首批 10 个 HTTP（空间／偏好 7 个、权限检查 2 个、回执查询 1 个）、请求
DTO、分页／错误适配和接口级兼容验证，部署与请求示例见 [公共空间 HTTP](../../platform/platform-workspace-http.md)
。用户默认空间通过显式幂等初始化获取；注册事务联动、历史数据迁移、资源分享和组织治理分别交付。

2026-10-10 验证记录（JDK 21）：

- 新增装配／响应式／生产配置闭环 15 项通过。
- core 公共契约与默认服务回归 137 项、app 身份／持久化／应用装配回归 107 项、AI 配置与执行上下文回归 31 项通过，共 275 项。
- 隔离 MySQL 8.4／Redis 7.4 集成 31 项通过，包含实际生产配置的 6 项应用闭环；临时测试容器已清理，未连接业务数据库。
- 性能验证覆盖批量事实查询结构、目录 keyset 和队列过载拒绝；尚未执行生产容量、吞吐或尾延迟压测。

扩大到原 AI 聊天／会话回归时，ChatHttpIntegrationTest、ConversationHttpIntegrationTest、ConfigurationAssemblyTest 合计出现
19 项失败／错误。既有 Mapper XML 使用 `#{workspaceSnapshot}`，Java Mapper 的参数仍声明 `@Param("snapshot")`；当前 HEAD
中已存在该不一致，且失败发生在仅运行 arte-ai、尚未进入 arte-app 装配的阶段。本批未改动这些 AI Mapper，也不能据此宣布全部旧
AI 回归通过。修正参数绑定并完成原 AI 回归后，再确认完整新旧兼容验收；公共空间装配交付与此分别记录。

## 2026-10-30 公共资源 ACL 第 1 批

新增 `platformResourceAccessService` 一个 Bean，同时提供 ResourceAccessService 与 ResourceRegistrationService。 装配必须注入
ResourceGrantStore；描述／领域条件提供者按集合显式组合，缺失时资源拒绝，不能以测试适配器补全生产依赖。 WorkspaceWriteGuard
已支持登记资源的当前 ACL 判定；旧基础构造仍拒绝业务资源。生产模型发现／执行路径尚未改接。
本批迁移、事务和验证边界见[公共资源 ACL](../../platform/platform-resource-acl.md)。

2026-10-30 模型第 2 批已增加真实 MODEL
领域提供者和内部模型管理服务，见[模型资源映射](../../ai/model-resource-mapping.md)。 模型创建先检查空间创建资格，管理元数据、公共
ACL 和回执保持原子提交；空间创建仍不准备任何模型。

## 公共空间 HTTP 早期回归

WorkspaceHttpIntegrationTest 通过 MVC、实际 WebAspect、真实身份与 MyBatis／core 服务验证全部 10 个端点、分页、偏好清空、幂等与版本冲突、
参数错误、账号停用、越权隐藏、权限批量顺序／上限、历史回执不重复写入、撤权后的回执拒绝以及权威故障／过载 503。
DefaultCommandReceiptQueryServiceTest 覆盖已交付命令的只读结果、当前读取权限、历史引用撤权、旧身份快照与损坏回执拒绝。
PlatformExceptionHandlerTest 覆盖全部 16 种公共错误映射和未知错误脱敏。 WebSecurityConfigTest 同时检查空间接口与已有 AI
接口的安全扫描兼容性。默认使用隔离 H2，不连接业务数据库。

2026-10-10 验证记录（JDK 21）：本轮新增 HTTP 场景 6 项、core 回执查询 6 项；连同公共契约／默认服务／授权／事务门控回归 156 项，
HTTP／安全／身份会话／应用服务装配／响应式适配／旧 Web 切面／异步认证回归 84 项，共 240 项通过，无失败、错误或跳过。 数据库接口闭环本次使用隔离
H2；没有连接业务数据库，也没有重跑真实 MySQL／Redis 或完整旧 AI 套件。 测试通过显式加载本地 Mockito Java agent
运行，避免受当前执行环境的自动 attach 限制；不修改项目测试配置或生产启动参数。
