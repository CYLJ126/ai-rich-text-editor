# ARTE OAuth 与 MCP 授权设计

> 版本 V1.8 · 2026-12-04 更新 · 阶段 0 和 1A 隔离验收已完成，1B 与阶段 2 已实现并进入集中验收。首期协议为 `2026-07-28`，OAuth 试点仍关闭。[1A 验证记录](../../verification/ARTE%20OAuth%20阶段%201A%20验证记录.md) · [1B 开发回归](../../verification/ARTE%20OAuth%20阶段%201B%20开发回归记录.md) · [阶段 2 开发回归](../../verification/ARTE%20OAuth%20阶段%202%20开发回归记录.md)
>
> 首期以文章 MCP 为试点，范围为阶段 0、1A 和 1B。阶段 0 的测试证据与正式试点放行条件分别记录。[阶段 0 验证记录](../../verification/ARTE%20OAuth%20阶段%200%20验证记录.md)
>
> 本文是 [身份、访问控制与安全治理总设计](ARTE%20身份、访问控制与安全治理设计.md)下的 OAuth／MCP 专项，保留原文件路径以兼容现有引用。稳定主体、租户与空间、资源授权、撤权及审计遵循总设计；本文细化客户端委托、协议与试点验收。发现冲突时登记并同步修订两份文档，不选择较宽松的规则。本文不定义站点全部认证和安全治理能力。
> 站点账号与会话的改密、撤销及升级目标见[认证会话整改专项](ARTE%20认证会话与撤销整改设计.md)；站点会话整改不能替代本文 OAuth 浏览器会话和客户端授权的安全事件传播与验收。
>
> 部署原则：按全新环境标准初始化与发布，不考虑旧环境升级、旧部署备份/留档或回退到旧环境；两类 MCP 入口均为新环境中的业务路由。
>
> 实施前置：正式实现本文前，必须先完成 [《ARTE 响应式改造》](../../archive/reactive-refactor/ARTE%20响应式改造记录.md)
> 并取得验收证据；前置是否完成以实际记录为准，本文不声明其已经完成。本文消费交付后的
> WebFlux、单数据源、响应式身份与事务能力；响应式改造不依赖本文，不要求提前实现本文的 OAuth 功能。

## 1. 目标与现有基础

本方案的实现基线是响应式改造完成后的应用：`arte-app` 使用 WebFlux/Reactor Netty、单 R2DBC 数据源、原生响应式安全上下文和
Spring AI 异步 MCP。下表记录需求编制时的历史代码与本阶段复用职责；实施时核查迁移后的实际接口，不重新引入旧 Servlet
Filter、同步 Holder、MyBatis/旧同步 SQL 或双数据源。

首期让用户通过支持 OAuth 的远程 MCP 客户端，使用现有 ARTE
账号访问有权读取的文章。客户端引导用户完成登录和授权，自动交换并携带访问令牌。后续扩展到无需个人账号的服务间调用，以及经授权的工具、工作流和
Skill。

| 当前实现                                                                                                                                              | 首期复用方式                                                                        |
|-------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------|
| `/arte/auth/login` 通过 Spring Security 校验账号，签发 ARTE 登录 JWT，并在 Redis 保存在线状态。现有站点安全链采用无状态会话。                         | OAuth 授权端复用同一套账号校验，单独维护授权浏览器会话、客户端注册和授权记录。      |
| MCP 传输从请求中取得 Spring Security 已认证的身份，文章适配器将其解析为 `TrustedActor`。当前解析器只识别 `JwtUserDto`，平台主体查询基于用户账户绑定。 | 为 OAuth 身份增加独立映射，复用既有稳定主体 ID、账号有效性和文章权限校验。          |
| 现有文章 MCP 提供搜索、正式版本读取、集合查询和编辑预检。                                                                                             | 首期 OAuth 客户端只获得三项只读能力。通过现有入口进行的编辑预检继续按现行权限执行。 |

[现有登录接口](../../../backend/arte-app/src/main/java/com/arte/app/web/controller/rbac/AuthorizationController.java) · [Web 安全链](../../../backend/arte-app/src/main/java/com/arte/app/config/ReactiveWebSecurityConfig.java) · [MCP 传输](../../../backend/arte-app/src/main/java/com/arte/app/config/McpServerConfiguration.java) · [平台身份解析](../../../backend/arte-app/src/main/java/com/arte/app/platform/identity/R2dbcRbacIdentityService.java) · [文章 MCP 工具](../../../backend/arte-article/src/main/java/com/arte/article/transport/ArticleKnowledgeMcpTools.java)

## 2. 首期授权方式与入口

首期采用 **OAuth 授权码 + PKCE（S256）**，试点客户端预注册 `client_id` 和允许的回调地址。第三方客户端的可访问范围由客户端授权、用户当前权限和数据出口政策共同决定。

首期固定 `2026-07-28`，采用 Spring AI `2.1.0`、MCP Java SDK `2.2.0` 的 WebFlux Modern Streamable HTTP 和 `ASYNC`。Inspector 以 `--protocol-era modern` 经隔离 HTTPS 验证了预注册、发现、浏览器回调、PKCE、工具列表和调用。每次 HTTP 请求按规范携带 `MCP-Protocol-Version`、`params._meta`、`Mcp-Method` 以及适用的 `Mcp-Name`。`server/discover` 用于查询服务能力，调用无须初始化握手或 MCP 会话。`2025-11-25` 属于历史探针基线。[新版协议与框架](https://modelcontextprotocol.io/specification/2026-07-28/basic/versioning) · [Spring AI 2.1.0](https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now/) · [隔离验证记录](../../verification/ARTE%20OAuth%20阶段%200%20验证记录.md)

| 入口                              | 调用方与凭据                                       | 首期行为                                                                                                                |
|-----------------------------------|----------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------|
| `/arte/auth/login` 及现有站点 API | ARTE Web 前端和现有 API 调用方使用 ARTE 登录令牌   | 登录、在线状态、续期、退出及现有 API 认证沿用现行链路。                                                                 |
| `/arte/mcp`                       | 现有 MCP 客户端使用 ARTE 登录令牌                  | 继续提供现有四项工具。每次发现和调用都须携带有效站点令牌。                                                              |
| `/arte/mcp/article`               | 试点 MCP 客户端使用面向该资源签发的 OAuth 访问令牌 | 受保护的 Streamable HTTP 入口。首期开放 `article.v1.search`、`article.v1.read_version`、`article.v1.list_collections`。 |

两个 MCP 入口按路径选择认证链。OAuth 资源链精确匹配新入口，优先于站点令牌的兜底认证链。两个入口显式装配各自的工具目录和调用许可，共用文章业务服务。OAuth
入口独立启用和停用，关闭后仍须拒绝对应路径。站点令牌入口沿用现行站点身份和四项工具，迁移到新协议后实行逐请求认证。后续是否收敛入口，以实际调用方迁移和验收结果为依据。

阶段 0 使用全新隔离环境验证新路径与邻近路径的边界，旧实现、已有客户端和现有网络兼容均留在实际部署范围内处理。现有 `/arte/mcp` 仅保留已登记的调用方，范围维持原配置。若实际部署拟新增外部调用方，先验证该范围的文章外发约束。无法证明访问范围或外发约束时，受影响入口保持关闭。认证隔离与数据外发分别留存验收证据。

[响应式 Web 安全链定位](../../../backend/arte-app/src/main/java/com/arte/app/config/ReactiveWebSecurityConfig.java) · [响应式多安全链配置](https://docs.spring.io/spring-security/reference/reactive/configuration/webflux.html)

## 3. 授权服务器与身份接入

### 3.1 授权服务器

- 以独立授权应用（暂名 `arte-auth`）接入 Spring Security Authorization Server，承载授权端点、浏览器登录、用户同意与令牌签发。
  `arte-app` 保持纯 WebFlux，承担 MCP 资源服务器与领域授权，不在其内装配 Servlet 授权服务器。授权页通过明确身份契约复用现有账号校验，使用独立浏览器会话和
  CSRF 防护。阶段 0 确定 Cookie 的 `Secure`、`HttpOnly`、`SameSite`、域和路径、会话固定防护及空闲和绝对期限，验证它们与浏览器回调、代理后的 HTTPS 兼容。站点登录 JWT 不参与授权码交换，首次授权可能需要再次登录。
- Spring Security `7.2.0` 官方授权服务器使用 `HttpSecurity/SecurityFilterChain`，内置持久化提供 旧同步 SQL 实现；
  `ServerHttpSecurity` 没有等价的授权服务器装配入口。授权应用按官方 Servlet
  模型运行，主应用继续响应式。二者可同仓库、同主机和同域名，由代理转发，但保持独立进程、安全链与生命周期，详见第 6 节。
- 由有权的运维或平台管理者登记和停用试点客户端，精确登记允许的回调地址。固定对外
  issuer，发布授权服务器元数据和签名公钥。客户端注册、用户同意和实际授权记录均持久化。授权页展示客户端、目标服务、所申请的能力及用户选定的租户／工作空间。
- 授权码绑定客户端、回调地址、PKCE 挑战值、平台稳定主体、已验证的 `resource`、获准 scope
  及授权引用。换码时复核绑定、授权有效性和账号状态，拒绝改变目标资源或扩大权限。授权码短期有效且只能使用一次。
- 首期访问令牌采用 [RFC 9068](https://www.rfc-editor.org/rfc/rfc9068.html) JWT 配置。按 Spring 签发扩展点固定 `typ=at+jwt`、`iss`、稳定主体 `sub`、文章 MCP 规范 URI `aud`、`iat`、`exp`、`jti`、`client_id`、获准 `scope` 及 ARTE 自有的 grant 引用。资源侧按允许的签名算法、可信密钥和声明规则验证，grant 复核再比对主体、客户端、受众、scope 与有效期。阶段 0 冻结声明命名、算法、密钥标识、时钟偏差及令牌、授权码、浏览器会话和 grant 的期限。验收账号改名保持稳定主体、同名新账号不继承授权，以及正常轮换与密钥失陷停用。
- 试点先采用预注册。若目标客户端必须自动注册，阶段 0 明确注册方式、信任边界及补充验收后再进入 1A。Spring Security
  默认不为公开客户端的授权码流程签发刷新令牌。首期目标是免手动复制令牌，令牌到期、浏览器会话变化及重新授权的交互均由真实客户端验收；无交互续期留到后续独立设计。

[Spring Security Authorization Server](https://docs.spring.io/spring-security/reference/servlet/oauth2/authorization-server/getting-started.html) · [客户端与授权持久化](https://docs.spring.io/spring-security/reference/servlet/oauth2/authorization-server/core-model-components.html) · [Spring 默认 JWT 声明](https://raw.githubusercontent.com/spring-projects/spring-security/7.2.0/oauth2/oauth2-authorization-server/src/main/java/org/springframework/security/oauth2/server/authorization/token/JwtGenerator.java) · [公开客户端刷新令牌行为](https://raw.githubusercontent.com/spring-projects/spring-security/7.2.0/oauth2/oauth2-authorization-server/src/main/java/org/springframework/security/oauth2/server/authorization/token/OAuth2RefreshTokenGenerator.java)

### 3.2 MCP 资源服务器

1. `/arte/mcp/article` 在 HTTP 层认证。缺少或携带无效令牌时返回带 `WWW-Authenticate` 和 `resource_metadata` 的 `401`
   。令牌有效但 OAuth scope 不足时返回 `403`，按 MCP 规范提示所需 scope。领域 ACL 拒绝沿用文章的不返回或不可见语义。代理后的对外
   URL、受保护资源元数据和令牌目标资源使用同一个规范标识。
2. 资源服务器每次请求校验访问令牌签名、签发方、有效期、受众和授权绑定。工具发现与直接调用均受 `mcp:article:read`
   和新入口的工具白名单约束。新入口向 Spring AI 工具传递经过验证的必要身份和授权信息，原始令牌不进入工具上下文、日志或执行队列。
3. `arte-app` 使用 `SecurityWebFilterChain`、`ReactiveJwtDecoder` 和响应式身份/授权查询复核当前账号及授权记录，向文章模块提供
   `TrustedActor` 及必要的受限授权信息。Spring AI 负责异步 MCP 传输和工具适配，`arte-article`
   负责文章、集合和出口规则，复用既有主体、成员关系和资源授权。
4. 两类凭据按入口分别验证与映射。OAuth `sub` 是稳定主体标识，不作为可修改用户名查询；`Authentication.getName()`
   不被假定为所有凭据类型的账号名。扩展身份解析，不将所有 Principal 强转为 `JwtUserDto`，不恢复 `UserContext` 等身份镜像。
5. 两个入口通过响应式安全链精确匹配并明确优先级，分别控制 `tools/list` 与 `tools/call`
   。全局工具扫描不等于目录隔离，隐藏的编辑工具仍须拒绝直接调用。OAuth 未启用时新路径明确拒绝，不落入旧放行规则。
6. MCP 401 返回规范发现响应而非 HTML 登录重定向；403 与领域 ACL 拒绝分别处理。代理转发后的 WebFlux base-path、公开
   URI、资源元数据、令牌目标与 issuer 在实际部署路径验证。

[MCP 授权发现与错误响应](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization) · [Spring Security 响应式 Resource Server](https://docs.spring.io/spring-security/reference/reactive/oauth2/resource-server/jwt.html) · [Spring AI 2.x MCP Server](https://docs.spring.io/spring-ai/reference/api/mcp/mcp-server-boot-starter-docs.html) · [当前 MCP 上下文](../../../backend/arte-app/src/main/java/com/arte/app/config/McpServerConfiguration.java)

### 3.3 授权范围与数据外发

每笔试点授权显式绑定一个租户及已选工作空间。服务端按用户当前可用空间和政策验证选择。工具参数 `scope` 仅表达查询的租户或工作空间，不能扩大 grant。OAuth scope `mcp:article:read` 是令牌中的能力声明，只允许尝试三项只读工具。调用时还要复核目标的实际归属、成员资格、ACL 和出口政策。

| 工具                          | 对外返回条件                                                                                                                                                             |
|-------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `article.v1.search`           | 输入为目标范围、关键词、页大小和可选游标。每条命中都按 `article:read`、`article:egress` 和出口政策过滤，标题、版本引用、摘要和分页均只从获准项生成。首期摘要为获准内容的有界确定性片段。 |
| `article.v1.read_version`     | 限正式版本／获准选区。正文和选区返回前校验 `article:read`、`article:egress` 及出口政策。                                                                                 |
| `article.v1.list_collections` | 输入为目标范围、页大小和可选游标。校验空间、集合读取权及允许向该客户端披露集合元数据的政策。按允许字段返回，成员正文与文章摘要须走文章工具。分页元数据不得暴露未获准披露的集合或成员。 |

站点版本读取沿用 `Purpose.REPLAY`。OAuth 读取使用明确的外发用途，搜索复核 `article:read` 和 `article:egress`，集合元数据要求集合读取权以及租户和空间的 `egressTypes` 都允许 `collection`。OAuth 与站点入口分别装配工具目录，原集合工具沿用页号契约。

| OAuth 工具 | 输入契约 | 输出字段 |
| --- | --- | --- |
| `article.v1.search` | `scope`、`keyword`、`limit`（1～20）、可选 `cursor`。 | `items` 中每条有 `title`、正式 `reference`、有界确定性 `excerpt`，以及可选 `nextCursor`。 |
| `article.v1.read_version` | `scope`、`reference`。引用包含 `resourceId`、数字字符串 `version`、SHA-256 `contentDigest`，可选 `rangeRef` 为 `节点ID:起始:结束` 的 UTF-16 半开区间。 | `title`、`reference`、`text`（最多 8,192 个 Unicode 码点）和 `truncated`。 |
| `article.v1.list_collections` | `scope`、`limit`（1～20）、可选 `cursor`。 | `items` 中只返回 `id`、`name`，以及可选 `nextCursor`。 |

`scope` 必须与 grant 的租户和工作空间一致。游标绑定工具、grant、工作空间、查询和页大小，两个节点共享现有文章游标密钥。搜索每次最多扫描 400 个候选，集合最多 800 个候选。只在扫描窗口内已经找到下一条可披露结果时返回续页游标，输出省略总数和扫描状态。交付前重查 grant、当前账号及成员事实，并重查本页和用于判断续页的资源授权。跨范围、无权读取及外发受限的单项读取均返回不可见的工具错误。

[文章读取与外发权限](../article/ARTE%20文章.md) · [文章 MCP 查询](../../../backend/arte-article/src/main/java/com/arte/article/application/ArticleKnowledgeService.java) · [文章用途权限校验](../../../backend/arte-article/src/main/java/com/arte/article/application/ArticleAiContextAdapter.java)

### 3.4 授权生命周期

每笔授权使用稳定 ID，记录主体、客户端、目标资源、获准
scope、租户和工作空间范围、相关成员资格代次、有效期及状态。资源服务器每次请求复核权威授权状态和当前账号资格。授权存储不可用时停止提供受保护数据。同一次请求可复用已取得的授权事实，跨请求的允许结果必须满足下一次请求即生效的撤销要求。

| 事件                         | 生效范围                                                                                                       |
|------------------------------|----------------------------------------------------------------------------------------------------------------|
| 站点退出                     | 按现行规则结束站点在线会话。OAuth 浏览器会话及客户端授权分别管理。                                             |
| 断开 MCP 客户端              | 用户撤销选定的客户端授权记录；该记录下已签发的令牌从下一次请求起失效。其他客户端或独立授权仍可按各自权限访问。 |
| 停用 OAuth 客户端            | 拒绝该客户端的新授权、换码及资源调用。                                                                         |
| 成功自行改密、管理员重置密码、停用、删除 | 账号安全事件提交后，旧 OAuth 浏览器会话不得继续授权，旧授权码不得换码，旧 grant 及其令牌不得继续调用。账号仍有效或恢复后，用户重新认证并重新授权。 |
| 移除租户或工作空间成员资格   | 对受影响的范围立即拒绝调用；重新加入需要为该范围重新授权。其他仍有效的授权范围继续按当前权限执行。             |

账号事件按[会话专项](ARTE%20认证会话与撤销整改设计.md#32-账号安全事件与写入入口)维护。两个应用对照同一稳定账号身份、当前状态与安全代次。OAuth 浏览器会话、授权码和 grant 均保存建立时对应的代次，账号更改在同源事务推进代次，OAuth 在授权页面继续、同意、换码和资源请求时使用新鲜权威读复核。停用和恢复、成员移除与重入、客户端停用与重新启用均不得恢复此前已经失效的授权。客户端生命周期用单一权威状态和停用代次判定。

撤权在两个实例及所有支持的协议路径生效。已经排队的响应须在交给下游传输前复核 grant、成员和资源资格。若存在活跃输出流，后续数据批次同样复核，批准批次与实际交付之间不得复用已过期许可。最终复核先于撤权提交的在途批次，按[总设计](ARTE%20身份、访问控制与安全治理设计.md#11-撤权一致性与故障)限定大小和交付窗口，并测量最后交付时延。

Reactor Context 和配置快照只能用于当前请求。每请求复核权威 grant、账号、客户端和成员资格代次，后续输出批次重新检查。Redis
Pub/Sub 只加速通知，不是唯一撤销机制，正向缓存不得延迟下一次请求失效。账号恢复或成员重入不自动恢复失效授权。后台恢复使用可信主体、授权引用和期限，原始
Token 不作为恢复凭据。

### 3.5 性能与运行边界

- 20 条结果的分页上限只限制返回量。OAuth
  入口同时限制候选扫描量、请求并发、执行时间和响应体积。集合查询使用有界游标分页，省去每页同步计算精确总数；文章搜索按有界批次筛选权限并读取所需版本。批次处理沿用文章
  ACL 和外发校验，游标继续请求时复核当前权限。
- 同一请求内复用同一检查边界的授权事实，最终交付按第 3.4 节复核。阶段 0 记录获准客户端数、同时授权与工具调用数、调用峰值、数据规模及不可见比例。1B 前冻结扫描数、响应字节、请求期限、并发和每客户端限流预算。按「请求率 × 资格复核数」「搜索率 × 单次最多扫描数」估算权威读取和候选检查负载，并将两个应用的数据库池、队列与保留余量一起计入预算。候选达到扫描上限但无法安全确定下一页时按冻结契约返回有界结果，禁止通过精确总数或被拒计数泄露数据。
- 试点压测记录授权端、JWT／grant、ACL、搜索和序列化各段 p95/p99、吞吐、查询数、连接等待和拒绝率。覆盖大空间、高不可见比例、并发授权和工具调用、客户端超限、单节点摘除及 MySQL/搜索依赖故障后的恢复。授权权威不可用时返回服务不可用并停止签发或交付。搜索故障按依赖矩阵降级，已授权的固定版本读取和站点入口是否可用由实际依赖及容量验收确定。依据实测判断是否需要优化。
- 首期即独立部署授权应用，单独配置授权端点限流、浏览器会话与实例间会话策略、共享签名密钥和轮换。`arte-app` 保持响应式资源链与单数据源，不增加
  Servlet/JDBC 授权端。审计记录主体、客户端、授权引用、范围、动作、结果与追踪 ID，区分认证失败、scope 不足、资源无权和依赖故障。授权打开、换码、撤销、工具发现及调用采用低基数结果标签，并验证代理与两个应用的追踪关联、实际告警送达和运维查询权限。令牌、授权码、Cookie、客户端秘密及正文禁止进入应用日志、代理日志和指标。
- 两应用的账号校验、稳定主体、授权状态与撤销契约在阶段 0 冻结，不假设跨进程共享 Bean、Session、ThreadLocal
  或本地事务。资源侧查询、分页、外发与限流采用响应式组合，有界调度仅用于必要计算/SDK 边界。

[现有集合分页](../../../backend/arte-article/src/main/java/com/arte/article/application/ArticleCollectionService.java) · [文章搜索结果校验](../../../backend/arte-article/src/main/java/com/arte/article/application/ArticleKnowledgeService.java) · [平台安全与运行要求](../../architecture/ARTE%20顶层需求及设计.md)

## 4. 实施阶段与验收

阶段 0 已验证真实 Inspector CLI 的发现、预注册、PKCE、浏览器回调及隔离 Nginx HTTPS 传输。1A 使用独立 `arte-auth` 和真实 MySQL 验证第 6.8 节的签发、持久化及生命周期契约。1B 按第 3.3 节实现三个工具，并通过真实双资源节点的开发回归。阶段 2 延续 1B 契约，正式端到端验收及试点放行仍待执行。[阶段 0 验证记录](../../verification/ARTE%20OAuth%20阶段%200%20验证记录.md) · [1A 验证记录](../../verification/ARTE%20OAuth%20阶段%201A%20验证记录.md) · [1B 开发回归](../../verification/ARTE%20OAuth%20阶段%201B%20开发回归记录.md)

实施顺序为 **1B 文章资源端 → 阶段 2 服务主体与多资源 → 集中端到端验收**。阶段 2 复用 1B 的 JWT 处理、资源受众及隔离入口，服务主体与互动用户分别查询各自权威授权。授权端仍独立承载 Servlet，主应用保持 WebFlux 和单 R2DBC 数据源。

| 阶段                               | 优先级与依赖                                                    | 实施内容与调用方                                                                                                                                       | 完成标准                                                                                                                      |
|------------------------------------|-----------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------|
| **0 · 锁定前置交付、客户端与拓扑** | P0，协议探针可提前执行，正式实施依赖前置交付 | 用实际 SDK 与客户端探明版本、发现、注册、代理路径、回调及 PKCE。记录自建理由、两应用和旧入口所有者，冻结权威记录模型、跨应用安全事件、令牌契约和试点预算。 | 前置交付有版本及验收证据，真实客户端探针成功，签发、失效和失败契约均已评审。 |
| **1A · 接入授权服务器** | P0，依赖 0。账号安全代次和写入口契约已冻结；签发及生命周期验收使用已实施的账号安全事件。 | 创建独立授权应用，装配官方 Servlet 授权服务器、会话、签发与持久化，通过冻结的身份契约使用既有 ARTE 账号授权。 | 完成 4.1 签发及生命周期用例，可用测试资源独立验证；arte-app 没有 Servlet/JDBC 授权依赖回流。 |
| **1B · 接通文章 MCP** | P0，依赖 1A | 试点客户端切换到 `/arte/mcp/article`，接入当前授权复核、工具目录隔离和文章外发校验。回归站点、Web 前端和站点 MCP 入口。 | 完成资源端实现及开发回归后接续阶段 2。通过 4.1 全部首期验收并签核后开放文章试点。 |
| **2 · 无人值守与更多 MCP 服务** | P1，正式编码依赖 1B 资源端实现及开发回归，范围与接口梳理可先行 | 为定时任务和服务间调用引入 Client Credentials，接入 `SERVICE` 主体治理及更多 MCP 资源。 | 编码完成后集中执行 4.2 的服务主体与多资源验收，并复跑 4.1 的适用用例。 |
| **3 · 接入工具、工作流和 Skill**   | P1，依赖各能力的发布和执行链路。用户调用依赖 1B，无人值守依赖 2 | 新 MCP 服务和 Agent 宿主复用同一身份边界，并接入 AI 执行治理。                                                                                         | 通过 4.2 中执行授权验收，再开放相应能力。                                                                                     |

### 4.1 首期上线门槛

1A 已通过适用的隔离签发和生命周期验收。1B 开工前冻结工具 Schema、字段政策与游标契约。1B 和阶段 2 编码完成后，按下表集中验证完整链路并记录目标制品、环境、客户端、协议、预算、证据与签核。真实客户端完成发现、登录、授权、发现工具及首次调用属于 P0。下表 P0 均阻断首期开放，容量和公网安全继续暂缓，恢复后按实际开放范围验收。

| 优先级与评审项                | 验收条件                                                                                                                                                                                                                                                                                                              |
|-------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **P0 · 响应式前置与部署边界** | 已核查前置提交、版本、接口和验收证据。arte-app 保持 WebFlux、单 R2DBC 数据源、原生上下文与异步 MCP；授权应用独立承载 Servlet 授权端，身份/数据契约明确，无旧 Holder 或双数据源回流。                                                                                                                                  |
| **P0 · 协议与发现**           | 固定客户端、Spring AI／SDK 和 MCP 修订。真实客户端从无凭据请求收到规范的发现信息，读取资源和授权服务器元数据，经浏览器授权完成工具发现和调用。在代理与 WebFlux base-path 下验证主应用 MCP 公开 URL、资源元数据的 `resource` 和令牌 `aud` 一致，授权服务器元数据和令牌 `iss` 均匹配配置的 issuer。                     |
| **P0 · 数据外发** | 按实际可达性逐入口验证外发边界。测试站内可读但禁止外发、同空间但 ACL 拒绝、客户端未获授权的空间，以及集合可读但元数据不可外发。核对标题、摘要、集合字段、计数、游标及页尾提示，覆盖排队后撤权再交付。 |
| **P0 · 签发与令牌校验**       | 检查实际令牌的稳定主体、资源受众、客户端和授权引用。同名账号重建不会继承原授权。错误回调、错误 PKCE、重复授权码、换码时更换资源、过期令牌、错误签发方和错误受众均被拒绝。                                                                                                                                             |
| **P0 · 双入口隔离和停用**     | 验证代理后的实际路由与安全链。两类令牌不可串用。OAuth 入口只列出三项工具，直接调用编辑预检被拒绝。验证 `401` 发现、scope 不足的 `403` 与领域 ACL 拒绝语义。同一令牌在资源节点间交替调用时逐请求复核授权。关闭试点后新路径不可用，站点入口四项工具及站点登录、续期和受保护 API 继续可用。 |
| **P0 · 授权生命周期** | 双实例覆盖站点退出、单 grant 撤销、客户端停用及恢复、自行改密、重置密码、停用与恢复、删除、成员移除与重入、文章 ACL 撤销。分别验证浏览器会话继续、旧码兑换、后续请求和适用的活跃批次，并核对独立授权继续有效的条件。验证权威故障、提交回执丢失、重启及恢复后旧授权仍被拒绝。 |
| **P1 · 客户端体验**           | 用实际客户端验证首次连接、拒绝授权、短期令牌到期、浏览器会话有效／失效、断开再连接。每条支持的路径均无需复制 ARTE 登录令牌。记录需要用户重新登录或同意的条件。                                                                                                                                                        |
| **P0 · 性能** | 正常、限流、单节点摘除和依赖故障恢复均通过第 3.5 节冻结的试点预算，记录分段 p95/p99、查询数、连接等待、错误率、最低可服务吞吐和最后交付时延。 |
| **P0 · 运行保障** | 验证客户端治理、限流、授权端 CSRF 与浏览器会话、代理规范 URL、正常密钥轮换与失陷停用、敏感字段脱敏、目标制品依赖扫描、跨应用审计追踪和值班告警送达。授权故障不得扩大其他入口的可达范围，站点按其独立契约回归。 |

### 4.2 后续阶段与验收边界

| 后续交付                         | 进入条件与验收                                                                                                                                                                                                     |
|----------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Client Credentials 与服务主体    | 阶段 2 交付 `SERVICE` 主体登记、查询、停用和租户／空间授权。目标客户端无需个人账号即可自动取令牌；只访问明确授权的服务与资源；主体停用后，拒绝新签发和后续调用。使用 MCP Client Credentials 扩展时验证客户端支持。 |
| 多 MCP 服务与扩容                | 阶段 2 为独立服务登记资源标识与 scope，验证令牌受众不可跨服务复用。在扩到更多客户端、服务前，按新规模重测性能与故障隔离；在首期已独立部署的授权应用上评估扩缩容与更广身份接入。                                    |
| 更广的客户端注册及无交互续期     | 首期按阶段 0 确认的试点注册方式交付。面向更多客户端的自动注册和无交互续期单独设计，分别验收客户端信任、令牌轮换、撤销及兼容性。                                                                                    |
| 工具、工作流、Skill 与第三方连接 | 阶段 3 逐项开放。验证跨客户端和跨范围隔离、排队或审批期间撤权、同一工作流步骤恢复、工具及 Skill 版本固定，以及第三方凭据只能访问各自的目标。完整工作流运行时和新增的发送、写入、导出动作分别验收。                 |

[MCP Client Credentials 扩展](https://modelcontextprotocol.io/extensions/auth/oauth-client-credentials)

#### 阶段 2 首个无人值守用例

`arte-catalog-check` 是独立的一次性目录巡检命令，由目标环境周期触发。任务使用单独登记的 `SERVICE` 主体，以 `client_secret_basic` 和 Client Credentials 获取 5 分钟令牌。令牌 audience 是 `/arte/mcp/article-catalog` 的规范 HTTPS URI，scope 为 `mcp:article-catalog:read`，绑定一个明确授权的工作空间。该入口使用独立发现路径、认证链和工具目录，唯一工具 `article_catalog.v1.list` 接收 `scope`、`limit`（1～20）及可选 `cursor`，返回 `items` 中的 `articleId`、`title` 及可选 `nextCursor`。标题取有效的单篇公开发布快照。目录核对公开发布政策、当前文章状态、撤回事实和租户与空间的文章外发政策。游标绑定服务主体、客户端和主体代次、空间及页大小。任务只输出状态和耗时。

授权端与资源端使用同一权威 MySQL 的目录主体记录与客户端状态。授权端签发前在事务内复核两者代次和空间状态。资源端逐请求复核签名、scope、受众及签发时的权威代次，并在交付前重查目录可见性。停用主体或客户端会推进相应代次，恢复后仅新令牌可用。集中验收覆盖停用和恢复、跨工作空间拒绝、目录与互动文章令牌的双向隔离以及既有站点入口回归。[配置与运维命令](../../../backend/arte-auth/README.md#目录-service-主体与巡检任务)

## 5. 后续能力如何复用

- **工具**。MCP 适配器使用已验证的身份和受限授权构建执行上下文。执行记录包含发起主体、实际执行主体、客户端、租户／空间、授权引用和期限。固定工具版本及绑定，通过
  `ToolAdmissionService` 检查动作、风险、预算与领域权限。入队、审批完成和派发时分别复核当前所需权限，审批决定不能延长授权期限或增加授权范围。
- **工作流**。固定工作流发布版本。用户发起的流程按用户授权执行，定时或自动触发的流程按已登记服务主体的权限执行。步骤继承并收缩权限，恢复时复用原
  TOOL Invocation 和已保存的执行身份；同一步骤已经提交时复用原调用及其状态。队列持久化执行身份及授权引用。现有工作流代码提供工具消费和恢复契约，完整的编排运行时属于后续建设。
- **Skill**。固定已发布版本及其声明的工具范围。某个 Skill 可以选择阅读文章的工具，发送、修改、导出等动作仍由执行层按各自权限和适用审批判断。
- **外部服务**。入站授权用于访问对应的 ARTE 服务。ARTE Agent 调用第三方 MCP 时，按目标和本次执行主体解析单独配置或兑换的凭据，沿用平台的凭据管理与网络出口规则。

[AI TOOL 需求及设计](../ai/ARTE%20AI%20工具.md) · [工具准入](../../../backend/arte-ai/src/main/java/com/arte/ai/application/tool/admission/ToolAdmissionService.java) · [执行上下文](../../../backend/arte-ai/src/main/java/com/arte/ai/common/execution/ExecutionContext.java) · [工作流消费 TOOL 契约](../../../backend/arte-ai/docs/implementation/tools/tool-workflow.md) · [OpenAI MCP](https://developers.openai.com/api/docs/guides/tools-connectors-mcp) · [AWS AgentCore 委托授权](https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/on-behalf-of-token-exchange.html)

## 6. 基于响应式交付的实施基线

### 6.1 前置能力和本阶段责任

本方案单向依赖 [《ARTE 响应式改造》](../../archive/reactive-refactor/ARTE%20响应式改造记录.md) 的验收交付：

| 前置交付                                     | 本方案新增责任                                                     |
|----------------------------------------------|--------------------------------------------------------------------|
| Boot 4.2.0、Security 7.2.0、JUnit 6 配套基线 | 按应用分别装配安全栈，新增 OAuth 协议与生命周期测试                |
| WebFlux/Reactor Netty、单 R2DBC 数据源       | 主应用以响应式方式补充 grant、账号与客户端复核，不恢复 chlorophyll |
| 原生响应式身份与稳定 TrustedActor            | 增加 OAuth 凭据映射及受限授权信息，不把 sub 当用户名               |
| Spring AI 2.1.0、ASYNC、Modern Streamable HTTP      | 新三工具入口与旧四工具入口隔离，重新冻结 SDK/协议矩阵              |
| 账号、成员关系、资源 ACL 和出口政策          | 与客户端授权、resource、scope 和期限取交集，增加明确外发用途校验   |
| 执行上下文、预算、Outbox、恢复与取消         | 保存授权引用和执行主体，在排队、审批、派发、恢复及后续输出复核     |

以上版本是前置方案当前冻结值，正式实施以真实交付为准。若版本变化先验证兼容，不将待实施设计当作已完成事实。

### 6.2 授权应用与主应用的依赖分配

| 应用                         | Maven 与运行模型                                                                                                                                                                       | 限制                                                                                                    |
|------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------|
| arte-app                     | 新增 `org.springframework.boot:spring-boot-starter-security-oauth2-resource-server`，版本由 Boot BOM 管理；使用 ReactiveJwtDecoder、响应式身份转换/认证管理器和 SecurityWebFilterChain | 不加入 Authorization Server Starter、Servlet 容器或 旧同步 SQL 授权存储，不把现有站点链改成只接受 OAuth |
| 独立授权应用，暂名 arte-auth | 使用 `org.springframework.boot:spring-boot-starter-security-oauth2-authorization-server`，版本由同一 Boot BOM 管理，按官方 Servlet 模型装配客户端、授权、用户同意、签名与会话          | 官方 旧同步 SQL 持久化的驱动和池只在该应用中装配，不通过依赖 arte-app 可执行模块来复用 Bean             |
| 共享契约/身份适配            | 复用不绑定 Web 栈的稳定主体、账号校验和授权引用契约，必要时通过受保护内部服务接入                                                                                                      | 不共享静态身份、原始登录 Token、浏览器 Session 或请求线程上下文，不向主应用传递 Servlet 依赖            |

两个应用可同仓库、同主机、同对外域名，代理按职责转发；各自独立启动、停止、保护管理端点与治理资源。主应用单数据源约束保持。授权应用如使用同一物理
app 库，使用自己的单库连接配置，不新增 chlorophyll；跨进程操作不是同一个本地事务。

首期按下表评审独立授权应用与同一权威 MySQL 的最小装配。若部署无法提供受控同库读，阶段 0 须验证替代的非阻塞查询契约、故障容量及撤权时效，再批准更改。应用数据库账号、框架表与业务记录的读写权限需要分别登记。消息同步仅用于辅助通知，提交后的下一次请求读取权威事实。

| 权威事实 | 写入方与事务 | 资源端读契约 |
| --- | --- | --- |
| 账号、稳定主体、状态及安全代次 | 平台身份负责账号安全事件及同源审计。 | 两应用按稳定身份从权威库读取当前状态和代次。授权端对账号验证后的签发资格做条件复核。 |
| 成员资格、资源和外发政策 | 公共平台与文章领域负责各自事实及代次。 | 资源端通过现有领域接口复核。授权端校验可选范围，资源端以实际目标复核当前资格。 |
| 框架客户端注册、同意、授权码及 OAuth 事务 | 授权端持有框架写权限。再授权、客户端治理及重启恢复使用同一持久化来源。 | 资源端通过受控业务契约取所需事实，不查询框架内部表。 |
| 业务 grant 与客户端有效状态 | 授权端持有写权，维护单一有效状态及客户端停用代次。grant 固定 ID、主体与账号代次、客户端与停用代次、目标资源和 scope、范围与成员代次、期限及状态。 | 通过受控只读业务查询按授权引用读取，匹配已验证令牌并复核当前权威事实。阶段 0 冻结字段、索引、缺失与故障语义及跨应用兼容。 |

用户同意生成与授权码关联的待兑换 grant。授权端须证明写入框架授权记录与关联 grant 能同事务提交，或提供在部分失败时始终拒绝兑换与交付的状态机。换码需验证授权码仅能消费一次，并把框架消费记录、grant 生效和签发证据置于同一可验证的提交边界。HTTP 返回凭据须在提交成功之后。任一事实缺失、写失败或状态不匹配时拒绝签发或交付；提交后响应丢失沿规范处理，已用授权码不会再次签发，客户端重新发起授权。通过并发换码和持久化失败用例核对权威记录。

阶段 0 记录选择独立授权应用的原因、可复用的现有身份服务能力与限制，以及谁负责浏览器会话、客户端登记、密钥、备份和事件响应。现行站点认证和领域 ACL 继续复用。资源端的在线权威复核可参考 [RFC 7662](https://www.rfc-editor.org/rfc/rfc7662.html) 的 active-state 语义，首期按本节契约实现，不因此新增通用 introspection 服务。

不手写不完整的响应式授权服务器，也不在事件循环中调用 旧同步 SQL 或整体线程池包装来伪装同进程兼容。主应用纯响应式与授权应用官方
Servlet 模型按应用边界分别验收。

### 6.3 身份、工具与执行上下文

1. OAuth 入口处理框架已验证的 Authentication，按明确凭据类型映射稳定主体。扩展前置交付中的
   ExecutionContextFactory、RbacIdentityProvider、ArticleIdentityConfiguration 对应接口，不假定 `getName()` 总是用户名。
2. 受限授权明确主体、客户端、grant 引用、resource、scope、租户/工作空间范围和期限。`McpModernRequestContext` 由工具适配层消费，领域使用与业务职责对应的受信参数或 DTO。
3. 原始 Authorization、访问令牌和 Cookie 不进入 MCP 工具上下文、日志、指标、Outbox、执行队列或持久化执行记录。
4. scope/客户端授权只决定允许尝试的能力，资源 ACL、成员资格及出口政策继续决定当前能否读取和外发，不以 SCOPE_ authority
   取代领域授权。
5. 执行记录区分发起主体、实际执行主体、客户端和受限授权，审批不延长授权期限或增加范围；后台恢复使用引用重新核验，不复用已经结束的
   HTTP SecurityContext。

### 6.4 双入口、会话与撤权

- 两个 MCP 入口都使用异步实现；新入口只读白名单同时约束工具发现与直接调用。采用框架支持的独立 Server/Transport
  或经验证的入口级过滤调度，全局注解扫描不自动完成隔离。
- 认证链按实际路由精确匹配，新入口优先于旧通配规则和兜底链；两类 Token 不互相接受，关闭新入口时保持拒绝且不扩大旧入口可达范围。
- Resource Server 默认 JWT 校验不自动提供 MCP 授权发现、resource/audience/grant 绑定、即时撤销和工具白名单，本阶段负责实现并验收。
- 两个入口均使用无 MCP 会话的 `2026-07-28`。Reactor Context、连接和配置快照只用于当前请求，下一次请求重新复核。
- 授权浏览器会话、CSRF 和签名密钥治理位于独立授权应用，账号复用不意味着浏览器 Session 或站点 Token 复用。
- 每请求检查账号、客户端、grant、成员资格代次与当前资源权限；依赖故障不返回受保护数据，缓存/快照不延迟撤销。账号恢复或成员重入不自动复活旧授权。
- 活跃流后续批次重新核验，Flux 返回值不自动等于 MCP 协议级逐 token 输出，通知/进度按实际 SDK 能力测试。
- 同库事务中的权威资格/写门控不改用跨请求缓存结论；Redis 只加速通知，不作为唯一撤销来源。

### 6.5 衔接与新增验收

以下均是本方案的验收，不向前置响应式改造反向追加完成条件：

| 编号 | 验收要求                                                                                                            |
|------|---------------------------------------------------------------------------------------------------------------------|
| A1   | 已核查前置提交、版本、配置、身份/事务/MCP 契约和验收证据，协议探针不代替前置交付                                    |
| A2   | 两应用实际进程、安全链和依赖树符合各自模型，主应用无 Servlet/旧同步 SQL/双数据源回流                                |
| A3   | 凭据分别映射稳定主体；账号改名、同名重建、未知类型、身份缺失和错误 issuer/audience 不误授权                         |
| A4   | 原站点与四工具回归通过，新三工具的发现和直接调用白名单均生效，关闭新入口不影响旧契约                                |
| A5   | grant 撤销、客户端停用、账号失效、成员撤销/重入、跨实例/连接复用及后续输出遵守第 3.4 节                             |
| A6   | 审计可追踪主体/grant 等必要引用，原始 Token 不进入工具/日志/队列；缓存不延迟撤权，依赖故障不放行                    |
| A7   | 身份/授权共享契约、写入所有权、会话、代理 URL、密钥轮换、新环境故障停用与修复重部署已验证，不假设跨进程共享本地事务 |
| A8   | 在实际 Spring AI/SDK/客户端及协议修订上通过第 4.1 节首期门槛，记录失败/待执行项，不以响应式回归代替 OAuth 验收      |

### 6.6 全新环境部署与故障处置

- 在前置响应式交付基础上，按新环境目标配置创建独立授权应用及资源端配置，不依赖旧部署、旧签名密钥、旧授权记录、旧会话或历史客户端数据。
- 提供客户端登记、用户同意、OAuth 授权及业务 grant/撤销记录的完整初始化脚本与配置说明，试点账号、客户端和回调在新环境受控创建。
- 新签名密钥、issuer、公钥发布、浏览器会话、回调与代理按新环境配置，验证实际签发与发现；正常运行仍需持久化有效授权和密钥并支持轮换。
- 按目标版本启动两个应用，通过本方案上线门槛后开放试点，不执行旧环境升级、历史授权导入、新旧部署混部或旧部署备份/留档。
- 发布或验收失败时停止开放受影响入口，修复后重新部署与验收；运行故障可停用 OAuth 入口并保持拒绝，修复后再启用，不恢复旧部署。
- 两个 MCP 入口均为新环境能力。停用 OAuth 时站点令牌入口及站点 API 仍按契约运行，这属于功能隔离验收，不要求运行或保留老环境。
- 保留当前目标版本的功能验收结果，不增加旧制品、旧配置、旧数据库或旧集群留存要求。
- 对已经启用的本环境制定授权及密钥的备份和恢复方案。恢复到早于安全事件的快照时保持 OAuth 入口关闭，先对账账号、客户端、成员和撤销事实，再废止无法验证的浏览器会话、旧授权码和 grant。无法证明撤销状态时清空既有授权资格并重新认证及同意，必要时从资源端撤除旧签名信任。验证客户端仍持旧令牌、另一实例已重启及密钥轮换后的拒绝行为，再由值班负责人批准开放。

### 6.7 官方依据

- [Spring Authorization Server](https://docs.spring.io/spring-security/reference/servlet/oauth2/authorization-server/getting-started.html)
  与 [授权持久化组件](https://docs.spring.io/spring-security/reference/servlet/oauth2/authorization-server/core-model-components.html)。
- [ServerHttpSecurity](https://docs.spring.io/spring-security/reference/api/java/org/springframework/security/config/web/server/ServerHttpSecurity.html)、[响应式多安全链](https://docs.spring.io/spring-security/reference/reactive/configuration/webflux.html)
  与 [响应式 JWT Resource Server](https://docs.spring.io/spring-security/reference/reactive/oauth2/resource-server/jwt.html)。
- [Boot 配套依赖](https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html)
  与 [Spring AI MCP 注解/异步过滤](https://docs.spring.io/spring-ai/reference/api/mcp/mcp-annotations-server.html)。

### 6.8 阶段 0 已定接口和数据契约

试点使用 Inspector CLI、`2026-07-28`、预注册公开客户端和 PKCE S256。登记精确的回环回调 URI。授权方和资源方使用同一 HTTPS 域名、独立进程和精确路由。`issuer` 固定为对外 origin，`resource` 固定为该 origin 下的 `/arte/mcp/article`。发现文档、授权和换码的 `resource`、JWT 受众均使用该 URI，由部署配置给定。临时探针地址只用于本轮复验。首期采用 ARTE 自建授权端，继续使用现有账号来源。[MCP 授权规范](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization) · [RFC 8707](https://www.rfc-editor.org/rfc/rfc8707.html)

| 权威数据 | 写入或读取契约 |
| --- | --- |
| 账号及稳定主体 | 账号和安全代次仍由 `arte-app` 写入。授权端用独立最小权限账号读取 `arte_rbac_user` 与 `arte_platform_principal_identity` 现有绑定。核对 `provider=arte-rbac`、账号 ID、原始创建时间、有效状态及绑定是否退休。仅授权端的登录校验读取密码哈希。缺少有效绑定的测试账号先通过现有平台流程初始化，再发起授权。 |
| 成员资格及资源 | 首期每笔授权固定一个租户和一个工作空间，保存租户及空间成员资格代次。授权端展示并校验可选范围，资源端按实际请求复核当前成员、ACL 和外发规则。 |
| 客户端状态 | 授权端登记 `client_id`、精确回调地址、状态和停用代次。停用时推进代次，重新启用后旧 grant 保持失效。资源端只读客户端当前状态和代次。 |
| 业务 grant | 按稳定 `grant_id` 主键查找，保存框架授权记录 ID（唯一）、稳定主体、账号代次、客户端及停用代次、`resource`、`scope`、租户与空间及成员代次、有效期与状态。状态为待兑换 `PENDING`、生效 `ACTIVE`、已撤销 `REVOKED`，到期按权威时间判断。资源端只读 grant 和客户端状态，账号相关表权限沿用平台职责。 |
| 查询和错误 | 框架记录只由授权端读取与写入。资源端以 `grant_id` 读取业务事实，比对已验证的令牌和当前身份。无令牌、无效令牌或失效 grant 返回 `401`，有效令牌 scope 不足返回 `403`，领域拒绝维持不可见语义，权威事实不可读返回 `503` 并停止交付。 |

签发契约使用 RS256、`typ=at+jwt` 和唯一 `kid`。Claims 包含 `iss`、稳定 `sub`、仅对应该文章入口的 `aud`、`iat`、`exp`、`jti`、`client_id`、`scope` 及业务引用 `arte_grant_id`。仅信任配置的发行者和签名算法。试点值为授权码 60 秒、访问令牌 5 分钟、grant 最长 8 小时、JWT 时钟偏差容忍 30 秒。令牌期限不得超出 grant。公开客户端使用重新授权续期。浏览器会话采用独立、仅当前主机的 Cookie，路径 `/oauth2`，启用 `Secure`、`HttpOnly`、`SameSite=Lax`、CSRF 防护和登录后会话 ID 更新。空闲上限 15 分钟、绝对上限 8 小时。最终配置随试点制品验收。[RFC 9068](https://www.rfc-editor.org/rfc/rfc9068.html)

停用、改密、成员撤销及重入沿用第 3.4 节。站点退出只结束站点会话，OAuth 授权撤销由独立入口管理。新版探针已验证请求可在两个实例间交替执行。1B 须以真实 grant 验证任一资源节点上的逐请求复核和撤权。后续交付批次仍检查当前主体、客户端、grant 和资源权限。

Spring Security 7.2.0 的授权码 provider 先查授权码，生成令牌并将授权码标为已用，再保存授权记录。Token Endpoint 在认证返回后才写成功响应。1A 在同一 MySQL 事务中锁定待兑换 grant 后复核账号、客户端、范围和期限，串行化同码兑换，将框架授权记录和 grant 生效一起提交。签发成功响应须等事务成功返回。框架在某些重复兑换路径会先作废先前令牌再返回错误，1A 必须验证这类有意作废与业务 grant 撤销能一起提交，且其他失败会整体回滚。验收覆盖并发同码、持久化失败、撤销交错和提交后响应丢失。阶段 0 的进程内模拟签发只验证外部协议行为。[换码 provider 源码](https://raw.githubusercontent.com/spring-projects/spring-security/7.2.0/oauth2/oauth2-authorization-server/src/main/java/org/springframework/security/oauth2/server/authorization/authentication/OAuth2AuthorizationCodeAuthenticationProvider.java) · [令牌端点源码](https://raw.githubusercontent.com/spring-projects/spring-security/7.2.0/oauth2/oauth2-authorization-server/src/main/java/org/springframework/security/oauth2/server/authorization/web/OAuth2TokenEndpointFilter.java)

试点规划按一个预注册客户端和合成工作空间起步。本轮只观测单次调用与两次并发同码兑换。127.0.0.1 探针只登记临时回调，正式入口的域名、客户端登记、签名密钥与值班归属随目标环境登记。授权端负责浏览器会话、客户端、grant、签名密钥及备份，平台与文章领域各自负责身份事件、资源权限和数据外发。容量预算、故障容量与公网验收按原计划暂缓。
