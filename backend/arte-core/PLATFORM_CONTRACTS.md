# 平台公共基础契约

本页说明公共平台的模块契约。core 定义领域规则与协作端口，app 提供生产身份、R2DBC 持久化和 HTTP
适配。资源授权、成员治理和保留型关闭已接入。部署及调用细节见[公共平台持久化与事务](../arte-app/docs/platform/platform-persistence.md)、[公共空间 HTTP 接口](../arte-app/docs/platform/platform-workspace-http.md)
和[公共资源 ACL](../arte-app/docs/platform/platform-resource-acl.md)。

## 包位置

| 内容                                     | 包                                                          |
|------------------------------------------|-------------------------------------------------------------|
| 主体、命令、错误等枚举                   | `com.arte.core.enums.platform`                              |
| 租户、空间、成员、邀请等枚举             | `com.arte.core.enums.workspace`                             |
| 归属、访问模式、授权与判断枚举           | `com.arte.core.enums.access`                                |
| 稳定身份、范围、回执、分页、事件等值对象 | `com.arte.core.pojo.platform`                               |
| 租户、空间、成员、政策、偏好、关闭等对象 | `com.arte.core.pojo.workspace`                              |
| 资源事实、ACL、授权及判断对象            | `com.arte.core.pojo.access`                                 |
| 业务消费者调用的接口                     | `com.arte.core.api.platform`、`workspace`、`access`         |
| 环境与领域实现的端口                     | `com.arte.core.spi.platform`、`workspace`、`access`         |
| 类型化应用错误                           | `com.arte.core.exception.platform`                          |
| 资源类型及动作名称                       | `com.arte.core.constant.platform`                           |
| 默认应用服务、基础授权及事务协作         | `com.arte.core.application.platform`、`workspace`、`access` |
| 结构校验辅助                             | `com.arte.core.utils.platform`                              |

公共领域对象保持不可变，集合采用防御性复制，与 ORM 和 HTTP 序列化边界分离。枚举数值码固定。HTTP 适配映射稳定的错误码和授权原因。

## API 使用边界

公共 API 提供身份、工作空间、成员、授权和命令回执能力。宿主通过 SPI 接入身份、存储和事务，各资源领域提供可信的归属、状态和版本。服务端从当前认证确定操作者，并核验请求所指的范围。

- `PersonalWorkspaceService`、`WorkspaceService`、`ScopeResolver`：个人初始化、空间管理及当前范围验证。个人初始化默认实现只接受有效
  USER，不给 SERVICE 建默认个人空间。
- `MembershipService`、`TenantService`：空间邀请／成员治理及租户治理。组织创建另受 `TenantProvisioningPolicy` 限制。
- `WorkspacePreferenceService`、`WorkspacePolicyService`
  ：本人偏好及获授权治理政策。默认空间关联不能通过偏好更新修改；完整政策及历史回执只供相应治理资格使用，不混入普通空间查询。政策治理查询视图在同次当前读提供父版本和
  epoch
  View。
- `AuthorizationService`：唯一通用动作判定入口；`check`、`require`、`batchCheck`、`requireInCurrentTransaction` 使用同一规则，最多
  100 项批量输入。领域必要条件通过
  `DomainAccessConditionProvider` 收紧，不能覆盖公共拒绝。
- `ResourceAccessService`：授权列表、授予、撤销及可见模式更新，内部仍调用统一判定器。
- `ResourceRegistrationService`：受信领域创建事务登记 ACL 及初始授权，不能开放为客户端自报归属的初始化 HTTP。
- `WorkspaceLifecycleService`：定义归档、取消归档、关闭预检、受理和进度查询，并有 core 默认实现。生产 HTTP 使用宿主的 R2DBC
  服务。详见[关闭协调与收尾端口](#关闭协调与收尾端口)。
- `CommandReceiptQueryService`：原操作主体按当前可见资格读取回执，不能读取存储信封或恢复已撤销授权。

批量授予资源权限时逐项返回结果，并提供本次变更后的 ACL 版本。授权管理在已核验的当前范围内执行。

## 通用资源集合

`com.arte.core.pojo.collection` 声明 `ResourceCollection` 和 `CollectionMemberChange`，`com.arte.core.api.collection` 声明
`ResourceCollectionService`。集合使用已有 `COLLECTION` 资源类型，按 `Scope` 归属工作空间，每个集合声明一种成员资源类型。成员以
`ResourceRef` 引用原资源。核心模型分别记录集合版本和成员版本。

查询先验证集合读取资格。成员分页基于当前可见成员计算总数和结果。写入在实际事务内验证集合编辑、成员真实范围和业务资格，然后用
`validateAgainst` 检查当前集合与预期成员版本。`membersToChange`
用本次目标中已存在的关系计算实际追加、移除或排序，未选成员保留位置。实际写入通过条件更新推进成员版本，成功回执和领域写入一起提交。成员变更最多
99 项，集合自身占同一批写门控的一项。

领域模块实现服务和持久化，并通过 `ResourceDescriptorProvider`
及现有资源登记接口提供可信归属和状态。当前由文章集合设计接入，物理表和文章规则见[文章集合实现](../../docs/design/article/ARTE%20文章.md#741-core-集合契约与文章实现)
。core 授权要求每种资源类型只有一个描述提供者。后续若多个模块共用 `collection`
类型，应由一个提供者按服务端登记的集合归属分派给相应实现，并保证集合标识在租户内全局唯一。

## access 管理关系与接口覆盖

`com.arte.core.spi.access`
的五个接口已覆盖顶层设计首版所需的协作职责；第二步已实现基础角色判定及租户／空间事务门控，业务资源 ACL 判定、受信初始登记、授权管理及
app 持久化已在 ACL 第 1
批接入。各资源领域提供可信描述及领域条件。跨模块规则见[顶层需求及设计](../../docs/architecture/ARTE%20顶层需求及设计.md#2-身份归属和授权)。

| SPI                             | 职责                                                             |
|---------------------------------|------------------------------------------------------------------|
| `ActionRegistry`                | 查询受信动作定义，拒绝未知动作                                   |
| `ResourceDescriptorProvider`    | 提供资源的可信归属、状态和版本，避免经已受保护的读取接口递归判断 |
| `DomainAccessConditionProvider` | 补充领域条件，收紧公共授权                                       |
| `ResourceGrantStore`            | 查询、锁定和条件写入 ACL，保留撤销历史                           |
| `WorkspaceWriteGuard`           | 在调用方的写事务内取得门控，重新判断授权后执行领域写入           |

业务模块通过 `api.access` 的统一判定、授权管理和受信初始登记服务使用这些能力。主体、成员、政策及 epoch 由 `spi.workspace`／
`spi.platform` 协作；事务、回执、审计与 Outbox 不另放一套在 access 包中。公共 ACL 管访问规则，领域管理业务数据及真实归属。

新资源登记先在既有范围验证创建资格，再与正文同事务登记初始 ACL；已有资源的授权变更在门控内重查资格并条件写入 ACL 与对应范围
epoch。提供者缺失或冲突、必要条件无法核对、CAS 失败及基础设施故障都不能静默放行。公共服务现按上述规则执行；没有注册领域适配及
ACL 的正文、模型配置或凭据仍不放行。

## 必须保留的规则

1. `Principal.subjectId` 为稳定身份，用户名不入映射键。`PrincipalIdentityStore` 保留注销关联且禁止重绑，已有 AI 用户接入时核对原
   subjectId。
2. `Scope` 只是选择。`TrustedActor` 仅由可信认证适配创建；`VerifiedScope`／`VerifiedAccess` 是检查快照，不是 bearer
   token。它们不能直接绑定 HTTP 请求后当作可信对象，实际写入仍重新授权。
3. `ResourceOwnership` 只允许 TENANT／WORKSPACE，createdBy 不产生永久权限。空间负责人从有效 OWNER
   成员推导，资源与空间不保存第二个可漂移的负责人字段。
4. 租户／空间角色为不同枚举，不隐式继承。OWNER 交接为独立命令；普通改角色不能授予 OWNER。
5. `GrantRecipient` 是写命令中的期望目标，不带成员代次。服务端验证当前资格后构建 `GrantTarget`
   ；具体主体授权绑定当次成员代次，重新加入不复活旧直接授权。
6. Grant 只表达 ALLOW，一记录一动作且各来源独立；禁止来自主体、成员、政策及领域状态。SPACE_SHARED 必须有明确空间／角色动作，不能自动生成完全控制。
7. `Action` 只检查命名格式，`PlatformActions` 只提供名称。未知动作必须由受信注册表拒绝，不能因构造成功、角色名称或前端显示而放行。
8. 领域提供者返回原始可信归属和状态，不调用已经受保护的业务读取 API，避免权限判断递归。资源正文、模型连接、凭据和预算不放进公共
   ACL。

## SPI 的事务与失败契约

生产环境使用共享 MySQL R2DBC 事务。同源写入加入原可写事务，最终授权与版本检查在该事务内完成。需要一致读取的展示查询使用独立只读快照。外部服务调用安排在数据库事务之外。

- 事务协作状态附着于实际事务。嵌套调用复用该状态，事务结束时清理。需要回滚时标记原事务，即使上层捕获异常也必须回滚。
- 个人初始化、邀请接受、资源与初始 ACL、负责人交接和授权变更，各自将相关写入、相关权限版本及必要的回执、审计、待发布事件原子提交。存储适配落实唯一约束和版本条件更新，权威读取失败时明确报告错误。
- 个人初始化与偏好写入先取得主体门控，再按约定顺序锁定治理范围。资源写入在调用方实际提交的事务中取得门控并执行最终授权。
- 幂等身份由可信主体、命令范围、命令类型和操作键确定。重放核对原请求与当前权限，保留原操作标识、结果版本和时间。回执结果由服务端契约校验，首次写入结果无效则回滚整笔事务。
- 回执、事件和审计只记录所需的公开结果或受控证据，凭据明文和未授权正文不得写入。

## 关闭协调与收尾端口

**已实现。** app 在租户与空间治理门控下推进已登记的关闭操作，记录实际系统协调者。保留检查读取领域证据。文章收尾可更新符合条件的上传和异步任务状态。必要检查缺失、不可用或仍待证据时继续阻塞关闭。AI
执行及账本保留原归属。

归档和关闭中的空间通过专用范围处理存量费用核对。核对按当前成员资格、具体账户权限和证据独立办理，提交还需费用操作授权。空间软删除后关闭该核对入口。

**已有端口。** `WorkspaceClosureInspector` 定义只读保留检查。`WorkspaceClosureParticipant` 与
`CleanupAuthorizationVerifier`
定义领域收尾和内部授权契约。使用通用收尾端口时，须在实际收尾事务内核验服务身份、工作项、固定目标、动作、版本及有效期。生产协调器按宿主预置的领域分支执行检查。注册新的检查器只登记领域标识，新领域的实际保留检查与收尾仍需宿主接入。

后续设计和待验收范围见[撤权、关闭与后台收尾](../arte-app/docs/platform/platform-workspace.md#撤权关闭与后台收尾)。

## 最终授权的当前读取

最终授权在调用方的写事务中按约定顺序取得治理门控，再读取当前身份、成员资格、政策和资源事实，结合资源状态及版本判断写入资格。即使外层事务已建立普通读快照，仍须从写库取得当前事实，并能看到本事务已完成的写入。权威读取失败时拒绝本次操作。

同一次授权批次可以复用已锁定的事实。批次结束后，后续组合命令重新读取当前事实。展示快照仅用于本次查询。生产事务与数据库验证见[公共平台持久化与事务](../arte-app/docs/platform/platform-persistence.md)。

## 空间候选游标与分页一致性

每批扫描最多 100 个候选，按创建时间降序，同一时间按完整空间范围升序。游标绑定查询主体并保存上一批最后一个完整排序键。续扫使用该边界，边界记录删除后仍可继续。改名和更新时间变化保持原排序位置。

`DefaultWorkspaceService` 验证批内及跨批键严格递增，并保留重复空间、空批继续及游标循环检查；适配器返回逆序或重复候选时拒绝整个查询。
候选记录与授权事实分开，结果按每批读取的成员、政策和生命周期逐项过滤后计数；不承诺多批查询为同一个时间点的成员目录快照。
持续存在的候选不会因改名、updatedAt 变化或先前记录删除而偏移；扫描期间新加入且位于边界前的候选在下一次查询出现，撤权按逐项检查生效。

生产目录浏览及计数见[公共空间 HTTP 接口](../arte-app/docs/platform/platform-workspace-http.md#空间目录)。

## 展示授权的批量读取与调用上限

批量检查将租户和完整空间范围分别去重，每次最多读取 100 个租户和 100 个空间的原始事实。适配器使用有界集合查询。
`WorkspaceAccessSupport.Batch` 复用同一批的已验证身份与范围事实，继续调用单项授权共用的成员、范围、生命周期、政策版本和动作规则；
不接受客户端传入的允许结果，不使用 createdBy 推断权限。空批与未接入的业务资源拒绝不发起事实查询。
允许结论的版本与返回摘要来自同一份已验证事实，保持输入顺序；重复动作不重复访问数据库。

事实映射只包含请求范围，成员只包含指定主体，映射键与记录范围必须匹配；越界事实导致整批拒绝。
缺失成员按不可见处理，缺失／未知政策按权威不可用处理；缺失单个范围不影响其他有效范围，基础设施故障不能伪装为空映射。
关闭、归档和负责人交接需要核对默认空间关联。按完整范围读取并匹配资源及成员事实，相同空间标识须按租户隔离。

`listAccessible` 每 100 个候选使用一次上述批量授权，并直接复用允许项的 `WorkspaceSnapshot`；不再先逐项 check 再逐项
snapshot。 N 个候选对应 B=ceil (N/100) 批时，非空目录为 B 次候选扫描、B 次事实装载、B+2 次身份读取和 1 次本人偏好读取；
同批出现主体失效拒绝时最多额外重检身份 1 次；每次事实装载由 app 实现固定表数的数据库查询，不能将一次 SPI 调用宣称为必然一次
SQL。 身份及共享租户事实在下一批重新读取，不跨批／请求缓存；返回前再次验证用户身份。事务内最终授权及治理门控不使用该批量读上下文。

租户生命周期与主体身份分别报告：已确认有效租户成员所访问的租户为 SUSPENDED／CLOSING 时， 范围读取抛出
`PlatformErrorCodeEnum.TENANT_INACTIVE(115)`，单项／批量／当前授权返回 `AccessReasonEnum.TENANT_INACTIVE(10)`，
require／requireInCurrentTransaction 保留租户错误码，不映射为主体失效或 SPACE_READ_ONLY。 主体停用／注销仍返回
SUBJECT_INACTIVE，原主体错误码不变；缺失／撤销租户成员先按 NOT_FOUND 处理，不能借租户状态泄露不可见范围。
空间列表排除不可用租户中的空间。直接操作不可用租户时，HTTP 返回 409。

兼容分页需要扫描候选以计算精确可见总数。现行目录将游标浏览与精确计数拆开，两者都以当前授权过滤候选。索引和查询边界见[目录改造契约](../arte-app/docs/history/workspace/workspace-directory-redesign.md)。

## 外层事务中的组合取锁

`WorkspaceGovernanceLocks` 在事务资源中保存主体及租户父锁的取得记录，所有默认写入、当前授权读取、初始化和偏好路径共享它。
记录仅用于顺序检查，每次重入仍从 Store 当前读取事实，不缓存授权或跳过身份重检。资源按实际事务隔离，不用 JVM 锁代替数据库锁。

- 新主体门控按稳定 subjectId 的 String.compareTo 顺序递增，必须在任何租户父锁前取得；已持有主体可重入。
- 新租户父锁按 tenantId 的 String.compareTo 顺序递增；已持有父锁可重入，不受当前最大 ID 限制。
- 租户父锁必须是排他锁，并覆盖该租户下全部空间、成员、政策及后续 ACL 的治理锁和写入。
  在已持有的父锁下可组合不同空间操作，不要求每次新增子锁都排在此前成员锁之后；相同租户的竞争事务已由父锁串行。
  首建同事务插入的父记录也由插入锁保护；默认结果读取仍会登记并重入该父范围。
- 多范围调用先检查完整新增父范围，再申请存储锁。逆序时抛出 GovernanceLockOrderException 并标记原事务必须回滚； Store
  取锁失败同样使锁状态失效。捕获异常后不能继续取锁或提交，授权入口不会将顺序错误转成普通拒绝结果。

组合命令可先在同一事务取得完整目标范围的门控并逐项授权，或按父范围规定顺序组合调用。涉及多个主体的受信流程须在取第一个租户父锁之前按序取得全部主体门控。领域调用与当前读取均复用共享锁定协议。

个人初始化和偏好写入会预先锁定涉及的父租户，个人回执重放还核对原结果引用。取得门控后仍须按当前资格过滤失效目标。

## 第二步默认服务

| 实现                                | 已提供能力                                                                                                       |
|-------------------------------------|------------------------------------------------------------------------------------------------------------------|
| `DefaultPersonalWorkspaceService`   | 有效 USER 初始化；同事务保存租户、默认空间、两级 OWNER、政策、偏好、回执、审计及事件；同键重放及不同键复用关联   |
| `DefaultWorkspaceService`           | 创建、读取、改名及可访问目录；版本条件更新；逐项过滤后分页和计数，不暴露候选 total                               |
| `DefaultWorkspacePreferenceService` | 本人启动／最近／收藏偏好，保留默认关联；更新只接受当前可访问目标；读取时将失效启动偏好回退默认空间并过滤失效引用 |
| `DefaultScopeResolver`              | 稳定主体重检、两级成员资格、范围匹配、政策版本及生命周期验证                                                     |
| `DefaultAuthorizationService`       | 租户／空间基础治理、资源创建资格及 AI 入口资格；check／require／batchCheck 共用规则，未知动作及政策版本拒绝      |
| `DefaultWorkspaceWriteGuard`        | 调用方实际事务内按确定顺序锁租户、空间及成员，再要求当前动作资格；已登记业务资源重检当前 ACL，未接入资源拒绝     |
| `DefaultCommandExecutor`            | 规范化长度编码摘要、完整操作身份、同事务回执及重放授权验证；回执冲突回滚领域写入                                 |
| `DefaultCommandReceiptQueryService` | 首批成功回执只读查询；原主体、当前身份与历史结果范围读取资格重检，不执行原命令或泄露存储信封                     |

`DefaultWorkspaceServices` 是无框架装配入口。app 传入 IdentityProvider、事务、各 Store（包括必填的
WorkspaceAccessFactsStore）、审计、Outbox、ID 生成器、Clock
和政策模板，分别取得上述服务。所有依赖必须真实实现，不能将测试用内存存储注册为生产适配。

基础动作针对服务端确认的租户／空间根引用：workspace 类型的 resourceId 必须等于当前 workspaceId，tenant 类型必须等于当前
tenantId。article:create 等创建动作在父空间根上判断，不对尚不存在的文章构造已授权资源。已有文章／模型的 read、edit、use
等需核验可信描述、ACL 和领域条件。未接入资源默认拒绝。成员治理命令还会核验目标角色。

租户根授权只核验主体、租户、租户成员、租户政策及生命周期。租户治理角色取得空间业务资格仍须满足该空间的规则。业务操作使用完整空间范围。混合范围写入统一按主体、租户、空间、租户成员、空间成员的顺序取锁。

当前普通范围读取支持 ACTIVE 和 ARCHIVED；ARCHIVED 允许空间读取／发现、符合角色的恢复和关闭，以及缩减既有成员／资源授权，基础业务写入拒绝。CLOSING／DELETED
不进入日常目录；关闭进度通过独立且核验当前治理资格的入口读取。系统默认空间可以改名，基础预设禁止归档、关闭及负责人转交；个人租户保持本人托管，租户
OWNER 转交预设仅针对组织租户。未实现的能力不装配为空服务。

政策模板可由 app 显式传入受支持的连接白名单。`conservativePersonalDefaults()` 的协议／供应商／目的地列表为空，个人凭据许可不等于允许任意连接；不会为尚未接入的
AI 模型生成可执行资格。Schema 和 rolePreset 当前只支持版本 1，未知版本拒绝，不静默按旧预设放行。

偏好收藏最多 100 个；批量权限最多 100 项。偏好查询不偷偷保存过滤结果或覆盖其他标签的
scope。默认空间本身不可访问时明确拒绝并交由恢复流程处理，不随机跳入别人的空间。关键写命令在持有治理门控的同一事务内检查资格，重放只验证原结果的当前可见资格，不重复执行或恢复旧权限。

core
的早期默认实现覆盖个人初始化、空间创建、空间改名和偏好更新。生产服务按命令所属领域分派回执查询，并核对原操作者和当前可见或治理资格。实际覆盖范围见[命令回执查询](../arte-app/docs/platform/platform-workspace-http.md#命令回执查询)。

## 验证记录

core 基线共通过 121 项相关测试，覆盖权限当前读、跨范围取锁、撤权、版本冲突、并发初始化、回执重放、候选扫描与契约边界。测试存储验证领域规则，真实行锁、回滚和跨实例行为由
app 的隔离 MySQL／Redis
用例验证。当前运行基线与复验入口见[公共平台持久化与事务](../arte-app/docs/platform/platform-persistence.md)。

个人租户生产默认政策通过 `PersonalTenantPolicyTemplateStore.findCurrent` 在初始化原事务内读取数据库发布修订；无配置回退。模板仅创建独立政策，来源版本保存在
`TenantPolicy.personalTemplateVersion`，存量政策不随模板发布改写。

## 公共 ACL 第 1 批补充

`DefaultResourceAccessService` 实现 ResourceRegistrationService／ResourceAccessService，作为一个生产 Bean
暴露，复用统一判定和既有命令事务。 通过带 ResourceGrantStore／领域提供者的 DefaultWorkspaceServices
构造装配；旧构造仅保留此前基础服务能力，不注册生产内存存储。 registerCreated 必须加入领域原写事务，首批登记空间归属资源。当前读
SPI 不提供退回普通查询的默认实现。
详细部署、共享来源、拒绝规则、扫描上限和后续批次边界见[公共资源 ACL](../arte-app/docs/platform/platform-resource-acl.md)。
