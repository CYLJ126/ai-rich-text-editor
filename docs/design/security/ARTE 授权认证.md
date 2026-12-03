# ARTE OAuth 与 MCP 授权设计

> 版本 V1.3 · 2026-11-18 · 依赖响应式改造，按全新环境部署独立授权应用与响应式资源服务，待实施和验收。
>
> 首期以文章 MCP 为试点，范围为阶段 0、1A 和 1B。本文中的 OAuth 入口、权限范围和验收条件均为目标设计，验收结果待记录。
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

编制时仓库使用 Spring AI `2.0.0`；正式实施以前置响应式交付的 Spring AI `2.0.2`、实际 MCP Java SDK、WebFlux Streamable HTTP
和 `ASYNC` 为基线。阶段 0 记录目标客户端、SDK 与最终验收的协议修订，不直接沿用历史代码的协议假设。MCP `2025-11-25`
可作为试点候选；若客户端要求 `2026-07-28` 或更新修订，先验证当前交付的实际支持情况，需要升级时在本阶段完成独立兼容验证再正式联调。初始化、会话、授权发现和错误响应按最终选定修订验收。

[响应式改造依赖基线](../../archive/reactive-refactor/ARTE%20响应式改造记录.md) · [Spring AI 2.0.2 发布说明](https://github.com/spring-projects/spring-ai/releases/tag/v2.0.2) · [MCP 2025-11-25 授权规范](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization) · [MCP 2026-07-28 变更](https://blog.modelcontextprotocol.io/posts/2026-07-28/)

| 入口                              | 调用方与凭据                                       | 首期行为                                                                                                                |
|-----------------------------------|----------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------|
| `/arte/auth/login` 及现有站点 API | ARTE Web 前端和现有 API 调用方使用 ARTE 登录令牌   | 登录、在线状态、续期、退出及现有 API 认证沿用现行链路。                                                                 |
| `/arte/mcp`                       | 现有 MCP 客户端使用 ARTE 登录令牌                  | 继续提供现有四项工具，工具调用仍按现行规则校验身份和权限。                                                              |
| `/arte/mcp/article`               | 试点 MCP 客户端使用面向该资源签发的 OAuth 访问令牌 | 受保护的 Streamable HTTP 入口。首期开放 `article.v1.search`、`article.v1.read_version`、`article.v1.list_collections`。 |

两个 MCP 入口按路径选择认证链。OAuth 资源链精确匹配新入口，优先于现有 `/mcp/**` 放行规则。两个入口显式装配各自的工具目录和调用许可，共用文章业务服务。OAuth
入口独立启用和停用，关闭后仍须拒绝对应路径。站点令牌入口在新环境保持既有认证行为、工具契约和明确可达范围。后续是否收敛入口，以实际调用方迁移和验收结果为依据。

[响应式 Web 安全链定位](../../../backend/arte-app/src/main/java/com/arte/app/config/ReactiveWebSecurityConfig.java) · [响应式多安全链配置](https://docs.spring.io/spring-security/reference/reactive/configuration/webflux.html)

## 3. 授权服务器与身份接入

### 3.1 授权服务器

- 以独立授权应用（暂名 `arte-auth`）接入 Spring Security Authorization Server，承载授权端点、浏览器登录、用户同意与令牌签发。
  `arte-app` 保持纯 WebFlux，承担 MCP 资源服务器与领域授权，不在其内装配 Servlet 授权服务器。授权页通过明确身份契约复用现有账号校验，使用独立浏览器会话和
  CSRF 防护。站点登录 JWT 不参与授权码交换，首次授权可能需要再次登录。
- Spring Security `7.1.2` 官方授权服务器使用 `HttpSecurity/SecurityFilterChain`，内置持久化提供 旧同步 SQL 实现；
  `ServerHttpSecurity` 没有等价的授权服务器装配入口。授权应用按官方 Servlet
  模型运行，主应用继续响应式。二者可同仓库、同主机和同域名，由代理转发，但保持独立进程、安全链与生命周期，详见第 6 节。
- 由有权的运维或平台管理者登记和停用试点客户端，精确登记允许的回调地址。固定对外
  issuer，发布授权服务器元数据和签名公钥。客户端注册、用户同意和实际授权记录均持久化。授权页展示客户端、目标服务、所申请的能力及用户选定的租户／工作空间。
- 授权码绑定客户端、回调地址、PKCE 挑战值、平台稳定主体、已验证的 `resource`、获准 scope
  及授权引用。换码时复核绑定、授权有效性和账号状态，拒绝改变目标资源或扩大权限。授权码短期有效且只能使用一次。
- Spring Security 默认以认证名称生成 `sub`，以客户端 ID 生成 `aud`。首期通过签发扩展点将 `sub` 设为已验证的平台稳定主体标识，将
  `aud` 设为文章 MCP 的规范资源 URI，客户端标识与授权引用单独保留。联调核对实际签发的访问令牌；账号改名后仍解析到同一主体，同名新账号不得承接既有授权。
- 试点先采用预注册。若目标客户端必须自动注册，阶段 0 明确注册方式、信任边界及补充验收后再进入 1A。Spring Security
  默认不为公开客户端的授权码流程签发刷新令牌。首期目标是免手动复制令牌，令牌到期、浏览器会话变化及重新授权的交互均由真实客户端验收；无交互续期留到后续独立设计。

[Spring Security Authorization Server](https://docs.spring.io/spring-security/reference/servlet/oauth2/authorization-server/getting-started.html) · [客户端与授权持久化](https://docs.spring.io/spring-security/reference/servlet/oauth2/authorization-server/core-model-components.html) · [Spring 默认 JWT 声明](https://raw.githubusercontent.com/spring-projects/spring-security/7.1.2/oauth2/oauth2-authorization-server/src/main/java/org/springframework/security/oauth2/server/authorization/token/JwtGenerator.java) · [公开客户端刷新令牌行为](https://raw.githubusercontent.com/spring-projects/spring-security/7.1.2/oauth2/oauth2-authorization-server/src/main/java/org/springframework/security/oauth2/server/authorization/token/OAuth2RefreshTokenGenerator.java)

### 3.2 MCP 资源服务器

1. `/arte/mcp/article` 在 HTTP 层认证。缺少或携带无效令牌时返回带 `WWW-Authenticate` 和 `resource_metadata` 的 `401`
   。令牌有效但 OAuth scope 不足时返回 `403`，按 MCP 规范提示所需 scope。领域 ACL 拒绝沿用文章的不返回或不可见语义。代理后的对外
   URL、受保护资源元数据和令牌目标资源使用同一个规范标识。
2. 资源服务器每次请求校验访问令牌签名、签发方、有效期、受众和授权绑定。工具发现与直接调用均受 `mcp:article:read`
   和新入口的工具白名单约束。如果试点协议使用 MCP 会话，会话绑定主体、客户端及授权记录，每次请求仍须认证和复核。新入口向
   Spring AI 工具传递经过验证的必要身份和授权信息，原始令牌不进入工具上下文、日志或执行队列。
3. `arte-app` 使用 `SecurityWebFilterChain`、`ReactiveJwtDecoder` 和响应式身份/授权查询复核当前账号及授权记录，向文章模块提供
   `TrustedActor` 及必要的受限授权信息。Spring AI 负责异步 MCP 传输和工具适配，`arte-article`
   负责文章、集合和出口规则，复用既有主体、成员关系和资源授权。
4. 两类凭据按入口分别验证与映射。OAuth `sub` 是稳定主体标识，不作为可修改用户名查询；`Authentication.getName()`
   不被假定为所有凭据类型的账号名。扩展身份解析，不将所有 Principal 强转为 `JwtUserDto`，不恢复 `UserContext` 等身份镜像。
5. 两个入口通过响应式安全链精确匹配并明确优先级，分别控制 `tools/list` 与 `tools/call`
   。全局工具扫描不等于目录隔离，隐藏的编辑工具仍须拒绝直接调用。OAuth 未启用时新路径明确拒绝，不落入旧放行规则。
6. MCP 401 返回规范发现响应而非 HTML 登录重定向；403 与领域 ACL 拒绝分别处理。代理转发后的 WebFlux base-path、公开
   URI、资源元数据、令牌目标与 issuer 在实际部署路径验证。

[MCP 授权发现与错误响应](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization) · [Spring Security 响应式 Resource Server](https://docs.spring.io/spring-security/reference/reactive/oauth2/resource-server/jwt.html) · [Spring AI 2.x MCP Server](https://docs.spring.io/spring-ai/reference/api/mcp/mcp-server-boot-starter-docs.html) · [当前 MCP 上下文](../../../backend/arte-app/src/main/java/com/arte/app/config/McpServerConfiguration.java)

### 3.3 授权范围与数据外发

每笔试点授权显式绑定一个租户及已选的工作空间范围。服务端按用户当前可用空间和政策验证选择，调用时继续核对实际目标的租户、空间、成员资格和资源
ACL。客户端请求中的 `scope` 参数用于指定目标，权限范围以服务端授权记录为准。OAuth scope `mcp:article:read` 只允许尝试三项只读工具。

| 工具                          | 对外返回条件                                                                                                                                                             |
|-------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `article.v1.search`           | 对文章执行 `article:read` 校验。响应含文章内容时逐项校验 `article:egress` 和出口政策。对可能向外部模型发送内容的试点客户端，先剔除禁止外发的文章，再生成摘要和分页结果。 |
| `article.v1.read_version`     | 限正式版本／获准选区。正文和选区返回前校验 `article:read`、`article:egress` 及出口政策。                                                                                 |
| `article.v1.list_collections` | 校验空间及集合读取权限，仅返回试点契约允许的集合元数据字段。成员正文和文章摘要须走相应文章工具。分页元数据不得暴露未授权集合。                                           |

当前版本读取复用 `Purpose.REPLAY`，现有搜索亦走普通读取校验。为 OAuth
入口增加明确的外发用途校验，复用文章领域授权能力。未经资格检查的资源不进入工具结果、摘要或分页统计。首期避免变更原 MCP
入口和站内文章浏览的工具及返回契约。

[文章读取与外发权限](../article/ARTE%20文章.md) · [文章 MCP 查询](../../../backend/arte-article/src/main/java/com/arte/article/application/ArticleKnowledgeService.java) · [文章用途权限校验](../../../backend/arte-article/src/main/java/com/arte/article/application/ArticleAiContextAdapter.java)

### 3.4 授权生命周期

每笔授权使用稳定 ID，记录主体、客户端、目标资源、获准
scope、租户和工作空间范围、相关成员资格代次、有效期及状态。资源服务器每次请求复核权威授权状态和当前账号资格。授权存储不可用时停止提供受保护数据。同一次请求可复用已取得的授权事实，跨请求的允许结果必须满足下一次请求即生效的撤销要求。

| 事件                         | 生效范围                                                                                                       |
|------------------------------|----------------------------------------------------------------------------------------------------------------|
| 站点退出                     | 按现行规则结束站点在线会话。OAuth 浏览器会话及客户端授权分别管理。                                             |
| 断开 MCP 客户端              | 用户撤销选定的客户端授权记录；该记录下已签发的令牌从下一次请求起失效。其他客户端或独立授权仍可按各自权限访问。 |
| 停用 OAuth 客户端            | 拒绝该客户端的新授权、换码及资源调用。                                                                         |
| 账号停用、删除或成功重置密码 | 使该主体的 OAuth 浏览器会话和现有 MCP 授权失效，拒绝旧授权码换码和后续调用。恢复账号资格后重新授权。           |
| 移除租户或工作空间成员资格   | 对受影响的范围立即拒绝调用；重新加入需要为该范围重新授权。其他仍有效的授权范围继续按当前权限执行。             |

撤权要在切换实例、复用 MCP 连接、发起后续输出时生效。若试点协议和工具存在活跃输出流，后续输出批次重新核验授权。服务端无法收回已交付给客户端的数据。

Reactor Context、MCP 会话和配置快照不能无限延长允许结论。每请求复核权威 grant、账号、客户端和成员资格代次，后续输出批次重新检查。Redis
Pub/Sub 只加速通知，不是唯一撤销机制，正向缓存不得延迟下一次请求失效。账号恢复或成员重入不自动恢复失效授权。后台恢复使用可信主体、授权引用和期限，原始
Token 不作为恢复凭据。

### 3.5 性能与运行边界

- 20 条结果的分页上限只限制返回量。OAuth
  入口同时限制候选扫描量、请求并发、执行时间和响应体积。集合查询使用有界游标分页，省去每页同步计算精确总数；文章搜索按有界批次筛选权限并读取所需版本。批次处理沿用文章
  ACL 和外发校验，游标继续请求时复核当前权限。
- 复用同一请求内已读取的主体和授权事实，并记录鉴权、资源查询和 ACL 各自的耗时、查询数及连接池占用。阶段 0
  根据试点数据规模和预期并发确定性能预算及压测样本。样本至少覆盖大空间、大量不可见候选、并发访问和超限请求；记录
  p95、p99，验收服务端工作量是否受上限约束。
- 首期即独立部署授权应用，单独配置授权端点限流、浏览器会话与实例间会话策略、共享签名密钥和轮换。`arte-app` 保持响应式资源链与单数据源，不增加
  Servlet/旧同步 SQL 授权端。审计记录主体、客户端、授权引用、范围、动作、结果与追踪 ID，区分认证失败、scope 不足、资源无权和依赖故障。
- 两应用的账号校验、稳定主体、授权状态与撤销契约在阶段 0 冻结，不假设跨进程共享 Bean、Session、ThreadLocal
  或本地事务。资源侧查询、分页、外发与限流采用响应式组合，有界调度仅用于必要计算/SDK 边界。

[现有集合分页](../../../backend/arte-article/src/main/java/com/arte/article/application/ArticleCollectionService.java) · [文章搜索结果校验](../../../backend/arte-article/src/main/java/com/arte/article/application/ArticleKnowledgeService.java) · [平台安全与运行要求](../../architecture/ARTE%20顶层需求及设计.md)

## 4. 实施阶段与验收

正式顺序为 **响应式改造完成并验收 → 本文阶段 0 → 1A → 1B → 后续阶段**。协议探针可以提前探索，但不能代替前置验收，也不构成主应用保留
Servlet、旧上下文或双数据源的理由。本文的设计、部署及 OAuth 验收只约束本阶段，不反向成为响应式改造的依赖。

| 阶段                               | 优先级与依赖                                                    | 实施内容与调用方                                                                                                                                       | 完成标准                                                                                                                      |
|------------------------------------|-----------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------|
| **0 · 锁定前置交付、客户端与拓扑** | P0，正式实施依赖响应式改造完成                                  | 核查前置依赖、身份、事务与 MCP 契约；用临时端点验证发现、注册、Streamable HTTP 与 PKCE；冻结独立授权应用、身份/授权共享契约、代理 URL、issuer 与回调。 | 前置交付有证据；记录真实版本/协议、体验与性能基线。客户端可发现授权服务器并拉起浏览器；探针不要求正式授权服务器或新工具上线。 |
| **1A · 接入授权服务器**            | P0，依赖 0                                                      | 创建独立授权应用，装配官方 Servlet 授权服务器、会话、签发与持久化，通过冻结的身份契约使用既有 ARTE 账号授权。                                          | 完成 4.1 签发及生命周期用例，可用测试资源独立验证；arte-app 没有 Servlet/旧同步 SQL 授权依赖回流。                            |
| **1B · 接通文章 MCP**              | P0，依赖 1A                                                     | 试点客户端切换到 `/arte/mcp/article`，接入当前授权复核、工具目录隔离和文章外发校验。用原客户端、Web 前端回归站点与原 MCP。                             | 通过 4.1 全部首期验收，记录各项证据后才开放试点。                                                                             |
| **2 · 无人值守与更多 MCP 服务**    | P1，依赖 1B                                                     | 为定时任务和服务间调用引入 Client Credentials，接入 `SERVICE` 主体治理及更多 MCP 资源。                                                                | 通过 4.2 中服务主体与多资源验收。                                                                                             |
| **3 · 接入工具、工作流和 Skill**   | P1，依赖各能力的发布和执行链路。用户调用依赖 1B，无人值守依赖 2 | 新 MCP 服务和 Agent 宿主复用同一身份边界，并接入 AI 执行治理。                                                                                         | 通过 4.2 中执行授权验收，再开放相应能力。                                                                                     |

### 4.1 首期上线门槛

阶段 0 通过后进入正式实现。阶段 1A、1B 完成后，须按下表在与部署路径一致的环境验证。P0 阻断首期上线；P1
的首期部分只要求支撑已选客户端与已确定的试点规模，后续扩容和产品能力按 4.2 交付。记录环境、目标客户端及协议版本、用例结果与证据，本文当前各项均待验收。

| 优先级与评审项                | 验收条件                                                                                                                                                                                                                                                                                                              |
|-------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **P0 · 响应式前置与部署边界** | 已核查前置提交、版本、接口和验收证据。arte-app 保持 WebFlux、单 R2DBC 数据源、原生上下文与异步 MCP；授权应用独立承载 Servlet 授权端，身份/数据契约明确，无旧 Holder 或双数据源回流。                                                                                                                                  |
| **P0 · 协议与发现**           | 固定客户端、Spring AI／SDK 和 MCP 修订。真实客户端从无凭据请求收到规范的发现信息，读取资源和授权服务器元数据，经浏览器授权完成工具发现和调用。在代理与 WebFlux base-path 下验证主应用 MCP 公开 URL、资源元数据的 `resource` 和令牌 `aud` 一致，授权服务器元数据和令牌 `iss` 均匹配配置的 issuer。                     |
| **P0 · 数据外发**             | 三项只读工具按各自授权返回数据。站内可读但禁外发、同空间但资源 ACL 拒绝、用户有权但客户端授权未包含的空间均不能通过相应工具取到内容。检查摘要、集合字段、计数和分页响应。                                                                                                                                             |
| **P0 · 签发与令牌校验**       | 检查实际令牌的稳定主体、资源受众、客户端和授权引用。同名账号重建不会继承原授权。错误回调、错误 PKCE、重复授权码、换码时更换资源、过期令牌、错误签发方和错误受众均被拒绝。                                                                                                                                             |
| **P0 · 双入口隔离和停用**     | 验证代理后的实际路由与安全链。两类令牌不可串用。OAuth 入口只列出三项工具，直接调用编辑预检被拒绝。验证 `401` 发现、scope 不足的 `403` 与领域 ACL 拒绝语义；若存在会话，验证跨授权访问被拒绝。关闭试点后新路径不可用，旧入口四项工具及站点登录、续期和受保护 API 继续可用。                                            |
| **P0 · 授权生命周期**         | 在两个实例上交叉验证站点退出、撤销单笔客户端授权、停用客户端、账号停用／删除／密码重置、成员资格和文章 ACL 撤销。核对其他独立授权是否按预期继续有效。已建立连接的后续请求及适用的活跃流输出不得复用旧许可。验证账号恢复或成员重新加入不会恢复失效授权，依赖不可用时拒绝返回内容，日志、工具上下文和队列不含原始令牌。 |
| **P1 · 客户端体验**           | 用实际客户端验证首次连接、拒绝授权、短期令牌到期、浏览器会话有效／失效、断开再连接。每条支持的路径均无需复制 ARTE 登录令牌。记录需要用户重新登录或同意的条件。                                                                                                                                                        |
| **P1 · 性能**                 | 按阶段 0 确定的试点规模和性能预算压测。大空间、高比例不可见候选和并发请求下，扫描量、响应体积及处理时间受限；记录分段 p95／p99、数据库查询数和连接池实测结果，达到约定预算。                                                                                                                                          |
| **P1 · 运行保障**             | 验证客户端登记／停用权限、入口限流与故障隔离，重启后可读取授权，按部署形态验证跨实例会话和签名密钥轮换。审计可按主体、客户端、授权及结果追踪。授权依赖故障不扩大新入口权限，老入口和站点通过回归。                                                                                                                    |

### 4.2 后续阶段与验收边界

| 后续交付                         | 进入条件与验收                                                                                                                                                                                                     |
|----------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Client Credentials 与服务主体    | 阶段 2 交付 `SERVICE` 主体登记、查询、停用和租户／空间授权。目标客户端无需个人账号即可自动取令牌；只访问明确授权的服务与资源；主体停用后，拒绝新签发和后续调用。使用 MCP Client Credentials 扩展时验证客户端支持。 |
| 多 MCP 服务与扩容                | 阶段 2 为独立服务登记资源标识与 scope，验证令牌受众不可跨服务复用。在扩到更多客户端、服务前，按新规模重测性能与故障隔离；在首期已独立部署的授权应用上评估扩缩容与更广身份接入。                                    |
| 更广的客户端注册及无交互续期     | 首期按阶段 0 确认的试点注册方式交付。面向更多客户端的自动注册和无交互续期单独设计，分别验收客户端信任、令牌轮换、撤销及兼容性。                                                                                    |
| 工具、工作流、Skill 与第三方连接 | 阶段 3 逐项开放。验证跨客户端和跨范围隔离、排队或审批期间撤权、同一工作流步骤恢复、工具及 Skill 版本固定，以及第三方凭据只能访问各自的目标。完整工作流运行时和新增的发送、写入、导出动作分别验收。                 |

[MCP Client Credentials 扩展](https://modelcontextprotocol.io/extensions/auth/oauth-client-credentials)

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
| Boot 4.1.2、Security 7.1.2、JUnit 6 配套基线 | 按应用分别装配安全栈，新增 OAuth 协议与生命周期测试                |
| WebFlux/Reactor Netty、单 R2DBC 数据源       | 主应用以响应式方式补充 grant、账号与客户端复核，不恢复 chlorophyll |
| 原生响应式身份与稳定 TrustedActor            | 增加 OAuth 凭据映射及受限授权信息，不把 sub 当用户名               |
| Spring AI 2.0.2、ASYNC、Streamable HTTP      | 新三工具入口与旧四工具入口隔离，重新冻结 SDK/协议矩阵              |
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

阶段 0 明确账号资格、客户端、同意、OAuth 事务记录与业务
grant/撤销记录的所有权、字段和读写权限。资源侧通过受控同库业务记录或非阻塞内部查询复核，不能无契约依赖框架内部表结构。若使用消息同步，仍须满足下一请求撤权要求，不能仅依靠最终一致通知。

不手写不完整的响应式授权服务器，也不在事件循环中调用 旧同步 SQL 或整体线程池包装来伪装同进程兼容。主应用纯响应式与授权应用官方
Servlet 模型按应用边界分别验收。

### 6.3 身份、工具与执行上下文

1. OAuth 入口处理框架已验证的 Authentication，按明确凭据类型映射稳定主体。扩展前置交付中的
   ExecutionContextFactory、RbacIdentityProvider、ArticleIdentityConfiguration 对应接口，不假定 `getName()` 总是用户名。
2. 受限授权明确主体、客户端、grant 引用、resource、scope、租户/工作空间范围和期限，使用有业务职责的受信参数/DTO；不把
   McpAsyncRequestContext 传入领域，不重建通用 UserContext。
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
- MCP 会话绑定主体、客户端与 grant，每请求继续复核；连接、会话 ID、Reactor Context 和配置快照不是免校验凭据。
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

### 6.7 官方依据

- [Spring Authorization Server](https://docs.spring.io/spring-security/reference/servlet/oauth2/authorization-server/getting-started.html)
  与 [授权持久化组件](https://docs.spring.io/spring-security/reference/servlet/oauth2/authorization-server/core-model-components.html)。
- [ServerHttpSecurity](https://docs.spring.io/spring-security/reference/api/java/org/springframework/security/config/web/server/ServerHttpSecurity.html)、[响应式多安全链](https://docs.spring.io/spring-security/reference/reactive/configuration/webflux.html)
  与 [响应式 JWT Resource Server](https://docs.spring.io/spring-security/reference/reactive/oauth2/resource-server/jwt.html)。
- [Boot 配套依赖](https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html)
  与 [Spring AI MCP 注解/异步过滤](https://docs.spring.io/spring-ai/reference/api/mcp/mcp-annotations-server.html)。
