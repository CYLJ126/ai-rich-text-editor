# ARTE 响应式改造

> 历史归档 · 现行运行方式见 [ARTE 运行架构](../../architecture/ARTE%20运行架构.md)。

> 编制日期：2026-11-18  
> 缓存契约复核日期：2026-11-19  
> 全文评审修订日期：2026-11-19；契约、阶段衔接、测量与冻结条件已补充，性能结果仍待实测。
> 状态：实施设计，尚未执行依赖升级或业务代码迁移。  
> 适用范围：backend 的 arte-core、arte-ai、arte-article、arte-app，以及关联部署、代理和测试配置。  
> 当前版本依据：项目 POM、实际 Maven dependency:tree、源码与部署文件；目标版本依据本文末尾的官方资料。
> 部署基线：完全按全新环境初始化、部署和验收，不承担旧环境升级、历史数据导入、新旧混部、旧部署备份/留档或回退到旧环境的工作。事务回滚和新环境运行故障恢复仍按业务契约验收。

## 1. 目标与确定的技术决策

将 Arte 后端收敛为基于 Spring 的响应式应用，业务请求从 HTTP/MCP 入口、身份与授权、应用服务到数据库、Redis、Elasticsearch 和外部
HTTP 调用，采用可组合、可取消、受控并发的非阻塞访问。

确定采用以下方案：

1. 服务端仅保留 Spring WebFlux，使用 Reactor Netty；最终运行时移除 Spring MVC、Servlet Web 容器和 Servlet 入口实现。
2. 继续使用 Reactor Mono/Flux；以 Spring Boot BOM 管理 Spring、Reactor、Netty、Spring Data 及相关客户端的配套版本。
3. Redis 明确使用 **Redisson 4.8.0**。业务主要注入 RedissonReactiveClient；必要的底层异步 API 可以适配为
   Publisher，但不得阻塞等待。无额外引入 Lettuce 或第二套 Redis 客户端的计划。
4. 数据库保留 MySQL， **仅保留 app 单数据源**，移除 chlorophyll 连接与双数据源实现。使用 Spring R2DBC、Spring Data
   R2DBC、R2DBC MySQL 驱动和连接池；不实现动态数据源、读写路由或跨库事务。
5. Elasticsearch 明确基于 **9.x**，采用 Spring Data Elasticsearch 的响应式客户端。本文不承担 ES 8/9
   双版本适配，不保留伪装请求头实现跨主版本兼容的方案。
6. MCP 使用 Spring AI 官方 WebFlux Starter、Streamable HTTP 和 McpAsyncServer。ASYNC 是 Arte 内置运行默认，不增加产品级同步/异步选择开关。
7. Spring Security 采用响应式安全链；可信身份显式传递，执行上下文使用 Reactor Context，不再依赖工作线程上的 ThreadLocal。
8. 本地推理、PDF、图片处理、密码哈希、文件系统及无法替换的 SDK 操作使用独立、有界的执行资源。响应式应用允许这些边界存在，但它们不得阻塞事件循环。
9. 保持业务协议、授权语义、事务原子性、幂等回执、预算账本、Outbox、恢复与取消语义；不以“返回类型改为 Mono”代替完整迁移。
10. 上下文遵循“框架原生优先、业务必要才保留”的原则：弃用并最终删除旧 ThreadLocal 工具及其调用链，不机械新增同名响应式工具。认证、事务、请求和可观测上下文直接使用
    Spring/Reactor 原生能力，只有框架未覆盖的业务执行语义才保留最小响应式适配。

本文代码片段用于明确实现方向。新类型、配置前缀和 Bean 名称标为“拟新增”的内容需要随对应阶段实施，不能只粘贴配置后宣称已生效。

## 2. 当前代码与主要差距

### 2.1 当前依赖基线

| 组件                                          | 当前实际版本/状态                  | 主要差距                                                |
|-----------------------------------------------|------------------------------------|---------------------------------------------------------|
| Java                                          | 21                                 | 可以保留                                                |
| Spring Boot                                   | 4.1.1                              | 升级配套补丁版本                                        |
| Spring Framework                              | 7.0.9，MVC 与 WebFlux 模块同时存在 | HTTP 入口、过滤器和异步写出配置以 Servlet/MVC 为主      |
| Spring Security                               | 7.1.1                              | HttpSecurity、SecurityFilterChain、OncePerRequestFilter |
| Reactor Core                                  | 3.8.7                              | 已用于 AI 业务，但部分下游仍为阻塞访问                  |
| Reactor Netty HTTP / Netty                    | 1.3.7 / 4.2.17.Final               | 已用于模型 HTTP 客户端                                  |
| MyBatis-Plus / 旧同步 SQL 驱动 / 旧数据库组件 | 3.5.16 / 8.0.33 / 1.2.28           | 持久层和事务需迁移；旧双数据源配置及动态路由直接移除    |
| Redisson                                      | 4.3.0                              | 同步、异步适配和响应式接口需要统一梳理                  |
| Spring Data Elasticsearch                     | 6.1.1                              | 当前业务注入同步客户端或直接同步调用 Rest5Client        |
| ES Java Client / Rest5Client                  | 9.4.5                              | 与部署的 ES 8.13.4 不在目标同主版本基线上               |
| 旧 ES RestClient                              | 9.3.2                              | 与 Rest5Client 并存，应核查并移除                       |
| Spring AI / MCP WebMVC                        | 2.0.0                              | MCP 工具同步，传输层绑定 MVC                            |
| Jackson                                       | core 3.1.0、databind 3.1.5         | 已存在版本混用，先消除手工覆盖                          |
| OkHttp / 七牛 SDK                             | 4.12.0 / 7.18.0                    | 远程图片、对象下载等业务封装存在同步 execute            |

### 2.2 关键文件与处理方向

以下路径均相对仓库根目录：

| 文件/目录                                                                                            | 当前职责                                   | 改造方向                                                                                |
|------------------------------------------------------------------------------------------------------|--------------------------------------------|-----------------------------------------------------------------------------------------|
| backend/pom.xml                                                                                      | BOM、版本和插件管理                        | 统一 Boot、Spring AI、Redisson；删除冲突覆盖                                            |
| backend/arte-core/pom.xml                                                                            | 传递引入 Web MVC、MyBatis、旧数据库组件 等 | 去除基础模块对服务端启动栈的绑定                                                        |
| backend/arte-app/src/main/java/com/arte/app/config/WebConfig.java                                    | MVC、序列化、Redisson 混合配置             | 拆分 WebFlux codecs、Redis 和基础 Bean 配置                                             |
| backend/arte-app/src/main/java/com/arte/app/config/WebSecurityConfig.java                            | Servlet 安全链                             | 替换为响应式安全配置                                                                    |
| backend/arte-app/src/main/java/com/arte/app/web/filter/AuthenticationTokenFilter.java                | Token 与账号校验                           | WebFilter/响应式认证管理器，保留失效与依赖故障语义                                      |
| backend/arte-app/src/main/java/com/arte/app/config/McpServerConfiguration.java                       | 自建 MVC MCP Transport、提取身份           | WebFlux Transport 与异步上下文，优先官方扩展点                                          |
| backend/arte-article/src/main/java/com/arte/article/transport/ArticleKnowledgeMcpTools.java          | 同步文章 MCP 工具                          | Mono 返回值和 McpAsyncRequestContext                                                    |
| backend/arte-ai/src/main/java/com/arte/ai/web/AiSseWebConfiguration.java                             | MVC SSE 阻塞写线程池                       | 最终移除，迁移为 WebFlux SSE                                                            |
| backend/arte-core/src/main/java/com/arte/core/datasource/dynamic/                                    | ThreadLocal + AbstractRoutingDataSource    | 删除 DbContextHolder、DynamicDataSource、MultipleDataSourceHelper，直接使用框架单数据源 |
| backend/arte-app/src/main/java/com/arte/app/config/DataSourceConfig.java                             | app/chlorophyll 双库与动态数据源 Bean      | 删除旧配置；R2DBC 单数据源由 Boot 原生配置装配                                          |
| backend/arte-app/src/main/java/com/arte/app/web/aspect/DataSourceSwitchAspect.java                   | AOP 切换数据源                             | 删除切面及关联调用，不新增响应式路由替代物                                              |
| backend/arte-core/src/main/java/com/arte/core/spi/platform/PublicTransactionRunner.java              | 同线程事务协作接口                         | 迁移为基于响应式事务状态的协作契约                                                      |
| backend/arte-app/src/main/java/com/arte/app/platform/persistence/                                    | 旧同步 SQL 平台存储、Redis 游标及 Outbox   | R2DBC 存储、响应式 Redis、短事务领取与确认                                              |
| backend/arte-ai/src/main/java/com/arte/ai/persistence/                                               | AI 执行、预算、工具等持久化                | 保留 SPI 和业务语义，替换底层 Mapper/旧同步 SQL                                         |
| backend/arte-article/src/main/java/com/arte/article/infrastructure/*Store.java                       | 文章 旧同步 SQL 存储                       | DatabaseClient/R2dbcEntityTemplate 或定制响应式 SQL                                     |
| backend/arte-core/src/main/java/com/arte/core/cache/                                                 | 同步 Cache/CacheManager                    | 调整为响应式缓存契约并迁移调用方                                                        |
| backend/arte-ai/src/main/java/com/arte/ai/infrastructure/search/RedisConversationSearchSessions.java | Lua 后 Future.get 阻塞等待                 | Reactive Lua 或延迟创建 Future 的非阻塞适配                                             |
| backend/arte-app/src/main/java/com/arte/app/platform/persistence/RedisOutboxPublisher.java           | 已有异步锁、Stream 与 Mono 桥接            | 保留有效逻辑，补齐取消/租约/资源释放测试，不机械重写                                    |
| backend/arte-ai/src/main/java/com/arte/ai/application/execution/RedisExecutionEventBroadcast.java    | Pub/Sub 与生命周期                         | 保留耐久重放、监听器清理及代际隔离                                                      |
| backend/arte-app/src/main/java/com/arte/app/config/ElasticsearchConfig.java                          | 同步 ES Bean、兼容请求头                   | Spring Data 响应式配置、9.x 正常协议头                                                  |
| backend/arte-article/src/main/java/com/arte/article/infrastructure/search/                           | Rest5Client.performRequest                 | 响应式 ES 操作；必要的低层调用采用异步 transport                                        |
| backend/arte-article/src/main/java/com/arte/article/infrastructure/ArticleRemoteImages.java          | 同步下载及地址校验                         | WebClient 流式访问，保留地址固定、出口与大小限制                                        |
| backend/arte-article/src/main/java/com/arte/article/configuration/ArticleQiniuConfiguration.java     | 对象 SDK 与同步下载                        | 非阻塞传输或有界 SDK 边界，保留上传下载协议                                             |
| deploy/elasticsearch/Dockerfile                                                                      | ES 8.13.4 与对应 IK                        | 迁移为 ES 9，锁定匹配插件                                                               |

## 3. 目标架构与边界

```mermaid
flowchart TD
    HTTP[HTTP / SSE / WebSocket] --> WEB[Spring WebFlux + Reactor Netty]
    MCP[MCP 客户端] --> WEB
    WEB --> SEC[Spring Security / 可信身份]
    SEC --> HA[HTTP 适配层]
    SEC --> MT[Spring AI WebFlux Streamable Transport]
    MT --> MS[McpAsyncServer + 工具适配层]
    HA --> APP[响应式应用服务 Mono / Flux]
    MS --> APP
    APP --> DB[Spring R2DBC + MySQL]
    APP --> REDIS[RedissonReactiveClient 4.8.0]
    APP --> ES[Spring Data Reactive Elasticsearch + ES 9]
    APP --> CLIENT[WebClient + 受控 HTTP 连接]
    APP --> COMPUTE[有界本地推理 / 文件 / SDK 执行资源]
    DB --> OUTBOX[同库 Outbox]
    OUTBOX --> REDIS
    OUTBOX --> ES
```

职责约束：

- HTTP/MCP 适配层负责协议和可信身份提取；应用服务负责授权与业务流程；存储适配器负责 SQL、连接和具体数据库映射。
- 应用服务使用 TrustedActor、Scope、ExecutionContext 和业务 DTO。MCP 上下文、ServerWebExchange 等协议类型不向领域和持久层扩散。
- 数据库为执行、预算、幂等与耐久事件的权威记录；Redis 为缓存、协调和通知；ES 为可重建查询投影。
- 数据库事务不包含 Redis、ES 或模型 HTTP 请求。跨存储可靠性仍由同库 Outbox、幂等消费和重放保障。
- 业务方法返回 Publisher，订阅由 WebFlux/Spring AI 等入口统一管理。只有生命周期明确的后台任务可以持有订阅，并负责停止、错误和资源清理。
- 不引入另一套 Web/ORM/缓存框架替代 Spring；必要的自有 SPI 只表达业务契约，避免重写 Spring 的连接、事务和协议基础设施。

## 4. Maven 依赖方案

### 4.1 统一目标版本

以下是本次改造基线，不表示每个组件必须追逐独立最新版本：

| 组件                                | 目标版本      | 管理位置                                                  |
|-------------------------------------|---------------|-----------------------------------------------------------|
| Java                                | 21            | 父 POM                                                    |
| Spring Boot / Maven Plugin          | 4.1.2         | 父 POM                                                    |
| Spring Framework                    | 7.0.10        | Boot BOM                                                  |
| Spring Security                     | 7.1.2         | Boot BOM                                                  |
| Reactor Core / Test                 | 3.8.8         | Boot BOM                                                  |
| Reactor Netty HTTP                  | 1.3.8         | Boot BOM                                                  |
| Netty                               | 4.2.19.Final  | Boot BOM                                                  |
| Spring Data R2DBC / Redis           | 4.1.2         | Boot BOM；Redis 项目默认不新增此客户端栈                  |
| Spring Data Elasticsearch           | 6.1.2         | Boot BOM                                                  |
| ES Java Client / Rest5Client        | 9.4.8         | Boot BOM                                                  |
| R2DBC MySQL，io.asyncer             | 1.4.3         | Boot BOM                                                  |
| R2DBC Pool                          | 1.0.2.RELEASE | Boot BOM                                                  |
| R2DBC SPI                           | 1.0.0.RELEASE | Boot BOM                                                  |
| Redisson                            | **4.8.0**     | 父 POM 明确管理                                           |
| Spring AI，包括 MCP 和 Transformers | 2.0.2         | 父 POM 导入 Spring AI BOM                                 |
| Jackson 3                           | 3.1.7         | Boot BOM                                                  |
| JUnit Jupiter / Platform            | 6.0.3         | Boot BOM；仅使用 Jupiter 测试模型，不引入 JUnit 4/Vintage |
| Maven Surefire / Failsafe           | 3.6.1         | 父 POM 的 build/plugins 显式锁定，不由 Boot BOM 管理      |

新环境运行服务基线：MySQL 8.4、Redis 7.4，补丁版本在部署清单中固定；ES 建议锁定 **9.4.9**，Java 客户端使用 Boot 管理的
9.4.8，Kibana 如启用则同步到服务端版本。ES 补丁版本之间仍需完成本文的真实集成验证。9.4.9 是本次核查已发布的服务端补丁；IK
对应构件可用性必须在准备阶段验证，不能假设下载地址存在。

### 4.2 父 POM 明确修改

在 backend/pom.xml 中合并以下配置，保留现有模块、仓库和 Log4j2 策略：

```xml
<properties>
    <java.version>21</java.version>
    <spring-boot.version>4.1.2</spring-boot.version>
    <spring-ai.version>2.0.2</spring-ai.version>
    <redisson.version>4.8.0</redisson.version>
</properties>

<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-dependencies</artifactId>
            <version>${spring-boot.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
        <dependency>
            <groupId>org.springframework.ai</groupId>
            <artifactId>spring-ai-bom</artifactId>
            <version>${spring-ai.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
        <dependency>
            <groupId>org.redisson</groupId>
            <artifactId>redisson</artifactId>
            <version>${redisson.version}</version>
        </dependency>
    </dependencies>
</dependencyManagement>
```

同时执行：

1. 删除 tools.jackson:jackson-bom:3.1.0 和 jackson-core:3.1.0 的手动管理，交回 Boot。
2. 删除旧 ES RestClient 9.3.2 的声明与版本管理；不手工覆盖 elasticsearch-java/Rest5Client 版本。
3. 将 Spring AI BOM 从 arte-ai 移到父 POM，删除子模块重复 BOM 和 MCP 的 2.0.0 硬编码。
4. Redisson 默认仅引入 org.redisson:redisson；继续使用 Spring @Configuration 装配，不引入额外 Redisson Starter、Lettuce
   或另一组连接池。清理未使用的 redisson-spring-boot-starter 管理项。
5. 迁移完成后删除 MyBatis、旧数据库组件、旧同步 SQL 运行时依赖及相关管理项。确有独立生成工具或迁移脚本需求时，放入独立工具模块/专用
   profile，不传递到生产运行时。
6. Spring Boot Maven Plugin 与 BOM 同步为 4.1.2；编译保留 Java 21 和参数名信息。
7. 保留统一 Log4j2 的 exclusions/管理设置；新增 Starter 后检查无 Logback 或日志桥冲突。

### 4.3 按模块分配依赖

下列版本均省略，由父 POM/BOM 管理。表格表达最终目标，迁移阶段可以保留被标记的临时依赖。

| 模块         | 保留/新增                                                                                                                                     | 删除/迁出                                                                            |
|--------------|-----------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------|
| arte-core    | reactor-core；实际使用的 spring-core、spring-context、spring-tx、spring-security-core、序列化及工具依赖；缓存实现使用 redisson                | 服务端 Web Starter、MyBatis、旧数据库组件、javax.servlet-api；模板生成工具迁出运行时 |
| arte-ai      | spring-webflux、reactor-netty-http、reactor-core、spring-r2dbc、实际使用的 spring-data-elasticsearch、redisson、spring-ai-transformers        | 旧数据库组件、MyBatis 运行时实现；将阻塞存储替换后删除相应代码                       |
| arte-article | spring-r2dbc；按使用情况 spring-data-r2dbc；spring-ai-mcp-annotations；实际使用的 spring-data-elasticsearch、redisson；保留本地处理和必要 SDK | 旧数据库组件、MCP WebMVC Starter；应用层不再负责服务端启动                           |
| arte-app     | WebFlux、R2DBC、Security、Elasticsearch、Actuator Starter；MCP WebFlux Starter；redisson；r2dbc-mysql                                         | Web MVC/Servlet WebSocket Starter、旧数据库组件 运行时依赖、MVC MCP Transport        |

目标 app 的关键声明：

```xml
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-webflux</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-r2dbc</artifactId>
</dependency>
<dependency>
    <groupId>io.asyncer</groupId>
    <artifactId>r2dbc-mysql</artifactId>
    <scope>runtime</scope>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-security</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-data-elasticsearch</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.ai</groupId>
    <artifactId>spring-ai-starter-mcp-server-webflux</artifactId>
</dependency>
<dependency>
    <groupId>org.redisson</groupId>
    <artifactId>redisson</artifactId>
</dependency>
<dependency>
    <groupId>org.springframework.boot</groupId>
    <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
```

说明：

- Spring Data Elasticsearch 无须虚构一个“reactive Elasticsearch starter”；现有 Starter/模块提供响应式能力，业务必须实际注入并调用响应式
  API。
- R2DBC Pool 由 Spring Data R2DBC Starter 引入并由 Boot 管理版本；单数据源直接使用自动配置，无须额外手动创建连接池或重复声明
  r2dbc-pool。
- 不同模块若源码直接使用某依赖类型，应在该模块明确声明，不依赖偶然的传递依赖。
- WebFlux WebSocket 使用响应式 WebSocket API，不保留 Servlet WebSocket Starter。若存在 STOMP/SockJS，应单列协议迁移，不能认为两个
  WebSocket 实现可以直接互换。
- HTTP 栈切换以消除所有 MVC 引入源为完成条件；显式设置 reactive 不是依赖清理的替代品。

### 4.4 测试依赖

**统一使用 JUnit 6，旧测试直接迁移，不采用 JUnit 4/6 混用或 Vintage 兼容引擎方案。** 当前目标为 Boot 4.1.2 管理的 JUnit
Jupiter/Platform 6.0.3，子模块不单独覆盖版本。

- 测试代码统一使用 org.junit.jupiter.api、org.junit.jupiter.params 和 Jupiter 扩展模型；JUnit 6 继续沿用 org.junit.jupiter
  包名，不存在需要替换成 org.junit6 的包。
- 移除 arte-core、arte-ai、arte-app 中 junit:junit 的显式声明，以及传递引入的 junit-vintage-engine；不引入
  junit-jupiter-migrationsupport 保留旧 Rule。各子模块按实际需要声明 test scope，不能依赖其他模块 test 依赖传递。
- 通用测试由 spring-boot-starter-test 提供 Jupiter、断言和 Mock 支持；仅需轻量纯单测的模块可显式声明 org.junit.jupiter:
  junit-jupiter。按实际需要使用 Boot 管理的 junit-platform-launcher，不引入第二套 JUnit 版本。
- 保留 reactor-test，使用 StepVerifier 验证完成、错误、取消与虚拟时间。
- Web 入口使用 spring-boot-starter-webflux-test、spring-security-test 和 WebTestClient，版本随 Boot。
- 数据库、Redis、ES 关键契约在外部启动的真实服务上执行，镜像版本与部署一致；不为此次修订新增 Testcontainers 依赖。
- R2DBC H2 只用于适合的快速测试，不能替代 MySQL 的行锁、隔离级别、JSON 和 SQL 方言验证。
- 合并 arte-ai 中重复的 H2 声明，移除不再需要的 MVC 测试与 旧同步 SQL 测试装配。

旧测试具体调整：

| 旧写法                                  | 目标写法/处理                                                                             |
|-----------------------------------------|-------------------------------------------------------------------------------------------|
| org.junit.Test                          | org.junit.jupiter.api.Test                                                                |
| @Before / @After                        | @BeforeEach / @AfterEach                                                                  |
| @BeforeClass / @AfterClass              | @BeforeAll / @AfterAll，按 Jupiter 生命周期规则处理静态方法                               |
| org.junit.Assert                        | org.junit.jupiter.api.Assertions 或现有 AssertJ；检查消息参数位置及断言语义               |
| @Ignore                                 | @Disabled；必须保留原因，不能为通过构建新增无说明跳过                                     |
| @RunWith(SpringRunner.class)            | Spring Jupiter 测试注解/扩展；Boot 测试注解已提供的扩展不重复装配                         |
| MockitoJUnitRunner / Mockito Rule       | MockitoExtension                                                                          |
| @Test(expected=...) / ExpectedException | assertThrows/assertThrowsExactly；响应式错误使用 StepVerifier                             |
| @Test(timeout=...)                      | Jupiter 超时或 StepVerifier 的验证期限；事务测试不随意改为抢占式超时导致线程/事务语义变化 |
| @Rule / @ClassRule                      | 使用现有 Jupiter Extension、@TempDir 或测试生命周期逐项迁移，不增加 Rule 兼容层           |
| JUnit 4 参数化 Runner / Suite           | Jupiter @ParameterizedTest/@MethodSource 或原生 Platform Suite                            |

执行与迁移约束：

1. 为旧用例建立清单，逐项记录保留、响应式改写或因功能移除而退役的依据；不能通过删除失败用例或减少扫描范围完成迁移。
2. 同步方法测试按需迁移生命周期与断言；响应式方法用 StepVerifier 验证值、完成、错误、取消及副作用，不把 block 作为默认测试方式。
3. 当前父 POM 导入 Boot BOM，并未继承 Boot Parent；JUnit 依赖版本管理不等于构建插件管理。Surefire/Failsafe 均锁定
   3.6.1，按下方规则发现测试，并更新 CI/IDE。此版本满足 JUnit 6 要求的插件最低版本 3.0.0；实际项目执行结果须在 R1 验证，不声称已通过。
4. 对照迁移前的用例清单检查发现数、执行数、跳过数和集成测试 profile；没有测试的公共模块可以显式登记，有测试源码的模块不得出现未说明的零执行。
5. 测试依赖树中不保留 junit:junit、junit-vintage-engine 或 JUnit 4 Rule/Runner 兼容支持；Jupiter 与 Platform 是同一 JUnit
   6 体系的不同组件，不属于混用两代框架。

拟合并到父 POM 的执行配置如下；这是原测试执行方案的具体化，不增加运行时依赖：

```xml
<properties>
    <maven-test-plugin.version>3.6.1</maven-test-plugin.version>
    <arte.skipITs>true</arte.skipITs>
</properties>
<build>
    <plugins>
        <plugin>
            <groupId>org.apache.maven.plugins</groupId>
            <artifactId>maven-surefire-plugin</artifactId>
            <version>${maven-test-plugin.version}</version>
            <configuration>
                <includes>
                    <include>**/Test*.java</include>
                    <include>**/*Test.java</include>
                    <include>**/*Tests.java</include>
                    <include>**/*TestCase.java</include>
                </includes>
                <excludes>
                    <exclude>**/*$*</exclude>
                    <exclude>**/IT*.java</exclude>
                    <exclude>**/*IT.java</exclude>
                    <exclude>**/*ITCase.java</exclude>
                    <exclude>**/*IntegrationTest.java</exclude>
                </excludes>
            </configuration>
        </plugin>
        <plugin>
            <groupId>org.apache.maven.plugins</groupId>
            <artifactId>maven-failsafe-plugin</artifactId>
            <version>${maven-test-plugin.version}</version>
            <configuration>
                <skipITs>${arte.skipITs}</skipITs>
                <excludes>
                    <exclude>**/*$*</exclude>
                </excludes>
                <includes>
                    <include>**/IT*.java</include>
                    <include>**/*IT.java</include>
                    <include>**/*ITCase.java</include>
                    <include>**/*IntegrationTest.java</include>
                </includes>
            </configuration>
            <executions>
                <execution>
                    <goals>
                        <goal>integration-test</goal>
                        <goal>verify</goal>
                    </goals>
                </execution>
            </executions>
        </plugin>
    </plugins>
</build>
<profiles>
    <profile>
        <id>arte-reactive-it</id>
        <properties>
            <arte.skipITs>false</arte.skipITs>
        </properties>
    </profile>
</profiles>
```

- test 运行单测。verify -Pdev,arte-reactive-it 同时运行单测与集成测试，并保留 dev 的 Maven
  资源过滤。既有集成测试名称不符合规则时重命名或显式声明，并按清单核对插件是否重复执行。
- 本次以外部启动的真实 MySQL/Redis/ES 为验收服务，不为此次修订新增 Testcontainers 或其他测试依赖。服务地址、TLS
  和凭据从测试环境注入；profile 开启后依赖缺失应失败，不用条件跳过伪装通过。
- 现有 workspace-baseline profile 的 testIncludes 仅用于局部诊断，不能作为全量验收命令。R1 核查父子 POM
  的有效配置，清除覆盖上述发现规则的意外限制。
- 浏览器桥接用例和 AiManualIT 保留显式运行。访问实时站点的新闻解析样本以 arte.test.live-news=true 显式运行。新闻离线样本和回环
  HTTP 用例由默认测试执行，手工用例与跳过原因计入验收清单。
- 模块没有对应类型测试时可以无报告，但必须在 R0 清单中明确登记；凡清单列出的测试出现未发现、未执行或新增无依据跳过，CI
  验收均失败。R1 保存 mvn -version、有效 POM、引擎及两类执行报告，禁止靠“构建成功”代替数量核对。

### 4.5 与响应式主线分离的工具库升级

以下不作为完成响应式的前置条件，避免与事务迁移同时引入大量行为变化：

| 依赖                     | 当前            | 已核实的候选/决策                                                        |
|--------------------------|-----------------|--------------------------------------------------------------------------|
| 七牛 SDK                 | 7.18.0          | 7.19.0；单独验证分片上传行为变化                                         |
| OkHttp                   | 4.12.0          | 由 WebClient 完全替代，删除显式声明                                      |
| LangChain4j 中文嵌入模块 | 1.15.0-beta25   | 首轮保持；可单独验证该模块已发布的 1.19.0-beta29，不套用其他模块的版本号 |
| jsoup / CommonMark       | 1.15.3 / 0.22.0 | 1.24.1 / 0.32.0，执行 HTML/Markdown 回归                                 |
| Commons Text / Hutool    | 1.13.1 / 5.8.29 | 1.15.0 / 5.8.48                                                          |
| Fastjson2                | 2.0.51          | 保留时可升级 2.0.66；逐步减少重复 JSON 实现                              |
| Bouncy Castle            | 1.77            | 统一评估 1.87，保持 bcprov/bcpkix/bcutil 一致                            |
| ZXing / PDFBox           | 3.5.3 / 3.0.8   | 3.5.4 / 保持 3.0.8                                                       |
| Gson / Protobuf          | 2.13.2 / 4.34.1 | 交回 Boot 管理：2.13.2 / 4.36.2                                          |

禁止未经测试强制覆盖七牛、ONNX、tokenizer 或模型包的传递依赖；“主库发布了新版”不等于每个模型模块均已发布相同后缀。

## 5. 各条链路的具体代码改造

### 5.1 HTTP、序列化与 SSE

1. WebConfig 中的 WebMvcConfigurer、拦截器注册、HttpMessageConverter 改为 WebFlux 对应配置和 codecs；业务无特别要求时使用
   Boot 自动配置，避免无必要地添加 @EnableWebFlux 接管全部配置。
2. HttpServletRequest/Response、Servlet Filter、HandlerInterceptor 和依赖 Servlet 的异常处理改为
   ServerWebExchange、WebFilter、响应式安全/异常处理。
3. 普通单结果接口返回 Mono<ResultContext<T>>；分页仍返回原有分页 DTO，避免将 Flux 在 application/json 下的聚合行为当作流式接口。
4. SSE 使用 text/event-stream 和 Flux<ServerSentEvent<...>>，保留事件名称、ID/游标、心跳、预览偏移与耐久事件去重。
5. 建连前完成身份、权限、调用归属和游标检查；建连后按既有协议发错误帧。不能在已提交响应后再尝试修改 HTTP 状态。
6. 删除 MVC SSE 写线程池和 configureAsyncSupport；为慢消费者设有界策略。可丢失的预览提示与不可静默丢失的耐久事件分别处理，耐久事件可从数据库重放。
7. SSE 客户端断开只取消观看订阅；执行停止仍经受权的耐久取消命令。保持“停止观看”和“停止模型执行”的业务区别。
8. 保留现有首段发送时机、紧凑 JSON、输出顺序及代理禁缓冲配置，不宣称已有性能收益。不得为序列化方便先 collectList 全部模型输出。
9. WebFlux 编解码器继续使用现有稳定 JSON 契约，不向外部 HTTP 数据开放内部带类型元数据的反序列化能力。

SSE 的有界策略固定如下，不改变已有事件名称和客户端业务协议：

| 对象            | 缓冲与溢出行为                                                                                                                                 | 游标与取消                                                                                   |
|-----------------|------------------------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------|
| text-delta 预览 | 每连接同时限制条数和编码字节；拥塞时允许丢弃预览，丢弃后以耐久 OUTPUT 校准，禁止无限补存预览                                                   | 使用现有文本偏移去重，不写耐久事件 ID、不推进 afterSequence；不能缓存另一个身份的预览        |
| 耐久事件        | 从数据库按有界页顺序读取；按客户端需求拉取，不把全部历史 collectList；超出连接缓冲或发送期限时停止本观看并关闭连接，禁止静默丢帧后继续推进游标 | ID 只使用已提交的事件 sequence；断线后客户端携带最后已处理游标重放，允许重复但不漏已提交事件 |
| 心跳            | 不进入业务耐久流；网络拥塞时不为心跳积压无限队列                                                                                               | 无业务游标，不改变执行或预算状态                                                             |

连接关闭前仅在仍能正常写出且不超过发送期限时复用既有错误帧；否则直接关闭，不承诺拥塞时错误帧必达。游标过期与非法游标沿用当前接口错误契约，R0
用实际响应样本固定，不新增协议。发送成功不等于客户端已处理；客户端处理位置才是下次续传依据。

心跳沿用当前每 15 秒一次，观看期限沿用 min (60 秒, 当前配置 maximumTimeout)，对应 AiInvocationController
的现有行为，不将这些协议现值冒充容量测量结果。每连接条数/字节、单帧上限、拉取页大小及拥塞发送期限按 8.8 测量和冻结；未冻结前不得用任意
onBackpressureBuffer 默认值作为实现。暂停客户端读取、只恢复部分连接并断线重连，验证耐久事件不丢、预览偏移正确、缓冲不越界，且模型执行不因观看超时停止。

### 5.2 身份、授权与上下文

迁移 WebSecurityConfig 和 AuthenticationTokenFilter：

- HttpSecurity/SecurityFilterChain 改为 ServerHttpSecurity/SecurityWebFilterChain。
- Token 验证、在线状态、账号禁用、会话撤销和权限查询返回 Mono，Redis/数据库读取不阻塞。
- 无认证、无权限、身份依赖故障继续区分；数据库不可用不能被误判为有效身份，也不把服务故障统一变成 401。
- 保留现有 CORS、CSRF 策略、静态/公开路由、资源访问、响应头及登录协议；根据 Token/Cookie 实际认证方式确定 CSRF，不无条件关闭。
- 请求身份从 ReactiveSecurityContextHolder/Principal 获取，进入业务前转换为 TrustedActor；租户/工作空间来自经过验证的资源归属和授权结果。
- UserContext、DbContextHolder、SecurityContextHolder 的线程值不能用于响应式身份判定。诊断 MDC 如需桥接，只传播可观测字段，不能把
  MDC 当作授权源。
- 方法级权限迁移至响应式方法安全，检查原有 @PreAuthorize 表达式、同步权限服务和自定义切面，不与 Servlet 方法安全重复装配。
- HTTP 与 MCP 共享同一业务授权、写门控和幂等规则，不能因工具协议而绕过。

#### 5.2.1 旧上下文工具的处置原则

UserContext 及同类自有工具必须逐项判断：没有独立业务职责则删除；确有框架未覆盖的职责，改成基于 Reactor Context
的最小响应式适配。DbContextHolder 已因单数据源决策明确不再需要，直接删除，不建立响应式数据源 Context。禁止为保持旧调用习惯而建立新的全局变量、静态
Map、ThreadLocal 或同步 current ()/get () 门面。

SecurityContextHolder 是 Spring Security 提供的同步上下文类，处理方式是移除项目对它的读取、写入与清理调用，直接使用
ReactiveSecurityContextHolder/Principal；不修改框架源码，也不自行复制一个 ReactiveSecurityContextHolder。

| 当前工具/用法                                                                        | 最终处理                                                                                    | 优先采用的机制                                                                                                       |
|--------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------------------------|
| UserContext、USER_INFO、setUserOnlineInfo/clear                                      | 迁移全部调用方后删除该工具；不建立平行的 ReactiveUserContext 保存另一份身份                 | HTTP/MCP 边界读取 Principal/ReactiveSecurityContextHolder，转换为 TrustedActor 并显式传入业务                        |
| UserContext.DEFAULT_USER/setDefaultUser                                              | 删除缺失身份时自动补 system 的路径                                                          | 后台任务通过受信执行记录或明确的系统执行者契约建立身份，不能因上下文为空而提升权限                                   |
| DbContextHolder、DynamicDataSource、MultipleDataSourceHelper、DataSourceSwitchAspect | 全部删除，清理关联注解、切面、测试与配置；不保留可选动态路由                                | Boot 单 ConnectionFactory/DatabaseClient 和响应式事务管理器，直接注入框架 Bean                                       |
| SecurityContextHolder.getContext/setContext/clearContext                             | 移除业务和入口中的同步调用，不保留双写身份桥                                                | Spring Security 响应式安全链、ReactiveSecurityContextHolder、Principal 参数                                          |
| 同步 TransactionSynchronizationManager 与自建事务线程标记                            | 改为响应式事务管理，不另存一份“当前事务”作为权威                                            | org.springframework.transaction.reactive.TransactionSynchronizationManager、TransactionalOperator 和 Spring 连接绑定 |
| RequestContextHolder 或其他请求线程变量，如存在                                      | 移除对线程请求属性的依赖，不将 ServerWebExchange 全量放入全局/业务上下文                    | 入口参数、ServerWebExchange/Principal，以及按需提取的不可变业务参数                                                  |
| RequestObservation/OperationObservation 的 ThreadLocal、日志 MDC 桥接                | 优先收敛到 Micrometer Observation/Tracing 与 Reactor 上下文；确有自有阶段统计才保留最小适配 | Spring/Micrometer 原生可观测机制；MDC 仅作日志投影，不承载身份或数据库连接选择                                       |
| ControlConfigurationReader.CURRENT 与同步事务快照                                    | 移除 ThreadLocal 与同步事务分支，保留操作快照/当前可写事务复核的业务区别                    | Reactor Context 的操作级快照 + Spring 响应式事务资源；不能用展示快照替代写入时的授权复核                             |
| ReactiveExecutionContext、ExecutionContextFactory                                    | 复用已存在的响应式路径，删除 MVC/同步 Holder 入口；审查并收缩重复能力                       | Reactor Context 承载执行 ID、deadline、取消及配置快照等领域语义，认证仍由 Spring Security 负责                       |
| ThreadPoolUtil 等手动复制 UserContext 的异步包装                                     | 删除身份复制与恢复逻辑，迁移调用方                                                          | 响应式组合、显式 TrustedActor/ExecutionContext、必要的有界任务调度                                                   |

这里的“保留业务上下文”不意味着再封装一套通用 Context 框架。现有 ReactiveExecutionContext
具有执行期限、取消和运行时约束，可以保留这些领域职责；若某个新工具只转发框架 getContext/contextWrite，没有附加必要语义，就直接使用框架
API。

#### 5.2.2 传播、缺失与生命周期约束

1. 上下文按订阅作用域读取，通过 deferContextual/contextWrite 或框架 API 组合；显式传入的 TrustedActor/ExecutionContext
   不要求再重复存入自定义身份上下文。
2. subscribeOn/publishOn、并发组合、重试和取消不能改变用户/租户归属。独立
   subscribe、原生线程池和脱离订阅的异步任务不会自动继承请求上下文，必须改为受控组合或明确传入经过验证的最小参数。
3. Context 容器不可变不代表其中对象线程安全。优先保存不可变身份/执行事实，取消句柄等可变运行状态有明确并发与生命周期约束，不放入可变
   UserOnlineInfo 供跨请求复用。
4. 缺失认证或执行上下文时明确返回相应错误；公开接口按其明确契约处理，不回退到上一请求、默认租户或 system
   用户。单数据源不需要从上下文读取数据库路由。
5. 事务与连接的状态由 Spring 管理，不能通过向 Reactor Context 放一个标志就冒充已加入实际事务；所有业务事务使用同一受管理
   ConnectionFactory。
6. 不在带身份或租户结果的 Publisher 上跨请求 cache/share。业务允许缓存时使用包含授权范围的缓存键和明确失效规则，不能将认证上下文本身缓存。
7. 请求结束、取消、错误或重试后，父/兄弟订阅上下文不受修改；原生资源清理由框架及明确生命周期处理，不复制旧式 set/clear 到
   doFinally 中模拟线程局部上下文。
8. 如 SDK 或日志组件确需临时 ThreadLocal 桥接，必须是明确登记的最小边界、由框架支持的传播/恢复机制管理；不得用于授权、数据库连接选择或成为业务同步工具的保留理由。
9. 后台 worker、Outbox、定时任务和恢复任务不依赖已经结束的 HTTP SecurityContext。根据可信任务记录显式恢复执行范围，并按业务要求重新核验当前资格与权限。

### 5.3 MySQL、R2DBC 与单数据源

最终使用：

- 使用 Boot 原生自动配置的单 ConnectionFactory/ConnectionPool 管理连接。app 表示原业务数据源职责，物理库名固定为
  arte，沿用现有部署命名；最终不保留名为 app/chlorophyll 的路由或第二个库。
- DatabaseClient 处理现有复杂 SQL；合适的简单对象操作使用 R2dbcEntityTemplate/Repository。
- 使用唯一的 R2dbcTransactionManager，配合 TransactionalOperator 或响应式 @Transactional 管理事务，不再按数据源名称选择事务管理器。

不要求把所有现有 SQL 改成 Repository 派生方法。MyBatis XML 的 SQL、条件更新和索引设计可以按语义迁移，动态
SQL、类型处理、审计字段、分页、生成键与 JSON 映射需要重新实现和验证。

目标只保留一个业务数据源，具体要求如下：

| 项目             | 改造要求                                                                                                                                                      |
|------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 连接池           | 只有一个业务 ConnectionFactory/Pool，上限、超时与关闭生命周期由同一配置管理                                                                                   |
| Bean             | 直接注入 Boot/Spring 提供的 ConnectionFactory、DatabaseClient 和唯一响应式事务管理器；不保留按库名区分的 Bean/Qualifier                                       |
| 平台/AI/文章事务 | 全部使用同一物理数据源；原本要求一起提交的业务、预算、幂等回执和 Outbox 仍在同一事务连接中完成                                                                |
| 旧实现           | 删除 DataSourceConfig 的 chlorophyll 与动态数据源装配，以及 DbContextHolder、DynamicDataSource、MultipleDataSourceHelper、DataSourceSwitchAspect 等实现和调用 |
| 单库业务结构     | 曾绑定 chlorophyll 的保留代码改为 app 单库访问，新环境初始化所需表、索引与种子；退役功能明确登记，不要求导入旧库数据                                          |
| 租户隔离         | 单数据源不改变逻辑租户、工作空间及资源授权；继续保持所有归属条件、行锁、审计与访问控制                                                                        |

本次按新环境单库结构初始化，不实施旧物理库合并、历史数据导入或旧环境处置；不增加分库分表、读写分离或动态路由。继续保留的业务能力须有完整的单库实现。

迁移顺序先覆盖身份/授权依赖，再覆盖业务读写；登录/权限仍访问 旧同步 SQL 时，不得宣称请求已全链路非阻塞。

#### 5.3.1 单库结构与空环境初始化

初始化入口固定沿用 deploy/docker-compose.yml 的 MySQL 初始化顺序及 deploy/mysql/sql/arte-current-schema.sql
清单，实施时直接修订这些现有文件，不新增迁移框架：

| 顺序/入口                                        | 单库职责与已有结构依据                                                                                                                                    |
|--------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------|
| deploy/mysql/init/00-create-databases.sql        | 只创建并授权 arte；删除当前额外创建/授权 nip 的部分，应用账户无第二业务库权限                                                                             |
| arte-base-ddl-mysql.sql                          | arte_base_tag、arte_base_tag_relation、arte_base_summary、arte_dw_sticky                                                                                  |
| arte-home-ddl-mysql.sql、arte-home-dml-mysql.sql | arte_home_website_info 与其必要种子                                                                                                                       |
| arte-rbac-ddl-mysql.sql、arte-rbac-dml-mysql.sql | arte_rbac_user、role、menu、menu_operation、relation 表及必要权限种子，实际表名以脚本完整前缀为准                                                         |
| arte-current-schema.sql                          | 按依赖顺序引用 backend/arte-app/scripts 中的平台结构、backend/arte-ai/scripts 中的执行/预算/工具结构、backend/arte-article/scripts 中的文章结构和必要种子 |

已有清单只是结构依据，不代表它已满足本次空环境验收。将本次保留功能需要的最终表/索引/约束收敛到当前初始化入口；消除依赖历史部署状态的
ALTER/补丁链，必要变更合入对应模块的当前建表定义。Compose 挂载、SOURCE 路径、USE arte 和运行账户权限一起核对；不执行旧库导入。

R0 必须从上述脚本、实体/Mapper/Store SQL 和实际调用点生成逐表清单，记录“表名、所属保留功能、建表入口、主键/唯一键、外键或应用级归属约束、访问该表的存储与事务调用链、初始化状态”。当前源码中切点
com.arte.chlorophyll.dao 的声明不证明该业务实现仍存在，须核对实际模块和引用；不存在的目标只删除残留，不凭空补建业务。保留功能未找到对应表或发现同名不同义表时，先解决清单冲突再进入
R2。

映射冻结规则：

- 主键类型、生成方、幂等唯一键、expectedVersion/fencing 条件、逻辑删除及归属条件保持既有业务语义；不能因为换 R2DBC
  重新生成已有业务标识或移除索引/约束。
- 时间列逐项区分 Instant、带时区业务时间和本地日期；数据库/连接会话时区与 Java 映射必须一致并用跨日/往返样本验证，不能把所有列统一改成某种类型。
- JSON、枚举、金额精度、可空字段、审计字段、分页排序和生成键读取，按实际 DDL 与旧映射逐项固定。读接口未找到为
  Mono.empty；影响行数必须发出一个数字，零行不是 empty，业务层按原规则处理冲突/不存在。
- R0 保存逐表清单和样本约定；R2/R4 用 information_schema/SHOW CREATE TABLE 对照实际库，并以真实 MySQL
  执行读写、约束冲突和事务验证。初始化缺表、种子错误、SOURCE 文件缺失或 SQL 失败都阻止进入对应阶段，不能忽略错误继续启动。
- 空环境初始化成功后再次运行，须明确检测已初始化并拒绝或按已声明的幂等语义完成；不得自动清空运行数据。初始化可重复验收不等于反复导入历史升级脚本。

### 5.4 响应式事务与现有协作契约

PublicTransactionRunner 当前包含 required、readOnly、resource、markRollbackOnly 等同线程约束，不能只把返回值机械包成 Mono：

1. 原 PublicTransactionRunner 原位迁移为下方 Mono 契约，底层委托 Spring TransactionalOperator；不再增加另一套平行事务 SPI
   或事务引擎。
2. required 仍参与当前实际事务；嵌套服务和实例共享同一事务范围的协作资源，而不是共享某个线程。
3. readOnly 仅允许在当前没有事务的入口调用，建立独立、readOnly、REPEATABLE_READ 的一致快照；已有任意事务时直接报错，不挂起外层事务再申请连接。此规则来自
   旧同步实现 PublicTransactionRunner.readOnly 的现有检查，纠正本文此前将它表述为 REQUIRES_NEW 的不准确之处。只读 flag
   不能单独视为数据库已禁止写入，保留写门控检查。
4. resource 绑定真实响应式事务生命周期、物理工厂和挂起/恢复状态；事务提交、回滚、取消后清理。
5. markRollbackOnly 作用于真实事务；业务捕获异常后也不能继续提交已标记回滚的事务。
6. 同一事务连接上的依赖 SQL 顺序组合，默认使用 flatMap/concatMap；不对同一事务任意并行 Mono.zip/flatMap (concurrency)。
7. 所有 SQL 通过同一受管理 ConnectionFactory 取得连接；不得在事务回调内部重新创建池或绕开 Spring 连接绑定。
8. 权限复核、版本比较、业务写入、预算分录、幂等回执和 Outbox 在原本要求的同一事务中完成。
9. 不把 Redis/ES/模型等待放入数据库事务。领取任务提交后再外呼，外呼完成后用短事务条件确认。
10. 事务异常或取消触发回滚；成功回执必须在提交已成功后对外可见，验证提交失败不会先向 HTTP/MCP 返回成功。
11. 事务内不用 subscribe、block、toFuture ().get 或新线程逃逸；异步 after-commit 投递改为同库 Outbox。

示意组合：

```java
// 原子工作包含业务变更、回执和 Outbox；只由入口订阅。
Mono<Void> write = updateWithExpectedVersion(command)
        .switchIfEmpty(Mono.error(new IllegalStateException("Missing affected-row result")))
        .flatMap(changed -> requireExactlyOne(changed))
        .then(saveReceipt(command))
        .then(saveOutbox(command));

// 完成事务后再读取/返回已提交回执，避免提前公布成功。
return appTransactionalOperator.transactional(write)
        .then(readCommittedReceipt(command.idempotencyKey()));
```

上例中的方法均为拟迁移后的响应式方法。重试必须基于幂等键和确定的数据库提交状态，不对整条“数据库 + 模型外呼”链路笼统 retry。

目标接口保留原有职责与名称，所有状态查询均在订阅时读取实际 Spring 事务：

```java
interface PublicTransactionRunner {
    <T> Mono<T> required(Supplier<? extends Mono<T>> work);
    <T> Mono<T> readOnly(Supplier<? extends Mono<T>> work);
    Mono<Boolean> isTransactionActive();
    Mono<Boolean> isReadOnly();
    Mono<Void> requireActive();
    Mono<Void> requireWritable();
    <T> Mono<T> resource(Object key, Supplier<T> factory);
    Mono<Void> markRollbackOnly();
}
```

| 契约                                               | 成功、缺失与错误规则                                                                                                                                                                               |
|----------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| required                                           | 无事务则创建，已有本工厂的可写事务则参与；已有只读事务或不匹配工厂则拒绝。work 只在订阅时调用一次；Mono.empty 是正常无结果，错误传播并标记真实事务回滚；调用方捕获嵌套错误也不能清除 rollback-only |
| readOnly                                           | 事务外建立独立 RR 快照，已有事务报错；不能取得写门控。按真实 MySQL 验证多次读取的一致性，不引入嵌套 REQUIRES_NEW                                                                                   |
| isTransactionActive / isReadOnly                   | 发出一个 Boolean；事务外均为 false，不用 empty 表示 false，不读同步 Holder                                                                                                                         |
| requireActive / requireWritable / markRollbackOnly | 成功为 Mono<Void> 完成；无实际事务报错，只读事务不能 requireWritable；回滚标记落在 Spring 管理的实际事务状态/连接资源上，不另存一个布尔值冒充                                                      |
| resource                                           | 仅在实际事务中取得同 key 的共享协作对象；factory 只允许非阻塞本地构造且结果非 null。重复/嵌套 required 共享，事务完成清理；事务外、空 key/结果及工厂错误均传播错误                                 |

required 参与外层事务时，方法完成只代表本段完成，最终成功回执仍由最外层提交边界控制。该 SPI
创建的最外层事务必须在提交成功后才向下游发出业务成功值；最多暂存一个 Mono 结果，不缓存 Flux
或在事务内流式发布成功。取消触发回滚请求；取消与提交竞态时不能承诺取消已撤销提交，须按幂等键查询最终回执，禁止据取消信号盲重做。

上下游迁移清单按“入口 → 应用服务 → PublicTransactionRunner → 平台/AI/文章存储 → 唯一 ConnectionFactory”登记；原
resource、requireWritable、markRollbackOnly 和同步配置快照的每个调用点都必须组合到返回链上。R2
出口要求这些签名及行为的跨模块契约测试通过，不能保留同名同步门面偷偷 block。

连接预算按 8.8 统计完整事务持有时间和后台并发。本次 readOnly 禁止事务内调用，required 复用原连接，因此不会为这两个 SPI
引入额外嵌套连接；须用小池和并发测试证明只读嵌套在申请第二个连接前失败。逐项审查其他 @Transactional 传播配置；若现有业务确需
REQUIRES_NEW，则单独登记其连接峰值和并发准入，未完成预算/饥饿测试不能发布，不靠新增池解决。

### 5.5 Redisson 4.8.0：客户端、缓存与非阻塞访问

#### 5.5.1 单实例、双视图、统一生命周期

从 WebConfig 拆出独立 RedisConfiguration，保留当前 JsonJackson3Codec/SerializerFactory 的兼容策略：

```java
@Configuration(proxyBeanMethods = false)
class RedisConfiguration {
    @Bean(destroyMethod = "shutdown")
    RedissonClient redissonClient() throws IOException {
        Config config;
        try (var input = new ClassPathResource("redisson.yml").getInputStream()) {
            config = Config.fromYAML(input);
        }
        config.setCodec(new JsonJackson3Codec(
                SerializerFactory.buildJsonMapperWithTypeProperty()));
        return Redisson.create(config);
    }

    @Bean(destroyMethod = "")
    RedissonReactiveClient redissonReactiveClient(RedissonClient client) {
        return client.reactive();
    }
}
```

说明：

- 配置解析与客户端创建属于启动边界；请求链路不做配置文件读取。
- 两个 Bean 共享同一个客户端；reactive 视图不单独 shutdown，避免重复关闭。
- 大部分业务只依赖 RedissonReactiveClient。保留 RedissonClient 不代表允许同步网络访问，仅为拥有生命周期或使用个别异步 API。
- 不同时启用另一个 Starter 的自动客户端，也不为每个缓存/服务调用 Redisson.create。
- 新环境统一 key、codec、TTL 和 Lua 语义，验证目标版本写入、读取、过期和重启恢复；不要求读取旧部署缓存或新旧节点混部验证。

#### 5.5.2 调用改法

| 当前用法                             | 目标改法                                                  |
|--------------------------------------|-----------------------------------------------------------|
| RBucket.get/set、RMap.get 等同步方法 | RBucketReactive/RMapReactive 返回的 Mono                  |
| evalAsync 后 Future.get              | Reactive Script；或 Mono.defer 内创建 Future 并非阻塞适配 |
| Future.join/get、同步 await          | 删除等待，使用 flatMap/then/timeout                       |
| Mono.just(syncCall())                | 替换为真正响应式 API；同步计算按边界延迟执行              |
| KEYS/全量收集所有 key                | 有界 SCAN、分批删除和明确前缀作用域                       |
| 每条数据独立往返                     | 适合时使用有界批次、Lua 或原子 Redis 命令                 |
| get 与 expire 两次独立调用           | 按业务需要使用原子带 TTL 写入/脚本，避免竞态              |
| Pub/Sub 监听器执行数据库或阻塞操作   | 只投递有界通知；后续响应式读取与耐久重放                  |

已有异步 API 通过 Mono.fromCompletionStage/fromFuture 适配可以构成非阻塞链路；要求调用延迟至订阅、处理取消及完成后状态，不要求为更换接口名称重写正确实现。

#### 5.5.3 缓存契约

本节于 2026-11-19 对照 Cache、CacheableDataSource、CacheManager、RedissonCache 及 RBAC
调用方复核。原先只有五个方法的示例不能覆盖现有契约；本次保留必要业务能力，修正空值、错误、事务和并发语义，不照搬原实现缺陷。以下是实施要求，尚未修改业务代码或完成真实
Redis 验收。

**能力覆盖与接口**

| 原有能力                     | 响应式处理                                                                                              |
|------------------------------|---------------------------------------------------------------------------------------------------------|
| get、multiGet                | 保留单值/批量读取；便利读取只返回非空命中值，底层 lookup 明确区分命中、负缓存和未命中                   |
| 默认 TTL 的 put、multiPut    | 保留；每个键的值与 TTL 一起原子写入，批量操作限制条数、字节和在途数量                                   |
| 显式时间单位的 put           | 改为 Duration；永久保存改为明确的 putPersistent，不以非法或零 TTL 隐式表示                              |
| evict、multiEvict            | 保留，返回实际删除结果；不存在不是异常，连接失败必须是异常                                              |
| evictByPattern、clear        | 保留必要的命名空间清理能力；模式删除仅为受控管理操作，clear 只清当前 cacheName，绝不清整个 Redis 数据库 |
| exists、expire、getExpire    | 保留；存在性不是业务实体存在性，剩余 TTL 仍为毫秒，-1 为永久、-2 为不存在                               |
| 单值/批量回源                | loader 改为 Mono；仅真正未命中才回源，负缓存不回源，错误不冒充未命中                                    |
| putAndUpdate、evictAndDelete | 退役通用 Consumer/BiConsumer 写库回调，写库与提交后失效由应用服务和 Spring 响应式事务编排               |
| 管理器、类型注册、配置和统计 | 保留必要注册与查询能力；本地元数据操作可同步，包含 Redis I/O 的销毁、清理和统计必须响应式               |

拟新增以下最小适配契约，底层直接委托 Redisson 4.8.0，不另建缓存引擎：

```java
// Hit 的 value 必须非 null；Negative 表示已确认的数据不存在，Miss 表示没有缓存记录。
sealed interface CacheLookup<V> {
    record Hit<V>(V value) implements CacheLookup<V> {}
    record Negative<V>() implements CacheLookup<V> {}
    record Miss<V>() implements CacheLookup<V> {}
}

interface ReactiveCache<K, V> {
    Mono<CacheLookup<V>> lookup(K key); // 总是发出一种状态，故障则 onError
    Mono<V> get(K key);                 // Negative/Miss 均为 Mono.empty()，只作便利读取
    Mono<Map<K, CacheLookup<V>>> multiLookup(Collection<K> keys);
    Mono<Map<K, V>> multiGet(Collection<K> keys); // 只含非空命中值
    Mono<V> get(K key, Function<K, Mono<V>> loader);
    Mono<Map<K, V>> multiGet(
            Collection<K> keys, Function<Collection<K>, Mono<Map<K, V>>> loader);
    Mono<Void> put(K key, V value);     // 使用该缓存的 defaultTtl
    Mono<Void> put(K key, V value, Duration ttl);
    Mono<Void> putPersistent(K key, V value);
    Mono<Void> putNegative(K key, Duration ttl);
    Mono<Void> multiPut(Map<K, V> values); // 每键原子，整批不承诺全有或全无
    Mono<Boolean> evict(K key);
    Mono<Long> multiEvict(Collection<K> keys);
    Mono<Long> evictByPattern(String logicalPattern); // 当前命名空间内的管理操作
    Mono<Long> clear();
    Mono<Boolean> exists(K key);
    Mono<Boolean> expire(K key, Duration ttl);
    Mono<Long> getExpire(K key);        // 毫秒；-1 永久，-2 不存在
}
```

方法返回的 Publisher 在订阅时才发起 I/O，不自行 subscribe，不在旧同步接口里 block。multiLookup
对每个去重后的请求键返回一种状态；批量便利读取忽略未命中和负缓存，无顺序保证。空集合返回空结果/零计数，null 集合、null 键和值、非法
TTL 明确报错。TTL 至少为 1ms，转换时校验溢出；读取默认不续期。exists 对实际存在的负缓存也返回 true。

单键写入使用带 TTL 的原子命令；批量可用受控并发或异步批处理发送多个带 TTL 写入，不能先 MSET 再逐键
EXPIRE，也不能把流水线当成整批事务。部分失败必须对调用方可见，幂等重试及补偿按业务决定。删除/超时不代表先前写命令一定未执行，不能据此推断数据库状态。

**空值、回源和错误**

1. Redis 中保存明确的、带格式版本的缓存记录，区分 VALUE 与 NEGATIVE；不使用业务字符串或特殊 ID 作为空值哨兵，不向 RBucket 传
   null。反序列化校验记录格式、类型和非空值，编码失败/损坏记录作为可观测异常处理。
2. 原 allowNullValues 改为明确的 cacheMissing 策略。只有权威查询确认“不存在”才允许短 TTL
   负缓存；超时、异常、权限过滤和未完成分页不能推断实体不存在。负缓存必须包含相同租户/工作空间/查询范围，实体创建成功后也需失效。
3. 原 CacheableDataSource 的读回源能力合并到 ReactiveCache 的两个 loader 重载，调用方迁移后删除旧接口，不增加平行回源抽象。单值
   loader 的 empty 表示确认不存在，错误保持错误；批量 loader 仅查询真正 Miss 的键，返回值不得含请求范围外键或
   null。只有完成的权威批量查询才可将缺项写为负缓存。
4. 使用 lookup 判定 Miss 后，通过 Mono.defer 调用 loader；不可对便利 get 直接 switchIfEmpty 回源，否则 Negative
   也会穿透。没有负缓存需求的独立场景才可使用 get + switchIfEmpty。
5. 每次订阅的单键加载不因捕获 loader 异常、解锁失败或写缓存失败而隐式再次执行
   loader。仅在缓存读取失败且该业务明确允许时降级回源；错误恢复范围限定为缓存操作，不能包住整条链而重复数据库查询。普通展示缓存写入失败可明确降级并记录指标，不能全局吞异常。
6. 热点同键合并必须有键数量、等待者数量、总并发、超时和清理上限，不永久缓存 Mono 或错误；锁失效、等待超时或取消后不无条件放开所有请求直查数据库。跨实例锁的
   owner、租约和迟到释放遵循 5.5.4；锁只减少重复加载，不能独自保证回源结果是最新版本。

**数据库写入与一致性**

数据库仍为权威状态。原 putAndUpdate 的 BiConsumer 无法表达“更新返回 false/影响零行”，也无法感知外层事务是否已提交，因此不保留这种通用双写助手：

- 应用服务检查实际业务成功条件；失败、零行、版本冲突、回滚和取消均不能把输入 DTO 写成已生效缓存。
- 业务变更和缓存失效 Outbox 写入同一个数据库事务；事务确认提交后执行失效，失败由 Outbox 幂等重试。需要请求内尽快失效时，仍保留耐久重试依据，不用脱离主链的
  subscribe。
- 默认失效后回源，不直接缓存可能缺字段的更新参数。清理用户、角色、菜单、操作权限及其派生结果的依赖关系，不能只删除被更新实体自己的一个键。
- 提交后删除和 Outbox 只能提供可靠的最终失效，仍存在“旧查询在删除后回填旧值”的竞争。本次采用下方“普通展示允许有界陈旧，安全决策直接复核权威数据库”的基线，不新增缓存版本栅栏或条件写接口；不能把延时双删或缩短
  TTL 当成强一致。
- 登录撤销、权限及预算门控不得仅信任可能过期的缓存。需要即时生效的决策必须复核数据库当前资格/权限或权威版本；依赖故障返回明确错误并拒绝放行，不能以
  stale 值、空集合或 exists=false 当作成功依据。这是在维护现有安全语义，不预设后续认证功能的实现。

本次一致性选择直接固定，不再让各调用方自行选择：

| 缓存/键                                     | 数据及失效范围                                                                                                                               | 一致性与故障策略                                                               |
|---------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------|
| userCache / 数据库确认的 userName           | 全局账号事实和现有 RBAC 展示投影；用户资料、角色/菜单/操作绑定或账号名称变更使 userCache 失效                                                | 展示可回源；鉴权重新查当前账号与权限，缓存中的 id/创建时间不能替代账号资格核验 |
| roleCache / roleCode                        | 角色及其菜单/操作投影；角色或角色关系变更使 roleCache、userCache 失效                                                                        | 仅用于展示/候选读取，当前权限决策不使用其陈旧值放行                            |
| menuCache / menuCode                        | 菜单；菜单/层级/状态变更使 menuCache、roleCache、userCache 失效；影响关联操作时同时失效 menuOperationCache                                   | 停用后的授权由数据库当前有效关系决定，不能等缓存 TTL 才生效                    |
| menuOperationCache / 唯一菜单编码与操作编码 | 缓存键由菜单编码长度、菜单编码和操作编码组成。权限判断继续使用现有 authority。操作或绑定变更使 menuOperationCache、roleCache、userCache 失效 | 带其他条件的查询直读数据库。重命名时清理整个命名空间，覆盖原键和新键           |

上述缓存只包含现有全局 RBAC 实体/投影；租户或工作空间派生结果不能塞进全局键。默认负缓存关闭，确有不存在查询压力时才按测量开启短
TTL；即使开启也不参与授权拒绝/放行的权威判断。defaultModelConfigCache 目前只有枚举声明的线索，R0 核对全部引用；无使用则删除残留，不为其新增业务能力。

普通展示写入有限 TTL，禁止 putPersistent；loader 有总期限，超期结果不回填。允许的陈旧上界按“回源总期限 + TTL”保守预算，在 R3
冻结并用暂停旧查询测试验证；超出既有业务可接受陈旧范围则缩减期限或绕过该缓存，不新增版本框架。账号/权限/预算安全决策调用既有权威服务，R2/R4
将该服务迁移为 R2DBC；其中资格/关系检查与业务写入原本要求原子时仍在同一事务，不能先用展示缓存得到允许结论。

失效事件复用现有 PublicEvent/PublicOutboxStore 与同库投递机制，PublicOutboxStore.append 原位改为 Mono<Void> 并由应用事务组合，禁止
fire-and-forget。目标事件固定为 CACHE_INVALIDATE、schemaVersion=1；id、CommandScope、occurredAt 和 version 沿用现有事件契约，version
不是新建的缓存版本。attributes 仅使用白名单 cacheName、operation=CLEAR、cacheScope=GLOBAL_RBAC，不携带
DTO、Token、正文或原始缓存值。CommandScope 仍为真实命令范围，不能用空范围伪造权限；消费者只能操作上表固定缓存命名空间，不能根据外部输入清任意
Redis key。

本次优先采用上表规定命名空间的有界 clear，避免在写事务中全量展开关联用户。一次变更为每个受影响 cacheName 写入一个事件，重复
id 同内容幂等、不同内容报错；消费者使用同名缓存句柄分批 SCAN/删除，整轮成功才确认该事件，失败/取消保持可重试。重复或迟到失效最多造成额外
miss，不能写回旧值；不把 SCAN 清理宣称为原子操作。R3 实测其缓存未命中放大量与追平时间；若不满足已冻结容量，只能在相同
evict/multiEvict 接口内改为能证明完整覆盖的键级失效并重新验收，不增加第二套消息/缓存体系。

**配置、管理器和 Spring 边界**

- 拟新增由 @ConfigurationProperties 绑定并校验的 Duration 配置，例如
  cache.default-ttl=60s、cache.negative-ttl=5s、cache.cache-missing=false；这些是新环境起始配置，实际各缓存 TTL 在 R0/R3
  明确冻结。当前 cache.default.expire=60000 被实现按“秒”读取，实际为 16 小时 40 分钟，不能擅自解释为 60 秒或 60,000 毫秒。
- 删除未生效的 maxSize、serializerType、enableStats 配置，或为确需保留的选项提供实际实现与验收；不得声称 max-size=65536
  已限制现有 RBucket 总数。当前统一 JSON codec 的方案不保留无效的多序列化器选择，统计改由明确的 Micrometer 指标和受控管理查询提供。
- 缓存描述包含不可变的名称、键/值类型、键编码、codec/记录格式版本和 TTL 策略。同名不同类型或配置在启动/注册时拒绝，不能仅按名称
  unchecked cast，不能 createCache 静默替换已注入 Bean 的实例；已有 userCache、roleCache、menuCache、menuOperationCache
  等注入点统一迁移。
- prefix/cacheName 固定或严格校验，业务键采用无歧义、稳定编码并包含必要授权范围。管理模式只能匹配当前命名空间的逻辑键，命名空间不能携带未转义的
  Redis glob 元字符；不接收业务请求任意指定完整 Redis 模式。
- clear/模式删除使用游标扫描与有界批次，处理重复扫描、超时、取消和部分失败，不全量
  collectList。扫描期间并发新增/重建的键不保证被清除；要原子失效整个命名空间时，另设明确的代际协议，不能宣称 SCAN
  删除已提供该保证。参见 [Redis SCAN 的迭代保证](https://redis.io/docs/latest/commands/scan/)。
- 缓存注册与本地名称查询无需机械返回 Mono；destroyCache 若保留，必须定义先禁止旧句柄写入再清理、失败重试及 Spring
  Bean/多实例生命周期，不能仅从本地 Map 删除。应用运行期默认不动态销毁已注入缓存。统计不能把整个 Redis 数据库 key
  数量冒充本缓存条数，昂贵扫描不进入请求热路径。
- 原 CacheManager 原位迁移：getCache (name,keyType,valueType) 返回本地 ReactiveCache<K,V> 句柄，getCacheNames 返回本地
  Set<String>；显式 createCache 必须同时给出键/值类型与 CacheConfig 并校验重名，禁止无类型覆盖。getStats 改为 Mono<Map<
  String,Object>>；若保留 destroyCache 则为 Mono<Void>，遵守前述生命周期；启动阶段沿用现有 CacheTypeRecord 注册，不新增通用管理器层。
- Spring Bean、配置校验、响应式事务及可观测能力直接使用框架。Spring @Cacheable 支持响应式返回值适配，但不能据此认定具体缓存提供者非阻塞，也不能代替本节的逐键
  TTL、批量和事务一致性契约；适用场景可以复用，必须验证底层实际异步读取/写入。参见 [Spring 缓存与响应式返回值](https://docs.spring.io/spring-framework/reference/integration/cache/annotations.html)。

**现实现问题与必须修复项**

下列路径相对仓库根目录，行号为本次静态复核位置；“条件风险”不表示已证实存在外部可利用入口。

| 问题                       | 现有依据与影响                                                                                                                                                              | 改造要求                                                                          |
|----------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------|
| 负缓存未实现               | RedissonCache.java:277–279、329–334 通过 put(key,null) 试图缓存不存在；当前 Redisson 4.3.0 RBucket 的 set(null) 执行删除，后续读取仍未命中；批量返回还混入 null，结果不一致 | 使用明确 NEGATIVE 记录和短 TTL，读写及批量行为一致                                |
| 异常触发重复回源           | RedissonCache.java:275、297–299，loader 抛异常后 catch 再执行一次；解锁异常也可能导致再次加载；等待锁中断后仍加载                                                           | 缩小恢复范围，loader 异常直接传播，取消不再启动加载                               |
| 数据库更新失败仍写缓存     | RedissonCache.java:344–349 只看回调是否抛错；MenuServiceImpl.java:88–93、MenuOperationServiceImpl.java:81–86 中 updateById 返回 false 仍把参数 put                          | 检查业务结果与提交状态，退役写库双写助手                                          |
| 未提交或过期权限可能可见   | UserServiceImpl.java:248–260 在事务提交前更新角色缓存；MenuServiceImpl.java:105–106 的关联权限失效仍有 TODO；OnlineServiceImpl.java:90–102 会消费用户/角色缓存中的权限      | 完善依赖失效、提交与竞争控制；保留当前账号资格校验，并为权限决策复核权威状态/版本 |
| 批量值与 TTL 不原子        | RedissonCache.java:148–158 先批量写值、再逐键设置 TTL，中途失败可留下永久键，并可能改变并发写入的新值 TTL                                                                   | 每键原子带 TTL 写入，限制批次并暴露部分失败                                       |
| 故障被伪装为不存在/成功    | get/multiGet/exists/getExpire 捕获异常后分别返回 null/空 Map/false/-2；写入删除也吞异常；multiGet(loader) 隐藏加载失败后返回部分结果                                        | 错误通过 onError 传播，显式按业务选择降级；安全判断不放行                         |
| 击穿保护不完整             | RedissonCache.java:266 显式 30 秒租约，慢加载超过租约可重叠；抢锁失败直接回源，批量回源无合并或并发上限                                                                     | 有界准入与合并、明确租约与版本条件，按 5.5.4 处理锁生命周期                       |
| 配置和管理器契约虚化       | maxSize/serializerType/enableStats 未驱动实现；RedissonCacheManager.java:38–60 忽略类型并允许覆盖实例，68–72 先移除再清理，85 统计整个 Redis 数据库                         | 配置与实际能力一致，类型/生命周期校验，明确统计范围                               |
| 键隔离与删除范围的条件风险 | CacheKeyGenerator.java:25–42 拼接任意 toString，未校验名称和 glob；若命名空间可控或类型混用，存在碰撞/扩大模式删除范围的风险，目前未证实外部可控入口                        | 固定命名空间、类型化编码、模式作用域校验与隔离验收                                |

负缓存判断依据为 [Redisson 4.3.0 的 RedissonBucket 源码](https://github.com/redisson/redisson/blob/redisson-4.3.0/redisson/src/main/java/org/redisson/RedissonBucket.java)
，不是仅凭注释推断。上述问题需在 R3 修复，并执行 8.4 的真实服务、竞争和故障测试；本次复核不表示漏洞利用已复现或问题已修复。

#### 5.5.4 分布式锁、Lua、Stream、Pub/Sub

- 保留锁跨线程的明确 owner 标识；异步链可能切线程，不能默认使用当前 Java 线程 ID。
- 获取/使用/释放通过资源生命周期组合，覆盖成功、异常、取消和超时；usingWhen 不能替代“获取超时但 Redis 随后成功授锁”的竞态处理。
- 租约时长、续租、释放失败有指标；不无条件 forceUnlock，也不把释放失败全部静默吞掉。
- 数据库版本/租约 token/fencing 是最终写入依据；Redis 锁失效后迟到任务不能继续确认业务结果。
- 预算、幂等、恢复操作的权威状态仍在数据库，不能迁移为 Redis 分布式事务。
- Stream 发布维持 eventId 和至少一次投递；发送成功后条件确认数据库 Outbox，失败重试不产生重复业务效果。
- Pub/Sub 保留断线重订阅、代际检查与监听器 ID 清理；不能把 Pub/Sub 作为耐久事件唯一来源。
- Redis Cluster Lua 保留同槽 key 设计；原子脚本更换 API 后校验参数编码、返回类型、TTL 和并发竞争行为。
- 关闭单个广播组件只移除其监听器，不关闭共享客户端。

### 5.6 Elasticsearch 9 响应式链路

#### 5.6.1 依赖与装配

- 使用 Boot 配套的 Spring Data Elasticsearch 6.1.2、Java Client/Rest5Client 9.4.8。
- 优先通过 Spring Boot 自动配置或 Spring Data ReactiveElasticsearchConfiguration 装配；二选一，不重复创建客户端/连接池。
- 业务注入 ReactiveElasticsearchOperations 或 ReactiveElasticsearchClient，不再注入同步 ElasticsearchClient。
- 删除当前把 Accept/Content-Type 强制改为 application/json 的跨主版本拦截器，保留客户端正常的版本协议头。
- 同步 Rest5Client.performRequest 改为响应式操作；底层没有对应高层 API 时，使用受控异步 transport 并适配
  Mono，不以线程池包装同步客户端作为最终方案。
- 响应式 ES 底层可以使用官方 Apache 异步 HTTP transport；全链路非阻塞不要求所有组件都使用 Netty。

#### 5.6.2 搜索和索引逻辑

1. 保留 SQL 权威过滤、公开投影与权限复核；ES 命中不能直接授予资源访问权限。
2. 查询、PIT 创建/续期/关闭、search_after、bulk、索引检查、别名切换和删除均迁移为异步组合。
3. bulk 批次同时限制条数、字节和在途请求；逐条处理失败，不把 HTTP 200 等同于全部 item 成功。
4. 超时/取消关闭 PIT、释放响应体和本地资源；PIT 过期按既有游标契约处理。
5. 保留 IK、元数据筛选、全文/向量混合、权重、高亮区间、公开文章与对话搜索的语义。
6. 迁移检查 mapping、dense_vector 维度/相似度、默认向量存储行为、分析器、排序与查询结果；本地嵌入模型升级另立批次，避免同时更改向量空间。
7. 避免把全部索引文档加载到内存。重建使用数据库游标/有界分页、背压 bulk 与可恢复进度。
8. 认证、TLS、代理、连接上限、请求超时和响应大小继续受控；不通过关闭证书验证来适配新客户端。

#### 5.6.3 ES 9 新环境初始化

直接部署 ES 9.4.9，安装匹配 IK，创建模板、索引、mapping 和别名，应用直接连接新集群。MySQL、Redis、ES
使用新环境配置与存储，不以旧环境、旧数据卷或旧索引为初始化来源。

- ES 与 IK 必须版本匹配；构件不可用时重新核定 9.x 基线并验证后发布，不静默更换分析器。
- Kibana 如启用，直接部署与 ES 服务端匹配的版本。
- 用新环境测试/种子数据验证数量、摘要、全文、向量、权限、mapping 和索引代际，不只检查连通性。
- 正常投影构建使用本环境数据库和 Outbox，保留有界批处理、幂等及失败重试；这些是新系统运行能力，不是历史数据迁移。
- 故障时停止相关流量或任务，修复配置/代码后重新部署并验收；可重建索引从本环境权威数据恢复。
- 不设计 ES 8→9 原地升级、旧集群同步切流、迁移窗口追平、旧集群保留或跨环境回退。

### 5.7 MCP：项目默认异步，使用官方结构

最终固定：

- spring-ai-starter-mcp-server-webflux，版本 2.0.2，由 Spring AI BOM 管理。
- spring.ai.mcp.server.type=ASYNC。
- spring.ai.mcp.server.protocol=STREAMABLE。
- 服务启用开关、名称和端点可以配置；不新增 SYNC/ASYNC 产品开关。

三者分别决定 HTTP 传输、Java 执行模型和协议，不能仅替换 Starter 后省略 type。Spring AI 默认 SYNC。

具体改造：

1. ArticleKnowledgeMcpTools 的方法改为 Mono<原有业务 DTO>，上下文改为 McpAsyncRequestContext。
2. 工具适配层只做身份提取、参数转换和应用服务调用；不在工具类重复实现数据库事务、权限或预算逻辑。
3. Spring AI 的 ASYNC 扫描会过滤非响应式返回方法，因此工具必须整体迁移，并通过 tools/list 验证全部预期工具。
4. 当前 McpServerConfiguration 的 MVC Transport 替换为官方 WebFlux 对应实现。优先使用目标版本提供的定制扩展点；必须自建
   Bean 时，完整应用 endpoint、消息限制、会话等属性并验证自动配置退让，避免配置文件与实际路由不一致。
5. Transport 从经过 Spring Security 认证的响应式 Principal 提取 Authentication/可信 actor，放入 McpTransportContext；不把原始
   Authorization/Host 字段视为已认证身份。
6. 应用服务接收 TrustedActor、Scope 和业务参数，不接收 McpAsyncRequestContext，保持 HTTP/MCP 复用。
7. Streamable HTTP 的 GET/POST/DELETE、会话、协议版本和 Origin 规则按实际启用能力测试；如配置
   disallow-delete，则验收其明确拒绝而非无条件要求 DELETE 成功。
8. ASYNC 不改变工具业务含义，不把同步客户端排除在外。客户端与服务端通过 MCP 协议协作，Java 侧同步/异步实现无需一致。
9. 一个工具通常返回 Mono<DTO/CallToolResult>；不假定 Flux 返回值自动等于 MCP 协议级逐 token 输出。通知、进度和流式结果按官方协议与版本能力单独验证。
10. 项目主动调用外部 MCP 的 McpStreamableHttpTransport 是客户端方向，不受 server.type 控制。保留连接隔离、Schema
    验证、协议协商、授权与预算，不盲目合并到服务端自动配置。

临时阻塞服务迁移时可以在受控 Scheduler 上延迟执行，但最终业务数据链路必须迁移到响应式存储，不能永久依赖 Mono.fromCallable
包住整段 旧同步 SQL。

### 5.8 模型 HTTP、文件上传下载与本地计算

- 保留 HttpConnectionRuntime/WebClient 的连接隔离、出口限制、凭据边界、响应大小、租约及取消控制。切换服务端不重建另一套不受控模型客户端。
- AI HTTP 连接池、ES transport、Redisson 可以各自持有事件循环；分别设定生命周期和资源预算，不为“统一 Netty”强行共享所有池。
- ArticleRemoteImages 等改用 WebClient 时保留原有 SSRF、DNS/目标地址固定、重定向和协议校验，不能为了复用客户端删除这些约束。
- 上传使用 FilePart/PartEvent、下载使用 Flux<DataBuffer>/DataBufferUtils；按现有业务上限流式处理，保留分块、校验、授权、范围请求与中断清理。
- 全部响应体都须消费或释放，取消后释放 DataBuffer、临时文件和远端连接；禁止以提高全局 codec 上限承接大文件。
- 七牛 SDK 若能用真正异步 API，适配并测试取消、回调与响应体；否则保留最小有界隔离或按官方协议实现受控 HTTP。升级 SDK
  不能直接算作非阻塞完成。
- 本地 embedding/ONNX、PDFBox、验证码、图片和 BCrypt 使用独立有界执行资源，按任务类型分别限制线程、队列、并发、超时及拒绝策略。
- 事件循环中不执行文件 I/O、压缩/PDF 转换、长时间 CPU 计算或同步 SDK 调用。小型普通 DTO 映射无需全部切线程。

#### 5.8.1 AI 执行、取消和预算的迁移判定

本次不重设计状态机。权威依据为现有
Invocation.State/canTransitionTo、Attempt.State/Dispatch、BudgetReservation.State、InvocationBudgetState，以及执行存储的
expectedVersion、fencingToken、结果/回执和预算分录约束；相关源码位于
backend/arte-ai/src/main/java/com/arte/ai/pojo/execution/ 与 pojo/budget/。现有测试作为迁移清单输入，不能因更换存储而删去
UNKNOWN、审批或恢复分支。

| 场景与注入位置                                          | 必须保持的状态/回执                                                                                                                                               | 预算与重试判定                                                                                     |
|---------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------|
| 观看断开、慢消费者关闭或观看期限到达                    | 仅结束本次观看，不写执行取消、不改变 Attempt 领取归属；重连按游标读取                                                                                             | 不据此释放预留、结算或重新调用模型                                                                 |
| 在 Dispatch.NOT_STARTED 前停止                          | 按现有取消门控条件提交 CANCELLED，终态回执最多一个；证明未发送外呼                                                                                                | 对已持有预留按现有规则幂等释放；无预留保持 NOT_RESERVED；不得再次派发                              |
| 已标记 MAY_HAVE_EXECUTED 后停止/断网/超时，远端结果不明 | 记录实际取消/超时事实；确定性未知使用 UNKNOWN，禁止用本地连接关闭证明远端未执行                                                                                   | 保持预算待核对，按已有账本进入/保持 PENDING_RECONCILIATION；不自动释放，不自动重发该未知调用       |
| 停止与完成交错                                          | 用现有 Reactor Sinks/测试门控控制两个提交顺序，不阻塞事件循环；以实际先成功的版本/租约条件提交为准，另一方读取最终回执，不覆盖既有终态；原有 UNKNOWN 核对路径除外 | 相同结算/释放依据最多入账一次；费用不明继续待核对，不以取消抢占“零费用”                            |
| 模型已返回，结果/账本/终态提交失败                      | 不把模型流完成或内存结果当成 SUCCEEDED；事务确认失败则无部分业务提交，提交结果未知先查耐久回执                                                                    | 可重试幂等保存/确认；不得因保存失败重做模型外呼。未具备持久化结果证据时按既有恢复/UNKNOWN 契约处理 |
| Worker 重启、租约过期、重复消息或迟到回调               | 旧 fencing/version 不能确认结果；只有有效领取者按既有恢复规则推进                                                                                                 | 不重复预留/结算；UNKNOWN 仅按现有远端证据核对收敛，禁止重开执行                                    |
| 工具等待审批与审批后派发                                | 通过现有 HTTP 审批入口验证等待时无有效派发、同键决定重放返回原回执、批准后同一子调用由 Worker 派发并推进原 Run 至终态                                             | 核对 Attempt、Outbox、工具副作用和预算记录；重订阅或决定重放不得再次派发                           |

AI 工具审批使用现有 HTTP 入口。MCP 按已注册的文章搜索、版本读取、集合列表和编辑预检工具验收，审批场景以 HTTP 和实际 Worker
为验收边界。

使用现有 JUnit/Reactor 测试设施和可控 HTTP 测试端点，在“发送前、标记可能发送后、收到结果后、数据库提交前/确认后”分别注入异常、取消和重启；同一场景同时检查
Invocation、Attempt、回执、结果、账本、Outbox 和外呼计数。真实 MySQL 的提交与竞争测试不可由 Mock 代替；可控模型端点只验证协议/竞态，真实供应商取消与
usage 返回能力需单独记录，未实测不得宣称供应商已停止执行或已确认最终费用。

#### 5.8.2 允许的同步边界与验收口径

仅本地 embedding/ONNX、PDF/图片/密码计算、文件操作和目标 SDK 缺少可用非阻塞 API 的最小调用可登记例外；数据库、Redis、ES 和已有
WebClient HTTP 不允许借此保留同步数据访问。每项登记调用点、所属既有 Scheduler/执行资源、并发/队列/字节上限、任务期限、拒绝及关闭行为，R6
前实测冻结；不为每个方法新增线程池。

未开始任务取消后移出等待队列；运行中的不可中断 SDK/本地任务在实际结束前仍占用容量，不能因 Mono.timeout 就计为已释放。仅在
SDK 确认支持时传播中断/取消，结果未知按原业务契约处理。验证资源饱和时及时拒绝、事件循环仍能服务其他请求、后台真实任务数不随超时持续增长；不承诺所有同步工作都可强制终止。

PDF 工具使用独立的 `pdf-work` 弹性调度器，最多 2 个执行工作位，每个工作位最多 2 个等待任务。Spring 的 multipart Part
解码器使用独立的 `multipart-io`，2 个文件 I/O 工作位，每个工作位的队列上限为 6 ×（Reactor 默认并行清理任务数 + 4）。HTTP
层最多同时接入 6 个 multipart 请求，超额在订阅请求体前返回 HTTP 503；正常及异常结束时，Spring 清理完 Part 后归还名额，断开时复用
Spring 的取消清理。PDF 调度拒绝仍返回 HTTP 503，输入维持每次请求累计 10 MiB 上限，运行中的 PDF 任务由原 `finally`
在退出后清理工作文件。饱和与取消实测见 §8.8。

## 6. 配置调整

### 6.1 HTTP 与上传下载

现有 application.yml 使用 Maven @...@ 过滤和分文件 spring.config.import。迁移保持这一组织方式，部署配置与资源模板同时更新，废弃键不保留为“看起来还有效”的配置。

目标示例：

```yaml
spring:
  main:
    web-application-type: reactive
  webflux:
    base-path: ${ARTE_API_BASE_PATH:}
    multipart:
      max-in-memory-size: 256KB
      max-disk-usage-per-part: 512MB
      max-parts: 32
  http:
    codecs:
      max-in-memory-size: 1MB
```

说明：

- 将 server.servlet.context-path 的有效路径迁移到 spring.webflux.base-path，或由统一网关承担，二选一并保持旧外部 URL。
- 删除 spring.servlet.multipart.* 和 旧数据库组件 Servlet 监控配置。
- 上述大小为示例初值；multipart.max-disk-usage-per-part 不等于业务总请求上限，PartEvent 流式处理也不能依赖此落盘限制。
- 业务层、反向代理、请求累计字节、分块协议、临时磁盘配额和并发上传数共同约束实际上传。每个客户端专用 codec 上限仍在对应连接配置生效。
- Netty 连接数、空闲超时、请求取消与优雅停机使用 Boot 原生属性及 Reactor Netty 扩展；线程数依部署 CPU/压测确定，不复制
  Tomcat 线程参数。

### 6.2 MySQL 单数据源

唯一业务数据源使用以下 Boot 原生属性，连接新环境 arte 物理库：

```yaml
spring:
  r2dbc:
    url: ${ARTE_DB_R2DBC_URL}
    username: ${ARTE_DB_USERNAME}
    password: ${ARTE_DB_PASSWORD}
    pool:
      enabled: true
      initial-size: 2
      min-idle: 2
      max-size: 20
      max-acquire-time: 3s
      max-create-connection-time: 5s
      max-idle-time: 10m
      validation-depth: local
```

ARTE_DB_R2DBC_URL 形式为 r2dbc:mysql://host:3306/arte，凭据不得拼入可输出日志的 URL。上述池大小和超时是待测初值，不是已验证容量；按
8.8 冻结后才能用于发布。TLS、时区、字符集、连接和查询超时根据 MySQL 驱动实际选项显式设置并验证。

单数据源配置清理：

- 仅保留 spring.r2dbc. *；不新增 arte.r2dbc.chlorophyll.*、数据源名称列表或路由键配置。
- 从 application.yml、profile/common.properties、profile/app.properties、测试配置、部署环境与文档中移除
  spring.datasource.旧数据库组件* 及其他第二数据源配置；不要求启动环境继续提供旧库连接和凭据。
- 将原 spring.datasource.旧数据库组件* 的有效连接参数映射到唯一 spring.r2dbc.*；R2DBC 全面接入后删除 旧数据库组件/旧同步
  SQL 残留配置。
- 由 Boot 自动装配一个池、DatabaseClient 和响应式事务管理器；需要定制时优先原生扩展点，不能额外创建另一个同目标连接池。
- 清除按 app/chlorophyll Bean 名区分的注入和事务管理器选择、切换数据源的 AOP/注解及 ThreadLocal。测试夹具、CI 和部署脚本同步修改。
- 应用运行账户仅配置单库所需权限，启动时无旧库网络探测；事务、健康检查、迁移与连接池指标指向同一业务数据库。
- 数据库结构/迁移工具可在独立启动前步骤使用 旧同步 SQL；不把它们重新带入生产业务请求链。

### 6.3 Redisson 配置

继续使用 backend/arte-app/src/main/resources/redisson.yml，配置由独立 RedisConfiguration 装配；新增参数初值示意：

```yaml
threads: 4
nettyThreads: 8
singleServerConfig:
  address: "@redis.singleServerConfig.address@"
  password: "@redis.singleServerConfig.password@"
  connectionMinimumIdleSize: 4
  connectionPoolSize: 32
  subscriptionConnectionMinimumIdleSize: 1
  subscriptionConnectionPoolSize: 16
  connectTimeout: 3000
  timeout: 3000
```

- 示例保留项目 Maven 过滤形式；也可以由运行环境安全绑定配置，但不能假定 Redisson 原生 YAML 自动解析 Spring 的所有占位符。
- 不在文档、日志或提交中写入真实密码；TLS、ACL、集群/哨兵等按实际部署配置。
- 业务 Mono.timeout 的预算与连接/命令超时协调，避免外围先放弃后后台命令无限运行。
- Redis 写入超时可能结果不确定，按幂等/原子操作语义处理，不能对任意 Lua/写入无条件重试。
- 模式扫描、批次、Pub/Sub 缓冲和锁参数均有边界与指标。客户端线程和连接池压测后定值。

### 6.4 Elasticsearch 配置

优先使用 Boot 标准连接属性：

```yaml
spring:
  elasticsearch:
    uris: ${ARTE_ES_URIS}
    username: ${ARTE_ES_USERNAME}
    password: ${ARTE_ES_PASSWORD}
    connection-timeout: 3s
    socket-timeout: 10s
```

对当前自定义 elasticsearch.* 中的 connection-request-timeout、pool、代理、TLS、映射与索引参数逐项处理：

1. 标准连接参数迁入 Boot 属性，删除重复来源。
2. Boot 未直接覆盖的 transport 能力使用 Spring Data/客户端官方定制扩展，不误写成不存在的标准属性。
3. 保留业务查询超时、bulk 限流、索引代际、mapping、IK 词典与搜索策略配置。
4. 如现有定制决定使用 ReactiveElasticsearchConfiguration，则明确使用同一配置对象，不同时启用第二套自动装配。
5. ES 连接与数据库/Redis 连接健康分别记录；不记录凭据或完整敏感查询正文。

部署同步修改 Elasticsearch Dockerfile、compose、Kibana 和镜像构建；镜像使用固定版本和可追溯摘要，不使用 latest 作为验收依据。

### 6.5 MCP 配置

backend/arte-app/src/main/resources/mcp/config/application.properties 的目标形态：

```properties
spring.ai.mcp.server.enabled=${arte.article.mcp.enabled:false}
spring.ai.mcp.server.name=@spring.ai.mcp.server.name@
spring.ai.mcp.server.type=ASYNC
spring.ai.mcp.server.protocol=STREAMABLE
spring.ai.mcp.server.streamable-http.mcp-endpoint=@spring.ai.mcp.server.endpoint@
spring.ai.mcp.server.streamable-http.disallow-delete=@spring.ai.mcp.server.disallow-delete@
```

配置要求：

- type/protocol 由项目确定，不需要每个环境重新选择；名称、启用与端点继续配置。
- 不修改 Spring AI 源码、不自定义同名枚举、不另造 Arte 同步/异步配置。
- 部署者若覆盖为 SYNC，应在启动核查/集成测试中明确失败或阻止发布，不能只看服务启动成功。
- 保留 base-path 与 MCP endpoint 的组合测试，避免重复加前缀或遗漏前缀。
- 自建 Transport 如有必要，必须接收同一属性对象，测试修改端点/DELETE 策略确实影响实际 Bean。

### 6.6 指标、后台任务和清理

- 通过 Spring Boot Actuator、Micrometer 与已有诊断体系记录 HTTP/MCP 时延、首段、池等待、SQL、Redis、ES、Outbox、拒绝和重试。
- 新增资源名和有界调度器名称清晰可辨；不对每次请求创建线程池。
- 记录数据库池使用/等待、Redis 连接/超时/锁释放、ES 在途 bulk/PIT、SSE 活跃/缓冲、临时文件、SDK/推理队列。
- 生命周期停止时先停止领取新任务，处理在途订阅，释放监听器与资源，再关闭共享客户端；有关闭期限与未完成任务恢复策略。
- 不开放未授权的 Actuator 管理端点，也不把高基数字段、Token、正文和凭据加入指标标签。

预算与测量统一使用 8.8 的记录，不另造配置中心或调度框架。现有 Actuator/Micrometer、JFR、JDK 线程/堆诊断、数据库/Redis/ES
原生命令以及测试端点足够完成本次测量，不新增监控或阻塞检测依赖。调度、Outbox、恢复任务逐个登记现有订阅所有者、每次触发是否延迟创建工作、重入限制和停机动作；不强制把所有
worker 改成 @Scheduled 或 @Async。

## 7. 分阶段实施步骤

每阶段完成独立提交和阶段验收；不以一次性替换 POM 作为交付。

### R0：冻结契约和建立基线

已采集的契约、逐表约束、测试发现范围、依赖树与真实服务复现命令见 [R0 基线记录](../../../deploy/tests/reactive-baseline/README.md)。

交付：

1. 保存实际依赖树、关键 API/MCP Schema、配置键和数据源归属；接口清单逐项记录方法/路径、入参、出参、empty/零行/错误、授权范围、幂等及取消行为，原协议用真实样本或已存在契约测试固定，不重复发明字段。
2. 列出所有同步存储/缓存/过滤器/外呼/文件边界，区分请求链路、后台任务、启动期和测试工具。
3. 建立可重复的真实 MySQL 8.4、Redis 7.4、ES 9.4.9+匹配 IK 测试环境；记录硬件、数据集和版本摘要。
4. 按 5.3.1 冻结初始化入口、逐表/映射清单和必要种子，验证 ES/IK 构件及空环境建库/索引；建立故障修复后的重复验收步骤。
5. 按 8.8 固定硬件限制、数据规模、请求构成、现有业务期限和测量方法；未实测的参数标“待测/未冻结”，不能写通过。先给标明假设的资源估算，R2—R6
   实测校准，R7 正式验收前冻结完整容量阈值。
6. 建立“原调用方 → 目标签名/存储 → 所属完整事务链 → 迁移阶段 → 验收用例/命令”的清单；冻结旧测试归类、两类测试预期执行数和可说明的退役项。

出口：静态契约、初始化和阶段清单明确，版本/环境/测量可复现；有依赖的契约或表尚未明确则不得进入对应迁移阶段。容量结果可以保持待测，不阻止不依赖该结果的实现；不得把
R0 出口当成容量已验收。

### R1：统一版本和 Spring 基础装配

- Boot 升至 4.1.2，Spring AI 至 2.0.2，Redisson 至 4.8.0。
- 清除 Jackson 覆盖、旧 ES RestClient、重复 H2 和无用管理项。
- 将旧测试迁移为 JUnit 6 Jupiter，移除 JUnit 4/Vintage 依赖；用例发现数、执行数和跳过数与迁移清单逐项核对。
- 将 Redis、序列化、Web 和数据连接配置拆分，避免后续删除 WebConfig 时丢失其他 Bean。
- 核查并迁移原 chlorophyll 业务依赖，移除第二数据源配置、动态数据源与切换切面。R1 如仍需 旧同步 SQL，也只保留新环境 arte 库的单
  旧同步 SQL 数据源；R2—R4 的开发阶段切换遵循下方完整事务链规则，不同时上线两套权威业务写路径。
- 暂保留必要 MVC/旧同步 SQL 实现，保持原有接口可运行；不提前把 MCP 改为 ASYNC 导致工具丢失。

出口：依赖收敛，旧行为回归通过；明确没有把版本升级认作响应式完成。

阶段记录（2026-11-19）：目标版本已解析，单 旧同步 SQL 数据源、基础 Bean 拆分及 Jupiter 迁移已在工作区实施。既有定向 verify 通过
116
例，14 个实时网站样本按条件跳过。拼音排序恢复使用 Hutool 支持的运行期组件 io.github.biezhi:TinyPinyin:
2.0.3.RELEASE。包边界测试与现有 TenantDirectoryViews.ViewLevel 及三个缺少适配器实现时明确拒绝的存储默认方法对齐，其余边界检查保持有效。R1
处于验收中。

本轮标准 verify -Pdev,arte-reactive-it 中，arte-core 的 308 个测试全部通过。构建进入 arte-ai 后发现 5 个断言失败、6 个执行错误及
2 个条件跳过。R1 的全量验收仍待通过。

### R2：响应式基础 SPI、单数据源与事务

- 通过 Boot 原生配置接入唯一 ConnectionFactory/DatabaseClient/响应式事务管理器，迁移到单 R2DBC 数据源。
- 迁移身份/授权依赖、事务协作接口及关键基础存储。
- 按第 5.2 节建立上下文工具处置清单：能直接使用 Spring/Reactor
  原生机制的删除封装，必要业务上下文才做最小响应式改造；迁移审计、权限和线程池复制身份的调用点，确认数据库路由上下文已删除。
- 完成回滚、只读快照、嵌套资源、取消、行锁与提交失败验证，确认所有业务使用同一数据源。
- 迁移过程中只允许一种权威写路径；不对预算/幂等账本增加无协调双写。

迁移单位是完整数据库事务调用链，而不是单个 Mapper。一条链只允许 旧同步 SQL 或 R2DBC 其中一种事务访问方式，不能让响应式事务内的下游回调继续调用
旧同步 SQL，也不能通过线程池桥接声称加入同一事务。R2—R4 尚未迁移的独立流程可暂留同一 arte 库的单 旧同步 SQL
路径；这只限开发阶段，不是最终双客户端/双事务管理器标准，更不能对同一业务命令双写。

R2 接入 R2DBC 后，过渡期若还存在 旧同步 SQL 池，两者合计连接和入口并发纳入同一数据库预算，并在阶段清单明确各自唯一的业务归属。相关
旧同步 SQL 事务链整体切换后才删除旧存储；跨模块调用涉及同一原子操作时整条一起迁移。R4 结束删除全部业务 旧同步 SQL
池/事务管理器，最终
D5/D6 不允许例外。

出口：5.4 的 SPI 行为与至少一条完整受权事务调用链通过真实 MySQL 的原子性、并发和提交验证；readOnly
嵌套在申请第二连接前拒绝。其他链不能因局部通过被标记为全响应式。

阶段记录（2026-11-19）

- Spring Boot 原生装配单个 R2DBC MySQL 连接池、DatabaseClient 与 R2dbcTransactionManager。停用用户接口的数据库调用由 R2DBC
  独立负责，在同一事务内锁定并复核操作者账号的主键、名称、创建时间和状态，再更新目标状态与审计字段。HTTP
  成功在提交后返回，既有账号缓存也在提交后失效。
- 其余独立账号、平台、文章与 AI 数据库调用继续使用过渡 旧同步 SQL 事务接口，由 R4 整条迁移。启动时校验两种访问方式指向同一个
  MySQL 主机、端口和 arte 库。启动环境通过 ARTE_DB_R2DBC_URL 或 spring.r2dbc.url 提供连接，用户名和密码默认沿用同库 旧同步
  SQL
  配置。过渡期两种访问方式须使用同一会话时区。
- 过渡期每进程的连接池默认上限为 旧同步 SQL 6 和 R2DBC 4，保持现有开发配置上限 10。ARTE_DB_旧同步 SQL_MAX_SIZE 与
  ARTE_DB_R2DBC_MAX_SIZE 如需覆盖，合计纳入同一 MySQL 连接预算。R7 用目标混合负载决定发布上限。
- 停用用户入口从 Spring Security Authentication 显式提取身份，SQL 审计直接绑定操作者，事务状态使用 Spring
  响应式事务上下文。DbContextHolder 和动态路由已于 R1 删除。MyBatis 审计、RbacAuthorizationReads、同步配置快照与线程池复制身份的剩余
  旧同步 SQL 调用随 R4 迁移。Servlet 认证过滤器、 PermissionCheckService、WebAspect、文章身份接入与 ExecutionContextFactory
  的同步安全上下文使用随 R6 迁移。
- R0 隔离 MySQL 8.4 上的 R2dbcMySqlIT 通过 8 例，验证 旧同步 SQL 登录时间戳与响应式复核一致、事务跨线程参与、资源随事务挂起与恢复、
  拒绝不同工厂的现有事务、只读可重复快照及禁止写入、异常与标记回滚、取消与行锁、实际连接被关闭时无成功信号。另有 14
  例包边界与装配回归通过。

### R3：Redisson 链路改造与问题修复

- 迁移缓存契约及调用方，删除 Future.get/join 和同步命令。
- 按 5.5.3 先冻结类型、键范围、默认/负缓存 TTL 和故障策略，再实现读写/批量/管理器、回源及应用服务提交后失效；同步修复列出的现实现问题。
- 迁移 Lua、批处理、游标、登录在线状态、锁、Stream、Pub/Sub 与 Outbox，修复已确认的语义和资源问题；不存在实测瓶颈时不额外重构正确逻辑。
- 验证新环境目标 codec 读写、TTL、抢锁、迟到释放、断线恢复、重复消息和资源关闭。

出口：本阶段迁移的 Redis 调用使用非阻塞 API。在线状态的响应式存储、读取、续期和撤销在真实 Redis 上通过独立验收。 5.5.3
的类型、失效与回源契约通过，TTL/陈旧上界和失效放大量已测量。已正确适配的异步逻辑保留，共享单个 Redisson 客户端。 Servlet
认证入口随 R6 切换，由 R6 验收真实认证请求的端到端非阻塞行为。完整混合容量仍在 R7 判定。

阶段记录（2026-11-19）

- Redisson 4.8.0 的响应式缓存支持三态读取、类型化记录、逐键原子 TTL、有界批量和命名空间内的 SCAN 清理。管理器校验同名缓存的键和值类型。
  四类 RBAC 展示缓存迁移到该管理器，权限事实直接从数据库取得。单键热点回源通过 Redis 租约合并，限制每个缓存同时加载 8
  个批次或键、等待单键回源 32 个。 起始配置为展示 TTL 60 秒、加载期限 5 秒、负缓存关闭（启用时 TTL 5 秒）。发布容量及混合负载最终确认在
  R7。
- 空间与租户目录游标、资讯 Redis 读写、注销会话删除已使用响应式命令。目录 SQL 和资讯查询仍在有界工作线程执行；网站抓取仍保留既有阻塞解析器。
  资讯分组和新闻列表使用各自的集合类型 codec，避免由泛型集合外壳推断 Redis 反序列化类型。
- 停用用户在同一 R2DBC 事务内锁定复核直接权限和启用角色的继承权限，同时追加用户缓存失效事件。继续使用 旧同步 SQL 的 RBAC
  写入在原事务内记录失效， 同一事务对同名命名空间只记录一次。全局 RBAC 事件使用显式命令命名空间。投递器仅清理白名单缓存，并在清理成功后以数据库租约令牌确认。
- 在线状态的写入、读取、续期、单个会话撤销和同账号旧会话清理通过真实 Redis 验证。注销入口已接入。现有 Servlet 请求的认证与续期仍按
  R6 出口验收。
- 搜索 Lua 和应用层分页已改为 Publisher 顺序组合。取消后迟到的操作租约按原 token 释放。真实 Redis 验证了名额、TTL、关闭和迟到授锁。
- R3 定向 verify 通过 138 例，覆盖双实例同键合并、迟到授锁、Pub/Sub 重连重放、回填过期与失效发件箱的提交、回滚和幂等。 同一命名空间的
  128 个热键在清理后产生 128 个 miss。批量回填增加一次 MySQL 查询，清理至回填完成的本轮实测为 35 ms。 同规模内存 loader
  对照实测为 27 ms。这些数据对应隔离测试负载。

### R4：业务存储与 AI 执行迁移

- 迁移平台、文章、AI 执行/预算/工具/恢复/自动化持久层。
- 保留同库事务、版本 CAS、审计、幂等回执、Outbox、耐久事件。
- 迁移 SQL 投影、读写门控和配置快照，不破坏此前资源授权与预算治理。
- 逐步移除各模块 旧同步 SQL/MyBatis 适配器及对应调度桥。
- 按 5.8.1 矩阵验证现有 AI 终态、取消、UNKNOWN、账本与恢复，保存外呼计数和真实数据库状态。

出口：所有业务 SQL 存储均为 R2DBC，业务 旧同步 SQL 池/事务管理器及跨方式事务桥已清除，AI 矩阵通过真实数据库验收；ES、HTTP/MCP
的最终出口分别在 R5/R6，不提前宣称端到端完成。

阶段记录（2026-11-19，部分验收）

- Outbox 领取、确认和重试使用 R2DBC。领取以数据库时钟和 `FOR UPDATE SKIP LOCKED` 管理租约，事务提交后才执行 Redis 操作。
  确认与重试使用独立短事务，校验租约令牌。仍在 旧同步 SQL 事务执行的业务命令继续在原事务追加 Outbox，随命令迁移切换追加入口。
- 用户、角色、菜单和菜单操作四类展示缓存的数据库回源使用 R2DBC。用户展示查询排除密码列，保留原有的启用角色和菜单筛选。
  角色与菜单操作按原筛选条件执行详情查询。展示缓存的读写与失效沿用 R3 的约定。
- 资讯站点配置查询和图标缓存未命中时的 SQL 查询切换到 R2DBC，删除该服务的 MyBatis Mapper。既有外部站点加载仍按 5.8.2 验收。
- 基础总结的查询、新增和更新使用 R2DBC，删除该服务的 MyBatis Mapper。真实 `arte_verify` 验证了自然键与显式主键的冲突处理、
  已有记录空内容更新、重复更新，以及外层事务回滚。该子步骤单独定向 verify 通过 20 例。
- 创建组织租户和创建资格查询使用 R2DBC。账户、稳定主体关联和权限在事务中锁定复核，新租户、负责人、初始策略、审计、Outbox
  和命令回执原子提交。回执保留既有摘要和 JSON 结构。定向 verify 通过 158 例，`arte_verify` 验证并发同键只写一次、同键异参拒绝、
  撤权后重放拒绝、回执主键冲突全部回滚，以及既有 旧同步 SQL 身份查询能读取同一个稳定主体。开启工作区后的正式 Spring Boot
  装配探针返回
  HTTP 2xx。
- `POST /workspace/updateTenant` 的租户名称更新使用 R2DBC。事务复核当前租户治理角色和 `EnvironmentTenants:update`
  ，按版本更新租户并 原子保存审计、Outbox 及回执。`arte_verify` 验证并发同键应用一次、同键异参和旧版本拒绝、撤权后重放拒绝，以及回执主键冲突时租户更新、
  审计与 Outbox 一起回滚。定向 verify 通过 126 例，其中真实 MySQL 21 例。
- AI 执行状态批量读取在同一 R2DBC 只读快照内查询 Invocation、Attempt 和 Reservation；状态查询和发布模型凭据解析使用该读取端口。
  `arte_verify` 验证了与现有快照解码一致、最多 20 个 ID、归属隔离、待核对的预算状态，以及预留关联不匹配时拒绝读取。 定向
  verify 通过 135 例，包含执行组装、HTTP/SSE、隔离 Redis 和真实 MySQL。
- 生成和付费工具的自动预算结算使用 R2DBC。保持同库锁序、结算键去重和预留版本 CAS，原子保存账户、Run 预算、分配与预留、结算事实、
  耐久事件及 Outbox，提交后唤醒发布器。定向 verify 通过 13 例。`arte_verify` 覆盖欠缺证据时拒绝释放、未知费用保持预留、并发同键只写
  一次、外层回滚后不唤醒、实际超额记账及阻断、Run 分配同步和既有 旧同步 SQL 账本查询的兼容。
- 自动结算使用的 `BudgetService` 账户、预留和最终账单查询使用 R2DBC。独立查询使用同库只读快照，调用方已有 R2DBC 事务时读取该事务的
  当前视图。装配及结构检查通过 12 例。`arte_verify` 的预算用例通过，覆盖跨归属查询返回空、待核对时无最终账单、事务内读取尚未提交的结算及
  回滚后读取结果。首次运行在验收账号播种触发 15 秒等待上限，独立复验使用 `-Darte.reactive.it.fixture-timeout-seconds=45`。
- 独立调用的 `BudgetService.reserve` 使用 R2DBC。事务核验调用归属、Attempt 版本及租约、币种、费率和余额，原子更新账户、Attempt、
  预留、耐久事件和 Outbox，在提交后唤醒发布器。145 个定向回归通过。首轮实库夹具混用了应用进程和 MySQL 时钟，改用数据库时钟后
  `arte_verify` 的预留、结算和快照三例均通过，覆盖高精度金额、同键并发只扣留一次、回滚不唤醒和 旧同步 SQL 账本互读。
- 独立工具的派发准备使用 R2DBC，在提交派发标记前复核 Outbox 租约和冻结报价。同一事务创建 Attempt、保存运行事件及必要的账户预留。
  免费工具不使用预算账户，余额不足只提交未发送的 Attempt。65 项工具派发、调度及装配定向回归通过。 首次合并实库复验中，免费和余额不足夹具耗尽
  30 秒截止时间，既有预留和结算回归遇到 MySQL 10 秒锁等待上限。 派发夹具使用数据库时钟和验收专用工具契约单独复验，
  `arte_verify` 三例均通过，覆盖免费、收费、余额不足、旧租约拒绝、外层回滚、 回滚时无事件唤醒，以及 旧同步 SQL 读取同一派发标记和账本。
- Run 子工具的派发准备使用 R2DBC，锁定父 Run 并校验取消回执、当前检查点、冻结步骤和计费计划。在同一事务按币种预留 Run 和账户余额，
  保存分配、Attempt、运行事件和派发标记。30 项定向回归和 2 项 `arte_verify` 用例通过，覆盖父 Run 取消后拒绝、CNY 预留不改动
  USD、 Run 触顶时账户仍有余额但不派发，以及外层回滚。模型派发仍依赖原事务内配置和资源授权门控。
- 工具 Run 计费旧套件有三项待复验。将 `ToolBillingIntegrationTest` 在工具派发修改前的 `8bc0b29b` 独立重跑，复现跨币种 Run、
  独立账户与 Run 限额、并发 Run 限额三项失败，对应用例为 `differentCurrenciesRemainSeparateInRunAndAccountLedgers`、
  `paidRunChargesSeparateAccountAndSharesCurrencyLimit`、`simultaneousRunChargesCannotOverdrawSharedRunLimit`。
- AI 执行与工具聊天的 `EVENT`、`RUN_EVENT` 通知 Outbox 使用 R2DBC 领取、核验、续租、延后和确认。领取沿用数据库时钟、锁键和
  fencing token，通知在领取事务提交后发送。`arte_verify` 验证了与现有 旧同步 SQL 消费者并发只领取一次、续租互认、错误归属和旧
  token 拒绝、 延后、租约到期重领及确认回滚与重放。定向 verify 通过 80 例，其中真实 MySQL 21 例，包含隔离 Redis 上的 HTTP/SSE
  测试。 Outbox 消息产生随原业务事务写入。
- 普通 AI 派发的 `DISPATCH` Outbox 领取、核验、续租、延后、确认及限流许可使用 R2DBC。使用同库锁键、数据库时钟和 fencing token，
  许可及固定窗口写入同一事务，续租同步许可截止时间。AI 装配、HTTP/SSE 和 Worker 定向回归通过 59 例。首次合并复验中，覆盖多次许可
  操作的完整回滚测试触发原 15 秒测试等待上限。将该用例的测试等待设为 45 秒后，普通派发和事件 Outbox 两例均在 `arte_verify`
  独立通过， 覆盖跨适配器领取与确认、重复申请、并发限流、续租、回滚及旧 token 拒绝。
- 分类派发 Worker 通过 R2DBC 领取和核验租约，沿用配置指纹、数据库时钟、类别及空间／供应商容量、空间轮转和 fencing token。
  Outbox 租约、分类许可和轮转游标原子写入，核验、续租、延后和确认同时约束 Outbox 与许可。80 个定向回归和 3 个
  `arte_verify` 用例通过，覆盖与既有 旧同步 SQL Worker 相互接续、回滚、旧 token 拒绝及已终态消息的清理。
- 分类队列超时由 R2DBC Worker 写入终态。锁定原调用和消息后再次比较数据库时钟，只结束从未派发的调用或具备已知无副作用证据的
  排队重试。终态、在途 Attempt 的 fencing、队列容量释放、会话占用、事件和 Outbox 随同一事务提交。122 项定向回归及 2 项
  `arte_verify` 用例通过，覆盖二次扫描、外层回滚、原 旧同步 SQL 查询读取终态及分类领取回归。其余入队和执行终态随对应业务链迁移。
- 已持久化且结果已知的工具终态由 R2DBC 恢复。事务复核领取、过期 Attempt、结果归属及原始字节摘要，原子更新旧 Attempt 的令牌、
  Invocation、终态证据、事件与 Outbox，无需重新调用工具。55 项定向回归及 2 项 `arte_verify` 用例通过，覆盖旧租约、伪造摘要、外层回滚、
  原账本读取兼容及排队超时回归。
- 派发后租约过期时，未发送的工具或模型及可能已发送的模型使用 R2DBC 写入原 Attempt 的恢复终态。保留发送事实、预算预留及必要的
  会话占用，按原取消标记区分 CANCELLED、INTERRUPTED 和 UNKNOWN。58 项定向回归和 3 项 `arte_verify` 用例通过，覆盖上述三态、
  缺失会话资格时保留占用、原令牌隔离、回滚及预留保持。
- 已存工具结果恢复及过期恢复的工具 UNKNOWN 终态使用 R2DBC。在同一事务复核原结果或其缺失，按固定工具版本及审批登记一次核对工作项，
  采用原 Attempt 时间确定核对窗口。47 项定向回归通过，最终代码在 `arte_verify` 串行复验 5 项通过，覆盖结果存在时拒绝无结果恢复、
  UNKNOWN 与核对工作项原子提交、回滚不产生核对工作项及原恢复状态回归。
- 本人账户的待核对分页和历史回执使用 R2DBC 只读快照。按结构化状态筛选，保留原分页次序和最早待核对时间。29 项定向回归及
  `arte_verify` 的核对查询用例通过，覆盖分页总数、跨归属拒绝、最早待核对时间和 旧同步 SQL 确认后读取同一回执。
- 人工账单确认、代办查询及代办回执在实际 R2DBC 事务内锁定并复核账号、两级成员、账户 ACL 和提交权限。首次确认原子保存费用、
  预留、执行终态、Attempt 令牌、事件、回执与独立审计。29 项定向回归和 3 项 `arte_verify` 用例通过，覆盖关闭中空间、工具与模型
  账单、旧权限拒绝重放、外层回滚及租户权限回归。
- 人工核对入口的预算账户读取和许可预检使用 R2DBC。预检许可固定目标账户及真实操作者，账单提交、代办分页和读取回执仍在各自事务
  中重新校验。29 项定向回归和 2 项 `arte_verify` 用例通过，覆盖只读许可拒绝提交、撤权后拒绝签发与复用旧许可。预算定义读取及
  账户责任人展示仍有旧配置和授权适配器调用。
- `RegenerationReconciliationIntegrationTest` 的四项既有 HTTP 测试返回 403（期望 200）。在本人核对查询修改前的 `f981dfc6`
  独立复跑时复现，分别为 `httpVerifiesAmountsEvidenceAuthorizationAndDurableReceipt`、
  `managedHttpEndpointsRequireAccountPermissionAndValidateExactBillFields`、
  `remoteReadOnlyGrantCanListButCannotConfirmAndRegenerationRequiresAKey`、
  `tinyBillAmountIsReturnedAsPlainDecimalString`。
- 匿名文章阅读会话签发使用一个 R2DBC 事务。事务锁定分享记录，核验密钥、当前策略和内容代次，提交后响应 Cookie。定向 verify 通过
  25 例，`arte_verify` 验证单篇、目录和集合的签发，目录／集合成员失效、限制文章、撤销、到期和任一层策略缺失均拒绝，
  以及只保存令牌摘要并沿用凭据代次。工作区、文章协作和 AI 同时开启的 Spring Boot 装配探针返回 HTTP 2xx。
- 匿名文章阅读会话的定时清理切换到 R2DBC，每轮最多删除 200 条已过期记录，轮次完成后间隔 60 秒。`arte_verify` 验证 201 条过期记录
  分两轮删除，未过期会话保留，合并进其他事务时能随外层事务回滚。定向 verify 通过 82 例，另有两例需独立 MySQL 建表夹具的文章
  ACL 用例按配置跳过。
- 文章治理的个人写作偏好和空间术语保存使用 R2DBC，同一事务复核工作区权限，按版本保存设置和幂等回执。兼容既有设置行键、JSON 和
  命令摘要。领域、装配及 ACL 回归通过 63 例，另有 2 个独立 MySQL 建表夹具用例跳过。合并运行的 `R2dbcMySqlIT` 在初始化首批
  SQL 时 触发 15 秒等待上限，单独在 `arte_verify` 复验设置用例通过，覆盖并发重放、版本冲突、撤权后拒绝、旧同步 SQL 读取同表
  JSON
  和外层回滚。
- 正式文章修订的命名检查点使用 R2DBC。在同一事务复核两级政策、文章读写 ACL 和容器授权代次，并原子保存检查点、审计和幂等回执。
  定向回归通过 62 例，其中 `arte_verify` 验证不存在修订拒绝、外层回滚、同键异参、回执重放和目录关系代次失效后拒绝重放。
  两个依赖独立 MySQL 建表夹具的既有 ACL 用例跳过。
- 正文保存、元数据更新和恢复正式修订的 HTTP 入口使用 R2DBC。正式版本、附件和画布绑定、检索与语义投影、跟随交付候选、
  Outbox、审计及回执随事务提交。无内容变化时保存原修订回执，不产生投影和事件。 定向回归通过 75 例，另有 2 个独立库夹具用例跳过。
  `arte_verify` 复验覆盖新附件授权、历史引用继承、无变化保存、幂等重放、 恢复历史正文、失权拒绝及外层回滚。草稿提交和其他组合写入仍待迁移。
- 文章创建入口使用 R2DBC，在同一事务写入文章、首个正式修订、初始 ACL、目录位置、自动共享任务、投影、审计、Outbox 及回执。 定向回归通过
  61 例，另有 2 个独立库夹具用例跳过。`arte_verify` 独立复验通过目录确认、初始授权、共享任务、外层回滚和撤权后拒绝重放。
  首轮创建夹具缺少正文块标识，补齐后通过。两个实库进程重叠时正文回归在插入 `arte_platform_command` 遇到 MySQL 1213。
  同一验证进程串行复跑创建和正文两例均通过，并发重叠场景仍需随 R4 出口复核。
- `POST /workspace/renameWorkspace` 的业务写事务切换到 R2DBC。事务按现有顺序锁定账户、身份、租户、空间与成员，复用策略和角色校验，
  用版本条件更新后原子保存审计、Outbox 和命令回执。`arte_verify` 验证了并发同键应用一次、同键异参和旧版本拒绝、降权后仅允许重放、
  撤销成员后隐藏回执、归档拒写、回执主键冲突全部回滚。定向 verify 通过 196 例，其中 `R2dbcMySqlIT` 20 例。
  `LocalWorkspaceTools` 中在 旧同步 SQL 事务内组合调用的改名随工具事务迁移。
- `POST /workspace/createWorkspace` 使用 R2DBC。在同一事务复核租户创建资格，保存空间、负责人和继承策略，递增租户版本与授权代次，
  执行响应式初始化并原子保存审计、Outbox 与回执。`arte_verify` 验证普通成员需租户策略允许、并发同键只创建一次、同键异参拒绝、
  初始化失败整体回滚及成员撤销后拒绝重放。定向 verify 通过 121 例，其中 `R2dbcMySqlIT` 22 例。首次合并运行在本机 TLS 握手后
  触发测试连接获取超时，复验使用测试夹具参数 `-Darte.reactive.it.acquire-timeout=12s`。
- `POST /workspace/initializePersonalWorkspace` 使用 R2DBC，以当前发布的个人租户策略模板初始化租户、默认空间、负责人和偏好，
  并原子写入审计、Outbox 与回执。`arte_verify` 验证初始化失败整体回滚、并发同键只创建一次、换键不重复初始化，以及成员资格撤销后
  新回执回退到默认空间、旧回执拒绝重放。平台与 HTTP 定向回归 153 例通过，合并实库回归 28 例中通过 25 例，包含个人空间用例。
  普通 AI 派发租约、只读事务隔离、外部事务拒绝的三个回归用例触发 15 秒测试等待上限，第一次单独复跑在连接初始化时超时，
  随后与个人空间用例一起复跑，4 例全部通过。
- `POST /workspace/leaveWorkspace` 使用 R2DBC 原子撤销成员资格和待处理邀请，并更新工作区版本和授权代次、写入审计、Outbox
  与回执。 定向 verify 通过 122 例。`arte_verify` 验证负责人拒绝退出、归档空间允许普通成员退出、同键并发只提交一次、重新加入后拒绝旧回执，
  以及外层事务失败时的回滚。其他成员治理命令按各自事务边界迁移。
- 租户和工作区的拒绝邀请入口使用 R2DBC，在同一事务复核受邀主体、邀请范围、待处理状态及有效期，保存拒绝、审计、Outbox 和回执。
  定向 verify 通过 100 例，`arte_verify` 覆盖尚无成员关系时拒绝两种邀请、跨范围拒绝、过期拒绝、并发同键重放及外层回滚。
- 租户和工作区的撤销邀请入口使用 R2DBC，复核管理员资格、范围、父版本及邀请版本，原子保存撤销、审计、Outbox 和回执。 平台与 HTTP
  回归通过 95 例，`arte_verify` 单独复跑撤销、拒绝和退出 3 例均通过。撤销覆盖归档空间、跨范围和过期拒绝、
  并发重放、外层回滚、父版本保持及降权后拒绝重放。首次合并运行的拒绝用例触发测试等待上限，撤销用例的受邀者夹具缺少外键引用，
  补齐真实账号与身份夹具后完成复验。
- 租户和工作区的发出邀请入口使用 R2DBC，按稳定主体 ID 顺序锁定邀请者与受邀者的账户和身份，再锁定业务范围。
  同一事务复核邀请者权限、受邀者状态、成员关系、父版本和待处理邀请，并原子保存邀请、审计、Outbox 及幂等回执。 沿用 7 天默认有效期和
  30 天上限，重放时复核当前管理资格及邀请状态。 平台定向回归通过 73 例。`arte_verify`
  独立通过双向并发邀请、过期和归档拒绝重放、同键异参、重复待处理邀请及外层回滚用例。 前两次实库运行在创建身份夹具时超过 15
  秒测试等待上限。第三次设置测试取连接上限 45 秒、夹具等待上限 90 秒和操作等待上限
  `-Darte.reactive.it.operation-timeout-seconds=60` 后通过。首次合并运行超时遗留的拒绝邀请夹具已清理。
  后续合并复验的个人空间和邀请发出、撤销用例分别达到操作或夹具等待上限，拒绝邀请用例达到 MySQL 锁等待上限。此前四项已分别有通过记录。
- 租户和工作区的接受邀请入口使用 R2DBC。首次接受时复核邀请者当前资格、邀请范围、有效期和版本，原子提交成员关系、邀请状态、
  授权代次、审计、Outbox 和幂等回执。接受工作区邀请可补建租户访客关系，接受租户邀请可将有效访客升级为成员并沿用原代次；
  已是有效成员时保留原角色。重放以受邀者当前成员资格和保存的成员版本为准。 平台定向回归 73 例通过。首次 `arte_verify`
  单独运行在正式接受工作区邀请时超过 60 秒测试等待上限，未取得该次写入结论。 使用
  `-Darte.reactive.it.operation-timeout-seconds=180` 单独复跑通过，覆盖非受邀者拒绝、外层回滚、首次加入、访客升级、
  已有成员保留角色和版本，以及邀请者降权后拒绝新接受、受邀者仍可重放其有效回执。
- 租户和工作区成员的角色切换使用 R2DBC。事务复核当前管理资格、目标成员和父级版本，保留成员代次并递增成员版本与范围授权代次，
  同一事务提交审计、Outbox 和回执。已有回执仍需当前管理资格，目标成员状态或版本变化后拒绝重放。 平台定向回归 73 例通过，
  `arte_verify` 通过成员代次、权限和版本保护、审计和 Outbox 落库、外层回滚、有效及失效回执的实库用例。 实库使用 180 秒操作等待与
  120 秒夹具等待参数。
- 租户和工作区的成员移除与负责人交接入口使用 R2DBC。交接在同一事务内降级原负责人、提升接任者并更新授权代次。
  租户移除保护仍拥有空间的成员，成功移除时原子撤销名下空间资格及待处理邀请。工作区移除仅撤销本空间资格和邀请。 平台定向回归
  73 例通过，`arte_verify` 合并复跑 4 例通过，覆盖交接回滚、移除保护和级联撤销，以及角色、邀请接受、退出的相关回归。
- 验收库 `arte_verify` 在 MySQL 8.0.46 上按 5.3.1 的顺序执行 43 个初始化脚本，创建 175 张表。过渡期启动校验比较 旧同步 SQL
  和
  R2DBC 的实际配置库名与地址；部署仍配置 `arte`。定向 Maven `verify -Pdev,arte-reactive-it` 通过 94 例，无失败或跳过。
  `R2dbcMySqlIT` 使用 `arte_verify` 和隔离 Redis 验证四类展示详情、资讯图标回源、Outbox 锁跳过及旧租约拒绝，并验证 Redis
  访问前领取事务已提交、清理失败可重试、成功后按令牌确认。
- 同一验收库上的 Spring Boot 装配探针通过，随机本机端口的 `POST /arte-verify/auth/getPubKey` 返回 HTTP 2xx。该探针使用
  进程内生成的 SM4 验收密钥，关闭本地向量推理、MCP 及后台轮询。
- `DispatchIntegrationTest` 在隔离 MySQL 8.4.11 的独立临时库上使用本地 HTTP/SSE 模型端点通过 7 例。派发前取消及预留后发送前取消的外呼次数为
  0；发送后取消和流中断保持 UNKNOWN、待核对预算和部分结果；两类租约过期恢复分别验证释放及保留预留，外呼次数均为 0；
  终态后的结算失败恢复验证外呼 1 次、结算记录 1 条。复验使用 `ARTE_R4_AI_MYSQL_ADMIN_URL`、`ARTE_R4_MYSQL_ADMIN_PASSWORD`，
  并通过 `-Dmaven.test.additionalClasspath` 提供项目已有的 MySQL 旧同步 SQL 驱动给测试 JVM。
- MySQL 8.4.11 上另有 7 例平台治理与工具用例通过，覆盖工具派发前取消、重启找回、同键并发幂等、人工核对审计回滚、
  权限撤销复核和预算版本冲突。用例为 `DatabaseAiControlIntegrationTest`、`PlatformToolExecutionIntegrationTest` 和
  `PlatformToolReviewIntegrationTest` 的相关场景。
- 真实 DeepSeek 的 `deepseek-flash` 和 `deepseek-v4-pro` 各执行一次 Chat Completions 流式直连探针，均返回 HTTP 200、文本、
  stop、usage 和 [DONE]。这是供应商协议探针。Arte 的模型配置、取消和计费仍按业务链路单独验收。
- R4 出口待通过。平台工作区的其余命令、文章业务事务及 AI 执行/预算仍包含 旧同步 SQL 或 MyBatis 存储，业务 旧同步 SQL
  连接池和事务桥仍有调用方。
  上述 AI 情景是迁移前业务行为基线。5.8.1 中观察者断开、停止与完成双向竞态、结果持久化提交失败、审批派发等剩余矩阵场景，
  随对应事务链迁移后复验。
- 工作区归档和恢复的 HTTP 写入使用 R2DBC。沿用原预期版本、两级负责人规则和默认个人空间保护，同一事务更新状态、授权代次、
  审计、Outbox 和幂等回执。45 项定向回归及 1 项 `arte_verify` 用例通过，覆盖无空间成员关系的租户负责人、失权后拒绝重放、
  同键异参、默认空间保护和外层回滚。首轮实库断言误按 Outbox 物理列筛选租户，改按事件内的范围筛选后通过。
- 工作区生命周期能力、关闭进度及关闭列表使用 R2DBC，沿用关闭记录和工作项格式，按当前负责人权限过滤。18 项应用回归及 1 项
  `arte_verify` 用例通过，覆盖读取既有工作项 JSON、关闭中禁止重复关闭能力、分页边界及跨账号不可见。
- 工作区关闭预览使用 R2DBC，在同一治理事务中复核当前权限并查询 AI、资源和文章保留事实。沿用原计数、扫描上限及阻塞原因，
  文章参与方缺失时返回不可重试阻塞。18 项应用回归及 2 项 `arte_verify` 用例通过，覆盖持有预算、文章计数、缺失参与方、
  越权及关闭中的拒绝，以及关闭状态读取复验。实库用例合计 128.7 秒，期间普通夹具 SQL 往返亦出现数秒延迟， 该耗时包含夹具及清理。
- 工作区关闭提交使用 R2DBC。提交时重新检查预期版本、当前负责人权限与保留阻塞，允许等待可补齐的证据。状态和授权代次、
  待处理邀请撤销、各领域工作项、审计、Outbox 及回执在同一事务提交，HTTP 保持 202。18 项应用回归及 1 项 `arte_verify` 用例通过，
  覆盖必需领域缺失时拒绝关闭、外层回滚、原工作项格式、同键重放和同键异参拒绝。
- 工作区关闭后台推进和关闭中的文章任务清理使用同一 R2DBC 连接池，分别在短事务中处理。保持 30 秒工作项租约、 version/fencing
  CAS、阻塞持久化和最后的状态、授权代次、系统审计及 Outbox 原子更新。75 项应用回归通过，2 项依赖
  `platform.acl.test.mysql` 的旧文章升级用例跳过。2 项 `arte_verify` 用例通过，覆盖旧关闭工作项、在途租约保护、过期接管、
  预算证据等待、关闭完成后的重跑，以及取消未完成的本地上传并保留已就绪附件。首轮实库发现严格 JSON 解码要求忽略的 fencing
  物理字段具有可空类型，修正映射后复跑通过。
- 通用工作区回执入口中的归档、恢复和关闭回执使用 R2DBC。按操作 ID 定位后，在同一事务中确认原请求人、当前负责人资格、
  回执范围和结果结构，原回执只读重放。27 项应用回归、22 项既有 HTTP 用例及 2 项 `arte_verify` 用例通过，覆盖归档和关闭回执、
  他人不可读及原操作者失权后不可读。两项实库用例合计 522.9 秒，包含 旧同步 SQL 夹具、SQL 往返和清理，仅作为本次验收耗时记录。
- 私有草稿创建、同步和丢弃的 HTTP 写入使用 R2DBC。草稿归属、编辑实例、基线和草稿版本与幂等回执在同一事务校验，附件及画布
  引用按原规则继承。57 项文章 ACL 回归通过，2 项旧升级用例缺少专用 MySQL 参数并跳过。1 项 `arte_verify` 用例覆盖正式修订回归、
  草稿创建重放、撤销附件授予后的原草稿引用继承、同步回滚、旧草稿版本拒绝和丢弃后正式正文不受影响。
- 文章私有草稿提交的 HTTP 写入使用 R2DBC。正式修订、草稿状态、附件与画布引用、投影、审计、Outbox 和回执在同一事务保存。
  正文和元数据均无变化时沿用正式修订，仅结束草稿并写回执。57 项文章 ACL 回归通过，2 项旧升级用例缺少专用 MySQL 参数并跳过。
  2 项 `arte_verify` 用例通过，覆盖原正式写入、继承草稿独有引用、外层回滚、原键重放及无变化提交。
- Draw.io 与思维导图画布草稿的 HTTP 保存使用 R2DBC。校验当前文章读写权限、草稿归属、分支、编辑实例、插入位置及草稿版本，
  同事务保存源数据及回执。画布应用和 ACL 回归 58 项通过，2 项旧升级用例跳过。1 项 `arte_verify` 用例覆盖 Draw.io 草稿创建、重放、
  更新回滚和旧版本冲突，复验文章正文与草稿写入。
- 无素材手绘白板草稿的 HTTP 保存使用 R2DBC。沿用源数据归一化和回执摘要，新版本原子解除旧素材引用。3 项画布回归及 1 项
  `arte_verify` 用例通过，覆盖归一化源、摘要和旧素材解除引用。
- Draw.io、思维导图和无素材白板的画布提交使用 R2DBC。事务内复核历史锚点、草稿版本及当前正文，原子写入画布版本、
  文章正文或草稿和引用，保存预览队列事件、审计和回执，并删除已提交的画布草稿。3 项画布回归及 1 项 `arte_verify` 用例通过，
  实库覆盖历史锚点仍有效时允许提交、外层回滚、固定画布版本及幂等回放。实库耗时 504.8 秒，包含夹具、大量 SQL 往返和清理。
- 无素材画布复制使用 R2DBC。事务锁定目标并校验源文章读权限、源分支及固定版本，创建独立的目标画布版本，更新目标正文或草稿并原子写入回执。
  3 项画布回归及 1 项 `arte_verify` 用例通过，实库覆盖固定源版本复制、不同的目标画布 ID、目标修订和原键重放。
- 含素材的手绘白板草稿保存使用 R2DBC，先在短事务内核验文章及素材权限并读取快照，事务外校验字节摘要及图像尺寸，
  写事务再次核验状态、版本、元数据和权限并固定引用。原键重放不重复读取对象。3 项画布回归及 1 项 `arte_verify` 用例通过，
  实库用受控异步对象读取器验证跨事务边界及引用持久化。七牛回调适配已接入，真实存储及外部分片组合仍待实测。
- 含素材的白板提交及复制沿用事务外校验、落库复核和固定版本引用。已移除画布写入 HTTP 入口的 旧同步 SQL 调用， 3 项画布回归及
  1 项
  `arte_verify` 用例通过，覆盖带素材提交、固定源版本复制、撤销直接授予后按已有引用复制、素材引用落库，
  以及回执重放不重复读取对象。附件、目录、集合、交付及文章内部调用方仍经同步事务。
- 模型派发、续租后的状态复核及结算恢复使用 R2DBC 按归属读取 Invocation 和 Attempt。17 项 AI 回归通过，Redis HTTP 节点用例
  因缺少隔离 Redis 跳过。1 项 `arte_verify` 用例通过，覆盖与 旧同步 SQL 快照一致、其他主体不可见、Attempt 与错误 Invocation
  组合不可见。
- 独立模型调用的 Attempt 创建使用 R2DBC，与工具路径复用序号、fencing、耐久事件和 Outbox 写入，创建后的 Attempt 保持
  `NOT_STARTED`。19 项 AI 回归通过，Redis HTTP 节点用例跳过。4 项 `arte_verify` 用例通过，覆盖旧调用版本拒绝、外层回滚、
  已有外发副作用可能时禁止重试、已知无副作用时递增序号和 fencing，以及原工具派发回归。模型派发标记仍在 旧同步 SQL
  写事务内复核授权后提交。
- 模型 Attempt 续租使用 R2DBC，在同一事务核验调用与尝试版本、当前 worker、fencing 和数据库租约时钟。11 项 AI 回归通过， Redis
  HTTP 节点用例跳过。4 项 `arte_verify` 用例通过，覆盖错误 fencing、旧版本、续租回滚、续租后 fencing 保持，以及三类租约过期恢复。
- 模型派发按原归属和快照 ID 通过 R2DBC 读取不可变输入内容，校验存储摘要与解码身份。17 项 AI 回归通过，Redis HTTP 节点
  用例跳过。1 项 `arte_verify` 用例通过，覆盖与 旧同步 SQL 写入的输入快照互读、跨归属隔离、缺失和摘要错误拒绝。
- 模型 Worker 通过 R2DBC 轮询耐久取消事实，按原归属与取消键读取。11 项 AI 回归通过，Redis HTTP 节点用例跳过。 1 项
  `arte_verify` 用例通过，覆盖取消前后、未知执行、跨归属隔离和现有 旧同步 SQL 标记互读。
- 模型延迟派发的入队状态通过 R2DBC 更新，原子写入耐久状态事件和 Outbox，保持原限流退避。11 项 AI 回归通过， Redis HTTP
  节点用例跳过。1 项 `arte_verify` 用例通过，覆盖外层回滚、当前版本重放、已有尝试时拒绝入队，以及随后创建和重试尝试。
- 模型的已知无副作用重试及未外发的租约过期重试使用 R2DBC。在同一事务核验版本、租约、旧尝试证据和取消事实，保存旧尝试、
  入队事件、Outbox 和耐久退避时间。5 项 `arte_verify` 用例通过，覆盖回滚、带副作用时拒绝重试、过期后 fencing 递增、 退避记录和
  旧同步 SQL 互读，以及原租约恢复回归。使用隔离 Redis 的 18 项 AI 回归全部通过，无跳过。
- 模型派发预检通过 R2DBC 核验固定文章资料，校验当前成员、租户与工作区政策、ACL、受限名单和容器共享规则，并校验正式修订、
  本人草稿或画布资料的固定摘要。最终资料复核可加入调用方的响应式写事务，固定模板示例继续核对内存中的精确引用。 52 项文章资料及
  AI 装配回归通过。`arte_verify` 通过 1 项实库用例，覆盖正式文章摘要不匹配、事务外调用被拒绝、同事务撤销外发
  授权后立即拒绝以及外层回滚后恢复。草稿、集合、画布资料及真实模型的合并派发仍待实库矩阵。模型资格和预算规则切换前，实际派发标记仍走原门控。
- 独立模型的 R2DBC 派发标记已具备同事务授权回调。授权复核后，锁定 Invocation、Attempt、取消事实及预算预留，按数据库当前时间检查
  租约、期限和预留有效期，再写入 `MAY_HAVE_EXECUTED`。3 项 `arte_verify` 用例通过，验证预留前拒绝、版本冲突、授权拒绝、
  只对同一事务可见的取消、外层回滚、提交后与 旧同步 SQL 互读及重复标记拒绝，同时复验原工具预留与文章资料复核。22 项 AI 回归通过。
  模型资格和预算规则的当前读接入后才能切换工作器入口。
- 派发事务内可通过 R2DBC 复核主体、工作区 AI 动作与开关、本人预算定义、正额度费率规则及当前审核目录。3 项 `arte_verify`
  用例通过， 覆盖事务外拒绝、在同一事务读取新预算及新审核修订、撤销规则后立即拒绝、夹具整体回滚，并复验原预留及派发标记。15 项
  AI 回归通过。 额度余额仍由账本预留核验，模型发布、凭据和 ACL 复核完成后接入实际工作器。
- 模型资格的 R2DBC 当前读已覆盖空间选择、精确发布、模型及连接状态、共享范围、凭据代次与用途、模型 ACL 和数据库出口政策。 2 项
  `arte_verify` 用例通过，覆盖本人已发布模型、同事务撤销凭据或 ACL 后拒绝，以及预算规则复验。15 项 AI 装配与资格回归通过。
  租户共享模型消费者代次、助手固定版本和真实供应商仍待组合验收。
  `PersonalModelPublicationIntegrationTest` 的旧 H2 装配缺少 `R2dbcTenantGovernanceService`，三项端到端任务在准备上下文时失败，
  另有一项跳过。优先用 `arte_verify` 执行当前读及合并派发用例，H2 夹具另行补齐。
- 独立模型工作器接上 R2DBC 派发门控。模型发布与凭据、使用 ACL、预算定义及费率规则、助手固定版本或试用、固定来源和
  `MAY_HAVE_EXECUTED` 标记共用同一事务。外发前独立重查资料，文章资料复核也走 R2DBC。62 项 AI 与文章回归、4 项
  `arte_verify` 验收通过，验证模型、预算和标记能共同提交及回滚，并分别复验文章撤权和预留保护。以模型发布、助手和文章资料全部打开的
  启动包装配复验，`POST /arte-verify/auth/getPubKey` 返回 HTTP 200。实际外部模型、助手试用及共享模型的完整实库链路仍待
  5.8.1 组合验收。
- 常规模型工作器通过 R2DBC 提交执行终态，原子写入 Attempt、Invocation、终态事件、Outbox、完成回执、会话占用及成功重答的候选选择。
  5 项 `arte_verify` 用例通过，覆盖派发前失败、普通文本 UNKNOWN、供应商部分输出的证据拒绝及提交、成功重答、事务回滚和新旧存储重放，
  并复验派发门控。12 项 AI 回归通过。完整状态竞态和真实模型仍待复验。
- 模型及工具结果字节改由 R2DBC 保存，常规结果读取及批量读取也接入同一端口。保留“先保存结果字节，再提交终态”的恢复契约。 6 项
  `arte_verify` 用例通过，覆盖写入回滚、旧同步 SQL 双向互读及重放、同键异内容拒绝、跨主体隔离、过期工具只允许重放原字节、
  以及此前的模型终态与工具恢复。28 项 AI 回归通过。
- 工具工作器通过 R2DBC 读取并续租当前尝试，使用与常规模型共用的终态事务。UNKNOWN 终态与核对工作项同事务保存，工具完成及恢复共用
  结果证据核验。8 项 `arte_verify` 用例通过，覆盖工具成功、UNKNOWN、过期恢复、错误 fencing、结果引用不匹配、事务回滚和重放，
  并复验常规模型。62 项装配、工具派发和审批回归通过。审批管理端的决定事务仍待迁移。
- 模型输出批次、事件重放及游标裁剪使用 R2DBC。批次序号、输出字节预算、首条文本的会话活动事实、幂等回执和发布 Outbox 同事务保存。
  8 项 `arte_verify` 用例通过，覆盖批次回滚、跨存储重放、字节上限、跨主体隔离、未发布事件禁止裁剪及过期游标拒绝，并复验模型和工具终态。
  12 项 AI 装配、会话行为及取消前不外发场景回归通过。
- 资源模型外发前通过 R2DBC 核验精确发布、凭据代次及当前用途、模型 ACL、预算和出口策略，再在事务外解密。6 项 `arte_verify` 用例
  通过，使用受控解密器验证正确代次仅解密一次、错代次拒绝，并复验派发及常规模型终态。15 项 AI 回归通过。开启模型发布、助手及文章资料的
  验收应用再次返回 HTTP 200。未外呼真实供应商。
- AI 派发路由、运行状态、预算状态和事件回放的执行读取改用 R2DBC。输出结果与输入快照以各自读取端口装配，继承工具结果的会话回放仍会读取
  原输入快照并复核工具使用资格。2 项 `arte_verify` 用例通过，覆盖旧快照互读、归属与摘要，以及工具撤权后立即拒绝回放。52 项 AI
  HTTP、装配及工作器回归通过。
- 在早期合并复跑的 7 个 AI 派发场景中，隔离 MySQL 8.4 曾等待超过 8 分钟。线程栈记录了旧 旧同步 SQL 执行 SQL 和临时库建表的等待。
  中止时停在 `DispatchIntegrationTest#cancelBeforeDispatchNeverCallsProviderAndWorkerCanRecover` 的建表阶段，未取得本轮结论。
  此前独立实库通过记录保留，临时库已清理。下一轮可按上文的 MySQL 夹具配置单独复验，完整矩阵仍以写事务切换后的结果为准。
- 分离上述夹具后，合并回归通过 189 例。随后 `R2dbcMySqlIT` 的 `@BeforeAll` 首次访问 `arte_verify` 时， 在连接池的 3
  秒取连接期限内未取得连接，合并运行未执行该类的业务断言。保持同一配置单独复跑仍在初始化时取连接超时。 工作区改名子步骤的合并回归沿用
  3 秒取连接配置，已完成该类的 20 例实库复验。
- 早期七个子步骤合并后，`R2dbcMySqlIT` 在 `arte_verify` 通过全部 27 例，另有 13 项包边界、文章依赖和 AI 装配用例通过， 其中
  Redis HTTP 节点装配用例使用隔离 Redis 单独复跑。D5、D6 和 5.8.1 的完整矩阵随剩余事务链迁移继续验收。

- AI 输入快照提供要求调用方持有同源 R2DBC 写事务的保存入口。沿用快照归属、持久化摘要和防重锁，事务外或只读事务调用会被拒绝。
  上下文查询及会话历史组装改用响应式快照和结果读取。2 项 `arte_verify` 用例通过，覆盖事务内可见、回滚、新旧存储重放、
  同键不同内容、摘要损坏及继承工具资料授权。35 项受理、资料及装配回归通过。受理入口切换时将调用、快照与发件箱接入同一事务。
- 普通独立模型受理复用 R2DBC 模型资格、预算和资料授权的当前读。输入快照、调用、幂等回执、首条状态事件、事件及派发 Outbox
  在同一事务提交。 已启用分类调度时，同一事务计入全局、类别、工作区与主体队列配额。仅已提交的新受理唤醒派发。2 项
  `arte_verify` 用例覆盖原子回滚、 事务内授权、旧同步 SQL 回执互读、幂等重放及冲突。35 项受理、资料及装配回归通过。
- 普通模型聊天受理将会话占用、轮次、候选、用户消息统计及已登记聊天命令一并纳入 R2DBC 写事务。继续校验会话版本、轮次序号和替换来源，
  并保留老入口的聊天命令门禁及默认设置约束。7 项 `arte_verify` 用例覆盖独立与会话受理、命令回滚和确认、候选替换及模型终态。
  64 项受理、会话、聊天命令和装配回归通过。
- 模型及直接工具调用的控制回执、事件、取消标记、未外发终态、Attempt 围栏、分类队列释放和会话解占用由同一 R2DBC 事务保存。
  可能已外发时保存取消标记，后续由原执行流程收尾。直接工具取消在调用控制事务内重验当前空间与工具菜单操作权限，重放也复核。 7
  项 `arte_verify` 用例覆盖回滚、未外发及可能已外发、跨归属拒绝、旧同步 SQL 回执互读、重复和迟到请求、撤权及聊天受理复跑。 154
  项执行、工具审批、装配与宿主权限回归通过。启用审批的工具取消、完整停止与完成竞态仍需组合实库验收。
- 普通会话、初始列表元数据及创建幂等回执在同一 R2DBC 事务写入。会话归属、轮次分页版本、候选轮次序号和活动执行投影使用
  响应式查询，组合查询在同一读快照内完成。7 项 `arte_verify` 用例覆盖会话创建回滚及双向回执互读、版本冲突、跨归属读取和模型会话状态；
  47 项会话 HTTP、受理、聊天命令和装配回归通过。当前启动包连接 `arte_verify` 和隔离 Redis 后，认证公钥接口返回 HTTP 200。
  活动工具 Run 投影仍待组合实库覆盖。
- 普通聊天历史、重新生成预检、幂等回执和结果证据读取接入 R2DBC 的调用、快照及结果查询。继承工具结果仍逐项复核当前读取权限。
  工具 Run 自身查询及文章采纳时同事务核对结果的 旧同步 SQL 路径仍待迁移。
- 助手试用的草稿核验、快照冻结、试用记录和原键恢复迁至 R2DBC。冻结事务内再次核对成员与助手编辑、使用授权，以及草稿修订和实际系统消息。
  冻结后沿用固定执行编号走模型受理。2 项 `arte_verify` 用例覆盖冻结及回滚、原键恢复、模型资格复核，18 项受理与装配回归通过。
  `AssistantExecutionIntegrationTest` 的 H2 夹具因缺少 `R2dbcTenantGovernanceService` 无法启动，未取得发布后试用的全链路结果。
- 工具审批的受理重放查询、详情定位和待办分页切换到 R2DBC，按原归属、参与者索引、审批状态、原快照摘要及投影列校验。 2 项
  `arte_verify` 用例覆盖参与者隔离、已关闭审批的详情与待办可见性、分页、快照损坏和取消撤权，85 项审批、执行及宿主权限回归通过。
  审批决定仍需迁移。
- 工具审批到期任务按数据库时钟扫描，在调用锁内复核待审批状态、固定执行快照和审批摘要，原子写入审批过期、待办清除、调用超时终态和事件
  Outbox。 3 项 `arte_verify` 用例覆盖到期处理、重复扫描、整笔回滚、审批查询和取消撤权，85 项审批、执行及宿主权限回归通过。
- 工具审批详情、工作流重放及派发准备读取固定工具快照时改用 R2DBC，复核快照摘要、归属和原调用记录。
  `arte_verify` 用例新增跨归属及固定绑定投影损坏检查，随本轮全量数据库用例通过。
- 工具 UNKNOWN 历史补建改用 R2DBC 扫描原恢复游标，与正常终态复用同一核对登记。补建与游标推进同事务，保留原
  Attempt、查询次数及有效窗。
  `arte_verify` 在工具常规终态和恢复终态的两项 UNKNOWN 用例中复验缺失工作项补建、重复扫描和游标回滚。
- 固定工具绑定的受理重放、派发和网关预检改用 R2DBC 读取。按原顺序锁定绑定与工具发布身份，复核归属、固定快照、启停状态及服务器上限。
  `arte_verify` 用例验证 旧同步 SQL 写入互读、跨归属拒绝、事务外拒绝和事务内撤销发布，绑定、审批、工具执行与装配回归通过。
- 新工具受理的只读预览与当前生效绑定核验改用 R2DBC，保留原审核兼容链、配置合并、Schema 校验和固定方案摘要。
  `arte_verify` 用例覆盖与 旧同步 SQL 解析一致、只读预览不留固定记录、未生效拒绝及生效版本互读。66 项绑定、审批及装配回归通过。
- 独立、免费、无需审批的工具受理通过 R2DBC 保存固定方案、执行快照、受理回执、状态事件及分类派发 Outbox。 提交时复核当前空间权限、AI
  开关、工具资格和生效绑定。5 项 `arte_verify` 用例通过，覆盖权限撤销、不同存储读取同一固定绑定、 缓存计划重验、同键重放、事务回滚及派发配额，另有
  124 项工具、审批及宿主权限回归通过。
- 工具审批决定及审批详情的宿主资格复核切换到 R2DBC。按调用、审批及当前资格的既有顺序锁读，批准原子落库状态、待办、事件和分类派发，
  拒绝复用无 Attempt 的终态事务。5 项 `arte_verify` 用例覆盖 旧同步 SQL 待审批记录的批准、拒绝和回滚，拒绝并发同键重放、权限撤销及审批到期处理。
  60 项审批、宿主权限和装配回归通过。真实工具外发及过期与批准的压力竞态随 R4 组合验收复验。
- 免费工具的待审批受理通过 R2DBC 原子保存待审批调用、固定方案、审批人与待办、受理和待审批事件。审批期间不占用分类队列。
  宿主按稳定主体顺序锁定请求人与审批人，再复核当前空间权限。5 项 `arte_verify` 用例覆盖本人确认待办、旧同步 SQL
  读取新回执、窗口冲突、重放撤权、
  回滚及后续批准和拒绝，90 项审批、工具执行、宿主权限和装配回归通过。独立审批从 HTTP 受理至真实工具完成的组合场景仍待验收。
- 独立付费工具受理使用 R2DBC 复核空间预算规则、按次费率、费率封锁与账户，受理事务只记载预算引用，继续由派发事务预留。 6 项
  `arte_verify` 用例覆盖受理及回滚、费率封锁、预算规则撤销和账本复验，另有 29 项付费、审批及装配回归通过。
  付费验证使用项目内登记的测试适配器，当前生产工具注册表没有付费适配器。
- Run 子工具受理通过 R2DBC 读取固定方案、Schema 和回执，新的子调用提交前锁定 Run、原步骤及固定币种预算，复核停止门闩、操作身份与工具计划。
  8 项 `arte_verify` 用例覆盖子工具原子受理、同键重放、停止时整笔回滚及已受理调用的派发预留，另有 81 项 Run
  存储、迁移、装配、工具及审批回归通过。 Run 根受理、编排及根控制事务仍待迁移。
- 工具核对 Worker 的到期领取和归属读取切换到 R2DBC。同事务锁定原调用、工作项和分类许可，递增原 Attempt 围栏；过期重领沿用原查询次数与窗口。
  6 项 `arte_verify` 用例覆盖容量饱和、活跃租约拒绝重领、到期重领、归属隔离及回滚，12 项核对持久化与迁移回归通过。
- 自动核对的证据查询和提交改用 R2DBC。工作区工具按原主体、范围和操作键查命令回执，查询前后验证租约。
  已确认的证据、结果、终态、事件和许可释放同事务保存。6 项 `arte_verify` 用例覆盖确认成功、未知后退避、原 Attempt 与许可释放及整笔回滚，
  42 项核对及工具回归通过。启用工具审批、核对及计费后的启动包认证公钥接口返回 HTTP 200。实库确认使用受控证据适配器。
- 人工核对的详情、待办、认领、确认、审计及提醒切换到 R2DBC。决定和重放均检查当前核对权限，原请求人不能自审。 5 项 `arte_verify`
  用例覆盖真实空间撤权、提醒去重、独立认领、同键回执、原结果与审计回滚，45 项核对、宿主权限和迁移回归通过。 启动包的认证公钥接口返回
  HTTP 200。实库人工确认使用受控证据适配器，实际工作区改名回执的端到端组合复验待补。
- 文章修订历史、固定修订正文、本人草稿及写作命令回执改用 R2DBC。保留历史游标、作者登录名、检查点顺序、编辑中草稿筛选及回执当前可见性。
  2 项 `arte_verify` 用例复验文章写入与读取、已丢弃草稿从列表移除、容器共享失效后拒绝读取修订和回执。写作 HTTP 响应契约回归通过。
- 工作区导航偏好读取和更新使用 R2DBC，沿用默认空间保护、当前可见性过滤、版本比较及既有命令摘要。 2 项 `arte_verify`
  用例覆盖并发同键应用一次、旧版本和同键异参拒绝、撤权后拒绝重放、偏好和审计一同回滚、登录证据捕获。 44 项工作区
  HTTP、装配和调度回归通过。
- 租户与工作区策略的读取、预览和更新使用 R2DBC。沿用原审批权限、策略上限、规则校验、版本与授权代次，以及命令幂等摘要。 2 项
  `arte_verify` 用例覆盖上限拒绝、旧预览版本拒绝、并发重放、降权后重放拒绝、策略及审计回滚。45 项工作区与模块边界回归通过。
- 文章详情、按编号定位和写作会话改用 R2DBC。详情在同一事务核对读权限、正式正文及各操作资格，保留作者和更新人名称字段。 2 项
  `arte_verify` 用例覆盖定位与详情一致、编辑与批注资格分离、共享失效后定位返回未找到。HTTP 契约及模块边界各 1 项回归通过。
- 工作区详情和范围验证改用 R2DBC，复用当前身份、成员及策略事实。工作区 HTTP 门面移除无生产调用方的同步事务回调。
  实库覆盖创建结果与后续详情一致、同一范围的授权快照及撤销成员资格后拒绝读取。
- 租户详情改用 R2DBC，在同一事务读取租户、正式成员、策略和当前 RBAC 权限。`arte_verify` 的 2 项定向用例覆盖策略并发和回滚、
  改名后详情、来宾拒绝访问，以及授予或停用角色后立即重算详情操作。工作区 HTTP 与装配共 39 项回归通过。
- 文章写作设置查询改用 R2DBC，沿用设置 ID、空记录默认值和访问权限。`arte_verify` 定向用例覆盖旧版 JSON 字符串回读、
  命令回滚后重读、角色降级和撤销成员资格。资源 ACL 与包边界回归实际通过 59 项，旧版文章发版与导出授权升级用例因各自前置条件跳过
  2 项。
- 租户目录改用 R2DBC 进行有预算的候选扫描和批量授权事实读取。每页重新核验身份与正式成员资格，仍用原 Redis 游标及续扫边界。
  `arte_verify` 和隔离 Redis 的 2 项实库用例覆盖角色撤销、游标条件不匹配、预算耗尽后空页续扫、尾页结束和缺失租户策略时拒绝响应。工作区
  HTTP 与装配共 39 项回归通过。
- 工作区游标目录改用 R2DBC 扫描成员候选，按完整租户与工作区键批量读取授权事实，沿用 Redis 游标和默认工作区标记。
  `arte_verify` 和隔离 Redis 的 2 项用例覆盖跨租户过滤、撤权空页、归档可见、关闭中隐藏及策略缺失时拒绝响应，另有 53
  项装配、HTTP、游标和包边界回归通过。
- 工作区页码列表和显式计数改用 R2DBC 每批提交的只读快照，共用游标目录的成员与策略校验。`arte_verify` 的 2 项定向用例覆盖
  104 条候选跨批次分页、 总数只计可见空间、末批策略缺失时整次查询失败，以及工作区 Redis 游标兼容。53 项装配、HTTP、游标和包边界回归通过。
- 画布提交与复制回执改用 R2DBC，在同一事务复核原操作者及文章权限。实库覆盖提交与复制回执一致、撤权即隐藏，画布草稿回执仍仅可由原写入入口按幂等键重放。
- 画布详情改用 R2DBC，保留固定正文版本、当前私有草稿、旧内嵌画布和编辑入口标记。`arte_verify` 定向复验覆盖私有草稿版本冲突、画布能力关闭、固定绑定及断链。
  文章装配、画布、AI 资料、ACL 与模块边界实际通过 92 项，旧版文章发版及导出授权升级沿用原前置条件跳过 2 项。
- 画布源校验的当前编辑权限与私有分支资格改用 R2DBC。在事务结束后用 Reactor 计算调度器执行原有源格式校验。
  `arte_verify` 定向用例覆盖合法源、错误摘要、已弃用私有分支和撤权后拒绝校验。另有 35 项文章与包边界回归通过。
- 画布预览查询与重试改用 R2DBC，预览落库前复核文章权限与固定版本绑定，按画布版本锁定 `READY` 状态。
  `arte_verify` 定向用例覆盖缺省 `PENDING`、失败后重试成功、并发成功与迟到失败、PNG 回读、越界与断链。35 项文章与包边界回归通过。
- 画布源与附件下载改用 R2DBC 核验固定绑定、私有草稿和素材引用。厂商对象读取使用现有异步对象接口，在数据库事务结束后进行。
  `arte_verify` 定向用例验证 Draw.io 原始字节、白板原生文件、草稿与正式附件、缺失附件及撤权后无对象读取。对象接口用事务感知测试替身观测，真实对象服务端仍待实测。92
  项回归通过，2 项旧版流程按前置条件跳过。
- 个人阅读与收藏查询及命令改用 R2DBC，同一事务复核文章权限、保存个人状态与原幂等回执。`arte_verify`
  定向用例覆盖同键并发、收藏时间不变、同键异参、回滚与撤权后禁止读取和重放。 装配、资源 ACL 和模块边界通过 61 项，2
  项旧版流程按前置条件跳过。
- 助手试用历史改用 R2DBC，重新核验工作区和助手读取权限，按原试用 ID 顺序仅扫描自身记录。`arte_verify`
  覆盖主体隔离、首页及尾页游标和试用快照回滚。 助手管理与模块边界回归通过 8 项。
- 会话固定的助手历史摘要改用 R2DBC。`arte_verify` 覆盖固定发布版本、撤销使用权限后仍可读摘要、停用后保留同一摘要并标记停用。另有
  8 项助手管理与模块边界回归通过。
- 启用响应式执行时，输入组装所需的助手指令从固定发布版本通过 R2DBC 解析，并在同一事务复核范围、当前助手状态、使用权限及发布摘要。
  实库覆盖固定指令及预期输出、来源版本一致，以及助手停用时拒绝解析。仍走旧事务的会话创建与同步助手校验留待迁移。
- 租户和工作区成员目录改用 R2DBC，事务内复核当前治理权限并读取页码、总数和有效账户名。`arte_verify`
  定向用例覆盖角色升级、两级权限隔离、分页及成员版本。 工作区装配及模块边界共 24 项回归通过。
- 成员治理能力和本人待处理邀请数改用 R2DBC。三个 `arte_verify` 定向用例覆盖个人默认空间禁止交接、组织负责人能力、访客退出、归档只读、邀请归属及过期后从待处理数排除。
  工作区装配与模块边界回归通过 24 项。
- 邀请目标查询改用 R2DBC。先复核发起人的邀请资格，再精确匹配启用账户并取得稳定主体。`arte_verify`
  定向用例覆盖两种范围、首尾空白、拒绝大小写变体及无成员资格，另有 24 项回归通过。
- 租户和工作区的治理邀请列表、本人邀请箱改用 R2DBC。两个 `arte_verify` 用例覆盖原排序、页码与总数、待接受和过期筛选、治理与本人视图字段，以及无治理权限时拒绝读取。
  24 项工作区装配及模块边界回归通过。成员治理 HTTP 控制器移除了原 旧同步 SQL 服务、持久化执行器和直接存储依赖。
- 工作区创建与改名回执改用 R2DBC。通过当前范围门控锁定并复核回执，仍以原版本和时间返回原主体。两个 `arte_verify`
  用例覆盖原主体、归档读取、匿名化撤权响应和无副作用重读。 45 项回归通过，包括响应式入口立即捕获身份、订阅后才查询数据库的约束。
- 租户和工作区策略回执改用 R2DBC。三个 `arte_verify` 用例覆盖原始历史策略、治理权限撤销、两级治理隔离，以及创建与生命周期回执的兼容回归。45
  项工作区与模块边界回归通过。
- 组织租户创建与改名、个人空间初始化与导航偏好回执改用 R2DBC。三个 `arte_verify`
  用例覆盖历史结果和受理时间、现行环境授权复核、已撤权的历史引用与仍可访问的默认空间回执。45 项工作区与模块边界回归通过。
- 成员邀请发出、撤销、拒绝及主动退出回执改用 R2DBC。五个 `arte_verify`
  用例复验两级范围、本人读取、无成员关系的拒绝回执、逻辑过期、当前治理权限撤销、再次加入后旧退出回执失效及工作区改名回归。45
  项工作区与模块边界回归通过。
- 接受邀请、成员改角色、移除及负责人交接回执改用 R2DBC。实库覆盖本人和跨主体、接受邀请后的成员版本变化、成员角色变化、移除回执为空以及原交接结果。工作区
  HTTP 通用回执入口已移除 旧同步 SQL 回退。
- 文章目录创建和详情改用 R2DBC。两个 `arte_verify` 用例复验创建策略、父级权限和目录环路、目录与初始 ACL、审计和 Outbox
  的原子提交、并发幂等重放，以及父目录撤权后隐藏父标识。另有 59 项资源 ACL 和模块边界回归通过，2 项沿用既有前置条件跳过。
- 新建文章与移动目标的目录候选改用 R2DBC。每批最多 50 个目录，按当前工作区成员代次批量检查目录读写授权。实库以 250 个不可见候选和
  31 个可见目录复验空页续读、30 条分页、无重复、撤权和游标用途隔离。两个实库用例及 59 项回归通过，2 项沿用既有前置条件跳过。
- 批注线程、选定线程及回复分页改用 R2DBC。实库验证原排序、过滤已删除评论和线程、分页、固定的当前正文版本、正文变化时标记锚点待确认，以及撤权后隐藏线程。两个实库用例和
  59 项回归通过，2 项沿用既有前置条件跳过。批注写入及其通知仍待迁移。
- 文章集合创建和详情改用 R2DBC。实库复验有封面集合、初始成员版本、外层回滚、并发幂等、摘要冲突、Outbox
  单次提交和撤权后隐藏详情及拒绝重放。两个实库用例和 59 项回归通过，2 项沿用既有前置条件跳过。
- 文章集合和回收站列表改用 R2DBC。实库跨批扫描 105 个无权查看的集合，复验可见总数、分页、移入回收站后的分流和恢复权限、撤权后的计数。两个实库用例及
  59 项回归通过，2 项沿用既有前置条件跳过。
- 文章集合编辑、回收和恢复改用 R2DBC。回收时在同一事务停用自动共享规则、推进 ACL
  与工作区授权代次并保存回执。实库复验回滚、版本冲突、无变化写入、幂等重读和恢复后规则保持停用。两个实库用例及 59 项回归通过，2
  项沿用既有前置条件跳过。
- 集合成员和标题读取改用 R2DBC。同一事务读取成员版本、按原顺序扫描现行关系并核对每篇文章的读权限。实库复验分页、历史关系过滤和撤权后的成员总数及标题。两个实库用例及
  59 项回归通过，2 项沿用既有前置条件跳过。
- 集合成员加入、移除和排序改用 R2DBC。实库覆盖自动共享确认、回滚、幂等重放、排序、移除后推进
  ACL、再次加入增长关系代次，以及按新代次登记共享任务。两个实库用例及 59 项回归通过，2 项沿用既有前置条件跳过。
- 文章集合复制改用 R2DBC。实库复验来源和成员版本、源成员原顺序、复制内事务回滚、独立 ACL、原回执重放和撤权拒绝。集合 HTTP
  路由已全部改用 R2DBC。两个实库用例及 59 项回归通过，2 项沿用既有前置条件跳过。
- 目录内容和目录回收站改用 R2DBC。实库复验根目录与子目录隔离、按可见记录分页、文章摘要及当前修订、撤权后的隐藏结果和回收站的父标识脱敏。两个实库用例及
  59 项回归通过，2 项沿用既有前置条件跳过。
- 文章目录位置读取改用 R2DBC。实库复验目录可读时返回原位置，目录权限撤销后隐藏目录和排序值并保留位置版本，文章权限撤销后隐藏整条结果。两个实库用例及
  59 项回归通过，2 项沿用既有前置条件跳过。
- 目录改名、移动、排序、回收和恢复改用 R2DBC。层级扫描使用当前行锁，沿用 32
  层上限及拖放排序规则。实库复验无变化改名也隐藏不可见父目录、停用自动共享、回滚和重放、禁止环路及回收非空目录。两个实库用例及
  59 项回归通过，2 项沿用既有前置条件跳过。
- 单篇文章移动和排序改用 R2DBC。同一事务保存位置及文章版本、目录关系代次、自动共享影响、检索元数据工作项和回执。实库复验回滚、重放、移出旧目录后更新
  ACL、重新加入时核对共享确认、按新关系代次派生任务及仅排序时保留文章版本。两个实库用例及 59 项回归通过，2 项沿用既有前置条件跳过。
- 批量移动改用 R2DBC。保留最多 48 篇的上限，在同一事务保存逐项和批量回执。实库复验后续文章版本冲突时回滚前序移动、请求中的文章顺序、派生幂等键及目标目录撤权后禁止重放。两个实库用例及
  59 项回归通过，2 项沿用既有前置条件跳过。
- 文章旧标签的读取和替换改用 R2DBC。公共标签启用时继续按原契约关闭旧入口。实库复验规范化去重、保留字典显示名、版本与检索工作项、回滚、无变化写入和撤权。合并复验通过
  89 项实库测试和 114 项回归，2 项旧版流程沿用既有前置条件跳过。
- 平台公共标签树的浏览、详情、检索和归档列表改用 R2DBC。实库复验路径顺序、子节点标志、分页总数、全角规范化与通配符字面匹配，以及归档治理权限和成员撤权。两个实库用例及
  65 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 平台公共标签创建、归档和恢复改用 R2DBC。实库复验名称冲突、并发幂等、父节点回执、禁止归档仍有活跃子节点的标签、拒绝自挂载、外层回滚及审计和
  Outbox 的单次提交。两个实库用例及 65 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 平台公共标签移动、排序与改名改用 R2DBC。实库复验兄弟节点的版本和分支回执、排序冲突、回滚与重放，以及改名在同一事务刷新已绑定文章的检索任务、作废旧租约。两个实库用例及
  65 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章公共标签绑定的读取、替换以及标签关联资源列表改用 R2DBC。实库复验归档标签拒绑、绑定与文章版本及检索工作项的回滚、逐资源过滤分页，以及仅保留读权限时可读取原回执。平台公共标签
  HTTP 路由已全部改用 R2DBC。两个实库用例及 65 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 公共标签的 旧同步 SQL 配置与存储已移至测试源码。应用启动时由 Spring 使用 R2DBC 工厂核验两张公共标签表。启动包已移除公共标签
  旧同步 SQL 适配器。
- 租户和工作区的展示型权限检查改用 R2DBC。每批在同一读快照查询去重后的范围，保留最多 100
  项及输入顺序。实库复验不存在与撤权、个人默认空间保护、租户更新所需的数据库 RBAC 权限，以及关闭中的常规动作与核对动作。3
  项实库检查和 62 项回归通过。
- 文章评论编辑、删除，以及线程解决、重开、重定位和删除改用 R2DBC。实库复验正文已更新时拒绝旧锚点、回滚评论更新、同键异参冲突、删除后隐藏回复、当前权限下的回执重放，以及通知、审计和
  Outbox 的单次提交。1 项实库组合用例和 89 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 批注创建和回复改用 R2DBC。同一事务保存线程、评论、已获授权的提及及回复通知、审计、Outbox 和回执。实库复验 Unicode
  锚点、整体回滚、并发幂等、提及去重、免打扰、成员撤权后的回执限制及回执与线程版本的区别。3 项实库用例和 111 项回归通过，2
  项旧版流程沿用既有前置条件跳过。
- 文章回收站列表改用 R2DBC。以文章 ID 续扫，在核验当前还原资格后分页。实库复验只显示回收状态、顺序和下一页、跨租户隐藏，以及撤权条目不计入分页。2
  项实库用例和 89 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 单篇与批量回收改用 R2DBC。保留最多 50 篇和请求顺序，回收状态、ACL 代次、交付及条目撤销、索引工作项、通知、审计、Outbox
  和回执同事务提交。实库复验末项版本冲突使全批回滚、公开交付凭据代次与索引目标版本、重放及还原资格撤销。2 项实库用例和 89
  项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章还原改用 R2DBC。同一事务校验还原和目标目录权限并推进文章版本、目录关系代次及 ACL
  版本。实库复验整体回滚、位置变更、幂等、撤权后限制回执，以及历史交付与条目维持撤销。2 项实库用例和 89 项回归通过，2
  项旧版流程沿用既有前置条件跳过。
- 移除旧批注和回收服务的 旧同步 SQL Bean。协作能力从实际控制器装配判断，原协作表的启动检查由 Spring 使用应用的 R2DBC
  工厂执行。附件、交付及导入导出的旧存储仍在迁移范围内。
- 文章变更事件查询改用 R2DBC，保留私有响应头、初始水位和每页最多 50 条的续读契约。实库复验批注写入后可续读、空页水位保持、分页、非法游标及成员撤权后的不可见性。2
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 站内通知标记已读改用 R2DBC。同一事务复核当前身份与空间读取权限，只修改本人未读通知；重复请求保留首次阅读时间。实库复验非法通知标识、其他成员持标识提交、事务回滚和重复提交。1
  项实库用例和 59 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 首页文章、我创建、共享、最近阅读和收藏列表改用 R2DBC。一致性读快照内每批扫描 100 条候选，最多扫描 10
  批；逐项校验文章权限，只为当前页补齐对应修订的封面和摘要。实库复验公开标签、规范标签名、无 ACL
  条目过滤、按候选续页、游标与筛选绑定、个人收藏隔离和成员撤权。3 项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 站内通知列表、随列表触发的维护复查和每 60 秒扫描的维护任务改用 R2DBC。保留个人免打扰、最多 100
  条候选、审阅参与者或文章编辑者资格以及按事实去重。实库复验通知隔离、审阅资格、已读回显、来源修订变化、到期提醒、任务补发和事务回滚。3
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章访问申请改用 R2DBC。同一事务复核申请者空间资格、文章状态、申请者与创建者的当前文章权限，只向仍可读取且未禁用通知的创建者登记去重后的申请。实库复验重复申请、空目标、已有读权限、撤权、双方收件箱隔离和回滚。2
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章维护计划详情与保存改用 R2DBC。查询保留空计划、逾期状态选择和来源变更判断。保存同事务锁定责任主体，校验文章读写资格、责任人读取资格和当前修订，保存计划、审计、Outbox
  与回执。实库复验责任转移、既有验证时间保留、错误修订、回执重放、撤权与失败回滚。2 项实库用例和 61 项回归通过，2
  项旧版流程沿用既有前置条件跳过。
- 文章引用与反链改用 R2DBC 快照读取。保留两个方向各 50
  条的限制，公开标题来自固定修订；当前资格失效时出站引用保留不可用标记，入站反链隐藏。实库复验固定标题、来源修订状态、锚点绑定与撤权过滤。2
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章引用建立和解除改用 R2DBC。同一事务复核目标编辑资格、来源读取资格及固定修订锚点，保存引用变更、审计、Outbox
  和回执。实库复验错误锚点、错误目标、写入与删除回滚、回执重放，以及解除后双向查询保持一致。2 项实库用例和 61 项回归通过，2
  项旧版流程沿用既有前置条件跳过。
- 文章模板列表改用 R2DBC。保留 50 条上限、固定来源修订、模板停用过滤、工作区资格及来源文章授权校验。实库复验模板停用、来源文章无权限及成员撤权。2
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章模板登记和停用改用 R2DBC。登记复核来源读写及导出资格，拒绝非整篇修订、限制传播的正文和带附件的来源。停用保留版本校验，变更、审计、Outbox
  和回执同事务落库。实库复验带锚点申请、访问限制、停用版本冲突、回执重放和回滚。2 项实库用例和 61 项回归通过，2
  项旧版流程沿用既有前置条件跳过。
- 从模板创建文章改用 R2DBC。同一事务复核模板有效版本、固定来源读取与导出资格、目的空间创建资格和传播限制，写入私有副本、新的正文节点标识、传播决定、审计、Outbox
  与回执。实库复验停用模板、无来源权限、沿用原固定正文、重复请求及全量回滚。2 项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章审阅记录、意见及候选审阅人改用 R2DBC
  快照读取。保留候选分页与成员顺序，重验候选人的当前身份、成员资格、文章读取和批注权限。审阅意见只向参与者和当前编辑者返回。实库复验空页、参与资格、意见、当前修订匹配及撤权后审阅人不可用。2
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章审阅发起改用 R2DBC。在事务中复核固定修订、发起编辑资格以及审阅人的当前读取和批注资格，审阅、按设置生成的站内通知、审计、Outbox
  和回执一同提交。实库复验拒绝自审、归一化说明、通知、回执重放和失败回滚。2 项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章审阅退回、批准、改派、取消及意见写入改用 R2DBC。同一事务执行当前权限、参与者、状态和版本校验，写入审阅、意见、通知、审计、Outbox
  与回执。实库复验非审阅者审批、错误版本、通知接收范围、回执重放和整笔回滚。文章治理 HTTP 入口已移除 旧同步 SQL 事务桥注入。2
  项实库用例和
  61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 普通文章复制改用
  R2DBC。同一事务处理固定修订、传播限制、目标目录授权及共享确认，保存新文章、固定修订元数据、来源记录、资产绑定、传播决定、投影、审计与回执。实库复验传播拒绝、固定标题摘要、继承已授权封面、来源引用、重放与原子回滚。2
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 目录和明确选中文章的复制改用
  R2DBC。保留来源目录版本、可选择的文章范围和顺序，目录、文章、各自的授权及回执同事务写入。首次实库复验被测试空间默认禁止建目录的策略拒绝，按既有目录测试启用验收空间政策后复跑通过。覆盖选中非本目录文章时整批回滚、复制排序和回执重放。2
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 独立授权目录和文章改用 R2DBC 快照读取。保留先目录后文章的游标、读取上限、父级隐藏和主体绑定，授权事实损坏时返回失败。实库首次复验发现父子目录的夹具清理顺序问题，随后发现
  MySQL 布尔表达式的 BIGINT 类型无法按 Boolean 解码。调整测试清理顺序及归属标识读取后，2 项实库用例和 61 项回归通过，2
  项旧版流程沿用既有前置条件跳过。
- 文章访问限制预览改用 R2DBC。保留资源授权管理权限，在当前事务读取限制类型、主体列表、文章版本和 ACL
  版本。实库复验只读成员无法预览、限制主体按原契约展示、两个版本正确返回。2 项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章访问限制更新改用 R2DBC。同一事务按稳定主体标识锁定相关账户，复核当前管理权限、成员状态、在途交付与文章及 ACL
  版本，保存限制、版本和授权事件。实库复验禁止自我拒绝和无管理资格的允许名单、主体缺失、撤权和恢复、重放、无变更回执及回滚。2
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 加入共享容器前的受众预览改用 R2DBC。读取与写入确认使用相同的自动规则排序、到期过滤与摘要计算。实库复验受众、预览摘要与创建确认一致，以及缺失确认时的拒绝和共享任务登记。3
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 共享规则列表、状态及最近任务进度改用
  R2DBC。保留归档后可查看并撤减共享的权限语义，规则排除项和后台任务经当前文章授权过滤。实库首轮的排除项夹具影响了同例后段的自动共享生成，隔离夹具后复跑通过。覆盖归档权限、不可见引用过滤和任务状态。2
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章、目录及集合的共享 ACL、管理列表、本人收到和本人签发的授权改用
  R2DBC。保留权限区别、分页总数、本人授权的成员代次匹配、归档撤减语义和共享模式来源过滤。使用原有不暴露内部成员代次的展示契约。2
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章类资源的直接授权改用 R2DBC，文章与通用资源的授权入口共用同一事务实现。保留可委派动作、接收者成员代次、期限与 ACL
  版本，授权记录、所属范围授权纪元、审计、Outbox 和幂等回执同事务提交。实库复验越权、过期、成员代次、版本冲突、重放与回滚。2
  项实库用例和 81 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章类资源的撤销授权和主动退出改用同一 R2DBC 实现。保留管理、空间治理、本人签发和受领人的权限区别，核对 ACL
  和授权记录版本，单条授权的撤销历史与其他独立来源保留。实库复验越权、禁止退出创建者授权、撤销回滚、重放和其他授权继续有效。2
  项实库用例和 81 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章类资源的共享模式变更改用
  R2DBC，文章与通用资源入口共用同一事务。实库复验越权、重复规则、回滚、重放、切回显式授权后保留独立授权。首次复验误从本人签发列表查找模式生成的授权，按原契约改从管理列表检查生成和撤销历史后复跑通过。2
  项实库用例和 81 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 通用资源 ACL 详情与管理分页对文章、目录及集合改用 R2DBC。详情须具备当前 ACL
  管理权限，归档后管理者仍可按分页读取授权记录以便撤减。实库从通用资源入口复验详情、分页及两种归档权限，2 项实库用例和 81
  项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 共享规则的成员预览改用 R2DBC 快照读取。保留候选上限、按可读成员分页和排序、关系代次、文章及 ACL
  版本、共享资格。实库复验标题和三个版本、空页、页码边界和归档拒绝。2 项实库用例和 61 项回归通过，2
  项旧版流程沿用既有前置条件跳过。指定接收者后的复核在下一子步骤迁移。
- 指定接收者的共享预览改用 R2DBC。快照读取后锁定相关账户和容器，复核接收者当前资格、期限、容器版本及每篇文章的关系代次、文章版本和
  ACL 版本。实库复验主体已可读、私有文章拒绝空间受众、过期拒绝以及归档拒绝。2 项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 固定和自动共享规则的创建改用 R2DBC。固定规则的授权及来源代次、自动规则未选成员的隐式排除、资源授权纪元、审计、Outbox
  和回执随规则同事务提交。实库复验两篇文章的固定授权、自动排除、版本冲突、重放和整批回滚。2 项实库用例和 61 项回归通过，2
  项旧版流程沿用既有前置条件跳过。
- 共享规则更新和撤销改用 R2DBC。替换排除项时保留当前不可见的记录，自动转固定时停用已离开容器的共享来源，归档后仍允许撤减。实库复验无变化回执、隐藏排除项保留、版本冲突、归档撤销、重放和回滚。2
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 共享任务重试改用 R2DBC，规则版本、当前成员代次、任务入队、审计、Outbox 和回执在一个事务处理。文章组织 HTTP 控制器已移除 旧同步
  SQL
  事务桥和同步身份注入。实库复验版本冲突、拒绝撤销规则的重试、回滚及幂等入队。2 项实库用例和 61 项回归通过，2
  项旧版流程沿用既有前置条件跳过。
- 自动共享的定时消费者改用 R2DBC。在事务中重取可信主体、规则与成员代次，保护并发尝试号，原子保存授权来源、ACL、审计、Outbox
  和任务状态。实库并发消费只生成一条授权来源，已变更的成员关系记为跳过。2 项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 普通附件上传凭据改用 R2DBC。核对租户和空间创建策略，申请单、私有 ACL、创建者初始权限、审计、Outbox
  和回执在一个事务写入。实库复验普通与分片上传时限、旧读取路径兼容、策略拒绝、幂等与整笔回滚。3 项实库用例和 61 项回归通过，2
  项旧版流程沿用既有前置条件跳过。
- 普通附件停用改用 R2DBC。同一事务检查删除资格、归属、版本和引用，更新附件状态、分片及外部删除标记。实库复验待上传附件停用、外部分片删除交接、回滚及重放。2
  项实库用例和 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。七牛删除由原存储消费者后续执行。
- 普通附件上传完成改用 R2DBC。事务外读取输入并校验大小、摘要和媒体，写事务重新核对当前主体、上传凭据和期限，按有界分片顺序写入，状态、审计、Outbox
  与回执同事务提交。Servlet 输入、临时文件和媒体校验使用既有 `boundedElastic`，R6 按 5.8.2 验收取消、饱和和临时文件资源回落。2
  项实库用例和 61 项回归通过，覆盖小文件字节、8 MiB 加 1 字节真实分片、摘要拒绝和回执重放，另有 2 项旧版流程按原条件跳过。
- 附件过期清理改用 R2DBC。定时按期限分页选取，写事务锁定并复核状态、期限及引用后停用。实库并发清理只推进一次未引用附件版本，仍被修订引用的到期附件保持可读。2
  项实库用例和 61 项回归通过，另有 2 项旧版流程按原条件跳过。
- 文章索引状态查询改用 R2DBC。在同一条查询读取重建记录与工作项统计，保留默认代次及工作区治理权限检查。实库复验缺省配置、失败与已索引计数、最早待处理时间和越权拒绝。1
  项实库用例与 61 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 文章索引重建的开始、暂停、恢复和取消命令改用 R2DBC。状态、失败工作项恢复、审计、Outbox
  和回执同事务提交。实库复验无索引装配时拒绝、过期版本、越权、回滚、重放和代次保持。2 项实库用例和 61 项回归通过，2
  项旧版流程沿用既有前置条件跳过。后台工作项读取与执行、ES 9 验收仍待后续步骤。
- RBAC 用户列表及按绑定目标查询改用 R2DBC。保留原字段筛选和已分配标记，在同一读快照计算总数并按用户 ID
  分页。查询只取展示字段。实库复验筛选组合、空页、关系标记和密码字段为空，1 项实库用例及 21 项账号与权限回归通过。
- RBAC 角色详情、分页及按用户展示角色改用 R2DBC。保留筛选、关系明细与只标记已启用角色的契约。实库复验分页、停用角色不标记、无效账号拒绝及现有详情字段，1
  项实库用例及 21 项账号与权限回归通过。
- RBAC 菜单详情、分页及按来源绑定查询改用 R2DBC。保留编码优先、菜单顺序、同序号按 ID 分页，以及无绑定时与部分绑定时的标记语义。1
  项实库用例及 21 项账号与权限回归通过。
- RBAC 菜单树改用 R2DBC，移除对应 Mapper XML。实库复验父子关系、筛选后孤立节点的隐藏及原展示字段。
- RBAC 菜单操作分页和按来源绑定查询改用 R2DBC。保留菜单集合、操作状态筛选及绑定标记，分页总数和行使用同一读快照。实库复验空页、有无绑定及已选和未选的三种返回，1
  项实库用例及 21 项回归通过。
- RBAC 按用户覆盖角色、菜单、操作，以及按角色覆盖菜单和操作改用
  R2DBC。清理旧绑定、去重新绑定和缓存失效发件箱同事务提交，审计主体来自当前认证。实库复验回滚、发件箱按缓存去重、不存在的用户不能绑定角色及空集合清除。2
  项实库用例及 21 项回归通过。
- RBAC 角色新增、更新和停用改用 R2DBC。显式绑定可信审计主体，业务行与角色及账号缓存失效发件箱同事务提交。实库复验重复角色编码、停用时同时匹配
  ID 和编码、非空字段更新、审计字段及回滚。3 项实库用例和 21 项回归通过。
- 按角色批量分配与取消用户改用 R2DBC，锁定现存账号并使用数据库账号名，重复选中同一账号只处理一次。保留停用角色取消限制、无变化返回及账号缓存发件箱。实库复验不存在的账号、重复选择、停用状态和整批回滚，3
  项实库用例及 21 项回归通过。
- RBAC 账号资料更新改用 R2DBC，只更新请求提供的业务字段，使用当前认证写审计。实库复验密码和创建审计保持原值、资料回滚，以及账号缓存失效事件随提交生效。4
  项实库用例及 21 项回归通过。
- RBAC 菜单操作新增、更新改用 R2DBC。实库复验已有菜单和操作键的重复新增返回、现有字段保持、显式可信审计，以及菜单操作、角色和账号缓存失效与写入共同提交或回滚。2
  项实库用例及 21 项回归通过。
- RBAC 菜单新增、更新改用 R2DBC。实库复验数据库默认展示标志和版本、更新保留未提交字段、审计主体覆盖以及回滚和缓存失效。3
  项实库用例及 21 项回归通过。
- RBAC 菜单停用及操作状态变更改用 R2DBC。停用菜单、停用匹配操作、删除用户和角色的操作绑定，以及缓存失效发件箱同事务完成。实库复验整条回滚、其他权限仍有效、缓存事件去重、重新启用操作后旧权限保持撤销。3
  项实库用例及 21 项回归通过。
- 平台模型 ACL 详情和管理分页改用 R2DBC，与派发校验共用模型资源事实和 ACL 读取。实库复验工作区和租户归属、仅模型使用资格无法读取
  ACL、按授权主键分页及派发事务复核。2 项实库用例和 81 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 模型授权撤销改用 R2DBC。复核当前撤销资格、ACL 与授权版本，撤销记录、对应租户或工作区授权纪元、审计、Outbox
  和回执同事务提交。实库复验两种归属、授权重放、其他模型使用授权继续有效和事务回滚。2 项实库用例和 81 项回归通过，2
  项旧版流程沿用既有前置条件跳过。
- 模型直接授权改用 R2DBC，文章与模型复用当前接收主体、成员代次、目标种类政策和期限校验。模型使用动作仍须检查发布状态及租户使用范围，授权、纪元、审计、Outbox
  和回执同事务提交。实库复验模型授权与重放、租户使用范围缺失时拒绝、租户成员代次及回滚。跨空间生成用例首次因测试使用旧配置键失败，改用现有本地模型端点种子后复跑通过。3
  项实库用例和 98 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 模型共享模式变更改用 R2DBC。检查当前管理及受托动作资格，模式授权、ACL、所属租户或工作区纪元、审计、Outbox
  和回执同事务提交。实库复验重复规则拒绝、开启和退回显式模式、重放及独立模型使用授权保留。2 项实库用例和 98 项回归通过，2
  项旧版流程沿用既有前置条件跳过。
- 模型的单项和纯模型批量授权展示改用 R2DBC，只读快照按输入顺序返回允许、动作未注册、资源缺失及未授权状态。实库复验重复输入顺序以及
  ACL 权威事实错配时整批失败。2 项实库用例和 98 项回归通过，2 项旧版流程沿用既有前置条件跳过。
- 预算账户的自助核对和责任人展示改用 R2DBC，在一个只读快照核对账户归属、当前 RBAC 操作、两级成员关系和
  ACL。实库复验关闭中的空间、自助核对、具名责任人、多个主责任来源的冲突和越权拒绝。3 项实库用例和 15 项回归通过，无跳过。
- 预算账户 ACL 详情和分页改用 R2DBC。在当前事务核验账本归属、ACL 和明确的责任人分配权限。实库复验空间拥有者凭核对权限无法浏览管理
  ACL，取得明确分配权限后可查询及分页。3 项实库用例和 15 项回归通过，无跳过。
- 预算账户授权与主责任人替换改用 R2DBC。只接受当前有效的直接主体，同事务撤销原主责任授权、写入新授权并发布授权纪元、审计、Outbox
  和回执。实库复验单一主责任人、原撤销历史、拒绝全空间目标、回滚、幂等，以及替换后的核对权限。3 项实库用例和 35 项回归通过，无跳过。
- 预算账户责任人及管理员授权撤销改用 R2DBC。复核明确分配资格、ACL 和授权版本，撤销、授权纪元、专用审计事件、Outbox
  和回执共同提交。实库复验关闭中的空间拒绝分配治理、回滚仍可核对、撤销成功后禁止核对和回执读取、撤销回执重放。3 项实库用例和
  35 项回归通过，无跳过。
- 密码更新改用 R2DBC。使用已通过旧密码校验的账户
  ID、精确用户名、创建时间及原密码散列作条件更新，只有当前有效账户且散列仍匹配时才能写入。新散列在有界调度器生成，同事务写入审计与缓存失效。实库验证账号代次不匹配、回滚、旧校验重放以及成功写入。首次夹具邮箱超过表字段长度，缩短后复跑通过
  2 项实库用例和 16 项回归，无跳过。Servlet 认证入口保留至 R6。
- 账号新增改用 R2DBC，使用认证主体审计及服务端默认密码。账号提交后启动独立 R2DBC
  事务，核对原账号后写入初始标签、菜单、操作权限及缓存失效。初始化失败保留已提交账号并记日志，沿用既有异步初始化行为。原
  Mapper 模拟测试改为实库覆盖，验证外层回滚不启动初始化、密码来自配置、默认条目完整、同事务失效事件去重。修正事件数量断言后复跑通过
  4 项实库用例和 20 项回归，无跳过。
- 登录账号、当前密码及权限改用 R2DBC 只读快照。账号校验、直接权限和启用角色的继承权限均从当前数据库读取，删除旧登录 Mapper
  SQL。Servlet 的同步 `UserDetailsService` 在 R6 切换，当前入口等待同一个 R2DBC
  读取。以实库复验未提交的密码及禁用操作对独立登录读取不可见、角色停用后继承权限消失，以及空名、缺失、禁用和空密码拒绝。原
  Mapper 登录用例移至实库覆盖，4 项实库用例和 32 项回归通过，无跳过。
- 存量会话权限刷新改用
  R2DBC。在当前只读快照校验账号主键、精确用户名、创建时间和启用状态，再加载直接权限及启用角色的继承菜单与权限。新的在线记录不写入密码散列。实库验证状态刷新、继承权限、改名、停用、缺少主键及创建时间和代次不匹配拒绝。4
  项实库用例和 25 项回归通过，无跳过。同步 Servlet 和 Redis 入口在 R6 切换。
- 移除用户服务继承的通用 Mapper 接口、角色与菜单及其权限关系的旧 Mapper，以及 RBAC 缓存失效的 旧同步 SQL 路径。存量 旧同步
  SQL
  事务中的账号身份锁仍由现有身份 Mapper 提供。清理构建后用 `arte_verify` 和隔离 Redis 复跑全部 104 项实库用例，另有 210
  项回归通过，2 项旧版流程沿用测试前置条件跳过。
- 附件外部存储定时任务改用 R2DBC，删除旧 旧同步 SQL
  任务及其存储方法。回读校验通过后清除本地字节，失败保留原数据并写入重试时间，已确认分片可在下次任务中续跑。附件行锁与停用互斥，分片按单块释放连接。回读复用现有异步接口，SDK
  写入和删除仍以有界调度器隔离。最终代码通过 1 项 `arte_verify` 实库和 11
  项回归，覆盖校验失败、退避、并发处理、分片续跑和删除。对象存储使用本地替身，真实七牛及任务饱和、取消和关闭的组合验证待按
  5.8.2 执行。
- 附件下载的授权、元数据和范围读取改用
  R2DBC。核对独立附件权限，或核对指定文章修订、封面及本人编辑中草稿的固定引用。字节流按所需分片顺序读取，沿用只读快照和异步对象回读，外部字节继续验证摘要。Servlet
  写出在 R6 切换，关闭字节流会取消续读。首次包边界检查拒绝核心事务 SPI 暴露 Reactor Flux，改用 Reactive Streams Publisher
  后复跑通过 2 项 `arte_verify` 实库和 9 项回归，覆盖范围跨分片、授权拒绝、修订及草稿代次和取消。慢消费者的数据库连接占用及真实七牛的范围传输仍待
  5.8.2 容量验收。
- 文章交付政策查询与变更改用 R2DBC。保留租户上限、空间约束、版本和回执摘要，变更与审计、Outbox、回执同事务提交。匿名阅读会话复用有效交付政策读取。交付政策和匿名阅读会话两项
  `arte_verify` 实库用例通过，另有 10 项回归通过。追加执行的平台工作区政策并发用例在 `arte_rbac_user` 锁读阶段出现 MySQL
  锁等待超时，三项组合构建因此未通过，待用稳定验收环境单独复跑。此次提交保留原平台工作区政策实现。
- 远程图片导入的附件权限、外发政策、有效主机交集及入库事务改用 R2DBC。沿用原网络地址约束与有界下载，入库时重新检查下载经过的所有主机，附件凭据、ACL
  登记、字节内容、审计、Outbox 和回执原子提交。使用本地图片与合成主机验证外发拒绝、主机政策收紧、回滚、重放及同键异参，未向真实站点下载。夹具清理方法及遗漏的资源登记回执断言修正后，1
  项 `arte_verify` 实库和 13 项回归通过。
- 附件粘贴改用 R2DBC。同空间复核读取及附加权限并返回原附件，跨空间复核源和目标资格，保留派生幂等键。内联字节与分片副本、目的空间
  ACL、审计、Outbox 和回执在同一事务提交。实库验证去重、两空间复制、跨分片字节、整笔回滚、重放及撤销读权限后的重放拒绝。首轮超过测试等待时间，延长夹具等待后发现撤权测试的动作值有误，换成注册动作并验证撤权确实写入后，1
  项 `arte_verify` 实库和 9 项回归通过。
- 公开发布和匿名分享的正文、派生附件及内容代次改用 R2DBC
  只读快照。阅读会话与内容读取复用有效交付政策、来源资格和成员代次查询，保留凭据轮换后的会话拒绝、固定修订和范围响应。用固定测试时钟复验会话有效期、过期清理、快照标题与当前作者、公开内容另存标记、凭据和内容代次失效、目录与集合关系变化。修正旧
  HTTP 夹具接口签名后，1 项 `arte_verify` 实库和 12 项回归通过。
- 个人标签关系的新增、删除和展示改用
  R2DBC。以登录用户名约束所属标签，新建和重复绑定沿用原响应合同，删除和显示只处理本人的标签。移除曾在启动时加载所有用户标签且可能保留已删条目的进程内映射。实库复验所有者隔离、旧唯一约束、重复绑定、回滚及账号默认标签。2
  项 `arte_verify` 实库和 10 项回归通过。
- 个人标签查询、树、新增、更新、排序及递归删除改用 R2DBC，移除旧标签
  Mapper。以登录用户名约束根标签及子树，排序请求涉及其他账号的标签时整批拒绝，递归删除在同一事务清理所选标签和关联。实库复验父级归属、树筛选与选中状态、排序、跨账号拒绝、循环父级拒绝和回滚。标签接口及关联定向复验通过
  2 项 `arte_verify` 实库和 10 项回归。
- 便笺分页及详情以 R2DBC 只读快照查询，新增、正文、尺寸、顺序、折叠、主题色与软删除通过 R2DBC
  事务提交。标签筛选和详情校验标签归属及便笺类型，无匹配时返回空页。移除便笺 Mapper、最后的同步标签关系查询和标签关系
  Mapper。实库复验生成主键、分页、跨账号写入拒绝、跨类型关系排除、软删除和回滚。1 项 `arte_verify` 实库和 10 项回归通过。
- 公开发布与分享链接的管理列表改用 R2DBC 只读快照，按来源权限、交付内容代次和当前条目权限展示固定标题。复验跟随候选代次、到期状态、成员关系变化、文章
  ACL 移除和跨账号拒绝。修复协作关闭时的测试装配、实库目录创建夹具权限，以及 MySQL 数值表达式的映射后，1 项 `arte_verify`
  实库和 61 项回归通过。2 项旧版流程按原前置条件跳过。
- 文章导出状态和下载改用 R2DBC 只读快照，按租户、工作区和导出主体过滤，并重新检查文章读权限和两级导出政策。只返回 READY
  结果的文件字节，沿用固定修订文件名和媒体类型。复验待生成状态、跨账号和跨空间拒绝、原始字节以及收紧政策后立即拒绝读取。1 项
  `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。
- 导出受理改用 R2DBC。固定修订校验、两级导出权限复核、任务与原版本回执、审计和 Outbox 在同一事务完成。保留画布源的 ZIP/JSON
  限制和旧回执的请求摘要。实库复验缺失修订、整笔回滚、幂等重放与冲突、唯一入队事件，以及禁止后拒绝重放。1 项 `arte_verify` 实库和
  61 项回归通过，旧版流程跳过 2 项。
- 导出后台任务使用 R2DBC 读取固定修订和附件，等待读取事务完成后在有界资源中生成文件。终态写入前再次复核主体与导出权限，以
  PENDING 条件提交结果。保留原四条扫描上限与 ZIP 字节限制，移除旧 旧同步 SQL 定时调用。实库用带图文章校验 ZIP
  清单和原字节、重复处理保留已提交结果、政策收紧后进入 DENIED。首次实库夹具遗漏附件 Schema 开关，修正后 1 项 `arte_verify`
  实库和 61 项回归通过，旧版流程跳过 2 项。
- 发布和分享预览、固定修订选项改用 R2DBC 只读快照。复核两级交付规则、当前内容权限、固定修订、目录或集合成员代次及发布所需的审阅状态。选项保留最多扫描
  1000 项、展示 100 项的边界。实库覆盖无政策、链接期限、审阅前后、已移动成员的旧选择、候选元数据和跨账号读取。1 项
  `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。
- 撤回公开发布、撤销分享和撤销条目改用
  R2DBC。锁定来源、当前操作者与交付版本，整笔提交撤销、凭据或模式代次、审计、Outbox、回执及公开投影工作。沿用原幂等摘要。实库覆盖条目撤销保持内容代次、整条撤销提升凭据代次、冲突、回滚和重放。撤销入口与原更新入口分别映射后，1
  项 `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。
- 分享凭据轮换和单篇公开复制许可改用 R2DBC，沿用原命令摘要和当前权限复核。轮换仅写入密钥摘要并提升凭据代次，首次提交后返回明文，重放只给回执。复制许可与交付版本、审计、Outbox
  和公开投影工作同事务更新。实库覆盖回滚后旧会话有效、提交后旧会话和密钥失效、重放无明文、复制许可开启与政策收紧后关闭。1 项
  `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。
- 固定与跟随模式切换改用
  R2DBC。开启跟随时在同一事务锁定交付策略、条目、固定修订与当前权限，保留原内容代次及复制许可，按模式写入或清空跟随主体并提升模式代次。实库验证政策拒绝、条目不存在时拒绝、模式切换、重放和主体字段。1
  项 `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。
- 公开发布和分享创建改用
  R2DBC。锁定当前权限、两级政策、来源和固定修订，整笔提交交付指针、条目、派生图、审计、Outbox、投影工作和回执。沿用原标签与图像预算，创建密钥只保存摘要。重放沿用原摘要，并复核原回执中的复制许可，防止同键更换该参数。实库用带图文章验证派生图、回滚、重复发布拒绝、匿名兑换及重放。1
  项 `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。
- 公开发布和分享正文更新改用
  R2DBC。按作用域和预期版本替换快照，推进内容代次和模式代次，保留分享凭据与复制许可，交付指针、条目、派生图及公开投影同事务提交。实库验证回滚后旧附件可读、提交后旧附件代次拒绝、旧会话可读新快照、投影进度和重放。1
  项 `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。该实库运行中 SQL 响应较慢，耗时只作为验收记录。
- 自动跟随消费者使用 R2DBC 扫描原每批 12 条候选。复核连续正式修订、当前跟随者与贡献者、策略及候选状态，整笔提交快照、候选终态、投影、审计和
  Outbox。移除 旧同步 SQL 定时入口，实库验证自动应用、贡献主体失去绑定时保留原内容并进入待确认、切回固定模式后取消旧候选。验收夹具按本次登记的事件
  ID 批量清理。1 项 `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。
- 批量 Markdown 导出在 R2DBC 只读快照中先复核所有条目的读与导出权限，再按请求顺序读取固定修订并在有界资源中生成正文。沿用原数量、去重和总字节限制。实库复验顺序、固定标题和正文、重复项、缺失修订及政策收紧拒绝。1
  项 `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。
- 单篇文件导入的预览与提交改用 R2DBC 复核创建权限及回执。保留原格式、摘要、清单和大小限制，解析在有界资源中执行。附件登记、正文引用替换、文章创建及回执同事务提交。实库验证图像
  ZIP 预览、错误摘要、回滚无附件残留、附件原字节、重放及同键异参拒绝。1 项 `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2
  项。
- Markdown 压缩包批量导入改用 R2DBC
  复核文章、目录及附件许可。保留解析排序与既有路径和大小限制，在同一事务内复用本次创建的父目录、写入附件和文章、登记批量回执。实库覆盖无目录权限、原顺序、父子目录、附件原字节、整批回滚和重放。1
  项 `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。
- 公开发布另存改用 R2DBC，按租户、空间顺序锁定来源和目的范围，读取固定公开修订及派生图。目标私有附件、文章、来源记录、审计、Outbox
  和回执同事务提交。实库覆盖无源空间成员关系的读者另存、旧代次拒绝、目标内容与私有附件、关闭复制后的新请求拒绝及旧回执重放。文章协作
  HTTP 控制器的 旧同步 SQL 事务桥注入已移除。1 项 `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。
- 编辑计划预览与确认提交改用
  R2DBC，保留正文摘要、选定节点和预览确认值。正式修订或私有草稿基准在提交事务内重新读取、校验后写入，和原幂等回执一并提交。实库覆盖错误确认、正式修订回滚与重放、旧基准拒绝、仅更新私有草稿。1
  项 `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。
- 固定文章来源 HTTP 预览改用
  R2DBC，在只读快照内复核成员、资源授权、固定修订及私有草稿，画布资料继续复核其嵌套来源。保留固定标题、正文摘要、选区和文本上限。实库覆盖旧修订读取、摘要和草稿版本不符、无空间成员记录拒绝及模型派发复核。2
  项 `arte_verify` 实库和 65 项回归通过，旧版流程跳过 2 项。画布来源规则通过定向回归，画布素材的嵌套预览仍待实库组合验证。
- AI 上下文的文章来源固定、选区解析、会话资料检查和回放改用
  R2DBC。复用调用方已有的快照，仍按用途检查读取和外发权限，保留片段摘要、引用标识及容量规则。实库覆盖固定修订与片段、错误摘要、同事务校验，以及撤销外发权后仍能回放但拒绝重新固定和派发。2
  项 `arte_verify` 实库和 65 项回归通过，旧版流程跳过 2 项。
- 文章搜索的作者筛选改用 R2DBC，保留可读文章范围、目录校验、作者 ID、名称匹配、分页顺序及游标绑定。实库验证读取授权前后同一作者的可见性、当前账户名匹配和缺失目录处理。1
  项 `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。
- 站内文章关键词的 SQL 查询改用 R2DBC。在只读快照中先复核文章权限，再匹配标题或固定正式修订，保留目录、作者、标签、字数和时间筛选以及分页。实库覆盖无权限时无结果、节点定位、仅标题、Unicode
  字数和公共标签。2 项 `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。索引模式下的源数据复核仍有 旧同步 SQL 调用。
- 移除工作区关闭的 旧同步 SQL 存储、资源保留检查和同步回执装配，历史测试夹具移至测试源码。`clean verify` 在 `arte_verify`
  通过关闭预览、关闭与回执原子性、进度分页和后台租约的 4 项实库用例，24 项回归通过。启动包排除上述旧类，启用文章协作、搜索和
  AI 后公钥入口返回 HTTP 200。启动日志仍记录 旧数据库组件 初始化。
- 公开文章的近期列表和 SQL 搜索改用 R2DBC，按当前发布状态、作用域及可交付条目复核，保留发布时间及检索游标、标题与摘录。实库确认修改编辑正文不会提前改变公开搜索结果，发布新代次后使用新的固定修订。1
  项 `arte_verify` 实库和 61 项回归通过，旧版流程跳过 2 项。显式启用索引的查询仍走现有索引路径。
- AI 文章检索从 R2DBC 快照取得候选，先校验同空间的读取与外发权限，再返回固定修订摘要、排序、检索水位和覆盖范围。实库验证撤销外发权后候选消失，允许回放的历史引用仍可复核。2
  项 `arte_verify` 实库和 91 项回归通过，旧版流程跳过 2 项。
- 工作区文章保留检查按现有文章功能开关启用 R2DBC 实现，移除 旧同步 SQL 检查装配。实库覆盖启用时的保留计数和后台收尾，以及缺少文章能力时阻止关闭。2
  项 `arte_verify` 实库和 66 项回归通过，旧版流程跳过 2 项。重新打包确认旧检查类仅在测试源码，启用文章搜索及 AI 启动后公钥入口返回
  HTTP 200。旧数据库组件 仍初始化，启动期间既有 ES 客户端连接探测出现连接重置，ES 验收归 R5。
- 模型管理详情及版本分页改用 R2DBC，在管理空间事务中复核模型读取资格、动作权限和版本摘要，沿用原有安全响应字段和分页顺序。实库验证仅有使用权限时拒绝详情、授权后的可用动作、精确版本与页末总数。1
  项 `arte_verify` 实库和 32 项回归通过。
- 模型创建选项及 ACL 范围查询改用 R2DBC，复核租户、工作区策略与当前 RBAC 操作权限后返回原选项和清单。实库覆盖个人与租户模型选项、未授权拒绝、空清单和已存清单。1
  项 `arte_verify` 实库和 29 项回归通过，更新了方法安全测试的响应式查询装配。
- 模型停用改用 R2DBC，在管理空间的治理事务中校验权限及预期版本，保留原审计、Outbox
  和回执。独立实库用例通过旧版本拒绝、外层回滚、成功停用、回执重放及同键异参拒绝。1 项 `arte_verify` 实库和 29
  项回归通过。首次将停用并入派发组合时，验收库响应变慢并触发用例内 AI 截止时间，未执行到停用断言。本次以独立用例复验停用，派发组合的完整重跑列入
  R4 组合验收。
- 个人和租户模型创建改用 R2DBC。模型、私有 ACL、创建者授权、租户共享初始范围、授权代次、审计、Outbox
  和回执同事务提交。实库覆盖租户创建额外权限、草稿可用动作、共享范围及回滚和重放。2 项 `arte_verify` 实库和 29 项回归通过。
- 模型资源生产控制器只注入响应式服务。旧目录关联及 ACL 清单手动更新保持关闭，关联入口保留当前权限、版本及已有回执的校验。实库覆盖关闭入口拒绝、无有效会话拒绝，以及版本和
  ACL 清单无新增。1 项 `arte_verify` 实库和 29 项回归通过。历史关联成功回执未构造组合实库场景。
- 租户模型共享页面改用 R2DBC 读取共享策略、凭据脱敏状态与成员选择器。实库确认个人模型不会进入共享管理、凭据状态和维护资格正确、租户成员字段与原接口一致。1
  项 `arte_verify` 实库和 46 项回归通过。
- 租户模型使用范围更新改用 R2DBC。按范围顺序加锁并复核可读取资格，策略、范围索引、租户授权代次、审计、Outbox
  和回执一并提交。实库覆盖未知空间拒绝、清空范围、索引回滚、重放和同键异参拒绝。1 项 `arte_verify` 实库和 46 项回归通过。
- 租户凭据消费者更新改用 R2DBC，按稳定主体顺序加锁，复核责任主体、凭据版本和租户成员代次后与策略、索引、审计及回执同事务提交。实库覆盖旧凭据版本拒绝、记录真实成员代次、回滚及撤销凭据后拒绝重放。1
  项 `arte_verify` 实库和 46 项回归通过。模型共享生产控制器只注入响应式服务。
- 移除租户模型共享的同步应用服务及 旧同步 SQL 控制器桥，旧 H2 契约夹具移至测试源码。`clean verify` 在 `arte_verify`
  通过共享范围、消费者及初始化的 2 项实库用例，另有 46 项回归通过。重新打包确认旧共享服务类未进入运行产物。
- 模型共享启动检查改用 R2DBC 读取当前 MySQL 库的表结构及共享记录。已有租户模型时，关闭共享门控会阻止启动。启动检查不执行
  DDL，并在 Spring 初始化线程限时等待。消费者事务用例在 `arte_verify` 同时覆盖开启和关闭门控的结果，1 项实库及 19 项回归通过，1
  项浏览器验收按既有前置条件跳过。
- 模型 ACL 与资源发布启动检查改用 R2DBC。实库分别写入 ACL 清单和发布记录，验证门控齐备时检查通过，关闭对应门控时阻止启动，随后清理夹具。1
  项 `arte_verify` 实库与 36 项回归通过，1 项回归按既有前置条件跳过。模型发布和凭据的业务存储仍需迁移。
- 模型草稿读取在 R2DBC 事务内核验管理空间与模型读取权限，读取草稿、脱敏凭据状态和精确发布证据。实库验证无权限时拒绝、无草稿、版本匹配、关闭发布检查时返回空状态，以及撤销凭据后的不匹配状态。1
  项 `arte_verify` 实库及 50 项回归通过，1 项按原前置条件跳过。草稿写入、模板与验证仍使用旧事务。
- 模型管理列表改用 R2DBC 扫描当前空间的候选记录，使用原候选上限和签名游标，在事务内核验模型的读取权限及可用动作。实库复验跳过隐藏模型、续页及查询条件变更后拒绝原游标。1
  项 `arte_verify` 实库和 39 项回归通过。
- 旧模型资源管理和 ACL 清单管理的 旧同步 SQL 应用服务退出生产装配，旧契约用例继续使用测试夹具。重新构建确认两项实现及夹具未进入启动包或嵌入的
  AI 模块。`clean verify` 通过 1 项 `arte_verify` 实库及 55 项回归，1 项按原前置条件跳过。运行时使用的资源描述适配和模型发布业务存储仍在迁移范围内。
- 模型凭据撤销改用 R2DBC。持有主体和范围锁后核验责任人及凭据版本，在同一事务清除密文、追加事件与审计并保存脱敏回执。实库验证退组责任人仍能撤销、其他主体被拒绝、外层回滚恢复密文且撤销重放只返回原回执。1
  项 `arte_verify` 实库及 33 项回归通过，1 项按原前置条件跳过。
- 连接模板查询改用 R2DBC，在同一事务核验成员、策略、当前审核目录及出口白名单。实库验证空目录、停用模板与未授权出口的过滤，以及返回字段脱敏。复用的目录指针、出口检查、模型派发与精确预算规则共通过
  4 项 `arte_verify` 用例。应用与核心回归通过 36 项，独立派发复验再次通过 2 项包边界测试，1 项发布回归按原前置条件跳过。
- 审核方案查询改用 R2DBC，在当前模型编辑权限下按有效的审核目录、连接模板及模型适配能力过滤方案。保留游标与主体、空间、模型和目录修订的绑定。1
  项 `arte_verify` 实库覆盖方案过滤、分页和目录变更后的旧游标拒绝，另有 39 项回归通过，1 项按原前置条件跳过。
- 模型草稿保存改用 R2DBC，在同一事务核验编辑权限、精确审核方案、连接资格和草稿版本，提交草稿、事件、审计与原格式回执。1 项
  `arte_verify` 实库覆盖写入、原回执重放与外层回滚，另有 36 项回归通过，1 项按原前置条件跳过。
- 模型凭据首次登记和换代改用 R2DBC，保留凭据种类、原责任人、版本校验、SM4 关联数据及脱敏命令回执格式。1 项 `arte_verify`
  用例覆盖首次登记、换代、验证密文可受控解密、按原幂等键重放与外层回滚。53 项回归通过，1 项按原前置条件跳过。
- 模型验证受理改用 R2DBC。当前验证权限、草稿与凭据代次、审核方案与模板摘要、待领取记录、审计、事件和回执在同一事务内处理。1 项
  `arte_verify` 用例覆盖待领取记录的持久化、重放与回滚，另有 36 项回归通过，1 项按原前置条件跳过。
- 模型验证领取、终态与状态查询改用 R2DBC。实库覆盖只领取一次、领取时受控解密、模拟成功结果提交、出口策略撤销后的失效及重放原受理回执。1
  项 `arte_verify` 用例和 37 项回归通过，含本地 HTTP 模型探测测试。1 项按原前置条件跳过。实际网络探测的动态出口策略及真实供应商验收仍待迁移和验证。
- 清理旧模型草稿应用服务及其 旧同步 SQL 装配。启动包检验确认旧服务和 H2 夹具只存在于测试源码，生产继续复用游标、凭据关联数据和方案核对规则。
  `clean verify` 通过 1 项 `arte_verify` 组合用例与 64 项回归，1 项按原前置条件跳过。模型发布仍使用草稿及验证的兼容存储。
- 模型发布状态查询改用 R2DBC，核验精确发布证据、管理空间权限、凭据代次和当前审核目录。实库覆盖发布有效、模板停用和凭据撤销三种状态。1
  项 `arte_verify` 实库和 39 项回归通过，1 项按原前置条件跳过。发布提交与实际聊天使用资格仍需各自复验。
- 模型发布写入改用
  R2DBC，同一事务复核草稿、凭据、成功验证和审核目录，登记定义来源、不可变版本和发布证据，更新模型状态及授权代次，并写入审计、事件与回执。个人模型实库用例覆盖写入、兼容定义复用、不同摘要拒绝、原回执重放及整体回滚。两次
  `arte_verify` 定向复验通过，首轮 59 项回归通过、1 项按既有条件跳过，补验另有 2 项包边界通过。租户共享发布与真实供应商组合验收仍待执行。
- 模型连接探测的生产出口白名单改由 R2DBC 即时读取，分别在 DNS 与发送前复核，继续固定 DNS 解析结果并限制探测并发。实库验证读取当前及撤销后的出口策略，回环
  HTTP 测试验证两次检查间撤销时不会发送。1 项 `arte_verify` 实库与 20 项回归通过，1 项按原前置条件跳过。模型生成与工具外发的其他出口调用仍需核对。
- 平台 AI 配置能力、出口策略查询和更新使用 R2DBC 当前 RBAC。全局策略的版本写入、事件、审计与回执同事务。2 项 `arte_verify`
  用例覆盖权限拒绝、规范化、权限撤销后拒绝重放和回滚。H2 回归夹具显式装配旧控制器分支后，37 项回归通过，无跳过。
- 平台审核目录、连接与模型方案展示改用 R2DBC，按当前平台管理权限读取同一目录修订并沿用安全视图。1 项 `arte_verify`
  用例覆盖未初始化目录、当前权限、连接停用、凭据脱敏和精确费率展示，另有 36 项回归通过。
- 平台审核目录初始化、连接发布与停用改用 R2DBC。当前权限、目录指针加锁、不可变修订追加、版本比较、全局审计和回执同事务。2 项
  `arte_verify` 用例覆盖空目录初始化、连接的精确版本、后续停用、重放旧回执和整组回滚。另有 36 项回归通过。
- 平台审核模型方案与默认 AI 策略的写入使用同一 R2DBC 目录事务。1 项 `arte_verify`
  组合用例覆盖方案升版、价格不变时复用精确费率、默认额度发布、连接停用和旧回执重放，另有 36 项回归通过。
- 租户和工作区的连接策略候选改用 R2DBC，按当前治理权限读取目录和出口策略。实库覆盖工作区候选受租户上限约束、平台配置管理者在租户范围可读取放行候选、非白名单目的地被过滤及租户不匹配拒绝。1
  项 `arte_verify` 实库与 36 项回归通过。
- 工作区预算规则读取和费率候选改用 R2DBC。实库验证历史模板的冻结额度、目录默认额度与现有规则取最大值、精确费率的已配置标记、100
  条分页及目录换版后的旧游标拒绝。1 项 `arte_verify` 实库与 36 项回归通过。
- 工作区预算规则写入与匹配的既有预算定义、账本额度、账户 ACL、工作区授权代次、审计、发件箱及命令回执使用同一 R2DBC
  事务。实库验证额度下调后已预留和已计费金额仍完整，旧版本拒绝、同键回执重放和整体回滚均通过。首次组合复验中，数值相等的金额因小数位表示不同导致测试断言失败。改为按金额数值比较后，新增实库用例与
  36 项定向回归全部通过。
- 工作区 AI 配置展示与模型候选使用 R2DBC。1 项 `arte_verify`
  用例验证读取不会初始化空间配置和预算、只有当前获准读取的资源版本可见、候选保留精确绑定和费率及策略限制、撤回读取权限后候选消失。另有
  36 项定向回归通过。
- 工作区 AI 首次准备和模型选择使用 R2DBC
  写入，配置与独立预算规则一并初始化，后续模型选择只更新空间配置。验收覆盖冻结模板、精确版本选择、权限撤回后的拒绝、旧回执重放、无隐式账户初始化、审计和事务回滚。1
  项 `arte_verify` 实库与 36 项定向回归通过。
- 模型网关在 DNS 解析前和发送前通过 R2DBC 读取最新出口名单。实库用例验证两次检查的读源及撤权立即生效。本地 HTTP
  用例验证租约已取得后撤权时请求没有发送，连接租约正常释放。1 项 `arte_verify` 实库与 77 项定向回归通过。修正连接治理 H2
  夹具中的重复建表和控制器重复注册后，另有 12 项回归通过。
- 聊天及文章 AI 报价从同一次 R2DBC 查询取得出口许可和策略代次。实库复验覆盖代次变更后使用新值、撤销出口后拒绝报价与发送，并确认没有调用旧
  旧同步 SQL 读源。1 项 `arte_verify` 实库与 87 项定向回归通过。
- AI 控制面启动核验通过 R2DBC 读取当前目录、独立预算规则表和出口策略。实库覆盖合法空目录、当前修订可读及拒绝缺少审核方案字段的旧载荷，拒绝时保留原数据。1
  项 `arte_verify` 实库与 48 项定向回归通过。
- 个人模型使用状态通过一个 R2DBC 事务核验当前成员、模型使用授权、精确发布与凭据代次、空间选择和两级出口策略，并读取当前主体的兼容预算账本。实库用例覆盖出口受限、需要自行准备预算及已有兼容账户三种状态。1
  项 `arte_verify` 实库与 51 项定向回归通过。
- 个人预算准备在同一 R2DBC 事务复核当前资格，按工作区已批准的精确费率创建本人预算定义、账本和空 ACL
  根，连同审计、发件箱和回执一起提交。实库验证初始化金额与归属、旧回执重放、撤回模型使用权限后拒绝重放及事务回滚。1 项
  `arte_verify` 实库与 51 项定向回归通过。
- 模型使用条件明细改用 R2DBC，并复用当前发布、出口、凭据用途和预算规则的核验。实库验证仅读权限只可见空间条件，凭据与个人账户保持未核验。资格齐全时检查通过且响应不包含预算引用和凭据标识，完整撤权后不返回明细。1
  项 `arte_verify` 实库与 51 项定向回归通过。
- 个人模型使用的状态、准备和明细入口已直接依赖 R2DBC 服务。原 旧同步 SQL 实现移到测试源集，用于现有 H2 回归。清洁构建验证启动包不含该
  旧同步 SQL 实现，1 项 `arte_verify` 实库与 50 项定向回归通过，1 项原有模型发布用例按前置条件跳过。
- AI 执行授权的账号到稳定主体解析改用 R2DBC，按当前空间状态和 AI 开关校验范围，并独立核验预算管理权限。实库验证关闭 AI
  后仍可执行授权读取、预算权限需独立授予、关闭中的空间仅接受允许的人工核对范围。1 项 `arte_verify` 实库与 36 项定向回归通过。
- AI 受理前的执行准备改用 R2DBC，在同一事务生成当前授权、审核目录代次、空间选定的精确发布及本人兼容预算。实库复验确认授权范围、资源绑定、批准预算和目录代次一致。1
  项 `arte_verify` 实库与 72 项定向回归通过。
- AI 读取入口通过 R2DBC 在同一只读事务读取资格并按需装配模型及预算。已有稳定主体直接读取，首次绑定才另开身份写事务。2 项
  `arte_verify` 用例覆盖关闭 AI 后的只读授权、加入已有只读事务、按需返回配置及授权范围一致性，另有 72 项定向回归通过。
- 独立控制配置、当前 Grant 和发送前的配置重读统一走 R2DBC，受理准备仍与当前执行主体和截止时间绑定。实库验证两次重读保留精确模型绑定及本人预算，保留旧夹具原同步调用语义后，1
  项 `arte_verify` 实库与 117 项定向回归通过。
- 模型结算的历史费率从 R2DBC 读取，按预留记录固定的精确费率版本匹配，无需当前操作者模型使用权限。实库验证目录新增费率版本之后旧价格仍可用于结算、未知版本拒绝。1
  项 `arte_verify` 实库与 95 项定向回归通过。
- DATABASE 模型资格发现及精确候选解析通过 R2DBC 复核空间选择、精确发布、当前模型
  ACL、凭据用途和出口策略。实库验证资格证明包含授权版本和发布上限，撤掉使用权限后候选仍标记为受保护且不再返回证明。1 项
  `arte_verify` 实库与 72 项定向回归通过，1 项旧发布用例按前置条件跳过。
- 文章 AI 和动作模板的准备凭证使用 R2DBC 保存及按归属读取，成对试用的候选和基线一起提交。实库复验覆盖跨主体拒绝、只清理未使用的过期凭证、保留已受理凭证、精确计划与输入往返及重复写入导致整批回滚。1
  项 `arte_verify` 实库与 44 项定向回归通过。准备后提交仍需迁移目标校验、凭证领取与受理事务。
- 动作模板试用在同一 R2DBC 事务核验启用状态、领取准备凭证、固定输入、登记受理和派发。实库覆盖禁用拒绝、领取时清空临时内容、同键重放以及整体回滚。2
  项 `arte_verify` 实库与 63 项定向回归通过。普通文章和画布动作的目标和工作租约复核另行迁移。
- 普通文章准备动作在 R2DBC 受理事务复核文章权限、正式版本或个人草稿和正文摘要，并锁定当前动作配置后领取凭证。实库覆盖正式正文和草稿放行、摘要变化、文章版本变化及草稿修订变化，以及模板试用回归。2
  项 `arte_verify` 实库与 70 项定向回归通过。
- 画布准备动作在 R2DBC 受理事务复核文章读写资格、轮次状态、工作租约栅栏及有效期、画布草稿版本、编辑实例、固定摘要与当前正文位置。1
  项 `arte_verify` 实库与 63 项定向回归通过。实库覆盖有效租约放行、草稿变更、取消、栅栏失效、过期租约及事务回滚。画布轮次登记、回执关联和候选写入仍待迁移。
- 文章 AI 操作的登记、近期记录、按调用读取和回执关联使用
  R2DBC。准备动作登记沿用原固定计划格式，在同一事务复核权限与文章基准。实库覆盖准备缺失、原键重放、摘要冲突、回执冲突、持久化受理时间及登记回滚。1
  项 `arte_verify` 实库与 88 项定向回归通过。
- 文章 AI 准备记录和模板试用来源使用 R2DBC
  保存与读取。保存时复核当前文章基准或固定资料授权，在同一事务清理有限数量的过期记录。实库覆盖新记录直接供动作登记使用、试用标题取固定修订、来源往返以及过期来源不可读取。1
  项 `arte_verify` 实库与 88 项定向回归通过。准备入口固定选区和写作约定的读取仍有 旧同步 SQL 调用。
- 普通文章会话关联、关联标识列表和会话来源文章读取使用 R2DBC。实库覆盖同键重放、空间隔离、当前文章标题和关联回滚。1 项
  `arte_verify` 实库与 88 项定向回归通过。
- 公开文章会话首次创建在同一 R2DBC 事务复核资格、写入会话与元数据、初始化默认设置并关联文章。实库覆盖原键重放、默认设置与关联同提交，以及关联完成后主动回滚时没有留存记录。1
  项 `arte_verify` 实库与 129 项定向回归通过。
- 文章会话目录的标题过滤、置顶分区、活动状态、总数、锚点和游标使用同一 R2DBC
  只读快照。保留原游标的文章、过滤条件和置顶分区约束。实库覆盖百分号按字面匹配、待确认状态、续页、过滤条件变化拒绝及锚点定位。1
  项 `arte_verify` 实库与 129 项定向回归通过。
- 公开聊天默认设置和既有回执由 R2DBC 读取。修改在会话行锁下复核授权和版本，设置与原键回执一起提交。实库覆盖未设置时的版本
  0、首次修改、旧版本拒绝、同键重放、异摘要拒绝及回滚后可重试。1 项 `arte_verify` 实库与 129 项定向回归通过。
- 发送预检凭证、已确认范围的查询和撤销使用
  R2DBC。凭证以数据库时间计算有效期并记录当前范围版本，撤销在会话行锁下清空授权并递增版本。实库覆盖跨归属拒绝、过期、旧版本拒绝、撤销回滚和新凭证继承撤销后的版本。2
  项 `arte_verify` 实库与 129 项定向回归通过。
- 聊天发送在同一 R2DBC 事务复核会话和默认设置版本及忙碌状态、领取确认凭证、更新确认范围并登记待发送回执。按原键、活动项和近期回执的查询使用
  R2DBC。实库覆盖领取与确认范围整体回滚、同键重放、异摘要拒绝、忙碌拒绝和待处理状态。2 项 `arte_verify` 实库与 129 项定向回归通过。
- 聊天撤回和超时收口使用 R2DBC，关闭待处理命令时释放活动槽位并清除输入。过期扫描逐会话事务收口并批量删除过期凭证。实库覆盖未到期保留、撤回回滚、重复关闭、超时收口和凭证清理。2
  项 `arte_verify` 实库与 129 项定向回归通过。工具 Run 的旧受理路径仍装配 旧同步 SQL 聊天命令门控。
- 绑定助手或固定资料的会话创建使用
  R2DBC，在登记事务复核当前助手发布版本和资料授权。包含固定资料时，同键重放仍复核资料授权。实库覆盖最新助手放行、已替换版本拒绝新会话、已绑定会话仍可解析固定版本、资料撤权后拒绝重放及整体回滚。2
  项 `arte_verify` 实库与 136 项定向回归通过。
- 通用会话列表、置顶和普通分区、元数据详情及修改回执查询使用 R2DBC。实库覆盖原游标续页、归属和分区隔离、非活跃会话过滤、锚点与置顶回退，以及读取原存储写入的回执。1
  项 `arte_verify` 实库与 129 项定向回归通过。
- 会话改名、置顶和取消置顶与原键回执在同一 R2DBC 事务保存，改名同步更新会话快照。实库覆盖改名回滚、活动执行槽位和执行版本保留、无变更回执、同键异摘要拒绝，以及两个命令竞争第
  7 个置顶名额时只有一个成功。名额释放后，原拒绝回执继续重放。2 项 `arte_verify` 实库与 129 项定向回归通过。
- 工具 Run 的状态、固定输入、原键定位、步骤、会话关联、事件游标、预算和停止标记读取使用
  R2DBC。实库覆盖不同归属不可读、预算分币种、事件排他游标、步骤摘要损坏拒绝和回滚后可读。2 项 `arte_verify` 实库与 74
  项定向回归通过。
- 正式宿主的工具 Run 停止在同一 R2DBC 事务复核权限、写入停止回执和标记，并唤醒工作项。唤醒保留当前租约，仅更新工作可用时间和信号序号。相同命令键重放返回原回执。
  `arte_verify` 的 2 个 Run 场景和 74 项定向回归通过，覆盖停止整体回滚、同键重放、租约保留及停止后拒绝子派发。
- 工具 Run 工作项的领取、续租和暂挂使用 R2DBC。按数据库时间复核可见性和租约，多行领取按根 Run 主键取得行锁。1 项
  `arte_verify` 实库与 74 项定向回归通过，覆盖并发领取只有一方获胜、续租保留围栏、暂挂保留期间收到的唤醒、重新领取递增围栏及旧工作者续租和暂挂均被拒绝。
- 根 Run 存储在同一 R2DBC 事务完成资格回调、固定输入、预算初始化、工作项、类型化轮次、会话占用、聊天确认、事件及 Outbox。
  `arte_verify` 的根 Run 受理用例及 74 项定向回归通过，覆盖回滚恢复聊天待确认、预算和事件同事务提交、同键重放及禁止跨受理形态复用命令键。复用会话受理逻辑后的普通模型
  3 个实库场景通过。
- 根 Run 推进在同一 R2DBC 事务检查租约、预期版本、停止标记和原截止时间，保存固定子步骤、检查点、推进回执及事件。结束时释放会话占用。成功时复核最终子
  Invocation 与完整模型结果字节，然后关联最终子调用、选中 Run 回答并保存助手消息事实。`arte_verify` 的成功终态与取消终态分别通过，74
  项定向回归通过。
- 数据库发布模型的根 Run 在实际 R2DBC 写事务内按固定预算计划复核模型账户的当前资格。工具聊天使用 R2DBC
  查询轮次序号、子调用、结果及工具快照，并通过响应式调用控制端口向子调用传播停止命令。5 项 `arte_verify` 实库用例分两批通过，88
  项定向回归通过。实库覆盖固定模型账户放行、缺失账户拒绝、子调用停止与租约围栏。同步模型许可的兼容适配仍依赖 旧同步 SQL。
- 启用工具聊天的应用使用 R2DBC 批量复核正文可读性。按当前归属和归档集合筛选会话，在同一只读快照核验可用会话、轮次候选和根
  Run 指向的最终子调用。1 项 `arte_verify` 实库与 74 项定向回归通过，覆盖归档、会话停用、跨归属隔离、排除中间子调用和拒绝损坏的根摘要。搜索命中回查与索引源的剩余
  SQL 仍待迁移。
- 普通文章 AI 请求、写作动作准备及文章模板试用通过 R2DBC 读取所选正文和引用修订，校验文章会话归属，在同一只读快照中读取本次生效的写作约定。选区边界和上下文计算继续用原规则。1
  项 `arte_verify` 实库与 104 项定向回归通过，旧版用例按现有前置条件跳过 2 项。实库覆盖正式版本冲突、私有草稿、固定修订摘要、会话关联，以及只在明确选择时加入个人偏好。
- 文章集合问答在同一 R2DBC 只读快照复核集合读取及 AI 使用权限、成员版本、文章读取和外发权限，沿用前 100 个可读成员中最多选取
  8 个固定修订的规则。1 项 `arte_verify` 实库和 104 项定向回归通过，旧版流程跳过 2 项。实库覆盖空集合、旧成员版本、固定摘要及由开关禁用集合能力。
- 画布 AI 会话与轮次历史使用 R2DBC。在同一只读快照复核文章读取资格、稳定主体及正式或私有分支归属，继续使用既有时间和标识的排他游标。2
  项 `arte_verify` 实库及 104 项定向回归通过，旧版流程跳过 2 项。实库覆盖同一时间按标识续页、分支隔离及原准备动作租约门控。
- 画布 AI 资料读取、候选详情、选区预览和引用读取使用 R2DBC。在同一只读快照复核主体、文章和分支归属，按原接口约定复核固定资料及画布草稿。2
  项 `arte_verify` 实库及 109 项定向回归通过，旧版流程跳过 2 项。实库覆盖引用和选区读取、候选过期、草稿更新后候选标记陈旧，以及原准备动作的租约门控。两项实库共用时
  947.7 秒，包含夹具及清理。
- 画布 AI 准备资料的登记和准备标识绑定使用 R2DBC，各自在写事务内复核主体及当前文章读写权限。保留旧资料 JSON、有效时间和一次性绑定。1
  项 `arte_verify` 实库与 109 项定向回归通过，旧版流程跳过 2 项。实库覆盖绑定回滚、回滚后重新绑定、有效期和原格式解码、重复绑定拒绝。准备资料组装仍使用旧只读事务。
- 画布 AI 后台扫描、领取、固定输入读取、主体核验和释放使用 R2DBC。领取检查当前状态、退避时间、原归属和围栏，释放只作用于本次领取。2
  项 `arte_verify` 实库与 109 项定向回归通过，旧版流程跳过 2
  项。实库覆盖并发领取唯一胜者、释放后退避、后继工作者领取、旧工作者无法读取或释放新租约，以及既有准备动作的租约校验。后台轮次更新仍使用
  旧同步 SQL。
- 画布 AI 轮次的取消登记和原键回执使用同一 R2DBC 写事务。按当前主体、文章读权限、分支及线程版本校验请求，更新轮次状态而保留线程版本及工作者围栏。1
  项 `arte_verify` 实库与 109 项定向回归通过，旧版流程跳过 2 项。实库覆盖状态与回执整体回滚、原键重放及同键异摘要拒绝。
- 画布 AI 轮次受理在同一 R2DBC 事务重新校验主体、文章写权限、固定准备资料、草稿及线程版本，登记线程和轮次并提交审计、Outbox
  及回执。2 项 `arte_verify` 实库与 109 项定向回归通过，旧版流程跳过 2 项。实库覆盖登记回滚、原键重放、同份准备资料不能换键再次使用、Outbox
  关联及原派发前的租约门控。
- 画布 AI 原键回执和固定输入从 R2DBC 读取，调用关联及取消、超时、异常和其他非成功状态在持锁写事务内推进。终态与对应线程活动槽位原子更新。2
  项 `arte_verify` 实库与 109 项定向回归通过，旧版流程跳过 2 项。实库覆盖取消期间保持调用关联、旧围栏拒绝、取消终态与槽位回滚及释放。成功结果的候选生成和落库待迁移。
- 画布 AI 成功结果的格式校验、转换和布局在事务外执行。候选写入、轮次结果及线程活动槽位在同一 R2DBC 事务提交。2 项
  `arte_verify` 实库和 110 项定向回归通过，旧版流程跳过 2
  项。实库覆盖候选及终态整体回滚、成功和取消终态、旧围栏拒绝及候选到期。定向回归包括现有画布准备、关联、生成、采纳和撤销流程，沿用模拟供应商。
- 画布 AI 任务列表的文章权限检查和采纳、撤销的原键回执读取使用 R2DBC。查询在同一只读快照核验稳定主体、回执结构及所属线程分支，原回执在候选到期后仍可读。1
  项 `arte_verify` 实库和 109 项定向回归通过，旧版流程跳过 2 项。实库覆盖既有回执结构和跨分支拒绝。
- 画布 AI 应用到原草稿及撤销使用 R2DBC。草稿内容和版本、采纳记录、线程版本、审计、Outbox 及原键回执在同一写事务提交。2 项
  `arte_verify` 实库和 110 项定向回归通过，旧版流程跳过 2 项。实库覆盖原草稿回滚、同键重放、撤销恢复原字节及标题保留，并回归普通画布草稿和文章修订。另存新草稿的采纳路径待迁移。
- 画布 AI 另存新草稿复用普通画布的 R2DBC 草稿写入。新草稿、草稿回执、采纳记录、线程版本、审计、Outbox 及原键回执一起提交。2 项
  `arte_verify` 实库和 109 项定向回归通过，旧版流程跳过 2 项。实库覆盖另存整体回滚、同键重放、新草稿和独立编辑实例、撤销恢复空画布，并回归普通画布及文章修订。
- 画布 AI 准备资料从同一 R2DBC 只读快照读取草稿、父轮次、候选、可用历史及固定引用。继续使用原输入格式、摘要及预算裁剪顺序，在同一快照复核保留资料。2
  项 `arte_verify` 实库与 110 项定向回归通过，旧版流程跳过 2 项。实库覆盖正式分支的历史摘要和固定引用、继承资料复核、预算不足裁剪及旧线程版本拒绝，并回归准备动作的派发门控。
- 画布 AI 启动使用现有 R2DBC 连接工厂探测资料、线程、轮次、候选和采纳表，以及工作者租约列。启用新调用时缺表或缺列会拒绝启动，关闭新调用时缺表或缺列会隐藏历史能力。2
  项 `arte_verify` 实库及 109 项定向回归通过，旧版流程跳过 2 项。在同一验收库和隔离 Redis 上开启画布、AI 动作和画布
  AI，应用包返回公钥 HTTP 200，日志确认装配 R2DBC 探测和画布 AI 服务，旧同步 SQL 画布 AI 存储未实例化。应用的其他 旧同步 SQL
  使用方仍会初始化 旧数据库组件。
- 正文章节摘要的独立查询和确认保存使用 R2DBC。读取时按当前正式章节摘要判断已保存内容是否陈旧，保存时在同一事务复核文章读写权限、修订和标题节点，并写入摘要及原键回执。1
  项 `arte_verify` 实库和 109 项定向回归通过，旧版流程跳过 2 项。实库覆盖整体回滚、同修订覆盖、同键异摘要拒绝、旧修订摘要标记陈旧，以及更新正文后仍能重放原回执。AI
  提案直接采纳时的摘要写入随采纳事务迁移。
- 文章写作和文章会话的 AI 采纳回执查询及提交重放使用 R2DBC。在同一只读快照核对原文章、实际落稿文章、回执范围和当前读取权限。1
  项 `arte_verify` 实库和 109 项定向回归通过，旧版流程跳过 2 项。实库覆盖旧回执解码、两个文章都可读时重放、换一个原文章拒绝和落稿文章不存在时拒绝。首次采纳和撤销的业务写入待迁移。
- 文章会话提案登记与按原标识查询使用 R2DBC。登记时在同一事务再次校验文章读取权限及会话关联，按数据库时间清理至多 16
  条已过期提案。1 项 `arte_verify` 实库和 109 项定向回归通过，旧版流程跳过 2
  项。实库覆盖未关联会话拒绝、过期提案不可查、原格式互读及插入和清理一起回滚。会话提案预览组装和采纳物理事务仍待迁移。
- 文章会话提案的可用动作和预览在同一 R2DBC 只读快照查询文章权限、正式或草稿底稿及现有摘要。保留同篇正式来源和明确导出授权的传播限制。1
  项 `arte_verify` 实库和 109 项定向回归通过，旧版流程跳过 2 项。实库覆盖编辑与新建动作、固定选区原文和底稿摘要、工具结果限制及外篇资料不得传播。
- 普通文章 AI 写作结果采纳使用 R2DBC。事务内复核当前文章权限、固定资料、文档摘要和目标修订，复用文章 R2DBC 写入，并原子保存原键回执。1
  项 `arte_verify` 实库和 109 项定向回归通过，旧版流程跳过 2 项。实库以固定 AI
  证据覆盖正式正文回滚及重放、私有草稿、创建新文章和追加到已有文章。文章会话结果采纳和续写撤销还有旧事务调用。
- 文章 AI 续写撤销使用 R2DBC，在同一事务读取原采纳回执、匹配当前底稿及撤销片段，保存修订或草稿和撤销回执。继续向文章写入入口传递原请求的认证对象。1
  项 `arte_verify` 实库和 109 项定向回归通过，旧版流程跳过 2 项。实库覆盖正式正文回滚、原键重放、私有草稿编辑实例校验，以及撤销后恢复原正文摘要。
- 文章会话结果落稿使用 R2DBC。写事务锁定原提案、会话关联、启用会话和当前轮次及调用，复核结果字节、固定来源、底稿及当前权限，再提交正文和原键回执。8
  项 `arte_verify` 实库及 109 项定向回归通过，旧版流程跳过 2
  项。实库覆盖应用落稿及回执整体回滚、证据拒绝后无写入、原键重放，以及已完成调用的固定输入和真实持久化结果字节互读与变更拒绝。模型响应由测试夹具提供。

- 文章 AI 重复准备在 R2DBC 只读快照中复核当前操作者、文章与分支，再比对原计划保存的底稿摘要。1 项 `arte_verify` 实库和 109
  项定向回归通过，旧版流程跳过 2 项。实库覆盖有效底稿、摘要不匹配、编辑后旧修订拒绝，以及准备记录的幂等和回滚。

- 文章 AI 启动时用应用 R2DBC 工厂核对会话关联、操作和章节摘要表。启用动作准备或公共会话提案时，继续检查相应表结构。1 项
  `arte_verify` 实库和 109 项定向回归通过，旧版流程跳过 2 项。实际启动包同时开启文章 AI、动作准备和公共会话提案，启动日志确认
  `articleAiSchemaCheck` 使用 `connectionFactory`，公钥接口返回 HTTP 200。旧同步 SQL 兼容存储和应用 旧同步 SQL 池仍在。

- AI 原键回执优先读取 R2DBC 受理存储，沿用主体、空间、动作或会话、请求摘要和当前资料权限校验。3 项 `arte_verify` 实库和 110
  项定向回归通过，旧版流程跳过 2 项。实库覆盖独立动作、普通会话和登记会话的提交回执，验证回滚后无回执、动作或会话错配时无记录、同键不同摘要时报冲突。

- 文章自动化入口通过 R2DBC 读取文章和固定修订，确认结果时在同一写事务复核当前身份、读取、编辑、导出与固定来源，再复用私有草稿命令保存正文及回执。1
  项 `arte_verify` 实库和 115 项定向回归通过，旧版流程跳过 2 项。实库覆盖确认摘要及来源错配、草稿和回执一起回滚、原键重放，以及正式修订保持原摘要。开启自动化的实际启动包返回
  HTTP 200，自动化任务和 Skill 检查点仍使用 旧同步 SQL。

- AI 自动化任务检查点和 Skill 固定版本改用应用 R2DBC 工厂和事务。写入前在同一事务核验当前权限，保留版本比较、原意图重放与有效试用检查。1
  项 `arte_verify` 实库和 116 项定向回归通过，旧版流程跳过 2 项。首次复验发现显式 UTC 转换与旧 旧同步 SQL
  连接时区不同。改用驱动按连接时区读写时间后，跨驱动读取同一 Skill 时间和任务内容一致。实库覆盖事务回滚、重复登记、撤权拒绝、任务检查点版本冲突、Skill
  试用和发布。启动包确认任务与 Skill 只装配 `r2dbcAutomationStateStore`，公钥接口返回 HTTP 200。旧同步 SQL 自动化存储仍供原
  H2
  测试构造。

- 文章检索增量工作由 R2DBC 领取并按来源版本、围栏和租约提交。同一只读快照读取活动与重建代次、正式文章或固定发布快照，事务结束后写索引。2
  项 `arte_verify` 实库和 109 项定向回归通过，旧版流程跳过 2
  项。实库通过测试索引验证活动与重建代次的相同投影、私有正文限制、已撤销发布的删除标记，以及旧租约不能覆盖重新排队的工作。完整重建、语义投影与索引候选的数据库复核仍待迁移。

- 文章检索重建的任务领取、文章与发布分页、检查点、语义工作回填和代次发布走 R2DBC。索引写入及刷新在数据库事务之外，发布在写事务内复核空间、任务围栏及增量水位。2
  项 `arte_verify` 实库和 109 项定向回归通过，旧版流程跳过 2 项。实库以测试索引验证私有与公开分页推进、语义回填、增量未完成时继续等待，以及追平后刷新并发布新代次。真实
  ES 验收归 R5。

- 文章语义投影的轮询、领取、续租、版本发布、失败重试与旧代次清理走 R2DBC。正文从同一只读快照获取，分块、嵌入和索引请求在事务结束后执行。2
  项 `arte_verify` 实库和 109 项定向回归通过，旧版流程跳过 2
  项。实库用固定嵌入与测试索引验证向量写入前全文版本已可查询、终态及清理标志生效、旧围栏无法续租和索引失败后保留上次在线版本。索引候选复核的
  SQL 仍待迁移。

- 文章检索启动时用应用 R2DBC 工厂核对增量、重建和变更通知表，启用索引时同时核对语义表。2 项 `arte_verify` 实库和 109
  项定向回归通过，旧版流程跳过 2 项。实库执行了含语义表在内的完整探测。实际启动包启用 SQL 检索，日志确认使用
  `connectionFactory`，公钥接口返回 HTTP 200。

- 公开索引检索用 R2DBC 取得发布候选和活动索引代次，查询索引后在新的数据库快照内复核公开资格、当前内容代次和固定正文。索引失败沿用
  SQL 降级与原分页契约。2 项 `arte_verify` 实库和 109 项定向回归通过，旧版流程跳过 2
  项。实库用测试索引覆盖有效发布、过时代次、索引查询期间切换发布代次，以及索引故障回退后复核正文。平台索引检索的剩余 旧同步
  SQL
  路径仍待迁移。

- 本地文章编辑工具用执行上下文在 R2DBC 只读快照复核主体、工作区及文章，并复用正式修订和私有草稿的编辑预览。1 项
  `arte_verify` 实库和 110 项定向回归通过，旧版流程跳过 2 项。实库比对工具和编辑器预览结果，覆盖跨空间拒绝和草稿版本过期。应用同时开启工具聊天、模型发布与本地编辑工具，日志确认工具注入
  R2DBC 修订服务，公钥接口返回 HTTP 200。

- 自动化服务移除生产代码中的 旧同步 SQL 存储构造器和事务适配。旧格式互读保留在测试源码，AI 模块的真实动作受理测试沿用现有
  H2
  库并使用内存检查点夹具。1 项 `arte_verify` 实库和 116 项定向回归通过，旧版流程跳过 2 项。检查启动包及内嵌 `arte-ai`
  JAR，确认自动化 旧同步 SQL 类和测试适配均未打包。整包仍含其他业务使用的 旧同步 SQL、MyBatis 和 旧数据库组件。

- 平台通用资源 ACL 展示入口按输入顺序在同一 R2DBC 只读快照核对主体、空间和领域
  ACL，支持混合类型与重复输入。文章和附件使用领域现有的名单、有效授权来源及状态规则，助手由当前工作区治理者撤销授权，ACL
  版本、授权纪元、审计、Outbox 和回执在同一事务推进。工作区写工具在同一 R2DBC
  写事务复核批准记录、调用与租约、固定绑定、当前成员及菜单操作权限，复用工作区改名与说明命令。结果字节超限时撤销工作区改动及回执。定向复验通过
  10 项 `arte_verify` 实库用例及 116 项回归，另有 2
  项旧版流程沿用原前置条件跳过。实库覆盖混合批次顺序、错空间、授权撤销及数据损坏使整批失败，也覆盖工具同键重放、错误租约令牌、撤权及输出超限回滚。同次构建包同时启用助手、工具聊天及工作区写工具，在
  `arte_verify` 和隔离 Redis 下启动，公钥接口返回 HTTP 200。

- 助手管理的列表、详情、能力、版本历史、创建、复制、保存、发布和停用使用 R2DBC。创建与初始 ACL、授权纪元、审计、Outbox
  及回执一起提交。发布在原事务锁定草稿与原试用记录，核对成功的独立调用及固定输入快照。运行前的助手资格校验复用 R2DBC
  固定发布和试用证据。AI 控制面的准入快照和目录读取装配独立于执行开关。定向复验通过 6 项 `arte_verify` 实库和 66 项回归，另有
  2 项旧版流程沿用原前置条件跳过。实库覆盖原键重放与撤权、草稿版本冲突、可见目录分页、试用发布、停用、审核目录修订及凭据脱敏。助手试用终态来自测试夹具，真实供应商调用仍按
  5.8.1 验收。整包以关闭执行及其依赖功能的有效配置启动，日志确认助手管理和准入快照已装配 R2DBC，公钥接口返回 HTTP 200。

- 私有文章的索引全文、语义和混合检索使用 R2DBC 核对候选与正文。读事务之外调用现有索引及嵌入端口，返回前在数据库当前快照复核文章权限、修订、索引活动代次或语义投影围栏。索引全文沿用已有
  SQL 降级条件，语义与混合检索沿用原失败语义。3 项 `arte_verify` 实库与 64 项定向回归通过，2
  项旧版流程依原条件跳过。实库使用测试索引及固定嵌入，覆盖旧修订、搜索期间切换代次、旧投影围栏、撤权、混合检索与 SQL 降级。真实
  ES 集成归 R5。

- AI 会话检索的命中二次回查和消息定位窗口使用 R2DBC。在同一只读快照核对当前会话归属、活动状态、轮次候选、最终 Run
  子回答和实际结果字节，归档校验仍在数据库事务之外并失败关闭。复验通过 2 项 `arte_verify` 实库和 39
  项定向回归，无跳过。实库覆盖当前标题、旧游标版本、伪造索引命中、归档、结果 Attempt 错配及 Run 最终回答。仅开启查询的实际启动包选择
  `r2dbcConversationSearchReads`，公钥接口返回 HTTP 200。

- AI 会话检索的扫描、回填、重试、同步账本和索引别名锁使用 R2DBC。索引准备与实际发送之间重新检查源版本、归档和数据库租约，取消后释放连接级维护锁。实库通过
  2 项，定向回归通过 79 项，无跳过。用测试索引覆盖标题、用户问题和 Run 最终回答投影、旧租约拒绝、发送前变更归档资格拒绝旧正文、归档清理及锁释放。启动包启用投影初始化并以隔离
  ES 地址探测装配，R2DBC 来源、账本和索引锁完成装配，公钥接口返回 HTTP 200。真实索引初始化和别名切换继续随 R5 的 ES 环境验收。

- 工具控制面的目录登记、固定依赖图、分页、手工刷新与审计回执、发布与停用均使用
  R2DBC。刷新在同一事务追加目录版本与回执，发布复核当前管理身份、两项管理权限、工作区、工具状态和固定契约，并锁定兼容边及版本后写入原始回执。执行关闭时也使用原生存储。通过
  1 项 `arte_verify` 实库用例和 108 项定向回归，无跳过。实库覆盖缺少一项管理权限、撤权后拒绝重放、刷新和发布原子回滚、同键重放及冲突、原格式互读和停用审计分页。整包在关闭执行并启用工具管理时确认三个
  R2DBC 适配器装配，公钥接口返回 HTTP 200。启动验收关闭了自动刷新，刷新事务在独立实库中验证。

- 私有工具绑定的列表、详情、不可变修订、默认准备、保存与启停、升级预览和提交、生效选择及历史都使用
  R2DBC。绑定指针、修订及命令回执原子写入，生效选择与固定方案同事务提交。预览摘要与既有记录格式兼容；撤权、关闭空间 AI
  或固定发布失效时重新判定，停用绑定仍保留单独的可读空间和操作权限要求。定向复验通过 5 项 `arte_verify` 实库和 186
  项回归，无跳过。实库覆盖归属隔离、同键重放、旧预览拒绝、两类写入回滚、关闭 AI 后拒绝激活但仍可停用，以及免费、申请人确认、付费和
  Run 子工具的固定方案复核。整包关闭执行并启用工具管理时选用 R2DBC 绑定存储，公钥接口返回 HTTP 200。

- 工具执行的历史查询权限复核、按次报价冻结检查、Attempt 账单写入与回看已接到 R2DBC。账单写入锁定原调用和
  Attempt，确认预留归属及币种，同一凭据重放只保留一份，冲突证据不得覆盖原账单。工具历史与停止分别要求现有的查询和调用操作权限。2
  项 `arte_verify` 实库和 37 项定向回归通过，无跳过，覆盖账单回滚、并发重放、主体隔离、历史与停止权限分离、UNKNOWN 预留以及
  Run 最终结算和超报价冻结。启用工具计费的启动包配合隔离 Redis，公钥接口返回 HTTP 200。

- HTTP、MCP 工具的连接获取与发送前资格复核使用 R2DBC，在同一事务核实当前账户、空间 AI 使用资格、调用菜单权限和空间 AI
  开关。沿用固定连接及免费工具的边界。2 项 `arte_verify` 实库和 43 项定向回归通过，无跳过。实库调用实际装配的连接管理器，覆盖撤权、空间
  AI 关闭及拒绝带预算上下文。协议回归连接本地测试端点。启用两种工具的整包使用隔离端点探测，公钥接口返回 HTTP
  200，装配探测未发起外部请求。

- 应用装配有 R2DBC 端口时，不再创建目录、发布、刷新、绑定、受理、审批、Run 与核对八个工具 MyBatis
  适配器。工具派发依赖执行查找、Attempt、终态与恢复端口。原生受理、审批与 Run 拒绝缺少同事务响应式授权的提交。整包同时启用工具计费、审批、Run
  和核对启动成功，日志确认八个旧适配器均未装配，公钥接口返回 HTTP 200。定向 `arte_verify` 实库 14 项和回归 117 项通过，无跳过。未使用
  Redis 的全量实库运行通过 161 项、按条件跳过 5 项。加入隔离 Redis 后的全量运行通过 164 项，模型发布和文章增量投影各有 1 项在
  Mockito 初始化阶段报断言，定向复跑两项均通过。联合全量仍有夹具稳定性待复查。

- 模型草稿、发布、工作区 AI 治理与凭据装配在应用中由 R2DBC 端口负责，旧草稿和发布存储、同步模板与执行适配不再创建。原生资格查询独立于执行开关。已持久化的模型发布仍要求
  ACL 与凭据治理，执行开启时还必须装配原生派发资格。通过 3 项 `arte_verify` 实库和 56 项定向回归，既有模型流程按前置条件跳过
  1 项。实库覆盖旧发布缺权威时拒绝启动、原生授权缺失时拒绝启动、审批证据与发布原子提交、凭据复核和共享消费者成员代次。开启和关闭执行的两种模型发布启动组合均通过，公钥接口返回
  HTTP 200。凭据和共享代次用例使用验证夹具，真实供应商请求仍在 5.8.1 验收范围内。

- 租户与空间邀请的启动表结构检查使用 R2DBC。同步邀请适配仅保留在旧业务语义的测试夹具中，启动包中已无该适配。用
  `arte_verify` 复验签发、接受、拒绝、撤销、退出和所有权转移等 7 项实库，并通过 24 项工作区装配与包边界回归，无跳过。启用成员治理的启动包完成邀请表检查，公钥接口返回
  HTTP 200。

- 按 5.8.1 用 Reactor 门控发起两种模型停止与完成顺序。停止先提交且尚无 Attempt 时，只落一个 `CANCELLED`
  终态，迟到的完成被版本条件拒绝。模型结果已持久化且完成先提交时，只落一个 `SUCCEEDED` 终态，迟到的停止返回
  `ALREADY_TERMINAL`。两条路径均检查版本、Attempt、停止回执重放、唯一终态事件及其 Outbox 对应关系，并确认无预算预留。合并取消、终态、结果和预算定向复验，共
  10 项 `arte_verify` 实库及 2 项包边界回归通过，无跳过。本批竞态使用固定结果和无预留调用。有预算且外呼状态不明时的组合竞态继续按
  5.8.1 验证。

- 会话检索查询、内容可见性、投影、同步进度和代次维护使用宿主提供的原生端口。旧 旧同步 SQL 工厂、适配器、Mapper 与 XML
  已移入兼容性测试，生产
  JAR 的内嵌 AI 模块已确认无这些文件。干净构建通过 2 项 `arte_verify` 实库及 97 项定向回归，无跳过。并开启查询和投影初始化的启动包用隔离
  ES 地址确认四个 R2DBC 存储端口完成装配，公钥接口返回 HTTP 200。

- 工具执行列表和统计切换到 R2DBC。候选按现有索引和游标扫描，调用、Attempt、审批、预留、结算和账单按原批量上限在同一只读事务复核。保留历史投影缺失标志、授权复核及未知费用语义。用
  `arte_verify` 通过 2 项实库复验，覆盖分页、历史缺失、主体隔离、投影摘要校验、待核对预留及最终结算。另通过 25
  项回归，无跳过。启动包确认观测应用服务注入原生存储，公钥接口返回 HTTP 200。同步存储仍供旧存储语义与 HTTP 回归夹具使用。

- 文章 MCP 的搜索、固定版本读取、集合列表和编辑预检改用现有 R2DBC 端口。搜索保留游标和扫描上限，返回前复核读取权限并读取固定修订摘要。用
  `arte_verify` 通过 3 项实库复验，覆盖授权前后可见性、编辑预检及外发权限撤销，另通过 33 项回归，无跳过。启用 MCP 的启动包确认文章工具
  Bean 注入原生查询、资料授权和修订端口，公钥接口返回 HTTP 200。MCP 协议调用与异步传输按 R6 验收。

- 通用聊天的表结构检查、命令登记和到期清理使用同一 R2DBC 会话存储，预检读取 R2DBC
  预算账户。文章关联会话沿用创建、初始设置和目录关联的同一事务，缺少对应的原生端口时启动报错。用 `arte_verify` 通过 5
  项实库复验，覆盖设置回执、确认范围、登记回滚、工具 Run 的预算原子性及结果可见性。另通过 90
  项定向回归，无跳过。开启发送、工具聊天和文章会话的启动包验证了原生装配，公钥接口返回 HTTP 200。未装配原生会话端口的组合仍保留兼容实现。

- 文章 AI、画布 AI 和文章自动化的操作人解析使用请求传入的 Spring Security 认证，从 R2DBC 校验有效账号及稳定主体，再进入业务链。用
  `arte_verify` 通过 4 项实库复验，覆盖跨调度线程解析、旧账号指纹拒绝、文章 AI 幂等和回滚、画布资料及自动化事务；另通过 40
  项回归，无跳过。启动包确认文章身份端口注入 R2DBC，公钥接口返回 HTTP 200。

- 人工预算核对的待处理列表、回执和确认提交均由 R2DBC 存储在当前账户权限事务内处理。缺少账户授权或操作人上下文时拒绝，移除了核对存储到
  MyBatis 的回退。用 `arte_verify` 通过 3 项实库复验，覆盖普通模型和工具的核对、撤权、回滚、重复提交和待核对账本。更新旧 HTTP
  测试夹具的独立核对权限后，57 项回归均通过，无跳过。启动包确认人工核对服务注入原生存储，公钥接口返回 HTTP 200。

- 工具聊天的子模型受理、固定输入、回执、事件及派发工作项同库提交，父 Run 已停止时整笔受理回滚。派发前同时锁定当前资格、父 Run
  固定步骤、父 Run 与调用账户的预算、Attempt 及发送标记，提交后才允许外呼。以 `arte_verify` 通过 8 项实库复验，覆盖撤权、错误报价、父
  Run 停止、双账本预留、终态结算及重复提交，另通过 80 项定向回归，无跳过。启动包在模型发布和工具聊天开启时完成原生装配，公钥接口返回
  HTTP 200。子模型终态使用验收夹具的结果和 usage。

- 已持有预算且 Attempt 标记为 `MAY_HAVE_EXECUTED` 时，用 Reactor 门控在 `arte_verify` 复验停止先提交和 UNKNOWN
  终态先提交两种顺序。两者均只提交一个 UNKNOWN 终态，原 Attempt 保持可能已发送，预算进入 `PENDING_RECONCILIATION`
  ，账户预留金额保持不变。停止、终态及核对分录重放均只有一条对应业务记录。合并结算和租约恢复共 12 项实库、2
  项边界回归通过，无跳过。竞态使用固定远端不确定事实，实际供应商停止后的执行和费用仍待组合验收。

- 平台个人空间、工作区目录与写入、偏好、政策、租户查询和治理使用原生装配。同步工作区服务集合移入 H2 测试，宿主中缺少原生写工具存储时拒绝执行。文章与
  AI 兼容代码使用的同步 ACL 和事务门控仍独立装配。用 `arte_verify` 与隔离 Redis 通过 7 项实库、73
  项回归，无跳过。启用已审批写工具及文章功能的启动包确认响应式工作区服务完成装配，公钥接口返回 HTTP 200。

- 文章正文、组织与画布的启动探测改由宿主 R2DBC 工厂执行，缺表或缺列仍会使启动失败。文章检索路由沿用原 SQL
  与索引分流，应用取消同步检索、公开交付和文件导入导出服务的 Bean 装配。用 `arte_verify` 通过 6
  项实库复验，覆盖表结构、投影、分享会话、撤回与固定版本导入导出。回归通过 91 项，2 项按原前置条件跳过。联合启动确认三个新探测执行，公钥接口返回
  HTTP 200。H2 兼容夹具仍可装配旧服务。

- 通用 AI 会话创建、元数据、轮次和分页直接依赖已装配的会话端口。会话分页使用现有平台分页值对象。原生受理开启时，聊天、历史重放和结果采纳只向原生端口取事实，同步证据采纳需要同步存储资格。用
  `arte_verify` 通过 15 项实库复验，覆盖元数据、受理和确认范围、结果回放和文章采纳。另通过 129 项回归，无跳过。通用 AI 与文章
  AI 联合启动成功，公钥接口返回 HTTP 200。

- 助手试用的草稿准备、快照冻结、重放和执行详情共用原生存储。调用详情按调用所属主体读取快照，跨主体返回 `AI_NOT_FOUND`
  。启用原生试用时不再解析旧执行、快照和试用依赖，H2 兼容夹具沿用旧存储。用 `arte_verify` 通过 2 项助手实库测试和 22
  项回归，无跳过。试用发布用例以已落库的受控成功结果验证资格，真实供应商试用仍待组合验证。

- 文章目录、集合和共享 HTTP 继续使用原生读写端口，目录能力按实际控制器装配判断。旧标签端点沿用公共标签开关决定是否开放，同步目录服务移入
  H2 测试装配。用 `arte_verify` 通过 4 项实库测试，覆盖目录、文章创建、标签和 Markdown 导入。回归通过 59 项，2 项沿用原 MySQL
  前置条件跳过。联合启动确认原生文章读写和目录控制器存在，公钥接口返回 HTTP 200。

- 文章正文、修订、草稿与回执 HTTP 只绑定响应式查询和写入，文章身份端口从显式认证对象核验当前会话。同步集合服务和治理存储移入测试装配，文章
  AI 使用原生资料与偏好，写作和治理能力按 HTTP 装配报告。用 `arte_verify` 通过 6 项实库测试，覆盖会话撤效、正文与修订、目录、治理与分享。回归通过
  90 项，2 项沿用原 MySQL 前置条件跳过。运行包开启文章写作、治理、协作、画布及 AI 后启动成功，公钥接口返回 HTTP 200。

- 原生执行启用时，通用 AI 受理、派发和预确认动作直接装配响应式执行、快照、动作票据、预算及回执端口，缺少原生事务许可时拒绝发起写入。宿主通过模型使用准备接口初始化预算，测试兼容配置仍可装配
  MyBatis 执行、快照和预算初始化。用 `arte_verify` 通过 18 项实库及 128
  项回归，无跳过，覆盖普通模型派发资格、资料撤权、动作受理重放、取消及终态。运行包确认原生受理与预确认动作装配成功，未创建通用
  MyBatis 执行和快照 Bean，公钥接口返回 HTTP 200。动作模板预览和配置管理仍有同步 SQL。

#### R4 门禁复验

- 工具目录与绑定的管理许可、独立审批、历史查询和停止均使用响应式宿主授权。实际提交重查当前主体、空间及数据库 RBAC，独立审批仍要求明确的
  `aiTool:approve` 和开启的空间 AI。原生许可禁止调用同步事务重验，兼容存储测试显式使用原 旧同步 SQL 构造。用 `arte_verify`
  通过
  11 项实库测试，覆盖陈旧会话权限、撤权、管理员不可替代独立审批、审批续跑、工具写入和远程连接复核，另通过 64 项回归，无跳过。启用工具、计费及
  Run 的运行包启动成功，公钥接口返回 HTTP 200。

2026-11-20 在 `arte_verify` 配合隔离 Redis 复跑 `R2dbcMySqlIT`，79 项全部通过，无跳过。包边界、AI 受理及资料、
聊天命令、会话、取消、工具工作流、审批、核对迁移及宿主权限的 229 项回归通过。该组合验收包括新旧存储互读，仍需用清除 旧同步 SQL
后的产物完成
R4 出口验收。 工具受理、审批和人工核对迁移后，在同一验收库复跑全量 `R2dbcMySqlIT`，84 项全部通过，无跳过。包边界、工具绑定、受理、审批、
Run、计费、核对和装配的 160 项回归通过。其后文章读接口的实库定向复验记录见上节。 合并文章写作读取、导航偏好、策略及工作区读取后复跑，
`R2dbcMySqlIT` 85 项、定向回归 205 项全部通过，无跳过。 启动包装配复验启用了模型发布、助手、工具审批、核对及文章 AI 资料，
`POST /arte-verify/auth/getPubKey` 返回 HTTP 200。 工作区通用回执入口迁移后，`arte_verify` 配合隔离 Redis 的
`R2dbcMySqlIT` 全量通过 88 项，无跳过。工作区 HTTP、装配、助手治理及模块边界回归通过 57 项。 画布回执、租户及工作区目录迁移后，
`arte_verify` 与隔离 Redis 的 `R2dbcMySqlIT` 全量通过 88 项，无跳过。画布、文章 AI 资料、资源 ACL、 工作区 HTTP 及包边界回归实际通过
141 项，旧版文章发版及导出授权升级仍按测试前置条件跳过 2 项。最新启动包仍含下表所列 旧同步 SQL 依赖。 画布详情和源校验迁移后，再次用
`arte_verify` 启动应用包，同时启用文章组织、画布及 AI 工具审批和核对。`POST /arte-verify/auth/getPubKey` 返回 HTTP
200，旧数据库组件 仍随应用启动。 合并画布、阅读收藏及助手读取后，`arte_verify` 和隔离 Redis 的 `R2dbcMySqlIT` 再次通过全部
88 项。另有
167 项装配及业务回归通过，2 项旧版流程沿用既有前置条件跳过。 合并工作区回执、文章目录、批注读取及集合迁移后，`arte_verify`
和隔离 Redis 的 `R2dbcMySqlIT` 通过全部 89 项，另有 114 项回归通过，2 项旧版流程沿用既有前置条件跳过。
启用文章组织、画布、工具审批和核对启动同次构建的应用包，`POST /arte-verify/auth/getPubKey` 返回 HTTP 200。启动日志确认
旧数据库组件 仍装配，启动包仍包含 MyBatis、旧数据库组件、MySQL 旧同步 SQL 驱动和 Spring 旧同步 SQL。 移除公共标签 旧同步 SQL
装配后，`arte_verify` 实库通过全部 90 项，另有 120 项回归通过，2 项旧版流程沿用既有前置条件跳过。应用包启动并返回 HTTP
200，旧数据库组件 仍随应用启动。 合并工作区展示权限及批注读写后，
`arte_verify` 配合隔离 Redis 的 `R2dbcMySqlIT` 通过全部 92 项，另有 155 项回归通过，2 项旧版流程沿用既有前置条件跳过。
回收站读取构建的启动包开启文章协作、文章治理、工具审批和核对后，`POST /arte-verify/auth/getPubKey` 返回 HTTP 200。启动日志仍记录
旧数据库组件 初始化，包内仍有下表的 旧同步 SQL 依赖。 移除旧批注和回收服务装配后，`arte_verify` 与隔离 Redis 的
`R2dbcMySqlIT` 通过全部
92 项，另有 157 项回归通过，2 项旧版流程沿用既有前置条件跳过。开启协作和治理的启动包通过表结构检查，
`POST /arte-verify/auth/getPubKey` 返回 HTTP 200，旧数据库组件 仍初始化。 合并文章索引管理及 RBAC 用户、角色和菜单查询后，同一
JVM
的回归组合出现工作区装配和文章 AI 测试夹具失败。按测试类隔离 JVM 重跑，`arte_verify` 与隔离 Redis 的 92 项实库测试及 169
项回归通过，2 项旧版流程沿用既有前置条件跳过。启动包已移除菜单树 Mapper XML。 合并 RBAC 绑定、角色、账号资料、菜单和操作权限写入后，按测试类隔离
JVM 复验。`arte_verify` 与隔离 Redis 的 97 项实库测试通过，无跳过。应用回归通过 167 项，2 项旧版流程沿用既有前置条件跳过，核心模块另有
2 项通过。启用文章组织、画布、协作、治理及 AI 工具审批和核对启动同次构建的应用包，`POST /arte-verify/auth/getPubKey` 返回
HTTP 200，仍记录 旧数据库组件 初始化。 扩展 Maven 验收在 arte-ai 模块执行了 807 项，5 项断言失败、6 项错误、2
项跳过，应用实库阶段未启动。失败覆盖
MyBatis Mapper 数量、工具分期脚本与基线、工具配置默认值、管理路由数量、AI 配置烟测装配时读取数据库，以及检索可见性夹具未初始化。文章与通知按定向组合复跑通过，全量
Maven 验收仍待复查。 收件箱和维护任务迁移后的应用包用同一验收库与隔离 Redis 启动，公钥入口返回 HTTP 200，日志记录 R2DBC
维护计划扫描及 旧数据库组件 初始化。 合并首页、收件箱、访问申请和维护计划后再用 `arte_verify` 与隔离 Redis 复跑整个
`R2dbcMySqlIT`
，97 项全部通过。应用回归通过 167 项、跳过 2 项，核心模块通过 2 项。后续引用读接口按上节实库定向验证。
启用文章治理、协作和工具审批启动模板复制迁移后的应用包，公钥入口返回 HTTP 200。旧数据库组件 仍初始化。 移除文章治理 HTTP 的
旧同步 SQL
事务桥注入后，再次启用文章治理和协作启动同次构建的应用包。公钥入口返回 HTTP 200。 合并文章复制、独立授权目录、访问限制与共享读取后，
`arte_verify` 和隔离 Redis 的所有 97 项实库用例通过，无跳过，应用回归通过 167 项、跳过 2 项，核心模块通过 2
项。直接授权迁移后的启动包启用文章和 AI 工具能力并返回 HTTP 200，包内仍有 MyBatis、旧数据库组件、MySQL 旧同步 SQL 驱动和
Spring 旧同步 SQL。
合并文章共享模式、管理查询、规则创建及更新、重试和自动共享消费者后，`arte_verify` 与隔离 Redis 的 97 项实库用例再次全部通过，业务回归通过
169 项，2 项旧版流程沿用既有条件跳过。运行包仍有 MyBatis、旧数据库组件、MySQL 旧同步 SQL 驱动和 Spring 旧同步 SQL，D5、D6
尚未通过。
合并普通附件上传、停用及过期清理后，最新启动包启用文章组织和协作、AI 工具审批与人工核对，`POST /arte-verify/auth/getPubKey`
返回 HTTP 200，启动日志仍记录 旧数据库组件 初始化。 合并普通附件、模型 ACL 查询与写入、模型授权展示后，`arte_verify` 配合隔离
Redis
的 99 项实库用例全部通过，206 项业务回归通过，2 项旧版流程沿用既有条件跳过。跨空间模型生成使用本地模拟端点。 预算账户 ACL
定向验收后，启用文章协作、治理、工具审批和核对的启动包以 `arte_verify` 返回 HTTP 200，启动日志仍记录 旧数据库组件 初始化。
RBAC
Mapper 清理后，使用 `clean verify` 和同一验收环境复跑 104 项实库用例和 210 项回归，构建成功，旧版文章流程按前置条件跳过 2
项。 附件外部存储任务启用后的启动包在 `arte_verify` 返回 HTTP 200，仍装配 旧数据库组件。附件下载构建包继续包含
MyBatis、MyBatis Plus、旧数据库组件、Connector/J 和 Spring 旧同步 SQL。
公开交付装配的首次启动探测在数据库表结构检查仍进行时达到探测时限，测试进程终止。延长探测等待后复跑，应用在
`articleCollaborationSchemaCheck` 获取 R2DBC 连接时触发配置中的 3 秒获取超时，两次均未取得公钥响应。导出后台任务迁移后，用默认连接获取配置和隔离
Redis 再次启动，启用协作、治理、工具审批与核对。
`POST /arte-verify/auth/getPubKey` 返回 HTTP 200，日志确认 旧数据库组件 初始化并在关闭时释放。此启动结果仍为双栈。

启用租户模型共享的整包探测未取得 HTTP 响应。首次在 `toolStartupDiscovery` 超过 30 秒，隔离复验仅关闭工具启动刷新后，
`articleCollaborationSchemaCheck` 在获取 R2DBC 连接时触发默认 3 秒超时。保留两次结果供整包验收复查，当前共享 SQL
事务已通过独立实库用例。 工作区 AI 治理和模型网关出口迁移后的整包，在 `arte_verify` 和隔离 Redis 下启用模型管理、模型发布、助手及文章
AI 资料，`POST /arte-verify/auth/getPubKey` 返回 HTTP 200。同次启动仍装配 旧数据库组件。 公开文章会话迁移后的整包启用了文章
AI、动作和聊天命令。第一次在 `articleCollaborationSchemaCheck` 遇到 R2DBC 连接获取 3 秒超时，使用验收启动参数延长到 30
秒复验仍超时。应用包的该组合启动未取得公钥响应，待复验连接与完整装配。 工具 Run 停止迁移的扩展组合中，
`toolCancellationRechecksWorkspaceAndCurrentPermissionInCallerTransaction` 在 `arte_verify` 执行约 202 秒，工具审批资格检查返回
`AccessDeniedException`，未执行到预期的回滚断言。该用例使用 120 秒的固定请求期限。根 Run 受理迁移后，在验收库重新执行该审批撤权用例，并与
3 个普通模型受理场景合并复验，4 项全部通过。 工具 Run 终态两次组合复验各通过一个场景。第一次成功终态通过、取消终态在测试复用租约后返回
`LEASE_LOST`。取消场景拆分探测与收尾租约后，取消终态通过，同次成功终态在最终复核时因 60
秒租约耗尽回滚。两条终态分别完成实库断言，组合稳定性及停止与完成同时竞争仍待 R4 出口复验。
工具聊天和模型发布同时开启的启动包曾在表结构检查阶段达到探测窗口，并触发 R2DBC
连接获取超时。迁移本地文章编辑工具后以同一验收库复验，工具聊天、模型发布和本地编辑工具同时装配，公钥接口返回 HTTP
200。联合启动成功，审批到工具 Run 的端到端业务验收仍待执行。根 Run 固定预算组合的首次实库复验碰到夹具请求期限，调整测试夹具期限后该组合通过，生产期限配置未修改。

停止与模型终态竞争提交后，以 `arte_verify` 和隔离 Redis 再跑联合全量。168 项实库中通过 166 项，无跳过。模型发布和文章增量投影的两个
Mockito 夹具再次在初始化阶段报断言，未进入 SQL 业务断言。此前对这两项的独立定向复验通过。本次另有 114
项工作区、工具控制与包边界回归通过。随后清理会话检索 旧同步 SQL 适配，以本节上方的干净构建和原生装配复验为证。

2026-11-21 完成工具聊天子模型和付费停止竞态后，在 `arte_verify` 与隔离 Redis 全量复验，首次通过 169 项，模型发布与文章增量投影的同两处
Mockito 夹具仍在初始化失败。将两组测试的接口夹具改用 Mockito 代理实现后，以相同环境复跑，171 项实库和 2
项包边界测试全部通过，无跳过。实库用例仍包含存量数据互读夹具，最终运行包的依赖与连接池需按 D5、D6 独立核验。

同日联合复验新增两项真实模型及一项审批恢复，首次通过 172 项。全量顺序暴露两个夹具问题，审批 Run 推进后生成的根 Outbox
事件未清理，模型重试夹具使用宿主时钟与数据库毫秒时钟比较。补齐夹具清理、只移除该测试遗留的四条事件，并改用数据库时钟后，以
`arte_verify`、隔离 Redis 和两项真实模型复跑，174 项实库及 2 项包边界测试全部通过，无跳过。

| 门禁    | 结果 | 实际证据与剩余项                                                                                                                                                                                                                                                                                     |
|---------|------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| D5      | 通过 | 构建的 `arte-app-boot.jar` 不含 MyBatis、MyBatis-Plus、旧数据库组件、Hikari、MySQL 旧同步 SQL 驱动、Spring 旧同步 SQL 或 旧同步 SQL 自动配置。以该启动包运行，未装配 旧同步 SQL 事务管理器、数据源或 MyBatis 会话工厂。                                                                              |
| D6      | 通过 | 单池装配用例核对唯一的 ConnectionFactory、DatabaseClient 和响应式事务管理器共享同一池，关闭上下文后池释放。打包应用仅配置 `arte_verify` 的 R2DBC 连接，在执行与仅受理两种配置下启动，均未创建 旧同步 SQL 数据源、事务管理器或 MyBatis 会话工厂。                                                     |
| 5.8.1   | 通过 | 同事务派发、模型和工具终态、UNKNOWN、租约恢复、写入回滚及停止／完成竞态均已复验。真实发布、共享模型、助手试用、外发后取消和 HTTP 审批至 Run 成功有实库证据。观看断开、到期和下游停止请求数据均验证了游标补读。真实 Worker 在终态写入提交成功、应用成功信号丢失后读取原调用并结算，外呼次数保持一次。 |
| R4 出口 | 通过 | D5、D6 和 5.8.1 的实库与启动包证据齐备。                                                                                                                                                                                                                                                             |

2026-11-21 直接调用 DeepSeek 官方接口验证两个验收模型。模型目录列出 `deepseek-flash` 和 `deepseek-v4-pro`，两者的普通请求均返回
HTTP 200 与 usage，流式请求均收到正文、usage 帧和结束标记。另一次 `deepseek-flash` 流式请求在首个正文帧后关闭客户端，关闭前尚无
usage 或结束标记。远端执行结果、最终费用及本应用停止后的待核对状态需用同一执行号和账本复验。供应商直连结果单独记录。

同日开启 `ARTE_R4_LIVE_MODELS=true`，用 `R2dbcMySqlIT#nativeToolRunSettlesLiveModelUsage` 分别验证两个模型。每次在
`arte_verify` 提交派发标记并持有 Run 与调用账户的预留后，由应用 Gateway、HTTP 运行时及 DeepSeek SSE
适配器执行一次真实外呼。两次均收到完整结果与供应商报告的输入／输出用量，结果和成功终态持久化，Run
和调用账户按测试费率扣款，预留归零，重复结算返回原回执。测试使用固定连接、权限和费率夹具，由测试推进 Worker
阶段，未验证线上模型发布与费率。两项真实模型及两项受控模型实库测试、59 项回归通过，无跳过。真实模型测试默认关闭，执行时从环境读取已有验收凭据。

同日用 `arte_verify` 复验已固定版本的免费审批工具。等待时无有效派发、Attempt 或预算预留，批准提交后只生成一条派发，重复审批返回原回执。分类
Worker 领取原子调用，派发标记及唯一 Attempt 持久化，模拟工具成功结果完成同一调用，重复终态返回原回执。原 Run
在原子调用成功后推进至下一模型轮 `READY_MODEL`，期间无预算预留。实库 6 项及回归 31 项通过，无跳过。付费工具不支持审批，复验沿用现有免费审批语义。H2
的受控模型用例验证重启后审批可推进到 Run 成功终态，实库用例由测试推进 Run，该批次尚未用完整应用的 HTTP 入口和 Worker 跑到
Run 终态。

2026-11-21 用验收账号经应用 HTTP 建立模型连接、出口许可、审核方案、草稿及加密凭据。真实 DeepSeek 验证接口探测目录后返回
`SUCCEEDED`，应用发布 `deepseek-flash`，发布来源为 `RESOURCE`，绑定版本为 `v1`。第一次跨重启派发时验收启动脚本重新生成了加密密钥，Worker
在发送前返回 `CREDENTIAL_NOT_AVAILABLE` 并释放预留。复验固定同一验收实例的密钥，重新验证及发布，通过 HTTP
启用已发布模型并准备原账户预算，重启后由真实 Worker 处理下列调用。凭据和密钥只在验收环境提供。

| 调用场景               | 调用号                                 | MySQL 持久化结果                                                                                                                                                           |
|------------------------|----------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 真实发布模型普通聊天   | `d4855cd2-0e29-4139-8da8-6014fe32c6ea` | `SUCCEEDED`，发送状态 `CONFIRMED`，供应商报告 12 Token，预算 `SETTLED`，结果接口可读。                                                                                     |
| 真实外发后的取消       | `dfe11f55-6d9c-4989-b9d6-eab6f1867e9c` | 观察到 HTTP 发起后提交取消，HTTP 返回 `ACCEPTED`。终态 `UNKNOWN`，错误 `INVOCATION_CANCELLED`，Attempt 保持 `MAY_HAVE_EXECUTED`，用量未知，预算 `PENDING_RECONCILIATION`。 |
| 助手草稿真实试用并发布 | `fcbd0319-053a-4162-b705-3833f22c11c9` | `SUCCEEDED`，发送状态 `CONFIRMED`，供应商报告 24 Token，预算 `SETTLED`。执行详情返回原试用关联，按同一成功试用记录发布助手。                                               |

三个调用各有一条 Attempt、一条派发 Outbox 和一条结算记录，日志各记录一次供应商 HTTP 发起。取消后的账本保留待核对状态，供应商最后执行及计费结果未知。

真实共享模型复验通过。应用 HTTP 创建验收组织和两个工作区，在管理空间登记租户凭据，批准另一个工作区和同一租户成员作为消费者，探测成功后发布
`RESOURCE/TENANT` 模型。在消费空间启用精确发布版本并准备本空间预算。应用 Worker 执行
`83102a47-047c-4f75-a558-c2e9bb17f5f8`，供应商 HTTP 发起一次。实库确认一条 Attempt、一条派发 Outbox、一条结算记录及
`SUCCEEDED/CONFIRMED/SETTLED`，用量由供应商报告为 12 Token。验收使用同一主体跨两个工作区，独立消费者成员代次和撤销使用前述实库授权用例复验。

真实审批复验通过。首轮文本计数工具的固定 30 秒策略无法同时满足审批及执行余量，Run 返回 `AI_TOOL_APPROVAL_WINDOW_INVALID`
，改用现有、已审核发布的 `workspace.updateDetails`。第二轮 `d5222ea4-6709-41f2-9121-b8b089ee69b9` 的审批已提交，网关仍按旧
旧同步 SQL 审批 Bean 查找派发校验，工具进入前返回 `TOOL_ACCESS_DENIED`。网关已切换到现有 R2DBC 审批端口，使用同一数据库事务复核固定审批、绑定、当前
Attempt、租约和取消标记，工具写入事务保留提交前复核。3 项 `arte_verify` 定向用例和 43 项回归通过，无跳过。定向用例验证当前批准和
Attempt 通过，fencing token 不匹配时拒绝派发。

修复后应用 Worker 处理 Run `4d76e3f6-cc1d-4a1e-89ee-91aee7113e19`。真实 DeepSeek 提议一次工作区写入，HTTP
用原决定键批准两次，均返回同一子调用回执。MySQL 保存一份 `APPROVED` 版本 1、工具子调用的一次 Attempt 和一条派发
Outbox，无免费工具预算分配。工作区版本由 9 增至 10。两个模型子调用各发起一次供应商 HTTP，均成功且各自的 Run 费用分配已结算，Run
剩余预留为 0。Run `SUCCEEDED/FINISHED`，仅有一条成功终态事件，结果及预算接口返回 HTTP 200。审批通过现有 HTTP 入口提交。

个人 AI 动作配置及动作受理读链已切到
R2DBC。配置列表、详情、修订历史、保存、启停、切换及回执在同一响应式事务中复核当前账号与空间资格，按原配置行串行写入，保留原字段、版本及幂等摘要。准备动作和模板试用读取生效状态及不可变修订，受理时锁定同一配置行再次复验。2
项 `arte_verify` 定向用例和 24 项回归通过，无跳过，覆盖配置保存回滚、历史指向、幂等回执、试用票据与受理原子提交，以及存储互读。整包通过
HTTP 验证 `canvas-drawio-generate` 的保存重放、个人修订切换及恢复系统版本。

画布 HTTP 使用响应式读写端口，能力接口读取当前画布路由的实际开关。画布 AI 配置直接要求 R2DBC 历史与受理，不再装配 旧同步
SQL
画布服务或画布 AI 存储。3 项 `arte_verify` 实库和 10
项回归通过，无跳过，覆盖准备事务、历史、采用、恢复和画布内容校验。打包应用在手绘关闭和启用两种配置下均通过文章能力接口复验，返回的画布、手绘及画布
AI 状态与配置一致。

助手管理、固定发布版本解析、会话受理和草稿试用直接使用 R2DBC 实现，旧助手 旧同步 SQL 装配移入 H2 对照测试。2 项
`arte_verify` 实库和
9 项回归通过，无跳过。打包应用以真实模型试用并发布验收助手，试用调用 `f3ccff7d-56c1-42d7-834a-79dc138ac1f1`
，随后用同一助手的精确发布版本建会话并完成调用 `2d5bfbe2-077b-409d-9600-a6371290770c`。两次均为 `SUCCEEDED`
，各一次外呼、Attempt、派发和结算。应用 HTTP 可回读试用关联及发布版本，启动时未装配旧助手存储、管理或执行授权 Bean。

文章 AI 的受理、会话目录、结果采纳和自动化草稿装配直接使用 R2DBC 端口，不再创建旧 `ArticleAiStore`，文章联动会话要求支持响应式事务。3
项 `arte_verify` 实库和 50 项回归通过，无跳过，覆盖准备计划、受理及回执回滚、绑定会话、文章权限、采纳和自动化私有草稿。打包应用通过
HTTP 创建文章，读取可用任务，创建并回查文章会话，保存并读取固定正文版本的章节摘要。

正文、附件写入、共享及画布引用的旧同步写服务退出启动装配，原存储对照测试由测试夹具提供旧实现。6 项 `arte_verify` 实库和 61
项回归通过，另有 2 项旧流程按原 MySQL 前置条件跳过。实库覆盖文章修订、初始 ACL、附件复制和存储、分享会话、撤权及回执原子性。全功能文章配置启动后再次通过文章
HTTP 验收，启动时仍保留文章描述与兼容读取所需的 旧同步 SQL 存储。

公共 ACL 从已迁移的文章、模型、助手和预算权限链读取和写入，旧同步 ACL 管理和初始化服务退出生产装配。5 项 `arte_verify` 实库和
30 项回归通过，无跳过，覆盖批量权限读取一致性、模型派发前撤权复核、模型及助手私有授权和文章初始 ACL
同事务写入。整包启动检查文章与模型批量授权，按请求顺序返回允许、资源不存在、允许，并成功返回文章管理权限和授权列表。启动时未创建
`platformResourceAccessService`。

文章内部读取退出 旧同步 SQL 装配。文章来源适配器直接使用当前 R2DBC 端口，检索投影及语义投影使用响应式存储，公共标签能力取自实际文章路由。应用删除
`ArticlePersistenceContext` 及旧文章描述、正文、附件、共享和检索存储的 Bean，对照测试显式创建所需的旧存储。4 项 `arte_verify`
实库和 91 项回归通过，2 项旧版对照沿用原条件跳过。实库检查资料授权、候选权限及语义围栏、投影增量与重建。整包在启用文章组织、附件、手绘与
AI 的配置下，复验文章创建、任务、会话关联及固定版本章节摘要。索引测试使用现有测试端口，真实 ES 验收仍归 R5。

AI 控制面由 R2DBC 准入实现直接提供当前身份、权限、固定配置和历史费率。生产环境关闭旧 `DatabaseAiControlService`
组件装配。额度确认的出口检查用同一次响应式策略读取比较来源与代次，派发及外发继续复查当前规则。7 项 `arte_verify` 实库和 62
项回归通过，1 项沿用旧版前置条件跳过。整包无旧控制面 Bean，真实模型调用 `54361773-27d7-4abc-9116-7c7d54860a40` 外呼一次，到达
`SUCCEEDED/SETTLED` 并由结果接口读回。

平台模型 ACL、预算核对及工作区授权装配直接使用 R2DBC 实现。旧同步权限服务、事务内工作区授权及模型和预算资源描述移至对照用例的显式装配。工作区的规则继承仍使用原有纯规则，个人租户模板从
R2DBC 实库读取。6 项 `arte_verify` 实库和 52 项回归通过，无跳过，覆盖批量 ACL、派发撤权、当前主体及两类人工预算结算。整包启动复验文章与模型权限，确认已选用原生模型
ACL 和预算核对授权，旧平台权限 Bean 未创建。

平台公共 旧同步 SQL 事务桥、专用执行器、MyBatis 会话及存储移至显式对照测试。生产的工作区结果核对使用 R2DBC
回执。租户模型共享沿用响应式模型操作，启动继续核对发布开关、必需表以及关闭共享时已有的数据。7 项 `arte_verify` 实库和 71
项回归通过，无跳过。全功能包成功完成登录与 ACL 查询，并将验收库中的待发 Outbox 投递到隔离
Redis。初次并发租约用例因验收库中已有待发记录中止，应用正常投递后以同库复跑通过。启动日志确认创建响应式 Outbox，未创建旧平台事务桥、平台
MyBatis 会话、审计存储和共享存储。

上述平台迁移后，应用继续移除主源码的 旧数据库组件 池、旧同步 SQL 事务管理器、全局旧 Mapper 扫描与 旧数据库组件 监控。旧池和
Mapper 仅由对照夹具启动，旧数据库组件 与 Connector/J 使用 Maven 测试范围。生产配置只提供 `ARTE_DB_R2DBC_URL`、
`ARTE_DB_USERNAME` 和
`ARTE_DB_PASSWORD`；Compose 配置解析通过。

- 工具目录登记、发布、发现管理和私有绑定业务入口已迁移。工具受理、审批、Run 与核对已切换原生装配，相关兼容适配源代码和测试互读仍使用
  MyBatis。已迁移文章 AI 的选区、集合资料选取与写作约定、数据库发布模型的根 Run 受理、推进及终态、Run 正文可读性、Run
  子调用读取和停止、Run 子工具受理、动作模板试用、普通文章和画布准备动作的受理事务，以及画布 AI 业务存储和启动探测。
- 执行授权、执行准备、只读快照、独立控制配置、出口策略、模型 ACL、预算核对及历史费率已走 R2DBC。模型草稿、发布、凭据、工作区 AI
  治理和个人模型使用状态已迁移。
- 文章的业务装配使用响应式端口，涵盖固定资料和编辑计划、检索与集合、公开发布与分享、导入导出、组织和治理、附件与批注。同步文章存储保留用于原始数据及契约对照测试。
- 租户和工作区的展示型权限查询、RBAC 角色和菜单管理请求、账号新增及提交后的默认数据初始化、登录读取、存量会话核验与权限刷新已迁移。通用
  ACL HTTP 展示检查及工作区写工具已迁移。稳定主体绑定由 R2DBC 使用原账号代次与已核对的配置规则完成，专用 旧同步 SQL 身份
  Mapper、存储和事务仅由对照测试装配。文章检索增量、重建、语义后台及站内和公开索引候选复核已走 R2DBC，AI
  会话检索候选回查、定位、扫描、回填、对账、同步账本及索引代次的数据库锁已走 R2DBC。ES 客户端及索引验收归 R5。

稳定主体绑定切换生产装配后，在 `arte_verify` 复验登录、账户停用、会话代次、角色撤销、邀请锁定及文章会话主体。全功能包的登录和批量
ACL 正常，启动只创建 R2DBC 身份服务，未创建身份 Mapper、旧身份提供者和 旧同步 SQL 身份存储。旧手工配置用例对不可达的本地 旧同步
SQL
测试端口持续重试后终止，保留专门的 71 项旧版身份、账号读取、工作区和 AI 控制面回归作为对照。

单池改造后通过 6 项 `arte_verify` 实库及 38 项回归，1 项延用既有前置条件跳过。全功能包的已发布模型
`60e83905-da57-4f52-8b7b-4239e42d5e68` 实际外呼一次，HTTP 结果可读，账本为 `SUCCEEDED/SETTLED`，各一条
Attempt、受理回执、派发和结算。仅受理配置关闭执行及依赖执行的工具，以相同数据库受理调用
`4cf168b1-c849-4c42-9ace-71aa3a2d5207` 返回 HTTP 202，确认只有原受理回执和待领派发，未写 Attempt
或结算。该配置仍使用同一响应式事务校验已发布模型资格。

启动包依赖收口后通过 8 项 `arte_verify` 实库和 81 项回归，1 项沿用对照测试原前置条件跳过。分页响应保留原字段和页数计算，便笺复核
`orders`、`searchCount` 和读写权限。枚举已有值和旧表编码未改变。模型草稿、发布和旧空间出口规则的同步装配由对照测试显式启用。Maven
保留对照测试的编译依赖，以可运行包的清单和实际启动作为 D5 证据。无 旧同步 SQL 库的启动包在 `arte_verify` 完成登录、发布模型读取、受理和
Worker 执行，调用 `dd8be782-ecb9-4334-ad93-b806edd362b4` 外呼一次，返回 `SUCCEEDED/SETTLED`，HTTP 结果可读。

最终无 旧同步 SQL 的启动包连接 `arte_verify`，启用当前 MCP Server 后，以验收账号复跑 `initialize` 和 `tools/list`，均为
HTTP 200，
`notifications/initialized` 为 HTTP 202。目录只有 `article.v1.list_collections`、`article.v1.prepare_edit`、
`article.v1.read_version` 和 `article.v1.search`。AI 工具审批现有入口为 HTTP `getApproval`、`decideApproval`
等。按修订后的矩阵，前述审批经 Worker 至 Run 成功终态的实测通过审批项。

观看断开实测使用调用 `d55ccf94-c75a-4a97-8c09-d3f21181cbe5`。在 `ACCEPTED` 收到耐久事件 1 后关闭 SSE，真实 Worker
继续派发并完成供应商调用，最终 `SUCCEEDED/SETTLED`。按游标 1 重连补齐事件 2 至 7，顺序与 MySQL 耐久事件分页一致，实库各一条
Attempt、派发及结算，日志只有一次外呼。较长输出的前一轮 `57a85238-0886-410e-92f0-abe4f0b26adc` 在断开后也发起一次外呼，因
`RESPONSE_LIMIT_EXCEEDED` 到达 `UNKNOWN/PENDING_RECONCILIATION`。它验证未知结果保留预算，成功和游标补读取短输出复跑为证。

在上述实测后重跑 17 项 `arte_verify` 持久化用例和 18
项回归，无跳过。结果字节保存和终态写入分别在写事务返回前注入失败，验证回滚后的旧状态、事件、Outbox、会话占用及原命令重放。停止先后顺序、审批后的当前
Attempt、过期尝试恢复和迟到围栏同时复验。此批事务故障使用已固定的模型结果。

终态提交确认丢失与观看到期组合复验，使用真实调用 `c80c22c3-c07e-468c-b4db-d1ae0aa9c8a2`。临时验收包以幂等键限定注入范围，将
SSE 观看期限缩短至 1 秒，并延后该调用的网关订阅 3 秒。HTTP 观看在约 1 秒后关闭，最后耐久游标为 3，关闭时调用仍为
`RUNNING/RESERVED`。真实 DeepSeek 收到一次发送。在 MySQL 提交成功并返回终态记录后，验收装配一次性丢弃提交成功信号，向 Worker
返回临时数据访问错误。首次派发未确认，10 秒租约到期后 Worker 重新领取，读取原 `SUCCEEDED/RESERVED` 调用并幂等结算至
`SUCCEEDED/SETTLED`。HTTP 结果可读，游标 3 重连补齐 4 至 7，与数据库耐久事件分页一致。MySQL
确认原调用各一份受理回执、Attempt、结果、结算和已确认的派发。注入点模拟应用层提交确认丢失，未改动数据库或生产入口。

慢消费者使用 `R2dbcMySqlIT#modelCompletionPreservesDurableEvidenceConversationAndReplay` 的 `slow-watch` 情况。对真实
MySQL 的事件流先请求一条记录，停止新增下游需求，读取 MySQL 复核原调用与 Attempt，提交原调用终态。观看到期只交付所请求的首条记录，按排他游标
1 重连补齐事件 2 和 3，逐条匹配耐久事件并回读同一终态。这次验证 Reactor 需求与耐久语义，实际网络出口的慢连接负载继续按 5.1
和 8.8 的容量验收执行。组合复验通过 12 项 `arte_verify` 实库及 8 项回归，1 项旧 Redis 对照依原环境条件跳过。

### R5：ES 9 响应式检索和投影

- 迁移响应式 ES 客户端、PIT、查询、bulk、索引与重建。
- 在新环境初始化 ES 9 索引和样例数据，验证全文、IK、向量、权限以及本环境数据库驱动的投影构建与增量处理。
- 验证启动失败、索引故障修复、可重建投影恢复及重部署后的健康检查。

出口：真实 ES 9 集成通过，客户端/服务端/IK 版本记录完整，不保留 ES 8 请求头兼容代码。

阶段记录（2026-11-21）

- 应用部署镜像固定 ES 9.4.9 及匹配的 IK，基础镜像和插件文件均校验摘要。全新隔离容器返回 ES 9.4.9，节点加载 `analysis-ik`
  9.4.9。项目的 Java Client 与 Rest5Client 9.4.8 在该容器使用原生协议头完成认证、版本读取和 IK 分词。可选 Kibana 配置对齐
  9.4.9，Compose 配置解析通过。[Elastic 官方 Kibana 镜像目录](https://www.docker.elastic.co/r/kibana/kibana)
- 删除 ES 8 头部改写，连接池获取连接采用 `elasticsearch.connection-request-timeout`，HTTPS 使用正常证书与主机名校验。关闭
  Apache HTTP 头和原始报文输出，调试级别复跑认证请求时日志未输出授权头。此轮使用隔离 HTTP 连接，TLS 握手留在 R5 集成验收。
- 重新打包通过 7 项 `arte_verify` 定向实库及单池装配回归。
- AI 对话的读别名解析、PIT 打开、查询续租和关闭由 Spring `ReactiveElasticsearchClient`
  执行。现有过期游标、分片拒绝、中文分词、高亮和权限复核继续参与同一请求。客户端装配复验确认目前读写共用同一个 Rest5Client
  和传输层。实测 ES 9.4.9＋IK 双分片正向读取 10025 个结果，反向读取 10024 个结果，覆盖快照隔离、同游标重试及 PIT 关闭后过期。另用同一
  ES 实例与 `arte_verify` 联合复验，两个 ES 候选中只返回当前数据库存在且可读的对话，归档后过滤所有旧快照候选。2 项实库、2 项
  ES／Redis 基础设施和 14 项装配回归全部通过。
- AI 对话的 bulk、条件删除、归档清扫、索引初始化和代次切换均接入共享 Spring 响应式客户端。节点插件探测通过同一传输层的官方异步端点完成。bulk
  每批最多 100 项、8 MiB 实际 NDJSON，同次写入逐批串行并在每批前复核数据库租约和来源。该上限是本轮运行边界，容量仍按 8.8
  实测冻结。真实 ES 与 `arte_verify` 联合验证初始化注册、读写别名、三条业务投影、旧版本与成功项混合回执，以及归档删除未记账残留。条件删除在刷新前可能撞到旧
  seq_no，实测释放租约后按原失败工作项重试恢复到 READY。2 项实库、2 项 ES／Redis 基础设施和 38 项回归通过。
- 隔离 ES 9.4.9＋IK 使用测试 CA 与仅含 `127.0.0.1` 的服务器证书。项目 Spring 响应式客户端信任 CA 时完成 HTTPS 认证、版本读取和
  IK 分词。缺少 CA 时出现 PKIX 握手拒绝，信任 CA 但访问 `localhost` 时因名称不匹配拒绝。三项 TLS 检查通过。
- 文章私有标题／摘要和公开标题／正文查询、增量和重建 bulk、mapping 与切换前刷新接入共享响应式客户端。bulk
  逐批确认回执后才保存重建进度；旧版本索引写入与重命名脚本维持原冲突及墓碑规则。ES 9.4.9＋IK
  实测通过命名空间隔离、公开正文匹配、标签改名与删除防回写，以及同批旧版本阻止和独立项写入。和 `arte_verify`
  联合复验正常增量双代写入、固定公开版本查询和数据库权限／版本过滤。定向验证 8 项均通过，其中 2 项文章 ES 测试和 2 项实库测试。
- 文章全文、向量和混合检索，以及正文块写入、向量复用与补写、旧版本清理接入同一响应式客户端。ES 9.4.9＋IK
  验证元数据过滤、中文全文、向量维度与作用域、块位置字段和过期栅栏清扫。和 `arte_verify`
  联合复验用固定二维向量夹具驱动真实投影，正文、向量、混合三种请求都回到当前文章，改动数据库栅栏或撤销读取授权后原命中不再返回。定向验证
  15 项全部通过，其中 3 项文章 ES 测试、2 项联合实库测试。
- 应用只装配一个 Spring 响应式 ES 客户端、一套异步传输和连接池。文章关键词和语义路径共用它，文章修订元数据编解码移出 旧同步
  SQL
  存储类。单个合集可含 30 篇文章。为兼容超过 8 MiB 的公开快照，公开投影逐份使用响应式单文档写入，保留 ES 原有请求大小限制；重建按数据库
  ID 游标逐份读取，整页完成后推进检查点。隔离 ES 实测超过 8 MiB 的合集仍可索引及命中。
- 在 ES 对指定索引设写保护，真实 bulk 返回 429。工作项仍待重试，租约释放；解除写保护后，同一工作项成功投影到两代。从空物理索引使用
  `arte_verify` 重建，数据库只在刷新并复核工作水位后切换代次，公开请求复验通过。
- 打包应用通过本地故障代理连接隔离 ES。首次启动在代理接收请求后不应答，ES 初始化探测按测试配置的 800 ms
  超时；恢复转发后原进程重试成功。第二次启动遇到连接中断，恢复转发后校验并沿用原读写别名。第三次启动直接通过，三次恢复或启动后公钥端点均返回
  HTTP 200。验证启动包只装配响应式客户端，文章投影未再加载 旧同步 SQL 类。
- R5 出口通过。最终组合复验 72 项，无失败或跳过，含 4 项 `arte_verify` 实库测试、2 项 ES／Redis 基础设施测试和 3 项文章 ES
  测试。PIT 在返回 ID 前发生断线时，客户端没有可供关闭的 ID，这种情况由 ES 的 keep_alive 回收。生产容量、代理配置和资源峰值按
  8.8 执行。

### R6：WebFlux 与 MCP 同步切换

- HTTP Filter、方法安全、异常、codec、base-path、上传下载、SSE/WebSocket 迁移。
- MCP 切换 WebFlux Starter、ASYNC、异步工具与响应式身份提取。
- 清理所有 MVC 引入源，启动 Reactor Netty，验证无 Servlet 安全链残留。
- 回归外部 MCP 客户端、模型 HTTP、取消/重试和预算行为。
- 核查所有 HTTP/MCP、worker、Outbox、定时任务和 SDK 边界清单，按 5.1/5.8.2 完成慢消费者、队列饱和、不可中断任务和关闭验证；校准并冻结
  8.8 的待测阈值。

出口：HTTP/MCP 端到端响应式；认证请求链使用 R3 验收的在线状态接口，验证 Token 解析、会话读取、续期和撤销以及账号权限复核均非阻塞。
预期 MCP 工具全部注册，原外部 API 契约保持。

阶段记录（2026-11-21）

- Bearer 会话读取与续期复用响应式 Redis，当前账户和权限由 R2DBC 复核。`/auth/onlineInfo` 返回 Mono 并沿用现有 JSON
  响应。Servlet 过滤器暂时在入口等待认证信号，后续切换由 Spring 响应式安全链直接订阅。实测验证签名后的令牌只能解析有效会话、停用角色会收回权限、续期延长
  TTL、撤销后同一令牌不再加载会话。MVC 回归验证会话存储故障返回 503、无效令牌无法进入受保护路由，现有异步分发仍可恢复同请求身份。定向复验
  23 项通过，其中 3 项 `arte_verify` 测试和 2 项隔离 Redis 测试。
- WebFlux 安全链已接通响应式会话与方法安全，权限表达式改用 Spring Security 的 authority，保留原有 `admin` 权限。WebFlux 实库与
  Redis 联合复验覆盖匿名和受保护路由、同一路径按请求方法区分、会话撤销、角色停用后的 403、切线程后的当前身份及未分类路由拒绝。定向复验共
  23 项通过。HTTP 应用在切换全部路由前仍由 Servlet 承载；其入口已停止设置 `UserContext`。Servlet 安全装配、AI
  的同步上下文入口和旧持久化夹具里的 `UserContext` 仍待清理。
- 登录、在线信息、注销和密码修改入口使用 Spring 响应式 AuthenticationManager、Redis 和 R2DBC。保留 SM2
  客户端密文、现有令牌格式与返回信封。单点登录按账户主键和创建时间撤销旧会话，在线记录只保存去除密码后的信息。实库与 Redis
  联合验证 WebFlux 登录拒绝错误密码、成功签发、再次登录撤销旧会话、标准 Bearer 头查询在线信息和注销，23 项定向复验通过。
- AI HTTP 入口直接接收 Spring 提供的 Authentication，并将主体显式传给上下文工厂。运行包已移除 `UserContext`，旧 MyBatis
  对照代码保留在测试源码。AI HTTP 回归 133 项通过，3 项按原条件跳过；应用和平台边界定向 65 项通过，含 MySQL／Redis
  实测和旧夹具回归。同步 Spring Security 上下文只剩待切换的 Servlet 过滤器。
- 打包应用改用 Reactor Netty 与 WebFlux 安全链，原 `/arte` 路径用 WebFlux base path 保留。Servlet 安全过滤器、同步 Spring
  Security 上下文和 MVC SSE 写线程池移到测试夹具。保留授权后的流式范围下载与有界上传，PDF 继续接收 multipart 字段并限制文件累计
  10 MiB。JSON 解码配置为 4 MiB，覆盖已有 2 MiB 正文及请求信封。修复了无前缀 SM2 密文首字节恰为 04 时偶发登录失败的问题。最终定向复验
  58 项通过。用 `arte_verify` 和 Redis 实际启动 Netty，确认匿名读公钥、登录、读取在线信息、访问受保护文章能力及注销后拒绝。实际配置未创建
  Servlet 安全链或 MVC 写线程池。低速连接、PDF 取消和临时资源峰值仍依 5.8.2／8.8 验收。
- MCP 切换到 Spring AI 2.0.2 WebFlux Starter、Streamable HTTP、ASYNC。运行包只含 WebFlux 传输和 Reactor Netty，旧 MVC
  依赖保留在对照测试的 test scope。传输每次从 Spring Security 的响应式 Principal 取身份，并沿用配置的 MCP 路径、保活与
  DELETE 策略。修订引用、编辑计划的条件字段在工具 schema 中按实际业务约束可省略。隔离 Netty、`arte_verify` 和 Redis
  联合验证自定义路径的初始化、四个工具注册及成功调用；复用会话但缺少或提供无效 Bearer 的调用被拒绝，禁用的 DELETE 返回
  405。最终定向复验 59 项通过。

阶段复验（2026-11-22）

- 用 `WebTestClient` 复验对话、对话搜索和工作区 HTTP。组合 `ConversationHttpIntegrationTest`、`ConversationSearchHttpTest`、
  `WorkspaceHttpIntegrationTest`、`R2dbcMySqlIT` 的认证、文章编辑预检和讨论事务用例，以及 `RedissonReactiveCacheIT`
  的会话续期和撤销用例，共 51 项通过，无跳过。实库为 `arte_verify`，Redis 使用独立验收实例。
- 在打包应用上用外部 HTTP 客户端复跑 MCP Streamable HTTP 初始化、通知、工具列表和四次成功调用。固定修订读取校验修订及摘要，编辑预检校验确认摘要；使用同一会话打开
  GET 事件流，收到保活后主动断开，并复验无效 Bearer 拒绝和禁用 DELETE。验收使用配置的 WebFlux base path 和 MCP 路径。
- 对 `/ai/invocation/watchInvocation` 用打包应用及 `arte_verify` 中已有的耐久事件复验。无凭据请求返回 401，负游标在开流前返回
  400。正常请求带追踪头并收到 `connected`，收到第一条耐久事件后断开，按 `afterSequence` 重连，收到原序列中该游标之后的所有事件且无重复。本次用例覆盖实际
  Netty 连接与耐久重放。
- `ToolManagementHttpTest` 改用 WebFlux 夹具后，38 项工具管理回归通过，覆盖必填头、字段校验、422
  错误信封、多语言、客户端身份与权限撤销。复用该夹具的本机浏览器桥已调整并通过编译，未单独运行页面验收。合并 3 项
  `arte_verify` 与 2 项 Redis 用例，共 43 项通过，无跳过。
- 预算和配置改用 WebFlux 夹具，测试配置源直接组合响应式身份复核。预算的无权限、账本错误、脱敏和配置发现等 27 项 HTTP
  回归通过。另通过 23 项对话与配置准备回归、3 项 `arte_verify` 和 2 项 Redis 用例，合计 55 项，无跳过。
- 聊天和调用已改用 WebFlux 夹具。复验发现客户端同时接受 JSON 和 SSE 时，普通调用查询及开流前的错误可能按 SSE
  编码。调用控制器显式声明非流式接口返回 JSON，异常处理保留 JSON 错误信封。观看成功仍返回 SSE，客户端只接受 SSE 时，开流前的错误仍有原
  HTTP 状态和 JSON 错误体。聊天与调用共 58 项回归通过，覆盖并发受理、幂等、取消、实时预览、排他游标、预算结算与跨实例 Redis
  通知。合并预算与配置回归、12 项 `arte_verify` 实库用例及 2 项 Redis 会话用例，共 99 项通过，无跳过。
- 慢连接和上传取消已在打包的本地 Netty 上预检。环境为 ARM64、12 逻辑 CPU、24 GiB 主机，使用 JDK 21.0.8、Docker 中的 MySQL 8.0
  `arte_verify`、隔离 Redis 7.4.9。观看使用独立合成调用的 83 条耐久事件，其中 80 条各含 12,000 个 ASCII 字节。三轮各打开 8
  条接收缓冲设为 4 KiB 的 TCP 连接，读到首条耐久事件后暂停。在每轮的两次 `lsof -Tqs` 采样中，8 条连接的服务端 TCP
  发送队列均有积压，观测峰值 145,584 字节。客户端断开后约 40–43 ms 内确认对应服务端套接字已消失，按首条 ID 重连精确补齐后续序列。同时每轮
  20 次公钥控制请求全部返回 200。MySQL 抽样未见活动 SQL，观测到的空闲会话由预检前 2 个变为预检后 3 个；未采集 R2DBC 池借出时长及
  Netty 直接内存缓冲。合成数据已清理。
- 慢连接到期首测失败。将隔离实例的观看期限临时设为 2 秒，完全停止读取时，观看事件源到期后仍有 145,584 字节留在服务端发送队列，三轮超过
  3 秒仍未关闭。修复后沿用现有观看期限，Netty 到期关闭仍未结束的写出，正常响应结束时撤销定时器。三轮积压连接在收到首条事件后约
  1.87–1.95 秒内消失，正常流播完后等待超过观看期限，同一 TCP 长连接仍能处理普通请求。修复未新增依赖或配置，观看关闭沿用耐久游标重连。
- 在隔离 JVM 临时目录，三轮各并发发送 3 个不完整 PDF multipart 请求，观察到每轮 3 个文件、共 2,339,070
  字节写入临时目录。客户端断开后这些文件均回收，Netty 隔离实例正常关闭。本项覆盖接收文件时的断开，PDF 转换中取消和真实对象存储
  SDK 仍待验收。
- 队列预检使用实际 Reactor 3.8.8 共享有界调度器，隔离 JVM 临时设 1 个执行线程和 1
  个等待位。三轮均验证队满拒绝、取消等待任务后可提交替代任务、正在运行且忽略中断的任务在 300 ms
  响应超时后仍占用线程、实际退出后释放和关闭后拒绝。最终组合复验 149 项通过，无跳过，含 12 项 `arte_verify`
  的认证、耐久回放、过期派发和附件对象存储替身用例，以及 2 项 Redis 会话用例。额外的
  `aiClassifiedDispatchSharesCapacityCursorAndFencingAcrossAdapters` 要求分类派发池全表为空，共用验收库已有 1
  条池记录，前置断言未通过；保留原数据，该项待在独立空状态库复验。
- 分类派发已在独立空库复验。使用新建 MySQL 8.4.11 容器的 `arte_verify`，按部署清单初始化。派发池、轮转游标和 Outbox 在验收前均为
  0 行。`R2dbcMySqlIT#aiClassifiedDispatchSharesCapacityCursorAndFencingAcrossAdapters`
  通过，覆盖配置指纹、分类容量、空间轮转、fencing、跨适配器与回滚。合并 40 项调度回归和 2 项隔离 Redis 会话用例，43
  项通过，无跳过。共用验收库保留原数据。
- 真实七牛存储复验阻塞。用打包应用的 `ArticleQiniuConfiguration` 和当前验收配置启动，应用拒绝启用附件存储。再用同一 SDK
  只读查询确认配置域名已绑定，Bucket 私有标记为 0，未写入任何对象。待提供独立私有验收 Bucket 和已绑定的 HTTPS
  域名后，再验证整件、分片、回读校验、删除和连接回落。现有 R2DBC 替身用例通过。
- PDF 转换中断已实测。用独立 MySQL、隔离 Redis 和打包 Netty，测试账号显式授予 PDF 操作权限。JVM 堆上限 768 MiB。三轮将同一份
  32 页合成 PDF 转为 300 DPI PNG，在线程栈确认 `boundedElastic` 正在渲染并观察到第一页后断开 TCP。断开 50 ms
  后原输入临时文件仍在，三轮转换均继续渲染至 32 页。断开后约 0.92–1.00 秒确认临时文件已删除、转换线程退出，随后真实 PDF
  元数据请求返回 200。验收输出已清理，应用优雅关闭。本项记录运行中任务的实际占用和回收语义；三轮短样本的进程 RSS
  尚未回到起点，不能据此冻结目标资源预算。
- 活跃模型 SSE 使用打包应用类和依赖、本地 Netty、`arte_verify`、隔离 Redis 及已发布的真实 DeepSeek Flash
  模型。共用库的分类调度指纹不匹配，首次受理按原契约返回 `NODE_NOT_READY`。活跃流预检改用已有非分类
  Worker，独立空库的分类派发结果另见上文，共用库的派发池未修改。长输出样本收到 225 条预览和 14 条耐久事件，触发供应商连接的响应上限，调用
  `bcb36961-49c8-4ffd-ad0f-1372788983c0` 为 `UNKNOWN/PENDING_RECONCILIATION`，保留原有核对流程。短输出改用不同的新调用。
- 在同一 JVM 中预热后连续三轮，每轮一个实际生成、一个正常读流、八个接收缓冲设为 4 KiB 的慢客户端。每轮等待首预览再暂停读取，分三次抽样服务端套接字。在模型仍为
  `RUNNING` 时断开八条观看，模型继续运行并最终为 `SUCCEEDED/SETTLED`。正常观看和按客户端排他游标重连的 ID 均与 MySQL
  分页一致，三轮分别为 11、9、9 条耐久事件。正常客户端测得 connected 45–236 ms，首预览 833–2,091 ms，首耐久文本 896–2,356
  ms。每轮 163–168 条预览，最大编码帧 190 字节。慢连接的内核发送队列峰值 379–1,902 字节。本次未填满应用预览队列。
- 通过实际 HTTP 通道的 Netty 分配器与 R2DBC 池指标，每 50 ms 采样。每轮预览监听由峰值 9 回到 0；池已借出峰值 4，等待峰值
  7–8。回落窗口内等待持续为 0，仍有少量后台借还，三轮分别观测到约 0.9 秒的连续无已借出连接区间。已分配连接 4 个留在池内。Netty
  直接内存三轮回落窗口最大值依次为 26,738,688、30,670,848、33,161,216 字节，尚未回到首轮基线 18,874,368
  字节。该指标是分配器内存占用，未取得每个观看者持有的直接内存。
- 另启相同配置的新实例补测一轮。真实模型成功并结算，预览监听和借用等待回落后继续采样 60 秒，三段 20 秒窗口的等待和监听始终为
  0，Netty 分配器的窗口末值依次为 29,491,200、29,491,200、29,622,272 字节，高于本轮基线 19,267,584
  字节。此轮暂停读取时未采到正值的内核发送队列。保留全部观测，用于后续区分分配器保留的内存和请求级活跃缓冲。
- 预览队列现同时限制每连接 1,024 帧和 128 KiB，字节按 Spring 实际渲染的紧凑 UTF-8 SSE 帧计量，达到任一上限时淘汰最早的预览。128
  KiB 是本地预检的实现边界，以先前真实短样本的最大帧 190 字节作量级校准，约可容纳 690
  个该大小的帧。取消会清空相应队列；耐久游标与原事件流保持原契约。按字节淘汰、按条数淘汰及标准 Spring 写出计量均通过，含
  `arte_verify` 实库和跨实例 Redis 在内的定向复验共 64 项，无跳过。
- 在同一 JVM 中压满三轮。环境沿用本地 ARM64、JDK 21.0.8、打包后的 Netty、`arte_verify` 和隔离
  Redis。验收启动器只替换标记调用的模型增量源，受理、Worker、事件、授权、SSE 和预算均走应用原链路。受控模型每轮产生 6,000
  个单字节增量，首个增量后按每 8 ms 最多 40 个增量发送，末尾留出 8 秒观察窗口。每轮一个正常读流和八个接收缓冲为 4 KiB 的慢
  TCP 客户端。每 50 ms 读应用队列计数、Netty 通道写队列和连接池。发现字节淘汰时确认模型仍在 `RUNNING`
  ，恢复四个慢客户端并断开其余四个。三轮单连接队列峰值均为 720 帧、131,040 字节，分别淘汰 3,152、4,443、6,448
  个预览，未触发条数上限。恢复读取可见预览偏移缺口，完整正文 6,000 字节和耐久事件与 MySQL 一致，断开的四个客户端按排他游标重连也无遗漏。所有调用最终
  `SUCCEEDED/SETTLED`。
- 上述每轮所有 SSE 通道的 Netty 待写字节合计峰值为 378,420–393,680，观察窗口内通道、待写字节、预览监听和连接池等待均回到
  0。Adaptive 分配器报告的直接内存自首轮基线 19,922,944 字节上升至三轮回落窗口最大值 30,621,696、35,405,824、37,765,120
  字节。使用仅适用于验收的非池化分配器再跑两轮，均达到相同的预览队列峰值并通过耐久重放，其直接内存峰值分别为
  524,295、262,151 字节，回落窗口最大值为 2,519、2,088 字节。保留两种分配器的观测，部署仍沿用既有分配器。
- 用同一代码追加真实 DeepSeek 短流复验，收到预览与 7 条耐久事件，重放一致，预算已结算。补充的直接缓冲引用探针中，共观察
  78,784 次直接写出；排除 Netty HTTP 编码器的不可释放常量后，仍有 13 次在完成回调取样时引用计数非零，最终未完成写出为
  0。该取样未能确认每个缓冲的生命周期，不作为默认分配器内存回落通过证据。
- 默认 Adaptive 另做三轮预热、四轮连续验收，再观察 60 秒空闲。七轮均达到预览队列峰值 131,040
  字节，通过正文和耐久游标核对。预热后的四轮直接内存回落窗口最大值为 38,125,568、39,829,504、39,960,576、40,091,648 字节。最后三个
  20 秒空闲窗口均为 40,091,648 字节，观看通道、待写字节、预览监听和池等待持续为
  0。空闲期间保留量稳定，连续负载轮次的保留量仍有增长，未达到冻结目标部署内存阈值的条件。
- 查明这组增长来自 Adaptive 缓存块。用 Netty 4.2.19.Final 在 JVM 启动时开启 JFR 的 `io.netty.AllocateBuffer`、
  `ReallocateBuffer`、`FreeBuffer`、`AllocateChunk`、`FreeChunk`。同一 JVM 重复三轮 6,000
  增量、一快八慢、暂停后恢复和断开重放，按时间及直接地址配对；重分配先核销旧地址，再配对新分配。744,409 条 Adaptive
  直接内存事件，记录未丢失数据，零缺失地址。在三轮写队列峰值分别有 1,603、1,667、1,585 个未释放直接缓冲，排空样点均为
  0，样点内配对无缺失或重复。分配器首个基线的 127 个块合计 19,398,656 字节，末轮空闲样点的 225 个块合计 36,323,328 字节，与
  `usedDirectMemory()` 逐字节相等，均为空闲池化块。该对照解释了前述完成回调时点的局限，结论限定于这组调用与观察窗口。延长空闲观测的第二段有一次连接池等待为
  1，探针按原判据停止，当时观看通道、监听及待写仍为
  0。正式资源预算仍须计入分配器保留量。[Netty 分配器 JFR 说明](https://netty.io/wiki/analyzing-memory-allocator-behavior.html)
- 在另建的 Compose 项目复验目标部署入口。独立 MySQL 8.4.11 按当前部署清单建库并导入 `arte_verify` 验收夹具，使用独立 Redis
  7.4、ES 9.4.9＋IK、Netty 和 Nginx 随机回环端口。共享 Docker 虚拟机发生全局 OOM，首次 ES 启动退出 137。ES 堆从 1 GiB 调为 512
  MiB 后通过健康检查。后端首次因语义检索已启用但缺少嵌入模型 Bean 而启动失败。隔离覆写关闭语义分支，保留 ES
  词法检索和投影，更正容器日志路径。Docker API 一度超时，代理返回 502。恢复后公钥接口返回 200，但空载后台已出现 R2DBC
  获取连接超时，采样见池中 4 个连接均已借出且有等待。混合负载预检仍停在入场复核，预定负载及冻结条件见 §8.8.2。
- 后续确认上次的五个隔离容器均已停止。后端退出码 137，Docker 未标为 OOM；首次 ES 的 OOM 状态另见上文。历史 TCP 拒绝发生在本项目
  MySQL 停库后，较早的池获取超时与共享虚拟机资源压力同窗，日志未定位具体 SQL 或连接。给隔离项目加内存硬上限，MySQL
  降低缓存和并发，后端缩堆，保持原 R2DBC 池和 3 秒获取期限。独立网络以应用用户和 TLS 读到 `arte_verify`，经 Nginx
  连续三轮通过登录、Redis 在线信息、模型配置、文章写读、工作区和调用状态。诊断时暂停 ES 功能，当前结果只覆盖 DB/Redis
  入场；未复现获取超时。见 §8.8.2。
- 隔离 ES 9.4.9＋IK 在 192 MiB JVM 堆及 512 MiB 容器上限下通过独立健康检查。416 MiB 上限会在启动时触发该容器
  OOM。恢复完整后端时，320 MiB 容器上限在 Netty 启动后触发该容器 OOM。同一窗口共享虚拟机还记录到另一个 ES 进程发生全局
  OOM。全栈烟测未通过，未启动混合发压。已确认隔离项目五个容器均停止、六个数据卷保留。
- 复用 R5 的 ES 9.4.9＋IK 后，隔离 Compose 全栈烟测、短时混合预检和 16 请求/秒的 30 分钟零丢弃工作点通过。修复了 JVM
  信号传递、在途模型的关停顺序及文章投影失败回写，校准了 SSE 探针。文章专用索引写阻断解除后自动追平，维持阻断时可优雅关停。§8.8.2
  保留 24 请求/秒长测的排程丢弃及原混合故障结果，并记录已冻结的本地边界。
- 16 请求/秒下的前台依赖故障复验通过定向判据。Redis、MySQL 单独及同时停机后，受保护探针明确返回
  503，原身份和同键文章写入在依赖恢复后通过复验。故障窗口的普通 HTTP 仍有客户端排程丢弃。证据与已冻结条件见 §8.8.2。
- 16 请求/秒下复验了 AI 待派发恢复、已外发执行跨 Redis/MySQL 停机、SSE
  重放和同键取消。派发没有重复，费用未知时保留预算待核对。文章和会话专用索引解除写阻断后自动追平，文章积压下可优雅关停。同轮一个文章检索
  400 及故障期间的持续吞吐仍待核对。证据与本地复验条件见 §8.8.2。
- 使用 R6 自有 ES 再复验文章词法检索。整容器停机后 10 次定向查询均走 SQL 并命中原文章，ES
  重启后自动追平停机期间的写入。全栈烟测通过，混合流量和整停复测记录见 §8.8.2。
- 修复公钥、凭据登录入口附带旧 Bearer 时的重复认证，在线信息复用已验证的主体。修复包通过定向停库与三轮全栈烟测。随后 8
  请求/秒样本再次出现池饱和，连续复验 ES 整停未通过故障注入前置检查，记录见 §8.8.2。
- 分段复验定位到共享 Docker VM 的直接回收与 CPU、内存等待。缩小隔离 ES 与后端 JVM 占用后，代理就绪恢复，完整烟测仍有登录和文章请求超时。容量试验与
  ES 整停继续以稳定烟测为前置条件。
- 持续复验确认隔离 ES 的 128 MiB 堆会耗尽。恢复为 192 MiB 后重新查到已写入的文章，前两次全栈烟测通过，第三次遇到共享 VM
  压力回升并再次失败。
- 同机资源释放后，两次 8 请求/秒短窗的普通请求和受控生成耐久校验均通过。两轮 ES 整停中，20 次文章检索均 SQL
  降级且匹配，停机写入均自动追平。AI 会话因隔离配置延长稳定键回扫周期而迟迟未入索引。调整隔离扫描间隔和单轮处理量后，两轮混合复验的四条新会话全部命中，最慢
  23.020 秒。§8.8.2 冻结相同本机配置下的新会话 PIT 可见性边界。

本机隔离环境的 R6 边界实测已补齐，见 §8.8 和 §9.5。2026-11-24 用七牛 SDK 只读确认当前 Bucket 私有标记为 0、配置域名已绑定。七牛私有
Bucket 保留待验收。

| R6 验收             | 结果与范围                                                                                                                                                                                                                                                             |
|---------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| §8.8 边界实测       | 本机隔离环境已冻结 Redis 与 MySQL 错峰停启换址、常态混合流量、三类会话 PIT 可见性、SSE 心跳、事件循环延迟和直接内存的复验边界。历史 16 请求/秒错峰停启样本中的 3 次客户端排程丢弃保留在 §8.8.2。正式容量和后续混合故障结果见 §8.8.3；历史偶发文章检索 400 保留待定位。 |
| 真实七牛私有 Bucket | 私有验收 Bucket 和已绑定的 HTTPS 域名就绪后，复验整件、分片、回读校验、删除和连接回落。                                                                                                                                                                                |

### R7：容量、故障、清理与发布验收

| R7 工作                | 状态                                     | 范围                                                                                                                                         |
|------------------------|------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------|
| 代码与依赖收尾         | 本轮已验证                               | 清理过渡代码、旧配置、未使用依赖和无必要线程池，核查异常隔离清单。清理已迁移的同步上下文、切面、测试夹具与兼容桥，使用定向测试复核本组改动。 |
| 全量回归               | 最终发布代码的严格集成 profile 通过      | §8.9 记录最终候选提交、同一次构建的 Surefire 与 Failsafe 结果、索引配置和按条件跳过的场景。                                                  |
| 正式容量与故障验收     | 本机隔离 Compose 通过                    | 100 并发 HTTP 与 1,000 条有效 SSE 各通过 30 分钟长测。冻结阈值、混合故障结果和先前失败样本见 §8.8。                                          |
| 全新环境部署与发布验收 | 本机独立空卷初始化、首次部署及重部署通过 | 结果见 §9.5。七牛私有 Bucket 单独保留待验收。                                                                                                |

- 认证和路由分类回归改用实际 WebFlux 安全链，删除旧 Servlet 认证配置、过滤器和 MVC SSE 写线程池夹具。会话检索取消或出错后继续使用响应式
  Redis 和 ES 清理会话、租约与 PIT，移除该路径的专用线程池。旧平台 旧同步 SQL 事务实现移至测试源码。
- 公共模块移除 MyBatis Starter。旧存储源码的编译兼容依赖使用 `provided`，MyBatis 自动配置、SQL 解析器、旧数据库组件、HikariCP
  和 MVC
  对照依赖仅供测试。移除无引用的 FreeMarker Starter 和 MyBatis 代码生成器，七牛的 Gson 继续通过 SDK 传递并使用 Boot BOM
  版本。现有旧存储和 MVC 对照用例仍有调用，保留其测试夹具。
- 使用 JDK 21 完成定向回归，189 项通过，12 项按原前置条件跳过。本组覆盖 WebFlux 认证和路由、跨线程会话与 SSE、AI
  调用和检索的关闭与取消，以及旧存储装配对照。Maven 运行时依赖树和最终启动包均核对无 MVC、旧同步 SQL、MyBatis 或旧连接池依赖。启动包仍包含
  WebFlux、Reactor Netty、R2DBC、Redisson 4.8.0、MCP WebFlux 和七牛 SDK／Gson。

R7 本机验收及发布回归已收尾。七牛私有 Bucket 保留待验收，历史偶发文章检索 400 保留待定位。

## 8. 验收点与证据

以下均为待执行的标准，不是已通过记录。每项保存环境版本、命令/请求、结果、指标及必要日志；不得包含真实凭据。

### 8.1 依赖与启动

| 编号 | 必须达到的结果                                                                                                                                             |
|------|------------------------------------------------------------------------------------------------------------------------------------------------------------|
| D1   | Maven 编译、必要单测与集成测试通过；仅使用 JUnit 6 Jupiter/Platform，无 JUnit 4/Vintage 依赖；旧用例迁移清单与发现/执行/跳过数一致，没有因换引擎而静默漏跑 |
| D2   | 生产运行时无 spring-webmvc、Tomcat/Servlet WebSocket Starter、旧 ES RestClient；无通过隐藏 Bean 冲突勉强启动                                               |
| D3   | Reactor Netty 为唯一 HTTP 服务端，响应式 Security 链和 MCP WebFlux 路由实际生效                                                                            |
| D4   | Redisson 为 4.8.0；Spring/Reactor/Netty/Jackson 按目标 BOM 收敛，无重复日志实现                                                                            |
| D5   | 最终业务运行时无 MyBatis、旧数据库组件、旧同步 SQL 驱动和 旧同步 SQL 事务管理器；独立迁移工具不计入此运行时                                                |
| D6   | 客户端/池各有单一所有者和关闭路径；业务数据库只有一个 ConnectionFactory/Pool 和一个响应式事务管理器，无 chlorophyll、动态数据源或第二套手动池              |
| D7   | 旧 UserContext/DbContextHolder 及无必要自定义 Context 工具已删除；认证和事务使用框架响应式机制，无同步 SecurityContextHolder 业务调用或全局身份镜像        |

### 8.2 非阻塞链路

- HTTP/MCP、业务存储和后台组合链中无 block/blockFirst/blockLast、Future.get/join、Thread.sleep、同步 旧同步 SQL/Redis/ES
  网络访问；非阻塞
  HTTP 统一按现有 WebClient/异步 transport 执行。
- 5.8.2 已登记的最小同步 SDK、文件和计算边界可在指定有界资源中运行；这类调用不要求从源码消失，但不得占用事件循环或借机保留整段同步业务。未登记的同步
  HTTP/SDK 调用不通过。
- 扫描只作为线索，逐条判断启动期、测试和桥接边界，不能简单要求所有 synchronized 或所有 fromCallable 消失。
- 用覆盖实际接口、回调及后台路径的负载配合
  JFR/线程采样定位事件循环上的网络/文件阻塞和长时间计算；在测试中覆盖每个已登记边界的正常、异常、取消和饱和分支。采样没有发现阻塞本身不等于所有路径已覆盖，不新增检测依赖。
- 所有 fromCallable、boundedElastic/自建 Scheduler 有明确用途；未用“把整个请求扔线程池”冒充迁移完成。
- 取消、异常、超时后池连接、DataBuffer、锁、PIT、监听器和临时文件回落，无持续增长。

上下文专项验收：

- 在 publishOn/subscribeOn、并发请求、重试、超时和取消下，用户、租户、工作空间、执行 ID、配置快照和事务归属保持正确；至少覆盖两个不同身份的交错请求。
- 身份缺失明确拒绝；不存在默认 system、上一请求身份或默认数据源掩盖错误。公开接口按白名单契约测试。
- 同一个 Publisher 多次订阅时各订阅上下文独立，嵌套 contextWrite 不污染父/兄弟订阅，身份结果不通过 cache/share 跨用户复用。
- 所有业务使用唯一 ConnectionFactory，事务标记与实际连接一致，不存在 Context 中“有事务”而数据库操作在事务外的情况；没有借助
  Context 选择其他物理数据库的代码。
- MCP 认证、HTTP 认证和后台任务恢复各有明确入口，异步线程不重新读取已结束请求的同步上下文。
- 逐项检查 UserContext、DbContextHolder、SecurityContextHolder、RequestContextHolder、ThreadLocal/InheritableThreadLocal
  及手动复制身份的引用；区分框架内部实现、测试夹具和业务实际调用，不能仅凭搜索无命中宣称通过。
- 日志 trace/MDC 桥接错误不会改变授权、预算、事务或连接选择；必要自有上下文均有保留职责与生命周期说明，没有重复封装框架能力。

### 8.3 数据库与事务

| 场景                   | 验收要求                                                                                                                      |
|------------------------|-------------------------------------------------------------------------------------------------------------------------------|
| 同幂等键并发写入       | 返回一致回执，不重复扣减、不重复创建业务事件                                                                                  |
| SQL 中途异常/超时/取消 | 业务变更、预算、回执、Outbox 一起回滚，不留半提交                                                                             |
| 提交阶段失败           | HTTP/MCP 不提前返回成功；恢复读取能判断最终状态                                                                               |
| 行锁/版本竞争          | 预期仅一个成功，迟到任务无法跨越租约/fencing 条件                                                                             |
| 嵌套事务协作           | 同一实际事务共享资源；挂起/恢复正确；捕获错误后 rollback-only 仍有效                                                          |
| 只读快照               | 事务外独立可重复读、禁止写门控；已有任意事务调用立即报错，未另取连接，未意外加入外层写事务                                    |
| 单数据源               | 平台/AI/文章与后台任务均使用新环境 arte 唯一数据库；不提供旧库配置仍能启动与执行业务；最终没有动态切换/路由及第二套业务连接池 |
| 单库初始化             | 曾绑定 chlorophyll 的保留业务已改为 app 单库访问，新环境表、索引、种子和权限完整；不依赖旧库连接或历史数据导入                |
| MyBatis 附加行为       | 审计字段、分页、逻辑删除、租户/资源过滤、生成键、JSON/时间/空值映射逐项等价                                                   |

### 8.4 Redisson

- 在 Redis 7.4 真实服务上通过单值、批量、TTL、Lua、锁、Stream 与 Pub/Sub 验证。
- 新环境验证目标版本 key/codec/TTL 的读写、原子操作与重启恢复，无需验证旧部署缓存兼容。
- 锁在成功、异常、取消、租约过期与迟到获取场景正确释放/失效；没有跨线程 owner 不匹配和误解锁其他任务。
- Redis 断开恢复后监听器不重复注册；耐久事件可补读；缓存回源受并发限制。
- Stream 重复投递不产生重复业务副作用，数据库 Outbox 不因发送超时被错误确认。
- 慢 Redis、超时和池满有可观测拒绝/降级，安全相关判断不错误放行。

缓存专项验收：

| 场景                | 必须达到的结果                                                                                                                                                          |
|---------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 命中/未命中/负缓存  | lookup 区分三态；负缓存不重复回源，过期后才重新查询；便利 get 不返回 null；新增实体后负缓存失效                                                                         |
| 默认/显式/永久 TTL  | Duration 配置单位明确，读不自动续期；毫秒 TTL、-1/-2 语义正确；非法值拒绝；值与 TTL 每键原子生效                                                                        |
| 批量读写            | 混合命中/负缓存/未命中正确；结果不越过请求键范围；输入、字节和并发有上限；部分写入失败可见，不留下“已写值但尚未设 TTL”的中间状态                                        |
| 回源错误与取消      | loader 抛错不触发隐式二次调用，批量错误不静默返回部分成功；取消/锁超时不无界直查数据库；缓存写失败不重复业务查询                                                        |
| 更新未生效/事务回滚 | 数据库 false、零行、版本冲突、提交失败和回滚不把参数发布成已生效缓存；事务内其他请求看不到未提交的权限变更                                                              |
| 提交与失效失败      | 业务变更和失效 Outbox 同事务；提交后 Redis 失败可幂等重试；覆盖用户、角色、菜单、操作权限的关联失效                                                                     |
| 并发旧值回填        | 人为暂停旧查询，完成变更提交和失效后再释放旧查询；展示陈旧不超过已冻结的加载期限与 TTL 上界，过期加载不得回填；权限通过权威数据库复核，不因旧值放行；不要求新增版本栅栏 |
| 故障分级            | 断网、超时、编码失败保持错误而非普通 miss；展示缓存按明确策略降级；权限撤销、资格及预算门控不因故障或旧值放行                                                           |
| 类型/命名空间/清理  | 同名类型冲突、键编码碰撞和非法名称被拒绝；模式/clear 不触及其他缓存、锁、会话或预算键；扫描重复、并发写入、取消和失败符合声明                                           |
| 配置/管理器/容量    | 无无效 maxSize/serializerType/enableStats 开关；Bean 不因重复注册变成不同实例；销毁生命周期明确；统计作用域和高基数回源的资源上限有实际证据                             |

### 8.5 ES 9

- 记录 ES 9.4.9、对应 IK、客户端 9.4.8、Spring Data 6.1.2 的真实版本和构件来源。
- 从空索引初始化及从本环境数据库重建均可重复、可恢复；正常业务增量在本环境正确处理。
- 全文、IK 词典、metadata filter、高亮、向量维度/排序、混合检索和公开投影通过固定样本比较。
- 私有/撤权/删除/归档数据不可因 ES 延迟获得越权访问。
- PIT 生命周期、游标过期、bulk 部分失败、429/超时/断线恢复符合契约。
- 重建/导出内存有界，bulk 在途和连接数受限；无同步 performRequest。
- 已移除兼容 ES 8 的请求头改写，Kibana 与服务端版本匹配；新环境初始化、故障修复与重部署验收通过。

### 8.6 MCP

| 场景                    | 验收要求                                                                    |
|-------------------------|-----------------------------------------------------------------------------|
| 无额外环境配置启动      | 内置 ASYNC + STREAMABLE，实际 Bean 为异步服务器                             |
| initialize / tools/list | 协议协商正确，四个现有 article.v1 工具均存在、Schema 保持                   |
| tools/call              | search、read_version、list_collections、prepare_edit 正常，结果与原语义一致 |
| 工具扫描                | 无同步返回方法被过滤而未发现的情况                                          |
| 身份与范围              | 无认证、失效身份、跨租户、越权与依赖故障分别验证                            |
| 自定义端点/前缀         | 改 endpoint/base-path 后真实路由一致，未遗留固定 /mcp                       |
| 会话与方法策略          | GET/POST/DELETE 按启用能力及 disallow-delete 配置生效                       |
| 同步和异步客户端        | 都能通过协议调用异步服务端，不要求客户端实现相同执行模型                    |
| 外部 MCP 调用           | 现有出口、Schema、工具授权、预算、取消和结果不确定性处理保持                |

### 8.7 HTTP、AI 与文件

- 登录、Token 续期/撤销、RBAC、工作空间授权、文章读写、附件、导入导出及静态资源路由回归。
- HTTP 状态、ResultContext、校验错误、分页、日期/JSON 格式及 CORS 保持。
- SSE 首段、心跳、顺序、慢消费者、断线补读、重复事件、取消观看和耐久停止命令分别验证。
- AI 工具审批、预算预占/结算/UNKNOWN、幂等恢复、worker 重启与多实例竞争无回归。
- 文件测试覆盖空文件、业务上限、超限、并发、中断、临时磁盘不足和客户端取消；内存不随文件大小线性无界增长。
- 本地推理/文件/SDK 饱和时有界拒绝或排队，不拖死 HTTP、Redis、ES 事件循环。
- 5.8.1 的每个 AI 场景逐项保存持久化状态、账本/回执与外呼计数；5.1 的慢消费者、预览偏移和断线游标规则逐项通过，不以“无回归”一句替代测试结果。

### 8.8 容量与故障验收

本节给出测量方法与冻结条件，不给没有依据的容量或性能结果。当前 HTTP 100 并发、SSE 1,000 连接及持续 30 分钟是验收负载要求；数据库池
20、Redis 池 32、线程数、codec/multipart 大小以及 TTL 示例均不是已测容量。已冻结的本地复验阈值及其适用范围见
§8.8.2。正式容量和故障场景仍须实测并按各自口径冻结。

#### 8.8.1 工作负载与估算口径

R0 为每类负载固定实际接口/后台任务、身份与数据集、读写比例、请求/响应大小分布、到达速率、并发上限、持续时间及模型调用方式。至少包括登录/权限、文章普通读写、搜索、AI
受理/状态、SSE 观看与实际生成、附件上传下载、Outbox/恢复/索引任务；只覆盖已启用功能，不新建业务。

SSE 分别登记活跃生成、只补读历史、空闲及慢消费者的连接数和帧速率，不能用 1,000 条空闲连接代替 1,000
条活跃流量。混合比例由目标使用构成确定并在预检前固定；无使用数据时标注假设，分别执行对应的最坏资源场景，不把假设写成真实用户分布。

普通接口同时记录设定的到达 QPS、实际完成/拒绝 QPS、在途请求和排队；100 并发不等于固定
QPS，不能因响应变慢而降低实际发压后仍称容量达标。使用已有压测/请求脚本及真实服务，记录脚本和配置；本次不引入新的压测依赖。模型可控端点用于可重复负载，真实供应商结果另列，不能互相替代。

以下只用于检查数量级和确定待测参数，不代表实测值：

| 资源               | 估算式与输入                                                                                                                                                 | 冻结时必须验证                                                                                                                           |
|--------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------|
| 数据库连接         | 平均占用约为 Σ(每类 QPS × 每请求累计占连接秒数) + 后台占用；使用持有连接的时间，不把模型等待计入事务。另计峰值、长事务、过渡 旧同步 SQL 与其他传播方式的连接 | 目标混合负载下获取等待/持有时长分布，后台预留与入口并发，连接总量不超过 MySQL 配置及唯一目标池预算；禁止只用平均值定上限                 |
| Redis 在途与回源   | 命令在途约为命令速率 × 响应时间；允许降级的展示查询正常回源约为 λ(1-h)，全 miss 时约为 λ，放大比为 1/(1-h)，h 来自实测命中率                                 | 连接池大小不是命令并发上限；分别冻结命令在途、缓存失效扫描、回源并发/等待及拒绝，所有使用者共享数据库预算                                |
| SSE 内存与网络     | 缓冲载荷上界按连接数 × 每连接字节上限估算，另计单帧、Netty/codec 缓冲、对象与连接开销；出口按活跃流帧数/秒 × 编码帧字节计算                                  | 同时限制条数和字节，测量堆/直接内存及出口；编码前后大小不得混用，预览和耐久事件分开计量                                                  |
| 上传/下载与临时盘  | 临时空间至少覆盖并发上传数 × 每请求累计落盘上限及清理中的在途文件；流式分块还要计入内存块和远端在途                                                          | 示例每 part 512MB、32 parts 相乘可达 16GB 量级，并非业务总请求许可。必须按原业务大小和总字节门控重新计算，PartEvent 不依赖该落盘配置兜底 |
| 本地计算与同步 SDK | 常驻模型/原生内存 + 运行并发 × 工作内存 + 等待任务输入；CPU/吞吐按实测任务时长和并发计算                                                                     | 各现有执行资源的线程、队列条数/字节、运行并发、最大等待期限；不可中断任务超时后仍按真实占用计入                                          |
| ES bulk 与投影恢复 | 在途请求 × 批次编码字节，加读取页与响应缓冲；积压 B、产生速率 λ、恢复消费速率 μ 同单位时，追平时间至少约 B/(μ-λ)，且须 μ>λ                                   | bulk 条数/字节/在途、PIT 数/存活期限；恢复与前台共同运行的实际 μ、错误率与追平期限。μ≤λ 时不能宣称能追平                                 |

端到端预算逐路径分配给排队、池获取、实际 SQL/Redis/ES/HTTP、编码和必要重试/退避；串行段按实际关键路径累计，平行段不能简单求和，p95/p99
也不能相加冒充端到端分位数。子操作预算不能超过剩余 deadline，连接建立与池获取存在包含关系时不重复计数。观看期限与模型执行期限独立，断开观看不借机延长或缩短执行。

#### 8.8.2 测量记录与冻结条件

每条记录写明：指标/单位、适用负载、硬件与数据规模、初始估算及假设、测量命令/脚本、预热/采样窗口与重复次数、观测结果、选择的阈值与理由、配置/提交、冻结阶段和状态。记录附在阶段验收材料中即可，不新增运行时配置系统。采样与重复方案在预检前登记，不能失败后选择性保留一次结果。

| 待冻结项                                 | 测量方法                                                                                                                                         | 冻结条件与失败判定                                                                                                                   |
|------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------------------------------------|
| HTTP p50/p95/p99、完成 QPS、错误/拒绝率  | 逐路由及混合负载记录客户端时间，关联服务端、池等待与业务错误；正常失败、容量拒绝、故障注入分开统计                                               | 对应现有业务期限和目标负载，明确各类允许错误/拒绝率与绝对时延目标；不能只看均值或聚合掩盖某类接口失败                                |
| SSE 建连、首预览、首耐久文本、心跳与重放 | 客户端记录请求起点、connected、首 text-delta、首带文本 invocation、事件 ID 和断线重连；区分服务端入队与客户端收到                                | 分项冻结期限、帧/页/缓冲上限和慢消费者关闭期限；空闲流不要求产生文本，不能以 connected 冒充首文本                                    |
| DB/Redis/ES 上限与降级                   | 分级加压，在真实服务上记录池等待/在途/超时/拒绝和前台延迟；缓存分别测热、冷、全 miss 与失效 clear                                                | 选择满足既有业务期限、内存/连接硬限制的工作点，明确后台预留和超限拒绝；尚未测出的上限不得标“有界已验收”                              |
| SDK/计算及上传容量                       | 混合原业务大小与并发，填满队列、暂停远端、取消等待及运行任务，观察真实运行数、输入字节与临时文件                                                 | 队列和实际运行数不越界；等待超期后不继续启动工作，运行中的不可中断任务不虚报释放；临时盘预算内且能按期清理                           |
| 事件循环延迟/阻塞                        | JFR/线程栈关联到负载路径；测试期间在实际事件循环提交轻量时间探针，测排队延迟，不用管理线程响应代替                                               | 根据既有心跳/请求期限与目标负载冻结延迟阈值；任何未登记网络/文件/长计算阻塞定位到调用点即失败；采样无命中不能替代路径清单            |
| 资源回落与增长                           | 登记预热后空闲基线和其自然波动；重复执行负载→取消/排空→观察，关联存活对象、直接内存、连接、监听器、锁、PIT 和临时文件                            | 冻结排空/回收观察窗口及允许波动，不要求池连接归零；请求级缓冲/句柄/临时文件应释放，存活占用跨轮单调增长且超出已冻结波动范围即失败    |
| 断线/重启恢复与积压追平                  | 在已登记负载下固定注入时点、故障时长和积压量；恢复后记录监听器、投递、回源、bulk 与前台曲线                                                      | 冻结停止/拒绝/降级行为、恢复窗口、追平期限和允许前台延迟；恢复任务受限速/在途约束，不得拖垮实时请求或扩大业务副作用                  |
| AI 会话索引可见性                        | 从会话创建成功响应起，用首条用户消息的唯一关键字反复打开新 PIT，核对目标会话和消息命中，每次关闭。另采样轮次入队、SQL 账本确认和物理索引可见时间 | 按经复验的资源、扫描配置、数据规模和负载冻结本机端到端时限，所有新会话均须命中。正式部署另测标题改名、用户消息及助手可读结果的新鲜度 |

冻结分三步：

1. R0 固定已有业务硬约束、负载假设、机器资源限制、方法和记录格式。缺少业务时延目标时明确登记“待确定”，不得从一次慢测量倒推出宽松目标；独立的实现工作可以继续。
2. R2—R6 在目标环境做分链测量及混合预检，填写观测值；根据业务期限、资源限制和测得的可持续工作点确定阈值、准入及恢复预算。任何目标与实测能力不相容时记录失败并调整实现/容量，不把失败样本删掉。
3. R7 正式容量验收前，全部适用项必须已冻结且无空值；记录与目标提交/配置一致。改动阈值、硬件、负载比例、模型、关键实现或数据规模后，重做受影响预检并重新冻结，不能在最终测试中临时放宽口径。未冻结或未执行的项目只能是待验收。

R6 本地分链回归已固定可复验判据。连接和内存的目标部署阈值仍按上表待测。

| 场景                   | 已固定的本地回归判据                                                                                                                                                                                                                                                              | 待冻结的目标部署阈值                                                         |
|------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------|
| 真实模型活跃观看       | 一次生成同时有一个快客户端、八个慢客户端，慢连接在执行 `RUNNING` 时中断。正常输出与断线续传按 MySQL 排他游标核对，最终账本状态为 `SETTLED`。                                                                                                                                      | 目标流量下各类连接比例、首预览和首耐久文本期限、实例总内存、单帧及发送压力。 |
| 预览队列饱和与耐久重放 | 冻结每连接至多 1,024 帧或 131,072 个编码字节，以先触及者为准。受控活跃生成约定一快八慢、6,000 个增量和 50 ms 采样；要求应用观测到字节淘汰，队列峰值不越界，恢复读取或重连后的耐久游标与 MySQL 一致。1,000 个连接的预览队列编码字节上界为 125 MiB，另计对象、耐久页和 Netty 缓冲。 | 目标混合流量下的单帧、耐久页、出口和总内存预算。                             |
| 观看后的连接池和监听   | 从最后一次重放完成后 1.5 秒至 4 秒以 50 ms 抽样。等待借用与预览监听均为 0，至少连续 500 ms 无已借用连接，允许原有后台轮询在其余时段短暂借还。                                                                                                                                     | 混合流量下借还时延、后台预留、内存自然波动和回落窗口。                       |
| SSE 待写缓冲回落       | 最后一次重放完成后 1.5 秒至 4 秒，所有本轮观看通道和 Netty 待写字节均为 0。分开记录部署分配器占用和非池化回落样本。                                                                                                                                                               | 默认分配器下达到稳定后的直接内存上限、允许波动和回落窗口。                   |
| PDF 与对象存储         | PDF 真渲染期间中断后，按实际任务结束检查临时文件删除、转换线程退出、下一个请求可服务。七牛继续要求私有 Bucket 与绑定 HTTPS 域名。                                                                                                                                                 | 混合并发下的文件与队列上限、临时盘峰值、真实私有对象存储的回落和降级。       |

应用每连接的预览上限为运行时约束，表中的负载与观测窗口仅适用于 R6 分链预检。内核 TCP 发送队列、Netty
分配器直接内存和应用预览队列分别测量。默认分配器末轮的空闲保留量已测，连续负载后的保留量仍在增长，隔离 Compose
的直接内存及混合负载发布阈值保持待测。

**隔离 Compose 混合预检**

- 环境为共享 Docker Desktop Linux/ARM64 虚拟机，8 CPU、8,319,770,624 字节内存；容器和数据卷按独立 Compose
  项目隔离。同一虚拟机同时承载其他容器，本次无独占资源配额。隔离库为 `arte_verify`，导入时有 46 条 AI 调用和 0 条待派发记录。R2DBC
  池上限为 4，ES 堆覆写为 512 MiB，预检启用模型 Worker，关闭分类调度、MCP 及可选语义检索，附件配置为本地存储。所有请求经本项目
  Nginx 回环入口；验收方现有的 12636 端口和 `arte` 库不纳入这个项目。
- 入场依次核对 Docker API、依赖健康、代理公钥、登录、工作区读、文章写和回读、索引可见及历史调用读取。第一次 ES 退出码为
  137，Docker 标记 OOM；调整堆后依赖健康。虚拟机记录全局 OOM，涉及同机其他容器，Docker API 随后多次超时。后端恢复公钥响应时，后台
  R2DBC 连接获取仍出现 3,000 ms 超时；后续代理烟测也触发客户端 8 秒超时。未启动预热和定速发压，QPS、时延及稳定内存阈值保持未冻结。
- 恢复复验限定在隔离项目。开机前虚拟机剩余约 1,082 MiB 可用内存、119 MiB 可用 swap。在复验覆写中给 MySQL、Redis、后端和 Nginx
  分别设 224、40、592、32 MiB 硬上限，禁止这四个容器使用额外 swap。MySQL 关闭 Performance Schema，InnoDB buffer pool 32 MiB，最多
  16 个连接；后端 JVM 使用 96–192 MiB 堆、96 MiB 直接内存上限、2 个有效 CPU，R2DBC 配置仍为最多 4 个连接、3 秒获取期限。独立容器用应用用户验证
  MySQL TLS 握手为 `TLS_AES_128_GCM_SHA256`，读到隔离库的 4 个工作区。临时关闭文章 ES 和 AI
  对话搜索的主、子开关后，三轮代理烟测全部通过。烟测后单样点后端、MySQL、Redis、Nginx 内存分别为 400.9、218.7、5.2、7.6
  MiB，虚拟机可用内存约 585 MiB、swap 只余 88 KiB。该样点用于判断下一轮 ES 启动的可用余量；这些限额和用量仅用于隔离诊断。
- 隔离 ES 使用 192 MiB 堆，对 416 MiB 和 512 MiB 两档硬上限复验。416 MiB 时 Docker 记录该容器 OOM 事件并退出 137；512 MiB
  时暂停后端和 Nginx，节点健康且接口确认版本 9.4.9、插件 `analysis-ik`，容器采样达到 512 MiB 并有内存限额回收，未发生该容器
  OOM。保留此 ES 并恢复完整后端时，尝试用 48–128 MiB JVM 堆、64 MiB 直接内存及 320 MiB 容器上限启动。Netty 开始监听后，该容器
  OOM 退出 137。同一启动窗口内核另有共享虚拟机全局 OOM 记录。每秒监测的 128 MiB 临时停机线未能避免该全局
  OOM，以上配置均不作为全栈内存容量证据。
- 自建 ES 的五容器方案再次入场前，登记虚拟机的持续可用内存、swap、内存压力和同机负载变化。该方案的五个容器硬上限合计 1,400
  MiB，预算还需留出共享环境的波动余量。先复验全栈启动和代理烟测，确认 R2DBC 获取期限内正常借还、实际 ES 查询及投影计数增长，且未出现容器或虚拟机
  OOM，再开始定速预检。以无负载时的单一资源样点无法冻结合格工作点。
- 复核待复用的宿主机 ES。隔离 Compose 经 `host.docker.internal:9200` 可认证并读取集群健康；节点返回 ES 9.4.2、`analysis-ik`
  9.4.2，且已有 20 个非点号索引。AI 对话搜索启动要求 ES 和 IK 均为
  9.4.9，当前实例不满足入场条件。此次检查仅做读取。后续复用符合版本的实例时，用独立文章命名空间和独立对话读写别名、索引代次，按本项目索引统计实际查询及投影。
- 复用既有 R5 验收容器 `arte-r5-es-chain-verify`。从该节点和隔离网络分别验证 ES 9.4.9、`analysis-ik` 9.4.9、认证及协议连通。只启动隔离
  MySQL、Redis、后端与 Nginx，四个容器的硬内存上限合计 808 MiB。后端为 512 MiB，JVM 堆 96–192 MiB，R2DBC 保持 4 个连接和 3
  秒获取期限。文章使用 `r6-mixed-3nlwjh` 命名空间，AI 对话使用对应的专用读写别名及物理代次，原索引保留。
- 全栈烟测经 Nginx 通过登录、Redis 在线信息、工作区、文章写读、`INDEXED` 查询、历史调用及模型配置。受控模型完成 6,000
  字节输出，正常观看及暂停后重连按 MySQL 排他游标核对 76 条耐久事件，终态为 `SUCCEEDED/SETTLED`。通过会话首条消息的唯一标记查到新投影并关闭
  PIT。脚本初次把 SSE 的 `connected` 注释识别为事件，后续用原始标题检索又碰到会话首轮自动命名，分别修正脚本后复跑通过。烟测窗口内，本项目对话索引搜索计数从
  0 到 40、写入从 178 到 249，含首次回填与失败样本；文章私有索引从 0 到 8 次查询、3 到 6 次写入，正文块索引新建并产生 3 次查询和
  3 次写入。上述为链路证据，不作为容量阈值。
- 已准备使用现有 Node.js 和客户端 SM2 库的定速脚本。先完成入场，再以 8 请求/秒预热 8 秒。两轮均依次以 8、16、24 请求/秒各发压
  20 秒，普通 HTTP 在途最多 32 个，记录未发出的排程请求。每十个请求安排两次在线信息、一次工作区读取、两次文章读取、两次 ES
  词法检索、两次调用状态读取和一次文章写入。这一比例是预检假设。每档在第 0 秒和第 5 秒提交标记请求，由验收启动器产生 6,000
  个可重复的模型增量；每次生成各有一个正常读流和一个暂停后断开的读流，按 MySQL 耐久游标核对重放、完整正文和预算终态。真实供应商的短流结果见
  R6 分链记录。
- 每档同时记录实际开始、完成、业务错误、容量拒绝、排程丢弃和逐路由 p50/p95/p99；关联 R2DBC 占用和等待、Redis 命令计数、ES
  查询与投影计数，以及 SSE
  连接、首预览、首耐久文本和回落窗口。冻结前须在虚拟机资源与其他负载可登记、全部入场检查通过的条件下重复测量。候选工作点须符合已有期限和连接预算，且耐久事件、预算终态与资源回落判据均成立。空闲直接内存以预热后的保留量为基线，继续分轮观测并按
  JFR 区分池化保留和活连接持有。事件循环延迟、对象存储、混合附件、缓存全 miss、限流、重启及积压追平沿用上表的单独测量与冻结条件。

**复用 ES 后的混合预检结果**

使用 `7bf8a636` 的烟测配置。同一 JVM 先预热 8 秒，64 个请求全部成功，61 个在窗口内完成，冷态检索最大 1,417 ms。随后以 8、16、24
请求/秒各发压 20 秒，两轮重复。两轮相同档位合计发出 320、640、960 个请求，全部成功，零拒绝、零客户端排程丢弃。窗口内完成速率分别为
8.00、15.95–16.00、23.65–23.90 请求/秒。最高档每轮在途峰值为 7 和 11，正常完成的最后 2 个和 7 个请求跨过 20
秒窗口；统计不将窗外完成计入窗口吞吐。

| 路由        | 24 请求/秒首轮 p50/p95/p99，ms | 24 请求/秒次轮 p50/p95/p99，ms | 同配置预检 p99 复验上限，ms |
|-------------|-------------------------------:|-------------------------------:|----------------------------:|
| 在线信息    |              9.7 / 41.0 / 79.3 |           16.5 / 100.9 / 302.8 |                         350 |
| 工作区读    |            11.6 / 52.0 / 239.6 |           17.8 / 101.4 / 256.9 |                         300 |
| 文章读      |            12.7 / 68.5 / 208.0 |           24.7 / 127.8 / 228.9 |                         250 |
| ES 文章检索 |           99.7 / 268.4 / 414.7 |        251.7 / 589.3 / 1,018.2 |                       1,100 |
| 调用状态读  |            14.8 / 57.3 / 170.5 |           26.2 / 178.3 / 398.6 |                         450 |
| 文章写      |           30.9 / 120.6 / 302.6 |           49.0 / 227.1 / 395.5 |                         450 |

每轮最高档每条路由 48 或 96 个样本，按最近秩计算，p99 对应该轮路由最大值。复验限值由两轮同路由的较大值向上取整并留出取整余量，适用于预热后的这一档短测。复验每轮发出
480 个请求，至少 473 个在 20 秒内成功完成，其余排空后成功，错误、拒绝和排程丢弃均为 0。本次共观测到 12 次受控 AI 调用，每次输出
6,000 字节、耐久事件 53–75 条，正常与断线续传事件均与 MySQL 一致，预算全部结算。正常连接 12.1–82.8 ms，暂停客户端建连最大
97.8 ms，首预览 2,085.4–2,474.1 ms，首耐久文本 2,130.7–2,495.5 ms，重连 9.2–46.7 ms。冻结本组复验判据为建连不超过 125
ms、首预览和首耐久文本各不超过 2.6 s，并保持重放和结算完整。受控模型含固定 2 秒首增量等待，供应商预算与长连接心跳继续待测。

用 50 ms 采样，普通混合档 R2DBC 实借峰值 4、等待峰值 8；预热的等待峰值为 9。隔离 MySQL 最大已用连接数 5，拒绝连接数
0，池获取超时未复现。每档结束 1.5–4 秒内，借用等待、预览监听及 Netty 待写字节持续为 0，后台最多短时借出 2
个连接。冻结该混合排空窗口内等待、监听和待写均为 0。Netty 分配器活跃窗口最高 3,317,760 字节，各档排空回到 3,186,688 字节；最后
60 秒按三段观察，各段末值一致。冻结此部署短测的分配器观测上限为 4 MiB，覆盖抽样峰值，JVM 配置的直接内存硬上限仍为 96
MiB。探针登记的观看通道从 7 增到 20，结束 60 秒仍为 20；随后检查应用端口仅有 LISTEN 和 3 个 TIME_WAIT，无
ESTABLISHED。该探针计数不能用于判定实际活动连接，通道生命周期阈值仍待以正确的探针和套接字对照复验。

专用文章元数据索引查询增加 1,064、写入增加 199，正文块索引查询增加 90、写入增加 91，AI 对话索引后台写入增加 36；对话 PIT
查询单列在烟测阶段。隔离 Redis 新增 2,658 次 GET、2,260 次 PEXPIRE、2,429 次 EVALSHA 和 70,521 次 PUBLISH。虚拟机每秒采样的最低可用内存为
350,996 KiB，四个隔离容器及复用 ES 的 cgroup OOM 计数未增加。以上为同配置复验边界。正式长时负载、数据库借用时长与降级及后台预留、事件循环排队、共享
ES 限流、SDK/附件、故障恢复积压和七牛仍待逐项实测。

**隔离 Redis 短暂停机复验**

- 混合预检排空并提交后，仅对本项目的 Redis 7.4 AOF 容器停止和重新启动，其他组件保持同一配置。初次 6.5
  秒客户端期限到期未收到服务端响应，且公钥对照误带 Bearer 并经过 Redis 认证。复验改用无 Bearer 的公钥对照、18 秒受保护客户端期限，停机约
  12 秒，从停机确认后发起一次同令牌的受保护历史调用状态读取；发起 Redis 启动后以 250 ms 间隔复试该只读请求。
- 共三轮，Redis 实际停机等待为 11,999–12,001 ms。受保护请求均在 6,117–6,834 ms 返回 HTTP 503 和
  `PLATFORM_AUTHORITY_UNAVAILABLE`，匿名公钥均为 HTTP 200。自发起 Redis 启动到首次认证成功为 481–1,076
  ms，原令牌、调用终态和预算态恢复一致。冻结同场景复验为受保护请求在 7.5 秒内明确返回 503、匿名公钥可用、自发起启动起 1.5
  秒内允许同令牌恢复读取。这组数据适用于排空后的单实例短暂停机，混合负载下的恢复、Redis 全 miss、清理失效以及积压追平预算保持待测。
- 复验结束已停止本项目四个运行容器，核对隔离 ES 仍停止、六个隔离数据卷保留、复用的 R5 ES 仍运行。隔离后端的 Docker 事件记录
  SIGTERM 后 20 秒由 SIGKILL 结束，退出码 137，`OOMKilled=false`。须另以容器入口进程和 JVM 关停日志定位信号传递及关停等待，部署优雅关闭仍待验收。
- 原启动脚本复现 PID 1 为 `sh`，JVM 为其直接子进程，Docker 停止等待 5 秒后退出 137。修复
  `deploy/backend/docker-entrypoint.sh`，继续按 shell 解释 `JAVA_OPTS` 中的引号，最后用 `exec java` 让 JVM 接任 PID
  1。隔离应用绑定修复后的入口，复用 R5 ES，启动健康后两次以 20 秒保护期限停止。JVM 两次都收到 SIGTERM 并记录 Netty
  开始和完成优雅关闭，Docker 分别用时 2.67 和 2.23 秒，退出码 143，均未触发 OOM 或
  SIGKILL。该结果通过空闲状态关闭复验，带在途请求关闭另测。[Docker 入口信号说明](https://docs.docker.com/reference/dockerfile/#shell-form-entrypoint-example)

**SSE 探针与 TCP 回落校准**

- 验收启动器改按 SSE 响应订阅建立计数，在完成、失败或取消时注销，并按仍在观看的实际 Netty 通道汇总待写字节。另由隔离后端每
  200 ms 读取 `/proc/net/tcp{,6}`，统计应用端口的 ESTABLISHED 和 TIME_WAIT。前者量的是请求生命周期，后者包含普通 HTTP 和代理
  keep-alive 套接字。首轮校准遇到隔离 MySQL 224 MiB 的 cgroup OOM；仅将该容器上限提高到 320 MiB，继续用相同数据库、TLS、连接池和代理配置复跑。
- 复跑通过真实文章索引、一个受控模型、正常 SSE 和暂停后断线重连、58 条耐久事件核对及对话 PIT 关闭。应用端峰值 2 个在途观看、2
  个预览监听，待写峰值 950 字节。最后一个在途观看消失后 1.5–4 秒，观看、监听、待写均为 0，PIT 烟测期间池等待短时为 1。TCP 峰值
  3，最后一次 HTTP 完成后约 60.24 秒首次观测到 ESTABLISHED 为 0，后续 138 个采样中的 ESTABLISHED 均为 0，符合 Nginx 的 60
  秒上游 keep-alive。冻结相同拓扑的复验判据为应用观看排空窗口 1.5–4 秒、停止流量后 65 秒内 ESTABLISHED 归零。老探针的累计数不进入此判据。

**长时混合基线**

- 复用同一 R5 ES，隔离 MySQL 保持 320 MiB。30 秒预热的 240 个请求都成功。计划持续 30 分钟、24 个普通请求/秒，每 20 秒在第 0
  秒和第 5 秒各安排一个受控模型，最多 2 个并发。各 HTTP 路由按前述比例发压，检索词随本轮新文章一起写入，以保持持续增长的专用语料可检索。第
  15 分钟记录 21,600 个普通请求、90 次受控模型均成功，零丢弃。第 932.891 秒后端进程触发自身 512 MiB cgroup OOM，Docker 退出
  137，随后的错误和排程丢弃保留。内核记录被杀 Java 进程匿名 RSS 518,000 KiB；故障前实际 Netty 分配器峰值为 3,776,512
  字节，R2DBC 等待在故障尾部达到 48。此次长时容量未通过，先前短测判据仍限定在短测窗口。
- 在可用内存 815,188 KiB 时启动复跑，将隔离后端限额提高至 608 MiB，继续使用 96–192 MiB JVM 堆、96 MiB 直接内存上限、4 个
  R2DBC 连接和 3 秒获取期限。复跑开始前已有 2,468 条已完成文章投影和 155 条会话元数据，复用同一验收数据库和专用 ES 索引。连续发压
  1,800 秒，计划 43,200 个普通请求，发出并成功完成 43,191 个，其中 43,189 个在窗口内完成，约 23.994 请求/秒。第 18 分 38
  秒附近客户端在途到达 32 个并丢弃 9 次排程，同窗搜索请求最长 2.21 秒、R2DBC 等待峰值 38。24 请求/秒的长时零丢弃工作点保持未冻结。
- 已发出请求的逐路由 p50/p95/p99（ms）为在线信息 10.87/42.74/126.60，工作区读 14.09/71.47/157.20，文章读
  17.64/68.64/153.76，文章写 55.22/136.12/217.89，文章检索 126.57/335.22/498.35，调用状态读 20.02/72.12/207.44。180
  次受控模型全部完成 6,000 字节输出、53–77 条耐久事件和预算结算。正常 SSE 的建连、首预览、首耐久文本 p99 分别为
  130.93、2,893.12、3,102.75 ms。每个 HTTP 事件循环收到 36,002 个定时轻量任务，4 个循环排队延迟 p99 为 2.60–3.09 ms，单次最大
  296.55 ms。冻结同配置、同采样脚本的事件循环复验 p99 上限 4 ms，并保留偶发峰值供栈归因。
- 后端 cgroup 每 5 秒采样的最大值为 567 MiB，虚拟机最低可用内存 214,948 KiB。四个隔离容器和复用 ES 的 cgroup OOM
  计数均未增加。Netty 分配器活跃峰值 3,710,976 字节，结束后回到 3,186,688 字节附近。1.5–4 秒内 R2DBC 等待、预览监听、活动观看和
  Netty 待写字节均为 0，保持 4 MiB 分配器复验边界。最终 `logout` 后约 64 秒的 5 秒抽样首次看到 ESTABLISHED 为
  0。专用文章元数据索引查询增加 8,869、写入增加 4,344，AI 对话索引后台写入增加 1,210。长时资源和回落证据仅适用于这一配置与
  24 请求/秒的已发请求样本，正式容量、发布目标和零丢弃吞吐仍须独立验收。

**混合负载中的故障与恢复**

- 使用上述 608 MiB 配置，独立预热后以 24 请求/秒发压 210 秒，受控模型比例与长测相同。第 35 秒停止隔离 Redis，确认停止后等约
  12 秒再启动。该段有 44 个 503、2 个客户端超时，容器启动确认后约 0.50 秒观测到首个新请求成功。第 90 秒停止隔离
  MySQL，确认停止后等约 8 秒再启动。该段有 194 个 500、1 个 503，容器启动确认后约 2.63 秒观测到首个新请求成功。整轮计划
  5,040、实发 4,555、成功 4,314、客户端排程丢弃 485，请求错误合计 241。22 次计划受控模型中 7 次完成全套耐久校验，15 次未通过，含
  8 次客户端并发上限跳过以及受理或观看失败。前台恢复已观测，混合故障吞吐、错误预算和 AI 耐久重放未通过本轮验收。
- 第 146 秒仅对本项目的文章私有物理索引启用写阻断，11.63 秒后解除并验证已还原。该段普通 HTTP 请求均成功，投影待处理由 1 增至
  27，恢复后前台继续写入时增至 103。负载结束后仍有 149 条 PENDING 和 1 条过期 RUNNING，线程栈显示 `scheduling-1`
  等待一次响应式定时订阅完成。具体验证停在单次调度内部的哪个异步调用仍待定位。停止并重启隔离后端后，从发起重启算起约 31
  秒公钥可用、72 秒积压为 0，FAILED 为
  0。该次手工重启的追平记录不作为自动恢复预算。[Elastic 索引写阻断说明](https://www.elastic.co/docs/reference/elasticsearch/index-settings/index-block)
- 该次故障态重启操作中，修复后的 JVM 收到停止信号，Netty 在约 9 ms 内记录优雅排空完成，但进程在 20 秒后仍由 Docker 以
  SIGKILL 结束，退出 137、OOM 标记为 false。空闲关停结果仍有效。卡住的投影订阅和 JVM 后续关闭阶段需结合关停栈复验，故障态优雅关闭与追平均保持未冻结。

**文章投影失败回写与过期租约复验**

- 在原启动包只阻断四条新文章所在专用 ES 索引的写入。解除阻断后 69 秒仍为 3 条 `PENDING`、1 条过期 `RUNNING`，领取次数停在
  1。应用栈为
  `R2dbcArticleProjectionWorker.finish → ArticleSearchStore.<clinit> → NoClassDefFoundError: org/springframework/旧同步 SQL/core/RowMapper`
  。索引返回失败后，退避计算触发旧 旧同步 SQL 类的静态初始化，Reactor 将该链接错误视为 JVM
  fatal，定时订阅停在固定延迟轮询的等待点。固定延迟任务会等待本次响应式订阅结束后再开始下一轮。[Spring 定时任务契约](https://docs.spring.io/spring-framework/reference/integration/scheduling.html#scheduling-annotation-support-scheduled)
- 增量投影和重建改用独立于存储实现的同一重试规则，保留最多 6 次和原退避序列。JDK 21 打包通过，检查最终启动包仍无 Spring 旧同步
  SQL、MyBatis、旧数据库组件、Hikari 或 MySQL 旧同步 SQL 驱动。部署新启动包后，原过期租约和同批其余 3 项均补入
  ES，无需人工调整状态或租约。
- 两轮各阻断约 12 秒并写入 4 篇文章。故障期间 R2DBC 写回 `PENDING/INDEX_UNAVAILABLE`，解除阻断后无需重启，两轮分别在 9、11
  秒采到全部 `DONE`，实际索引查询均返回 4 篇。另一次保持写阻断且 4 项都待重试时，通过 Compose 正常关停，Netty 记录完成排空，2.791
  秒退出 143 且无 OOM；解除阻断并启动后 12 秒采到全部完成，ES 写阻断设置已恢复。冻结该拓扑小批复验为解除写阻断后 15
  秒内追平、故障态空闲 5 秒内优雅退出。叠加 MySQL、Redis 停启或更大积压时仍按混合故障口径复测。

**带在途 SSE 的关停**

- 在一次受控模型已发出首预览后停止容器，旧生命周期下 20 秒后被强制结束。再用 50 秒诊断窗口，JVM 于 32.60 秒自行退出，但
  Netty 截至约 30 秒仍有活动请求并中止排空，两轮客户端均未收到完整输出，重启后首次查询仍为 `RUNNING/RESERVED`。线程栈确认
  JVM 正在等待 Netty，日志显示派发 Worker 和事件发布器先于 Netty 排空停止。Worker 在原停止阶段取消了在途执行。
- 调整 Spring 生命周期。模型派发、耐久事件发布、实时预览发布保持到 Netty 排空完成才停，相依的 Redis 广播再退出。普通和外部
  Compose 的后端停止宽限均设为 40 秒，覆盖已观测到的 30 秒框架排空阶段及其余关停时间。JDK 21 打包通过，14 项派发、唤醒和 SSE
  定向回归通过。
- 两次在途 SSE 复跑使用实际 `docker compose stop backend`，从首预览后发信号到退出分别耗时 11.936、12.051 秒。两轮都是 Netty
  先完成排空、Worker 和发布器随后停止，退出 143，未被强制结束。均收到完整 6,000 字节，重启后 MySQL 核对耐久事件分别为 55、54
  条，均为 `SUCCEEDED/SETTLED`。冻结同一受控关停场景 15 秒内退出、输出及耐久账本完整。故障后调度卡住时的关停判据仍待独立复验。

**长时零丢弃工作点**

- 使用 `15a9715c` 的打包应用、隔离 MySQL 320 MiB、后端 608 MiB、R2DBC 池 4 个连接与复用 R5 ES。发压前已有 7,284
  条已完成的文章投影、351 条会话元数据。预热 30 秒成功 240 个请求，按原比例以 16 个普通请求/秒持续 1,800 秒，每 20
  秒安排两个受控模型，客户端在途上限仍为 32。28,800 个普通请求全部发出并在窗口内成功完成，峰值在途 15，零错误、零拒绝、零排程丢弃。180
  次受控模型均输出完整 6,000 字节，与 MySQL 核对 53–85 条耐久事件且预算结算。
- 冻结同配置、同请求比例及模型节奏的 16 请求/秒工作点。复验要求窗口内成功 28,800 个、零排程丢弃、180 次模型和耐久校验全部完成。按六个
  5 分钟区间分别计算 p99，以下上限依据其中最大实测值向上取整。

| 路由       |     全程 p50/p95/p99，ms | 5 分钟区间最大 p99，ms | 复验 p99 上限，ms |
|------------|-------------------------:|-----------------------:|------------------:|
| 在线信息   |    11.38 / 40.62 / 89.73 |                 110.37 |               125 |
| 工作区读   |   14.35 / 65.03 / 152.21 |                 251.18 |               275 |
| 文章读     |   18.46 / 66.78 / 138.93 |                 181.66 |               200 |
| 文章写     |  62.81 / 156.33 / 235.28 |                 280.97 |               300 |
| 文章检索   | 132.71 / 362.12 / 506.90 |                 567.71 |               600 |
| 调用状态读 |   20.85 / 61.53 / 125.91 |                 177.51 |               200 |

- 正常 SSE 建连、首预览和首耐久文本的全程 p99 分别为 69.71、2,482.45、2,531.78 ms，复验上限为 100 ms、2.6 秒、2.6 秒。单次首耐久文本最大
  2,716.59 ms。四个实际 HTTP 事件循环各采 35,999 次，排队 p99 为 2.38–2.85 ms，符合 4 ms 的同配置边界。单次最大 484.19 ms
  继续单列，待定位峰值路径。
- R2DBC 借用、等待峰值为 4、17，应用日志未出现获取超时。后端 cgroup 每 5 秒采样峰值约 547.5 MiB，虚拟机可用内存最低 181,372
  KiB。隔离后端、MySQL、Redis、Nginx 和复用 ES 均未增加 cgroup OOM 计数。Netty 直接内存峰值 3,776,512 字节，排空后在 3,186,688
  字节附近，符合已冻结的 4 MiB 边界。结束后 1.5–4 秒内等待、在途观看、监听、待写字节均为 0，最终 HTTP 请求后约 63 秒采到 TCP
  ESTABLISHED 为 0。
- 文章元数据索引查询增加 5,978、写入增加 2,905，MySQL 文章投影 10,189 项全部完成。AI 对话索引后台写入增加 531。在长测末次计数保存后
  185 秒，单独采样本轮对话索引代次，待处理为 13、失败为 0。190 秒时采到待处理与失败均为 0，后续两次采样仍均为
  0，作为本轮常态后台尾部记录。该常态工作点仅覆盖复用 R5 ES 的隔离拓扑。100 并发 HTTP、1,000 条 SSE、复合故障、附件及七牛仍按各自负载和恢复条件实测。

**16 请求/秒下的前台故障恢复**

- 前后两次使用相同的隔离 Compose、专用 MySQL `arte_verify`／Redis 和复用的 R5 ES，各以每秒 8 请求预热 30 秒，再按 16 请求/秒持续
  125 秒。本轮关闭模型发压，以隔离认证入口。第 12、46、84 秒依次只停止隔离 Redis、只停止隔离 MySQL、同时停止两者。容器停止确认后分别等待
  12、8、12 秒再启动；故障窗口内并行探测匿名公钥、受保护在线信息、工作区、历史 AI 调用状态及文章创建，客户端期限 8 秒。
- 修复前 MySQL 事务获取连接失败发生在 Bearer 认证的账户复核阶段，`CannotCreateTransactionException` 透传成 HTTP 500。Redis
  故障定向探针最长 7.625 秒，混合窗口有请求触及客户端期限。修复在 WebFlux 认证入口将授权查询限定为 4 秒，事务无法开启或授权查询超时统一返回
  HTTP 503／`PLATFORM_AUTHORITY_UNAVAILABLE`。已验证身份的会话续期失败后继续，最长等待 2 秒。
- 第一轮复跑中，复合故障开始时有 1 条已通过认证的 AI 状态查询在业务读取阶段断开 MySQL，原来返回 HTTP 500。AI
  状态只读接口对数据库资源不可用改为 HTTP 503，沿用系统错误码 `301001`，未预期的程序错误仍按 HTTP 500 处理。最终定向测试 54
  项通过，3 项依原前置条件跳过，打包和隔离烟测通过。
- 第一轮复跑的 12 个受保护定向探针均返回规定的 503，耗时 4.009–4.019 秒。匿名公钥均为 200。组件启动确认后，用同一个 Bearer 每
  150 ms 重试工作区和历史 AI 调用状态，两条读链分别于各轮 265、806、556 ms 内均恢复。随后以故障期间的原幂等键创建并重放文章，三组各返回同一个回执，实库每组只创建
  1 行。
- 最终复跑的三组受保护定向探针均为规定的 503，耗时 4.011–4.022 秒。匿名公钥均为 200，同一 Bearer 的两条读链分别于
  408、829、681 ms 内均恢复，三组同键写入和回执复验均通过。冻结同一拓扑和脚本的定向判据为受保护探针 4.5 秒内返回规定的
  503、匿名公钥为 200、组件启动确认后 1.5 秒内恢复两条读链、每个幂等键只产生一条业务写入。容器停止和启动耗时另计。
- 混合负载修复前计划 2,000、实发 1,617、客户端排程丢弃 383，出现 135 个 500、105 个 503 和 2 个客户端超时。最终复跑计划相同，实发
  1,711，其中成功 1,356，355 个均为 503，最长 4.191 秒。零 500、零客户端超时，最后一次恢复探针完成后发出的请求全部成功。本轮客户端在途上限为
  32，故障窗口仍丢弃 289 次排程，故障期间的可持续吞吐与错误预算保持待测。

**16 请求/秒下的 AI 执行、重放与后台积压**

- 待派发验证单独执行。关闭隔离执行 Worker，以真实 HTTP 受理一条调用。隔离 Redis 停机前和停机约 5 秒期间，MySQL 都保留 1
  条受理、1 条耐久事件和未确认派发，Attempt 和预算预留均为 0。Redis 启动后用原 Bearer 重试完全相同的请求和幂等键，返回原调用。再启用
  Worker 并重建隔离后端，核对只有 1 次受控提供者订阅、1 次已确认 Attempt、1 条预留及 1 条 `PROVIDER_BILL`，派发和事件通知均已确认。原调用为
  `SUCCEEDED/SETTLED`，56 条连续耐久事件逐条对上 SSE，输出 6,000 字节。
- 三个 Redis/MySQL 活跃执行用例于 16 请求/秒混合流量的第 8、36、69 秒发起，第 92 秒开始 ES
  写阻断。停库前先收到受控提供者预览和首条耐久文本，关闭该观看，记住最后一个耐久序号，并查 `arte_ai_attempt` 和
  `arte_ai_reservation` 确认同一次 Attempt 已标记 `MAY_HAVE_EXECUTED`，预算已预留。恢复后从排他游标重连，对照逐页读取的耐久事件和
  `arte_ai_event`，核对终态、输出、预留及结算事实，并计数提供者实际订阅。

| 活跃执行场景                                  | 隔离复验结果                                                                                                                                                                                                                                            |
|-----------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Redis 确认停机后等待约 5 秒再启动             | 恢复后 3.264 秒完成状态读取和排他重放，原调用 `SUCCEEDED/SETTLED`，65 条耐久事件、6,000 字节，MySQL 只有一条 `PROVIDER_BILL`。关闭观看未取消执行。                                                                                                      |
| MySQL 确认停机后等待约 8 秒再启动             | 恢复后 105.840 秒完成状态读取和重放，过期租约收敛为 `UNKNOWN/PENDING_RECONCILIATION`，原因 `WORKER_LEASE_EXPIRED`，保留 12 条耐久事件、769 字节和一条 `UNKNOWN_COST`。                                                                                  |
| Redis 确认停机后等待约 3 秒再启动，并显式取消 | Redis 恢复后 671 ms 内两次同键请求返回同一个已接受的控制回执。此后 468 ms 内确认 `UNKNOWN/PENDING_RECONCILIATION` 并完成排他重放，66 条耐久事件中仅有一条 CONTROL，结算事实为一条 `UNKNOWN_COST`。虽已耐久保存 6,000 字节，受控提供者还未送达终态用量。 |

- 两个 Elasticsearch 写阻断仅设置在该验收项目的文章私有索引和会话物理索引。文章阻断约 19 秒，普通写入持续，待处理与运行中的投影从
  1 增至最多测得 42；12 篇带唯一标记的文章均落库，并记录 `INDEX_UNAVAILABLE`。写阻断解除后约 8 秒，12 项均为 DONE 且通过实际
  INDEXED 查询，约 53 秒采到文章整体待处理和 FAILED 均为 0。会话索引阻断约 22 秒，观测到 2 项重试失败计数。本轮在阻断期间受理的新会话，模型仍成功结算并保存
  59 条耐久事件，解除阻断后约 37 秒由 PIT 搜索找到并关闭 PIT。会话代次的失败计数随后回到
  0，周期扫描仍会产生新待处理项；本地判据以同一会话查到和失败清零为准。
- 活跃 Redis、MySQL、显式取消和会话索引阻断四个用例累计只观察到 4 次受控提供者订阅，每个调用均只有 1 次 EXECUTE Attempt、1
  条预算预留、1 条结算事实，派发全部确认。显式取消用例的事件通知在混合流量结束后仍短暂剩 1 条，后续采样归零。再次维持文章索引写阻断且
  4 项待重试，以 Compose 停后端，Netty 完成优雅关闭，2.896 秒退出 143，未触发 OOM。解除阻断时启动同一容器，从解除起 7 秒采到 4
  项完成，再由真实 ES 查到 4 篇。两个专用索引的写阻断均已恢复。
- 冻结同配置、同受控流和故障时点的本地复验判据。一次受理最多一次实际提供者订阅，明确成功的调用必须有完整 6,000
  字节、连续耐久序号和一笔结算；不确定执行保留待核对预算，并可从排他游标读回故障前已保存的正文。Redis 恢复后 10
  秒内完成成功用例的状态和重放；MySQL 恢复后 130 秒内完成原调用的租约收敛和重放，时间从组件启动确认计。文章 12 项定向积压
  15 秒内追平，观察到的 42 项量级积压 60 秒内清空，单个会话恢复后 45 秒内可查且 PIT 关闭，四项文章积压下 5
  秒内优雅退出。以上为此次隔离负载的复验上限。
- 161 秒普通流量计划 2,576、实发 2,440、成功 2,239，客户端排程丢弃 136。失败由 200 个明确的认证 503 和 1 个文章检索
  `400 INVALID_ARGUMENT` 组成，无 500 或客户端超时。检索 400 出现在 MySQL
  停机切换瞬间，同一时间窗见数据库连接关闭，现有日志未关联该请求的实际异常类型。待以相同固定检索请求复压，在停库边界记录
  HTTP 跟踪标识及脱敏异常类型，确认它能否稳定返回规定的依赖故障响应。故障吞吐、该检索错误归类和真实七牛私有存储保持待验收。

**2026-11-24 恢复验收**

- 原 R5 复用容器已不存在。本轮使用原 R6 隔离项目的 `arte_verify`、Redis 7.4、ES 9.4.9＋IK 与 Nginx。后端 608 MiB，MySQL 320
  MiB，R2DBC 4 个连接和 3 秒取连接期限。单独核对 MySQL 应用用户从同网络用 TLS 登录，库名与时区正确。首启遇到 R2DBC
  连接超时，用本项目显式的 Spring R2DBC 配置恢复。ES 启动覆盖改为项目内的节点；节点同时运行时在 512 MiB 上限触发容器
  OOM，按重试前测到的虚拟机余量将该节点上限设为 640 MiB，恢复了索引查询烟测。配置变化使本轮与原复用 R5 ES 的混合工作点分别记账。
- 检索专压用于捕获异常，固定请求 16 次/秒、102 秒、客户端在途上限 96，整窗仅第一次 MySQL 停启与发压窗口重合。计划 1,632、实发
  1,552，记录 1,289 个明确的 503、68 个 HTTP 200／系统错误码 `301001`、195 个超时与 80 次客户端排程丢弃。故障注入前已出现系统错误和超时，R2DBC
  借出峰值 4、等待峰值 96；采样窗口的 Netty 分配器直接内存峰值为 2,907,136 字节。该失败样本的负载全部是文章检索，原 16
  请求/秒的混合基线继续限定于原比例和拓扑。合法固定检索请求未返回 400，故意超出查询限制的对照仍为 400。
- 定位两种检索降级错误。停库窗口的控制器栈显示，已通过认证的读取在开启业务事务时抛出 `CannotCreateTransactionException`
  ，落到全局 200 错误信封。文章异常处理改为返回既有 HTTP 503／`AUTHORITY_UNAVAILABLE`。ES 连不上时，响应式客户端发出的受检
  I/O 异常穿过了既有非受检异常分支。文章 ES 匹配入口将其转换为 `INDEX_NOT_READY`，使私有检索复用既有 SQL 降级。两条路径各有定向回归。
- 最终打包及 23 项定向测试通过，3 项需独立 ES 的既有用例跳过。用实际异步 ES 客户端访问拒绝 TCP 连接的回环端口，243 ms 内得到
  `INDEX_NOT_READY`。固定查询在隔离库与 ES 索引烟测通过后停掉整个专用 ES 容器，10 个请求均触及 8
  秒客户端期限；恢复后下一组混合预检也未通过索引种子入场，停库负载未执行。本轮只确认已收到连接错误或无法开启事务时的异常映射，整个
  ES 宕机时的端到端降级期限、文章 400 的根因及故障期吞吐继续待验。需要在健康且可稳定获得资源的目标环境分别注入拒绝连接与无响应，记录客户端传输状态、SQL
  降级入口及出错请求的追踪标识，再冻结预算。
- PDF 在打包 Netty 上复现了完整 multipart 接收后的残留。使用 799,597 字节、12 页 A4 的合成 PDF，以 150 DPI 转为
  PNG。收到首个输出文件后中断客户端；实际转换仍完成 12 页，应用的输入副本已删，WebFlux 磁盘 Part 在观察 15 秒后仍保留
  799,597 字节。Spring 7.0.10 的 HTTP 适配器在处理链完成后调用 `cleanupMultipart()`，连接取消不会到达这一段。应用在
  multipart 处理链的取消路径复用 `ServerWebExchange.cleanupMultipart()`，保留 Spring 的正常清理流程和已有 PDF 计算隔离资源。
- 修复后用同一隔离 MySQL、Redis、Nginx 和 608 MiB 后端复跑两轮，单独停用 ES 检索与模型
  Worker。每轮分别验证一次单任务、两任务并发和一次转换中断。正常两轮各产生 12、24 页输出，双任务临时输入峰值均为 3,198,388
  字节；客户端中断后实际转换均仍完成 12 页，输入残留在 366 和 516 ms 内归零，随后的 PDF 元数据请求为 49 和 77
  ms。两轮末尾临时目录无文件。冻结同一文件、配置、并发和 50 ms 采样口径的本地判据为输入临时文件峰值不超 4 MiB、断开后 1
  秒内归零、后续元数据请求成功。20 项定向回归通过，其中新增验证使用真实 WebFlux 磁盘 multipart
  解码，取消后检查临时文件已删除。混合负载下的文件与调度队列预算以及真实对象存储仍按各自前置条件待测。
- 延续停用 ES 和 Worker 的配置，用 8 请求/秒持续 75 秒复验 MySQL 停启。流量为在线信息及文章读取各 30%，工作区读取及固定 SQL
  检索各 20%。第 25 秒发停库信号，容器停机确认后等待约 5 秒再启动。计划、实发均为 600，509 成功，89 条认证 503、2 条文章
  `AUTHORITY_UNAVAILABLE` 503，零排程丢弃和客户端超时。两条文章 503 均由停库切换时已在途请求的连接断开引起，跟踪结果为
  `DataAccessResourceFailureException`。有效检索无 400、500 或 200 通用错误信封，非法查询对照仍为 400。Docker 确认启动后约
  1.367 秒首个受保护请求成功、3.418 秒首个原 SQL 检索成功，最后连续 308 个请求成功。每秒采样见池借出峰值 4、等待峰值
  17、Netty 分配器直接内存峰值 2,834,432 字节，后端 cgroup 峰值 499,179,520 字节。这组为停用 ES 后的单次定向复验，目标部署的全栈吞吐、停库瞬间
  400 的根因及未冻结的边界仍待复测。

**2026-11-24 文章 ES 整容器停机复验**

- 上轮请求等待 ES 客户端主动报错，客户端配置的连接和读取期限分别为 10 秒、60 秒。文章词法候选查询现在从订阅起最多等待 2
  秒，超时取消当前 ES 请求并返回 `INDEX_NOT_READY`。私有检索沿用原基于 R2DBC 的 SQL 查询、可见性与修订复核。2 秒约束只覆盖一次
  ES 候选查询，索引投影和评分游标检索保持各自契约。
- 用应用相同的异步客户端连接接受 TCP 后不返回 HTTP 的环回端点，连续三次在 2,238、2,008、2,004 ms 内返回 `INDEX_NOT_READY`
  ，服务端同时看到三次 TCP 连接关闭。首次计入客户端冷启动。13 项定向测试通过，3 项需独立 ES 地址的既有用例未启用。验收使用打包应用。
- 在原 R6 隔离 Compose 上，经 Nginx 确认固定查询能按 `INDEXED` 命中当轮写入的文章，再停掉整个 ES 9.4.9＋IK 容器。保留 MySQL
  和 Redis，暂关 AI 会话投影的初始化与扫描及模型 Worker，隔离文章故障。停机确认后按 2 次/秒发出 10 次同一检索，均在
  1.320–3.414 秒内返回 HTTP 200 和 `SQL`，均命中原文章，同时一条直接 SQL 查询和一笔新文章写入成功。与上轮 10 次触及 8
  秒客户端期限分别记账。
- 从 Docker 确认 ES 启动起，46.192 秒重新以 `INDEXED` 查到原文章，49.189 秒同时查到停机期间写入的文章，无需手工补投影。停机至追平窗口每秒采样的池借出峰值为
  4、等待峰值为 2，Netty 分配器直接内存峰值为 2,834,432 字节。保留 8 秒端到端故障探针判据，代码中冻结单次 ES 候选查询的 2
  秒期限。随后两次复跑分别在创建种子文章和登录时触及 8 秒客户端期限，均未再次停 ES。46.192 秒和 49.189
  秒保留为单轮观测，恢复与追平上限待在相同负载下取得重复样本后冻结。

**2026-11-24 自有 ES 全栈混合预检**

- 继续使用独立 `arte_verify`、Redis 7.4、ES 9.4.9＋IK、Netty 和 Nginx。后端、MySQL、ES 容器上限为 608、320、640 MiB，R2DBC 最多 4
  个连接，获取期限 3 秒。原会话代次在数据库有注册记录，当前 ES 缺少其物理索引。隔离配置指定新代次 `g02`
  ，由应用初始化索引、绑定别名并启动会话投影。启用生成 Worker，模型传输使用只匹配合成请求的受控流。公网模型、语义嵌入和对象存储按各自的验收记录。
- 经 Nginx 完成登录、Redis 在线信息、工作区读取、文章写入与索引检索、历史 AI 调用状态、会话 PIT
  打开和关闭及已发布模型的预算准备烟测。混合发压为开放式定速，按在线信息 20%、工作区读取 10%、文章读 20%、文章写 10%、文章检索
  20%、AI 状态读取 20% 排程。每个请求设 8 秒客户端期限、普通请求在途上限 64。两次受控模型按单轮第 10 秒、60
  秒安排。记录每个请求的计划、发出、完成、HTTP 和业务码，配合每秒 R2DBC 池、Netty 分配器和后端 cgroup 采样。
- 16 请求/秒持续 120 秒，文章检索为稀疏固定词、每页上限 10。计划 1,920，发出 1,657，成功 288，客户端丢弃 263。收到 1,261 个
  503、1 个 500、1 个 HTTP 200／系统错误码 `301001`，另有 106 个客户端超时。检索 p50 为 4.208 秒、p95 为 8.001
  秒，计入触及客户端期限的样本。R2DBC 借出峰值 4、等待峰值 68，Netty 分配器直接内存峰值 2,867,200 字节，后端 cgroup 峰值
  519,884,800 字节。两次受控模型分别在创建会话时返回认证 503、在观看流中返回 SSE 错误。该请求构成下的吞吐和各路由时延均未通过，原复用
  R5 ES 的 16 请求/秒长测按原拓扑保留。
- 原池配置下，后续对照调整为 8 请求/秒，文章以本轮写入的共有词取单条命中。预热期间种子文章写入成功，检索等待命中至 60 秒仍遇认证
  503，故未发压。以上混合请求和 ES 单故障场景的合法查询均无 400，非法查询对照为 400。上轮 MySQL 停机切换的偶发 400
  仍待验收。复现时固定请求，记录停机信号及连接关闭时刻、HTTP 跟踪标识和脱敏异常类型，并按故障发生前后的时间窗对照。
- 另一次重启复验因隔离环境文件已有池配置仍使用 4 个连接，登录触及 8 秒客户端期限。更正隔离覆写后，在容器内确认上限为 6
  且实际分配到 6 个连接。代理启动公钥烟测成功，随后发压脚本首次公钥请求仍触及 8 秒期限，第二组 8
  请求/秒对照也未进入发压。混合预检和排空期间，Docker 虚拟机采到最低可用内存 212,900 KiB。一次事后 MySQL
  抽样未见当前行锁等待，尚未取得能解释池等待与匿名超时的同窗证据。
-
当前隔离拓扑的全栈容量、错误率、逐路由时延和资源回落保持未冻结。先在稳定资源窗口记录正常烟测、队列和连接观测，再重复相同请求比例、检索深度和模型时点的定速预检。只有计划流量在窗口内全部成功、两次模型均完成终态和耐久校验、资源指标具备可重复的峰值和回落窗口，才据此冻结相应工作点。复测须单独关联一条
500、系统错误信封和 SSE 错误的跟踪标识。整容器停机与追平采用固定时点的独立采样。七牛私有 Bucket 保持待验收。

**2026-11-24 认证入口与池饱和复验**

- 在同一隔离 Compose、4 连接池和全栈开关下，分别从容器内、宿主机直连 Netty、宿主机经 Nginx 各测 20 次匿名公钥，均返回
  200，最长分别为 0.995、0.478、0.545 秒。随后的正常凭据对照中，公钥仍可读，6 次登录的前 5 次触及 8 秒客户端期限，最后一次在
  210 ms 成功，在线信息和工作区读取同时恢复。探针准备阶段出现的凭据拒绝来自夹具散列输入多出的换行，修正后才执行上述对照。
- 登录异常窗口池的 4 个连接均借出，常见 3–5 个等待。同一轮 Docker VM 抽样见 CPU、内存、I/O 的 PSI `some avg10` 分别为
  87.17%、87.74%、38.66%。MySQL 一次抽样见 4 个应用会话为 `Sleep`，当前行锁等待为 0。派发领取、耐久事件发布和公共 Outbox
  的日志同窗出现无法开启事务或获取连接超时。JVM 快照中 HTTP 和数据库事件循环均在轮询 I/O，未取得单次慢 SQL
  或事务持有者的归因。压力回落后，池样本回到零等待。正常登录上游慢请求和上轮匿名公钥超时继续按各自观测记账。
- 前端会给公钥和凭据登录请求附带当前存储的 Bearer。WebFlux 认证过滤器现在对这两个 POST
  入口直接交给控制器，避免旧会话读取占用池或阻断重新登录。在线信息复用过滤器已验证的主体，保留无身份时的业务失败和返回体的密码清空；不再二次获取
  Redis 会话、读取 R2DBC 权限。12 项认证、身份和包边界测试通过，打包通过。额外执行的 `WebAspectTest` 有 1 项旧 Servlet
  multipart 日志摘要断言失败。
- 旧包在暂停隔离 MySQL 的对照中，匿名公钥 472 ms 返回 200。附 Bearer 的公钥、登录和受保护的工作区在 4.410–4.412 秒返回
  `PLATFORM_AUTHORITY_UNAVAILABLE`，解除暂停后首次附 Bearer 登录也返回同一 503。
- 修复包首次因 `DatabaseAiControlStartupSafety` 的 30 秒数据库核验超时而未就绪。隔离日志路径指向容器卷后重试，保留全部启动检查和
  4 连接池。随后连续 6 轮公钥、登录、在线信息、工作区和注销全部成功，公钥 12–50 ms、登录 72–456 ms。烟测窗口 12 个池样本的借出峰值为
  3，等待均为 0。
- 修复包复验 MySQL 暂停。匿名、附 Bearer 的公钥分别在 19、17 ms 返回 200，受保护的工作区在 4.061 秒维持认证 503。附 Bearer
  的无效密文走凭据入口，在 35 ms 返回现有登录失败码 `200001`。解除暂停后附 Bearer 的有效登录在 2.331 秒成功，随后在线信息可读。无
  Bearer 公钥的历史超时本轮未复现，Docker VM 压力下的容量按混合负载结果单独判断。
- 恢复后在同一打包后端连续三轮经过 Nginx 通过全栈烟测，包括登录与在线状态、工作区、文章写读与 ES 实际命中、AI 历史状态读取、会话
  PIT 查询与关闭、已发布模型预算准备。三次非法文章查询对照均为 400。此项作为 8 请求/秒预检的入场记录。

**2026-11-24 认证修复后的 8 请求/秒复验**

- 使用同一隔离 `arte_verify`、Redis、ES 9.4.9＋IK 和 Nginx。后端 608 MiB、MySQL 320 MiB、ES 640 MiB、R2DBC 4 个连接和 3
  秒获取期限。按上轮六路比例、单结果索引查询、8 秒客户端期限及 64 个普通在途请求执行。计划窗口 120 秒。首次在历史 AI 状态预热遇到
  1 个客户端超时及 4 个认证 503，未进入发压。
- 池采样连续四次零等待且有空闲连接后重试，文章真实索引检索、AI 历史状态和非法查询 400 对照通过。PIT
  关闭触及客户端期限，两个模型版本查询均在认证阶段返回 503。脚本随后仍执行六路普通流量，受控模型运行条件未满足。本轮按高压诊断样本记录。
- 普通请求计划 960，实发 958，窗口内成功 148，排程丢弃 2。其余为 612 个认证 503、2 个无 JSON 业务码的 503、196 个客户端超时。检索取到
  27 个实际 `INDEXED` 命中，p50 为 4.885 秒，p95 为 8.001 秒，计入客户端超时。合法检索无 400，历史 MySQL 停机边界的偶发 400
  仍待带追踪标识复现。
- 120 个应用样本的池借出峰值为 4、等待峰值为 58，Netty 分配器直接内存峰值为 2,768,896 字节，后端 cgroup 峰值为 486,862,848
  字节。15 个对齐窗口的 Docker VM 样本中，可用内存最低 224,620 KiB，CPU、内存、I/O 的 PSI `some avg10` 最高分别为
  94.20%、93.80%、44.86%。8 请求/秒工作点未通过。先取得可持续的全栈烟测窗口，再按同请求与模型构成复跑，工作点、各路由时延及池资源阈值保持待测。

**2026-11-24 认证修复后的 ES 整停复验入场**

- 在保持 AI 会话投影和生成 Worker 启用的全栈配置中，复用固定文章检索、直接 SQL 对照和停机期间写入的脚本。只有当正常索引命中当轮种子文章才停止隔离
  ES。前两次池等待未持续回零，随后登录都触及 8 秒客户端期限。第三次观察到池回落后登录成功，创建种子文章收到认证
  503。三次均未进入故障注入，未取得新的 SQL 降级与恢复时延。
- 单次 ES 候选的 2 秒约束、上轮 10 次成功 SQL 降级和一次重启追平证据继续有效。整停恢复上限待在同一健康拓扑重复测量，分别计时启动确认后的原文章恢复、停机写入的投影追平及前台错误。历史检索
  400 与七牛私有 Bucket 保持待验收。

**2026-11-24 隔离 Compose 资源等待分段复验**

- Docker VM 为 8 vCPU、7.748 GiB。只启动隔离 MySQL 时，三次内存 PSI `some avg10` 为 0.00%、0.18%、0.14%，可用内存约 973–1,106
  MiB。加入原 192 MiB 堆的 ES 后，后端启动前可用内存降到 446,872 KiB。后端启动阶段同时采集 VM 及隔离后端、MySQL、ES 的
  cgroup，约 167 秒内 VM 的 CPU、内存、I/O PSI 峰值分别为 88.33%、89.82%、43.66%。三个隔离 cgroup 的内存 PSI 峰值分别为
  11.24%、1.56%、2.95%，OOM kill 和 CPU 配额节流计数均未增加。近似对齐窗口内，VM `pgscan_direct` 增加约 2.11 亿页次，三个隔离
  cgroup 合计增加约 639 万页次。页次是扫描次数，同一页可以重复计数。
- 在切换隔离后端和 ES 的空档，通过无网络诊断容器读取 VM 内 cgroup 资源计数。共同采到的 27 个其他容器合计约 6.30 GiB cgroup
  占用，8 秒窗口累计使用约 44.26 CPU 秒。记录支持共享 VM 直接回收和 CPU 等待的定位。全栈加入后扩大了内存压力，同窗的大部分直接回收发生在三个受测
  cgroup 之外。资源计数无法定位单条业务 SQL。
- 将同一打包后端放入隔离容器本地层，启动探针直连回环端口，诊断日志输出到 Docker 本地轮转日志。原 ES 配置下，后端未在启动观察窗口内达到
  HTTP 就绪。随后用同一隔离数据卷启动 ES 9.4.9＋IK，JVM 堆降至 128 MiB，代码缓存上限 48 MiB，编译止于 Tier 1。原 ES
  容器保留用于复核，同一数据卷单节点挂载。轻量 ES 的匿名内存抽样为 405,577,728 字节，原 ES 同期启动采样约 5.20 亿字节。后端启动到
  Nginx 就绪用 14 秒，同次启动前 VM 可用内存为 731,776 KiB。
- 该轮首次全栈烟测仍在登录触及 8 秒期限。窗口内 VM 内存 PSI 再升至约 79%，R2DBC 4 个连接全借出且出现等待。继续只调整诊断后端的
  JVM 工作集，使后续数据按相同功能和独立资源配置记录。
- 在隔离 MySQL 容器内，以应用账号经项目内网 TLS 单独建连和执行只读查询。12 次中 2 次触及 7 秒终止期限，5 次成功样本为
  2.133–6.525 秒，末 5 次成功样本为 25–96 ms。这个探针独立于应用 R2DBC 池。它和池计数共同显示，慢请求同时出现在应用借用连接和底层数据库请求两侧。
- 再将诊断后端 JVM 调为 64–160 MiB 堆、48 MiB 代码缓存、Tier 1 编译，保留相同打包应用、功能开关与 4 连接池。启动到 Nginx 就绪用
  20 秒。首轮全栈烟测在两次 AI 历史读取和种子文章创建触及 8 秒期限。51 个应用样本中，池借出峰值为 4、等待峰值为 3，后端
  cgroup 峰值为 394,551,296 字节。同窗 7 个 VM 样本的 CPU、内存、I/O PSI 峰值分别为 77.41%、70.19%、32.14%。两轮 JVM
  资源调整降低了所测占用，完整烟测仍未达到连续稳定。
- 混合脚本在历史状态、PIT 或模型预热失败时于发压前终止。本轮三种配置均未达到连续全栈烟测条件，8 请求/秒与 ES 整停未启动。保留原实测的
  2 秒 ES 候选期限和既有恢复证据，容量和恢复阈值继续待冻结。复验时在相同功能配置下，同时记录 VM 压力、内网 TLS 及 R2DBC
  借出和等待，完整烟测稳定后复跑 8 请求/秒，再记录两轮 ES 整停降级与追平。历史 MySQL 停启边界的偶发 400 本轮未加注入，七牛私有
  Bucket 继续待验收。

**2026-11-24 低空闲连接与后台轮询对照**

- 启动前共享 VM 可用内存为 1,244,876 KiB，内存与 I/O PSI `some avg10` 均为 0。复用上轮隔离 JVM
  配置和验收数据，后端达到代理就绪。首轮全栈烟测仍发生两次历史 AI 状态超时，种子文章的实际 `INDEXED` 命中也未在探针期限内完成。123
  个应用样本的池借出峰值为 4、等待峰值为 5。同窗 19 个 VM 样本的可用内存最低为 292,268 KiB，CPU、内存、I/O PSI 峰值分别为
  80.73%、75.17%、34.34%。
- 新对照只修改隔离后端配置。Redisson 4.8.0 的工作与 Netty 线程数各设为 4，普通连接池空闲下限／上限为 4／16，订阅连接池为
  1／8。公共 Outbox、AI 派发恢复轮询和 AI 会话索引扫描的间隔设为 3 秒，R2DBC 保持 4 个连接。两类配置一起对照，结论限于组合配置。烟测计入重试前的
  503 与超时，只有连续三轮无此类错误，才在该组提交后发出混合负载。
- 启动日志确认 Redisson 实际初始化 4 个普通连接与 1 个订阅连接。第一轮最终完成文章索引、AI 历史读取、PIT
  关闭和预算准备，但此前有三次登录超时、三次历史状态读取超时和一次历史状态认证 503。72 个应用样本的池借出峰值为 4、等待峰值为
  5，后端 cgroup 峰值为 420,171,776 字节。同期 VM 最低可用内存 283,300 KiB，CPU、内存、I/O PSI 峰值分别为
  81.53%、77.35%、35.50%。该轮判定未通过。
- VM 压力回落后再试，种子文章已写入，检索返回 HTTP 200 和 `SQL` 模式。隔离 ES 在 128 MiB 堆下连续出现高比例 GC，退出前有多个约
  1 秒的窗口几乎全部用于回收，最终日志为 `java.lang.OutOfMemoryError: Java heap space`。Docker 退出码为 3、
  `OOMKilled=false`。这是 JVM 堆耗尽，128 MiB 配置只保留为失败样本。堆转储位于临时容器层并随容器清理。用原隔离数据卷复起 192
  MiB 堆，容器上限维持 640 MiB。
- 192 MiB 堆恢复后，ES 9.4.9 与 IK 健康检查通过，节点抽样已用堆为 161,175,656 字节。先前写入的种子文章在恢复检查的第一次检索中以
  `INDEXED` 命中，该请求耗时约 643 ms。该值是一次查询用时。整容器恢复上限继续按两轮计划故障采样。
- 恢复后前两轮全栈烟测的请求无超时与 503，池等待采样均为 0。第三轮 AI 历史状态读取有四次认证 503、一次客户端超时，连接池借出峰值为
  4、等待峰值为 6。第三轮同窗 VM 的 CPU、内存、I/O PSI 峰值为 83.95%、81.83%、37.48%，可用内存最低为 259,936 KiB。未达到连续三轮条件，8
  请求/秒混合负载与计划 ES 整停均未启动，容量与整停恢复上限继续待测。历史偶发 400 和七牛私有 Bucket 保持待验收。

**2026-11-24 持续稳定窗口复验**

- 复用 192 MiB 堆的隔离 ES、同一数据卷、低空闲连接与 3 秒轮询配置。仅启动依赖时，后端启动前 VM 可用内存为 577,624 KiB，内存
  PSI `some avg10` 为 0。全栈启动后该指标再次升至约 86%。在代理进入就绪前，三次宿主机直连 Netty 的匿名公钥均为 200，耗时为
  1.192、0.348、0.428 秒。
- 连续烟测继续以公钥和登录、Redis 在线状态、工作区、文章读写与真实 `INDEXED` 命中、AI 历史状态、会话 PIT 与模型预算准备为判据。先从池无等待及
  VM 压力回落的观测窗口开始，遇到任何 503 或客户端超时即停止当轮。窗口选择只用于安排探针时机。
- 从后端启动到代理就绪用 204 秒。就绪后观测 110 秒，未遇到同时满足池无等待与 VM 压力回落的连续样本。随后仍经 Nginx
  发起实际烟测，首轮登录触及 8.003 秒客户端期限，当轮结束。代理就绪至尝试前的 139 个应用样本中，池借出峰值为 4、等待峰值为
  4。同期 28 个 VM 样本的最低可用内存为 239,520 KiB，CPU、内存、I/O PSI 峰值为 88.79%、88.43%、38.40%。登录窗口池等待峰值仅
  1，采样同时见 VM 内存 PSI 72.85%。
- 共享 VM 尚未形成连续可验收窗口，8 请求/秒混合负载和计划 ES 整停继续待测。历史偶发 400 与七牛私有 Bucket 继续待验收。

**2026-11-24 同机资源释放后的全栈烟测**

- 用户停止一项同机 Docker 服务后，隔离栈启动前 VM 可用内存为 2,556,132 KiB，内存 PSI `some avg10` 为 0。复用上一轮的 192
  MiB ES 堆、原数据卷、后端配置和四连接池，后端启动到 Nginx 就绪用 9 秒。
- 经 Nginx 连续三轮通过全栈烟测，覆盖登录与注销、Redis 在线状态、工作区、文章写读及真实 `INDEXED` 命中、AI 历史状态、PIT
  关闭和模型预算准备。三轮无客户端超时或 503，非法文章检索对照均为 400。从代理就绪至末轮结束的 40 秒内，14 个 VM 样本的可用内存最低为
  1,586,872 KiB，CPU、内存、I/O PSI 峰值分别为 0.62%、0.00%、1.71%。40 个应用样本的 R2DBC 借出峰值为 1、等待峰值为 0。
- 该资源窗口通过本机隔离项目的全栈烟测入场检查。8 请求/秒的容量样本与计划 ES 整停恢复继续按各自场景实测。

**2026-11-24 资源释放后的 8 请求/秒混合复验**

- 在同一隔离配置及六路流量比例下执行两轮，每轮 120 秒，单结果文章索引检索，8 秒客户端期限，64 个普通在途上限。两轮各计划、发出并在窗口内成功完成
  960 个普通请求，零排程丢弃、零超时和业务错误，客户端峰值在途均为 2。每轮 192 次文章检索均以 `INDEXED` 命中当轮关键字。合法检索未见
  400，两轮预热里的非法查询对照均为 400，先前 MySQL 停启边界的偶发 400 仍待复现。
- 四次受控生成分别在每轮第 10 秒和 60 秒受理。均为 `SUCCEEDED/SETTLED`，各读到 48 个预览帧和 18 个连续耐久事件，SSE 耐久序号与
  HTTP 重放逐条一致。客户端建连 12–22 ms，首预览 558–600 ms，首耐久文本 579–627 ms。

| 普通请求     | 每轮样本数 | 第一轮 p50／p95／p99（ms） | 第二轮 p50／p95／p99（ms） |
|--------------|-----------:|---------------------------:|---------------------------:|
| 在线状态     |        192 |                  8／14／32 |                  8／10／13 |
| 工作区       |         96 |                 10／14／32 |                  9／13／31 |
| 文章读       |        192 |                 15／23／28 |                 14／19／26 |
| 文章写       |         96 |                 37／46／57 |                 36／47／60 |
| 文章索引检索 |        192 |              139／176／244 |              136／173／200 |
| AI 历史状态  |        192 |                 18／22／53 |                 17／21／57 |

- 两轮每秒各采 120 个应用样本。池分配峰值 4、借出峰值 2、等待峰值 0。后端 cgroup 峰值分别为 417,550,336、406,532,096 字节，Netty
  分配器直接内存峰值均为 2,940,928 字节。VM 每 3 秒采样，各轮最低可用内存分别为 1,565,772、1,588,948 KiB，两轮内存 PSI 峰值均为
  0。隔离五个容器的 cgroup OOM kill 计数均为 0。
- 冻结当前本机隔离配置下的普通流量和受控生成复验工作点。保持六路比例、8 请求/秒、120 秒，960 个请求须全部在窗口内成功，每轮两次受控生成须结算，且
  SSE 耐久事件与重放一致。
- 新会话搜索可见性单独判定未通过。四次生成的 45 秒 PIT 轮询均返回 HTTP 200，未命中目标，导致混合脚本两轮均退出 7。首轮约 2
  分钟处复查，两条会话尚无该代次的扫描任务，物理 ES 文档均为 0。结束后对四条会话再做实际 PIT 检索，距创建约 80–277
  秒，全部仍未命中并成功关闭 PIT。同窗账本有 4 条有效会话、2 条扫描任务及 2 条索引账本记录，未见扫描失败，ES 搜索上下文为
  0。保持原请求与数据规模复测，分别记录会话创建至扫描入队、投影确认、ES 可见、PIT 首次命中的耗时，再冻结新会话可见性。该项与正式长时容量继续待验收。

**2026-11-24 资源释放后的两轮 ES 整停复验**

- 在同一隔离栈、生成 Worker 和会话扫描开启的配置下，先用每轮独立的种子文章验证 `INDEXED` 和直接 SQL。确认隔离 ES 整容器停止后，以
  2 次/秒提交 10 次原 `INDEXED` 检索，同窗执行一条直接 SQL 对照和一笔带单独幂等键的文章写入。保持 8 秒客户端期限。两轮共 20
  次检索全部返回 HTTP 200、`SQL` 模式并命中原文章，直接 SQL 和停机写入均成功。

| 观测点                                      |         第一轮 |         第二轮 |
|---------------------------------------------|---------------:|---------------:|
| Docker 停止命令至确认停止                   |       3.249 秒 |       2.895 秒 |
| 停止确认至启动确认                          |       8.291 秒 |       8.310 秒 |
| SQL 降级端到端耗时                          | 2.790–2.852 秒 | 2.802–2.831 秒 |
| 启动确认至原文章首次 `INDEXED` 命中         |      17.613 秒 |      17.280 秒 |
| 启动确认至停机写入与原文章均 `INDEXED` 命中 |      52.227 秒 |      52.126 秒 |
| R2DBC 投影 `DONE` 且版本一致                |           2／2 |           2／2 |

- 两轮从发出停止命令至索引追平各采 63 个应用样本，池借出峰值均为 3、等待峰值均为 0，Netty 分配器直接内存峰值分别为
  3,039,232、2,973,696 字节。VM 每轮 21 个样本，最低可用内存为 1,600,992、1,591,348 KiB，内存 PSI 均为 0。末轮隔离 ES 为
  Docker 健康状态，单节点 7 个主分片活跃。
- 按两轮实测向上留量，冻结相同拓扑、资源配置和请求形状的本机定向复验界值。每轮 10 次原检索须在 4 秒内正确走 SQL，直接 SQL
  与停机写入须成功。从 Docker 启动确认起，20 秒内以 `INDEXED` 查到原文章，60 秒内查到停机写入，两条投影均须为当前版本 `DONE`
  。恢复以约 800 ms 轮询间隔加每次请求耗时观测。单次 ES 候选查询的 2 秒期限见前文。更大积压、混合故障及正式长时容量仍按各自条件复测。

**2026-11-24 AI 会话 PIT 未命中定位与定向复验**

- 隔离库复查时有 541 条会话、538 条轮次、543 条调用。读、写别名指向后台写入的同一个 g02
  物理代次。后端按来源哈希键循环扫描会话、轮次、调用，先处理到期工作，再继续扫描；新来源的排序位置若已经过游标，须等待下一次扫描抵达。此前隔离项目因共享
  VM 资源压力，将会话扫描间隔由默认 250 ms 覆写为 3 秒，每轮仍处理最多 10 项。按本轮数据量，仅一次走完三类来源的轮间等待就约需
  8 分钟，另有 SQL、校准和写索引时间。这解释了 45 秒 PIT 轮询期间没有相应任务、物理索引也没有文档的样本。
- 复用原库、g02 及同一打包后端，将该进程的 `arte.ai-search.sync.tick` 恢复为 250 ms。上轮四条未命中的会话重新打开 PIT
  均命中并关闭。一个新会话从创建成功响应到首次命中并关闭用 42.238 秒。扫描周期日志一段约 60 秒内处理 1,600 项，轮内耗时合计
  19.390 秒，当时无失败。按观测到的轮间等待和轮内耗时，继续只调整隔离容器启动参数，设 `arte.ai-search.sync.tick=100ms`、
  `arte.ai-search.sync.work-per-tick=20`，发现批次维持 20，单轮预算维持 2 秒。
- 调整后顺序复验两条新会话，创建成功响应至新 PIT 首次命中并关闭分别为 5.858 和 7.697 秒。轮次任务入队和当前投影版本确认分别在创建后第
  5.361 和 6.955 秒的 SQL 样点已观测到。两次受控调用均为 `SUCCEEDED/SETTLED`，各有 18 条连续耐久事件且与 HTTP 重放一致。

**2026-11-24 会话索引配置调整后的 8 请求/秒混合复验**

- 沿用上节隔离启动参数及已预热的 g02，使用同一打包后端、`arte_verify`、隔离 Redis 与 ES 9.4.9＋IK，来源记录总量约 1,600 条。每轮经
  Nginx 通过烟测后执行 120 秒混合流量，保持六路比例、8 秒普通请求期限、64 个普通在途上限和单结果文章检索。每轮在第 10、60
  秒各创建一条会话并提交受控生成。
- 两轮各计划、发出并在窗口内成功完成 960 个普通请求，客户端峰值在途均为 2。384 次文章检索均以 `INDEXED` 命中，文章检索 p99
  分别为 253 和 189 ms，其余路由 p99 均不超过 55 ms。四次生成全部 `SUCCEEDED/SETTLED`，每次 48 个预览帧及 18 个连续耐久事件，SSE
  事件序号与 HTTP 重放一致。
- 从创建成功响应起，使用第一条用户消息的唯一关键字查询新 PIT，每次关闭后等待约 900 ms 再查。按相同会话 ID 和 `MESSAGE`
  命中计时，另以约 1 秒间隔用 SQL 按轮次键读任务及确认账本、对 ES 物理代次按会话 ID
  查首个可见文档。表中各列均以创建成功响应为起点，独立采样会有先后误差，物理可见文档也可能是标题。

| 轮次／样本       | 观测到轮次入队及当前版本确认（秒） | 首次观测到物理 ES 有该会话文档（秒） | 新 PIT 首次命中用户消息（秒） |
|------------------|-----------------------------------:|-------------------------------------:|------------------------------:|
| 第一轮／第 10 秒 |                             22.320 |                               20.849 |                        23.020 |
| 第一轮／第 60 秒 |                              6.897 |                                8.551 |                         7.635 |
| 第二轮／第 10 秒 |                             21.191 |                               17.618 |                        21.829 |
| 第二轮／第 60 秒 |                              5.910 |                                6.091 |                         5.726 |

- 从创建响应起计时的四组轮询共打开 65 个 PIT，全部关闭，两轮结束时 ES 打开的搜索上下文均为 0。每轮 120 个应用样本，四连接池借出峰值均为
  3、等待峰值均为 0，Netty 分配器直接内存峰值均为 2,973,696 字节。608 MiB 后端容器的 cgroup 内存峰值分别为 558,628,864 和
  513,462,272 字节，高于调整前两轮短窗。VM 最低可用内存分别为 1,527,768 和 1,552,244 KiB，内存 PSI 为 0，五个隔离容器的 OOM
  kill 计数均为 0。持续负载的资源上限仍待测。
- 冻结同一隔离拓扑、资源、扫描参数和数据规模下的新会话本地复验阈值。两轮各以 8 请求/秒跑 120 秒，每轮两次新会话的首条用户消息均须在创建成功响应后
  **30 秒内**由新 PIT 命中，关闭所有 PIT，保持普通请求零丢弃和受控生成结算、耐久重放完整。四个样本实测 5.726–23.020
  秒，最慢样本距阈值 6.980 秒。正式部署的 P95、标题改名、助手回答和更大数据量单独实测。
- 本次合法检索未见 400，两轮预热的非法检索对照均返回 400。MySQL 停启边界曾出现的合法文章检索 400 仍待复现。七牛私有 Bucket
  继续待验收。

**2026-11-24 MySQL 停启边界的文章检索复验**

- 在会话索引调整后的同一隔离环境保持 ES、Redis、AI Worker 和 Nginx 开启。每轮以 8 请求/秒发压 48 秒。固定请求各占 25% 的
  SQL、INDEXED 检索，同一关键字、空间与单条命中；其余四路分别读取在线状态、文章、工作区和 AI 调用状态。客户端期限 8 秒，前 64
  个请求全部成功才注入故障。第 15 秒停止隔离 MySQL，停止确认后等 5 秒启动。用同一个 Bearer
  复验原查询。每次检索均带独立追踪标识，隔离诊断包按标识记录应用处理到的异常类及首个相关栈点，不记录正文、SQL 参数或凭据。

| 结果                                       |          第一轮 |          第二轮 |
|--------------------------------------------|----------------:|----------------:|
| 计划／实发／业务成功                       |   384／384／342 |   384／384／314 |
| HTTP 503／`PLATFORM_AUTHORITY_UNAVAILABLE` |              42 |              70 |
| SQL／INDEXED 检索中的上述 503              |          11／10 |          18／17 |
| 检索 503 最大耗时                          |        4.014 秒 |        4.017 秒 |
| 容器启动确认至 SQL／INDEXED 首次命中       | 1.009／1.241 秒 | 0.865／0.819 秒 |

- 两轮合计 384 个合法检索，零 400、500、超时、排程丢弃和 HTTP 200 错误信封。每轮最后 64 个请求全部成功。两次非法查询对照均返回
  400，追踪均为 `ServerWebInputException` 经 JSON 解码传出的参数校验错误。沿用 4.5 秒明确拒绝和 1.5
  秒恢复的本机时间界值，复验范围补充相同隔离拓扑与负载下的两种文章检索模式。
- 再做一次停库前已进入业务查询的定向验证。仅在隔离库短时持有文章文档表写锁，确认两条已通过认证、分别走 SQL 与 INDEXED
  的查询在等待文档表锁后停库。两条请求均在约 70 ms 返回 HTTP 503／`AUTHORITY_UNAVAILABLE`，追踪对应
  `DataAccessResourceFailureException`，下层为 MySQL 连接关闭。重启后沿用原 Bearer 与请求均恢复命中。本轮验证认证阶段及已进入检索阶段的现有故障响应。历史单次
  400 缺少可关联的异常记录，根因仍未证实。

**2026-11-24 会话索引调整后 16 请求/秒的混合边界预检**

- 使用当前本机隔离 Compose、`arte_verify`、Redis 7.4、ES 9.4.9＋IK 和预热后的 g02 会话索引。应用以 `71c55f6d4`
  后端构建为基础，隔离启动器采样实际 Netty HTTP 事件循环，并为验收调用产生受控模型输出。R2DBC 池上限 4，获取期限 3
  秒，后端容器内存上限 608 MiB，会话扫描间隔 100 ms、每轮最多处理 20 项。会话、轮次与调用来源总量仍约 1,600 条。
- 每轮全栈烟测通过后，以 16 请求/秒运行 300 秒。沿用六路比例、8 秒客户端期限、64 个普通在途上限和单结果文章检索。每轮第
  10、60、120、180、240 秒各受理一次生成，受控输出均为 48 个增量，其中第 120 秒的样本延长流式输出至约 31 秒以观测心跳。两轮各
  4,800 个普通请求全部在窗口内成功，零排程丢弃、零拒绝与超时。普通请求峰值在途分别为 4 和 6，1,920 次文章检索均返回
  `INDEXED` 且命中。

| 路由            | 第一轮 p50／p95／p99（ms） | 第二轮 p50／p95／p99（ms） | 两轮 60 秒子窗口最大 p99（ms） | 同配置复验 p99 上限（ms） |
|-----------------|---------------------------:|---------------------------:|-------------------------------:|--------------------------:|
| 在线状态        |                   5／8／11 |                   5／9／16 |                             50 |                        75 |
| 工作区          |                 10／18／31 |                 10／17／34 |                             76 |                       100 |
| 文章读          |                 13／22／35 |                 13／21／32 |                             54 |                        75 |
| 文章写          |                 29／57／83 |                 26／52／64 |                            192 |                       225 |
| 文章检索        |              137／189／229 |              137／182／213 |                            308 |                       350 |
| AI 历史调用状态 |                 14／23／32 |                 14／22／37 |                             47 |                        75 |

- 复验 p99 上限将两轮各 5 个子窗口的最大值向上取整并留量。十次生成均为 `SUCCEEDED/SETTLED`，各收到 48 个预览帧。八次常规观看各有
  18 条、两次长观看各有 53 条连续耐久事件，均与 HTTP 重放一致。SSE 建连 13–23 ms、首预览 545–582 ms、首耐久文本 564–608
  ms。两个长观看从客户端发起观看起分别在 15.015／30.015 秒和 15.013／30.013 秒收到了心跳。
- 每条会话分别验证三个搜索目标。用户消息自创建成功响应计时，匹配同一会话的用户消息。助手结果自持久化终态事件时间计时，匹配同一调用的消息。标题自改名成功响应计时，匹配目标会话标题。每次打开新
  PIT，关闭后等约 900 ms 再查。所有样本共打开并关闭 482 个 PIT，两轮结束时 ES 搜索上下文均为 0。

| 新 PIT 首次命中 | 每轮样本数 | 第一轮范围（秒） | 第二轮范围（秒） |
|-----------------|-----------:|-----------------:|-----------------:|
| 新会话用户消息  |          5 |     8.580–25.668 |     1.007–23.747 |
| 助手耐久结果    |          5 |     7.696–19.306 |     9.573–22.071 |
| 改名标题        |          5 |     4.813–22.937 |     3.011–23.688 |

- 两轮各 300 个应用样本。R2DBC 借出峰值均为 4，各有一个等待数为 1 的样本，应用日志无连接获取超时。Netty 直接内存峰值分别为
  2,973,696 和 3,252,224 字节，后端 cgroup 峰值分别为 518,266,880 和 496,214,016 字节。VM 每轮各取 98 个样本，最低可用内存为
  1,443,644 和 1,436,632 KiB，内存 PSI 均为 0，五个容器 OOM kill 计数均为 0。以 50 ms 周期在 4 条实际 HTTP
  事件循环预约轻量任务，每轮每条循环采 6,000 次。两轮各循环排队 p99 分别为 1.818–1.907 ms、1.601–1.858 ms，单次最大 148.499
  ms，峰值关联的路径待进一步定位。末轮注销后按 1 秒抽样，约 61 秒后首次观测到后端监听端口的 TCP ESTABLISHED 连接为 0。
- 冻结相同隔离资源、数据量、模型节奏和负载组合的复验标准。每轮 16 请求/秒、300 秒，4,800 个普通请求均须在窗口内成功，按 60
  秒子窗口执行上表 p99 限值。三类 PIT 查询的每个样本都须在 **30 秒内**命中并关闭 PIT。受控生成建连不超过 100
  ms，首预览和首耐久文本均不超过 750 ms。每次长观看的两次心跳分别落在 15 秒和 30 秒的前后 250 ms 内。每条 HTTP 事件循环排队
  p99 不超过 4 ms，Netty 分配器直接内存不超过 4 MiB，耐久重放与结算完整，无连接获取超时和 OOM kill。
- 上述工作点覆盖当前隔离项目。目标部署的 CPU、内存、数据量和模型节奏变化时，按本节方法重测。正式 HTTP／SSE 并发、缓存全失效、同步
  SDK 与文件混合压力、复合故障持续吞吐，以及七牛私有 Bucket 保持待验收。

**2026-11-24 Redis 与 MySQL 错峰停启及服务地址变更**

- 沿用上一组全栈隔离项目、会话扫描、四连接池和 608 MiB 后端。经 Nginx 以 8 请求/秒运行 100 秒，普通请求沿用六路比例，64
  个在途上限，8 秒客户端期限。前 12 秒完成的请求全部成功才注入故障。第 20 秒发起 Redis 停机，停止确认后再等 3 秒发起 MySQL
  停机。两者停止确认后等待 6 秒启动第一个组件，再等 3 秒启动第二个组件。期间保持普通流量，并独立验证匿名公钥、受保护在线状态和同键文章写入。
- 修复前，800 个普通请求全部发出。停机前后合计 162 个业务成功，638 个为 HTTP 503／`PLATFORM_AUTHORITY_UNAVAILABLE`，拒绝最长
  4.022 秒。两者启动确认后的 512 个普通请求全部仍是 503，原 Bearer 恢复失败。两次启动顺序使 MySQL 和 Redis 交换了地址。容器内系统
  DNS 已解析到 MySQL 新地址，后端日志持续连接旧地址并被拒绝，R2DBC 池未建立新连接。这一轮内存 PSI 为
  0，失败时焦点在新连接的地址解析。[Docker Compose 服务发现说明](https://docs.docker.com/compose/how-tos/networking/)
- 用 Boot 的连接选项定制器为现有 MySQL 驱动指定 Reactor Netty 异步解析器，复用 TCP 事件循环。正向 DNS 缓存至多 1
  秒，负向不缓存，解析器由 Spring 随应用关闭。现有驱动改为编译可见以使用类型化连接选项。只接入 MySQL
  解析器的复跑中，连接日志已尝试新地址，库内重新观测到应用连接。Redis 仍只有探针连接，Redisson 命令超时，两者启动确认后的 513
  个请求仍为认证
  503。[MySQL 驱动 resolver 配置](https://github.com/asyncer-io/r2dbc-mysql/wiki/Configuration-Options#resolver)
- Redisson 4.8.0 的现有客户端也将所用异步解析组的正向缓存限制为 1 秒、负向不缓存，继续使用 Redisson
  的服务地址监测及连接恢复，解析组由客户端持有并关闭。解析组沿用 Redisson 传入的 Netty 通道类型和系统 DNS 服务来源。JDK 21
  打包和 2 项包边界测试通过。[Redisson 地址解析与监测配置](https://redisson.pro/docs/configuration/)
- 以同一修复包各跑一轮 Redis 先恢复、MySQL 先恢复。两轮均核实 Redis 和 MySQL 交换地址、服务名解析为新地址、后端进程未重启。Redisson
  日志确认监测到换址。

| 8 请求/秒、100 秒                      |  Redis 先恢复 |  MySQL 先恢复 |
|----------------------------------------|--------------:|--------------:|
| 计划／发出／窗口内完成                 | 800／800／800 | 800／800／800 |
| 业务成功／明确 503／排程丢弃           |   692／108／0 |   699／101／0 |
| 普通请求 503 最大耗时                  |      4.013 秒 |      4.097 秒 |
| 两者启动确认至五条原 Bearer 读链均恢复 |      2.383 秒 |      0.986 秒 |
| 两者启动确认至原幂等键写入和重放均成功 |      2.430 秒 |      1.039 秒 |

- 两轮分别有 50 个普通请求在两者停止确认到首组件启动确认之间发出，均返回约定的认证 503。匿名公钥均为
  200，停机期间的在线状态和受保护同键写入在 4.005 秒内明确返回 503。原 Bearer 恢复后，工作区、文章读取、`INDEXED` 检索、AI
  历史状态和在线状态均正常，同键重复提交返回同一文章，每轮实库仅新增一条。两轮均无合法请求 400、500 或超时，非法检索对照为
  400。结束时 ES 搜索上下文为 0。
- 两轮客户端在途峰值均为 33，R2DBC 借出峰值为 2／3、采样等待均为 0。Netty 直接内存峰值均为 3,112,960 字节，VM 内存 PSI 为
  0，五个隔离容器的 OOM kill 计数均为 0。冻结这套隔离拓扑、负载和停启时点下 8 请求/秒的复验边界。800
  个普通请求均须发出并在窗口内返回业务成功或约定的依赖拒绝。拒绝不超过 4.5 秒，匿名公钥可用，两者启动确认后 3
  秒内恢复五条原读链并完成同键写入和重放，权威库仅有一条写入。

**2026-11-24 错峰停启故障期间的混合工作点**

- 在换址修复包上保持上一组的故障时序、六路普通请求比例、8 秒客户端期限和 64 个客户端普通在途上限，先复验 16 请求/秒。当前样本
  Redis 先恢复，MySQL 和 Redis 均实际换址，后端进程持续运行。
- 16 请求/秒运行 100 秒，计划 1,600、实际发出并在窗口内完成 1,597 个普通请求，包括 1,331 个业务成功和 266 个规定的认证
  503。最慢拒绝为 4.043 秒，零 400、500 或客户端超时。两者启动确认后五条原读链在 806 ms 内恢复，原幂等键写入和重放在 860 ms
  内通过。三个计划请求在第 24.126、28.186 和 32.250 秒被客户端在途门槛挡住，峰值在途为 64，三个被挡样本的排程偏差绝对值均不超过
  1 ms。以 16 请求/秒乘约 4 秒拒绝期限估算，达到 64 个在途，与观察一致。这一档未通过零排程丢弃判据。
- 以 12 请求/秒按相同条件重复两轮，各覆盖一种启动顺序。每轮均验证两个依赖地址交换、后端未重启、原 Bearer 恢复、同键重放与实库只新增一条文章。

| 12 请求/秒、100 秒                     |        MySQL 先恢复 |        Redis 先恢复 |
|----------------------------------------|--------------------:|--------------------:|
| 计划／发出／窗口内完成                 | 1,200／1,200／1,200 | 1,200／1,200／1,200 |
| 业务成功／明确 503／排程丢弃           |       1,048／152／0 |       1,037／163／0 |
| 客户端普通在途峰值                     |                  49 |                  51 |
| 普通请求 503 最大耗时                  |            4.013 秒 |            4.193 秒 |
| 两者启动确认至五条原 Bearer 读链均恢复 |            1.017 秒 |            2.559 秒 |
| 两者启动确认至同键写入和重放均成功     |            1.051 秒 |            2.617 秒 |

- 两轮均无合法请求 400、500 或客户端超时，各轮最后 15 秒的 180 个请求全部为业务成功。故障期匿名公钥均为 200，R2DBC 借出峰值为
  3／2、每秒采样的等待峰值为 0。Netty 直接内存峰值均为 3,252,224 字节，VM 内存 PSI 为 0，容器 OOM kill 计数均为 0，末轮 ES
  打开搜索上下文为 0。
- 冻结同一隔离拓扑、64 个普通在途上限和故障时序下 12 请求/秒的工作点。每轮 1,200 个计划请求均须发出，并在窗口内返回成功或约定的依赖拒绝。拒绝不超过
  4.5 秒，匿名公钥可用，两者启动确认后 3 秒内完成五条原读链及同键重放复验，实库仅新增一条文章。正式部署的故障流量、客户端在途预算和其他故障组合继续按各自配置验证。

**R7 会话搜索候选配置复测（2026-11-25）**

- 在同一隔离 MySQL、Redis、ES 9.4.9＋IK 上复用 `SearchQualityAcceptanceTest` 的固定标注集，每轮从新测试库与新索引启动。初次回填均为
  1,132 个索引文档。每轮在两路并发查询下集中提交十组共 30 条事件，分三类各采 10 个新鲜度样本，全程通过新 PIT 观察并关闭，未手工刷新索引。

| 扫描间隔／空闲上限／单轮任务数 | 初次回填耗时 | 用户消息 p95 | 助手回复 p95 | 标题改名 p95 |
|--------------------------------|-------------:|-------------:|-------------:|-------------:|
| 250 ms／5 s／10（默认配置）    |    167.508 s |     60.988 s |      2.127 s |     48.936 s |
| 100 ms／250 ms／20（候选配置） |     86.414 s |     25.545 s |      1.610 s |     26.649 s |

- 候选配置下所有新鲜度样本达到原 30 秒判据，检索没有产生错误。结果适用于这套夹具、资源和事件分布。正式部署仍要在目标数据量、混合流量与完整响应式链路上复测新鲜度，采集池等待、ES
  写入及故障追平的资源预算，再确定发布配置。

**R7 普通请求分级并发预检（2026-11-25）**

- 复用 §9.4 的隔离部署制品和数据卷，开测前库内有 7 篇文章。Docker VM 共 8 vCPU，试验开始时可用内存 1,053,784 KiB。后端限额
  768 MiB，JVM 堆上限 256 MiB、直接内存上限 96 MiB，R2DBC 4 个连接、获取期限 3 秒。MySQL 限额 512 MiB，ES 限额 640 MiB、堆 256
  MiB。
- 走 Nginx HTTPS，沿用 §9.4 在线状态、工作区、文章读、索引查询与文章写入的 20／20／30／25／5 配比。每个客户端收到响应后发下一次请求，每档发压
  15 秒、上限 2,000 个请求，停止派发后等待在途完成。每档运行一轮，间隔 1.2 秒。表中 QPS 按 15 秒内实际完成数计算，分位数包含窗口后收到的响应。

| 客户端并发 | 实发／最终成功 | 窗口内成功 | 窗口完成 QPS |          p50／p95／p99 | 文章检索 p99 |
|-----------:|---------------:|-----------:|-------------:|-----------------------:|-------------:|
|         10 |   1,485／1,485 |      1,475 |         98.3 |        62／321／390 ms |       440 ms |
|         25 |       923／923 |        898 |         59.9 |   257／1,182／1,281 ms |     1,329 ms |
|         50 |       747／747 |        697 |         46.5 |   626／3,012／3,366 ms |     3,445 ms |
|        100 |       709／709 |        609 |         40.6 | 1,303／7,222／7,461 ms |     7,709 ms |

- 所有请求最终成功，容器无 OOM，后端无重启。后端 cgroup 内存采样峰值为 731,885,568 字节。并发加大后窗口完成量下降，100
  并发时文章检索 p99 距本机此前使用的 8 秒客户端期限约 0.29 秒，另有 100 个请求在发压窗口结束后才完成。该档只保留为容量预检证据。正式验收前需在目标数据规模及流量下复测
  R2DBC 池、ES 在途请求、事件循环与内存回落，并完成 §8.8.3 的长窗和故障验收。

**R7 隔离环境 HTTP 容量边界定位（2026-11-25）**

- 沿用 `arte-r7-release-82b088` 原卷、HTTPS 入口、MySQL 8.4.11、Redis 7.4.9、ES 9.4.9＋IK 和上一轮运行制品。Docker VM 为 8
  vCPU／7.75 GiB，后端限额 768 MiB，有效 CPU 数 2，R2DBC 最多 4 个连接，获取期限 3 秒。每轮由 100 个并发客户端循环发出请求 60
  秒，单次期限 8 秒，在线状态、工作区读、文章读、索引检索和文章新建占比为
  20／20／30／25／5。分别记录窗口内完成、窗口后排空、超时和负例。无真实部署流量构成数据，该比例为本机测试假设。

| 配置                | 实发／最终成功 | 窗口完成／其中成功 QPS | 合法检索实发／超时 | 后端采样内存峰值 |
|---------------------|---------------:|-----------------------:|-------------------:|-----------------:|
| 原日志级别第 1 轮   |   2,141／1,630 |           34.02／26.33 |           535／511 | 672,501,760 字节 |
| 原日志级别第 2 轮   |   2,170／1,645 |           34.50／26.58 |           537／525 | 675,590,144 字节 |
| 隔离后端根日志 INFO |   2,948／2,710 |           47.47／43.72 |           737／238 | 664,616,960 字节 |

- 三轮均达到 100 个在途请求，均有 100 个请求跨过发压结束时点。四条非检索接口全部成功，合法检索未见 HTTP 400，三次非法参数对照为
  400，后端采样未见 OOM kill。第一轮在 Nginx 记录到 511 个 499，与客户端超时数一致。约 48 万条后端 DEBUG 日志以 MySQL
  驱动请求、响应和 SQL 输出为主。INFO 一轮的检索开跑前返回零项及 `scanLimited=true`，另用新建文章哨兵证实 ES
  能命中。当前工作区持续增加文章，历史关键字会跨过候选窗口，早期 15 秒容量样本的结果不外推到这一检索路径。
- 代码中索引检索每页最多选取 50 个关系库候选，最多扫 8 页。每页在向 ES 匹配前逐篇读取文章、ACL 和授权，ES
  命中后再次在数据库快照核验权限、修订、代次和内容。INFO 降低了日志干扰，仍有超时超出 8 秒期限。保留三轮失败样本，100 并发
  HTTP 的时延、成功吞吐及配套资源阈值暂未冻结。

**R7 私有文章索引检索复验（2026-11-25）**

- 查询先限定可见工作区、候选页与活动代次，再由工作区的私有索引筛选命中项。命中的文章在返回前仍使用同一数据库快照核对
  ACL、当前修订、活动代次和正文。超过 8 个可见工作区时沿用逐篇预筛和索引范围约束。R2DBC 实库用例通过，覆盖修订过期、索引切代、SQL
  降级和命中后撤权过滤。HTTP 检索故障映射用例通过。另用真实隔离 ES 和同一个历史检索关键字复验两轮。

| INFO 配置、100 并发／60 秒 | 实发／最终成功 | 窗口成功 QPS | HTTP p99／检索 p99 | 后端采样内存峰值 |
|----------------------------|---------------:|-------------:|-------------------:|-----------------:|
| 候选第 1 轮                | 19,532／19,532 |       323.85 |    1,424／2,284 ms | 718,159,872 字节 |
| 候选第 2 轮                | 21,407／21,407 |       355.12 |        936／976 ms | 681,570,304 字节 |

- 两轮起始仍为零检索项及 `scanLimited=true`，无超时、合法请求 400 或后端 OOM kill。候选在同一 8 秒期限下解决了短测所见的检索超时。两轮后抽样为
  2,602 篇文章，投影 `DONE` 922、`PENDING` 1,680。现有每次最多轮询 12 项，默认固定延迟 3 秒，即使处理耗时为零，消费上界也只有
  4 项／秒，低于本档约 16–18 次文章写入／秒。短测满足前台期限，后台追平容量需独立实测后再冻结。

**R7 投影与 MySQL 容量预检（2026-11-25）**

- 在隔离覆写中将文章投影固定轮询间隔设为 250 ms，仍使用原 12 项每批与串行领取；启用 AI 执行
  Worker，受控端点仅监听隔离后端回环。模型经现有治理、验证和发布接口建立，实测 SSE 建连 29 ms、首预览 671 ms、首耐久文本 689
  ms、收到两次心跳，最终 `SUCCEEDED/SETTLED`，重放序号 1–63 连续。
- 无 HTTP 压力时，一个 31 秒抽样区间内 `DONE` 从 1,546 到 2,602，已观察积压归零。随后同口径 100 并发第 1 轮完成
  12,430／12,430 个请求，窗口成功 205.50 QPS。第 35 秒附近一次采样已积压 286 项，消费落后于约 10 次/秒的文章写入。第 2 轮完成
  21,546 个请求，其中 14,956 成功、6,590 返回 503，合法检索未见 400。Docker 在距开跑约 52 秒时记录隔离 MySQL 的 OOM、退出码
  137 和自动重启，与 SQL 探针失联、应用 503 同窗。后端无重启，MySQL 重启后实测达 512 MiB 容器限制。
- 250 ms 配置能提升空闲时消费，故障前的混合负载仍出现积压，且当前 MySQL 内存预算未通过。先复验隔离 MySQL
  内存配置与应用池等待，再决定本档能否冻结。上述结果保留，正式 30 分钟窗口尚未启动。

**R7 池等待与投影长测入场复验（2026-11-25）**

- 保留隔离 MySQL 512 MiB 限额，在隔离覆写关闭 Performance Schema、将 TempTable 全局内存上限设为 32 MiB。应用改用同一 R2DBC
  池的 8 连接上限，获取期限仍为 3 秒。随原后端制品启动只读采样探针，采集实际 R2DBC 借出/等待、Netty 事件循环、堆、直接内存与
  cgroup。受控模型、250 ms 投影轮询、流量比例及 8 秒客户端期限沿用。
- 第 1 轮 100 并发／60 秒实发并最终成功 21,386 次，窗口成功 354.77 QPS，HTTP p99 为 1.090 秒、检索 p99 为 1.514 秒。合法检索零
  400。MySQL cgroup 峰值 403,877,888 字节，无重启。后端应用采样峰值 805,113,856 字节，cgroup 峰值达到 768 MiB 硬上限，记录到
  160 次触及上限，无 OOM kill。池借出峰值 8、等待峰值 100。实际四条 Netty HTTP 事件循环的排队 p99 约 122–124 ms，直接内存峰值
  2,998,272 字节。
- 首轮开始前 `DONE` 3,974、待处理为 0，末次窗口内采样 `DONE` 4,147、`PENDING` 877。该档前台成功，但有约 18 次文章写入／秒，期间投影仅推进约
  3 项／秒。第二轮因新文章在 12 秒烟测期限未命中 ES，在发压前停止。保留 8 秒客户端及零正常失败判据，当前拓扑的正式 HTTP
  时延、吞吐、资源与追平阈值仍待冻结。100 并发／30 分钟长测等待在相同流量下满足入场条件。

**R7 SSE 分级与代理内存预检（2026-11-25）**

- 经同一隔离 Nginx HTTPS 使用真实 `/ai/invocation/watchInvocation`。每 20 ms 分批建连，计划观看构成为 20% 活跃、5% 延迟读、75%
  首次输出延迟 22 秒。另发 20 次历史排他游标补读。活跃分组由本地受控端点每秒发一帧，慢消费者每个数据帧延迟读取 500
  ms。实际模型调用上限为 2。约 28.5 秒后取消观看，再查权威事件验证序号连续。此样本为短时预检。

| 计划观看 | 客户端观看峰值（不含补读） | 后端实际 TCP 峰值 | 建连 p99 | 意外断流 |
|----------|---------------------------:|------------------:|---------:|---------:|
| 100      |                        100 |               101 |    24 ms |        0 |
| 500      |                        500 |               501 |   202 ms |        0 |
| 1,000    |                        607 |               687 | 4,191 ms |      979 |

- 100／500 两档无 SSE 错误帧，20 次历史补读和两条活跃调用的耐久序列均通过。500 档排空末尾实测应用端口保留 3 个普通连接，预览缓存峰值为
  1 帧／198 编码字节。1,000 档 Nginx cgroup 在 48 MiB 硬限额下记录 9 次 `oom_kill`，主容器无重启；后端、MySQL 零
  OOM。前端网络重置和后端已取消套接字集中在同一时段。提高隔离代理预算后须复测该档。SSE 正式工作点暂未冻结。
- 首次尝试 100 档时，两条同一主体、不同幂等键的创建会话请求并行提交，其中一条返回 500／`301001`，InnoDB 死锁记录指向
  `arte_ai_conversation_creation` 两条插入竞争主键间隙。上述 SSE 样本改为顺序创建受控会话后进入发压。并发受理和 SSE
  数据面分别验收。

**R7 SSE 代理纠偏与 1,000 条入场复验（2026-11-25）**

- 仅把隔离 Nginx 限额从 48 MiB 调为 128 MiB，按原比例、建连间隔、受控模型和超时再测两轮。代理峰值分别为
  71,348,224／75,329,536 字节，两轮零代理 OOM kill。后端物理 ESTABLISHED 采样峰值均为 1,000，包含尚在授权和准备中的 TCP 连接。
- 两轮应用侧观看峰值分别为 679／730（不含历史补读），建连 p99 为 13.948／12.037 秒，HTTP 503 分别为 145／92，HTTP 500 分别为
  57／12，流内错误分别为 83／138。应用日志出现 R2DBC 连接获取超时，池等待峰值为 614／679，8 个连接均用满。两轮各通过 20
  次历史排他游标补读，取消后监听器采样均回到 0，结束时直接内存均为 3,170,304 字节。实测编码帧最大 198 字节，进程单连接预览队列记录的累计峰值为
  20 帧／3,960 字节。
- 代理内存问题已通过前后对照定位，容量限制已转到应用授权及事件数据访问。实体连接峰值达到目标，应用观看数和响应期限仍未达标，1,000
  条 SSE 的正式阈值未冻结。30 分钟 SSE 长测待同一构成下观察到 1,000 条有效观看且无正常流量错误后启动。

**R7 隔离依赖停启与文章检索复验（2026-11-25）**

- 每轮使用同一登录态和新建唯一文章关键字，健康时先确认真实 `INDEXED` 命中。ES 整停后每 200 ms 发一条合法 INDEXED 请求，共
  10 条，并在停机期间新建一篇文章。两轮共 20 条均返回 SQL 模式和正确命中，轮内最慢 2.092／2.061 秒。ES 重新启动确认至健康为
  21／16 秒，健康后首次轮询命中原文章用时 0.135／0.210 秒，新文章用时 24.858／31.940 秒。停机写入两条投影均为 `DONE`，两轮结束均无打开的
  ES 搜索上下文。
- 以上述两轮及现有 2 秒 ES 候选期限冻结该隔离拓扑低并发定向边界。每轮 10 条原检索应在 4 秒内正确走 SQL，停机写入成功，从
  Docker 启动确认到原文章恢复限 25 秒、到停机写入可检索限 60 秒，结束后的搜索上下文为 0。计时含健康确认和轮询，恢复以实际命中为准。
- MySQL 和 Redis 分别停启两轮。每轮 15 秒内按 8 请求／秒交替发出 60 次 SQL 与 60 次 INDEXED 合法检索，进场 2 秒后触发停机，停止确认后保持
  4 秒再启动。MySQL 两轮分别返回 58／53 次成功和 62／67 次约定 503；Redis 分别返回 114／115 次成功和 6／5 次约定 503。四轮最慢拒绝
  4.012 秒，零客户端超时或 500。依赖健康且定速窗口结束后，原 Bearer 的同一检索在第一次恢复轮询成功，用时 14–25 ms。沿用 4.5
  秒明确拒绝和 1.5 秒恢复轮询的隔离判据。
- 另在 MySQL 停机前短时持有文章表写锁，确认两条已通过认证的 SQL／INDEXED 查询进入表锁等待后停库。分别在 77／76 ms 返回 503／
  `AUTHORITY_UNAVAILABLE`。上述正常及故障样本中合法检索均无 400，六次非法参数对照均返回 400；历史单次合法检索 400 的根因仍待复现。
- 已冻结边界限定为本段定向负载与实际隔离配置。长时混合负载下的多实例竞争、缓存全 miss 与批量失效、ES 限流、R2DBC
  池耗尽注入、模型慢响应跨 Worker 重启和同步执行边界饱和仍待正式验收。

**R7 并发会话创建实库复验（2026-11-25）**

- 实库用两个并发事务在写入前同步，修复前稳定复现 MySQL `1213/40001`。改为在同一 R2DBC
  事务内先登记幂等键，重复时再读取并锁定已存在的回执。会话、元数据、创建授权和关联初始化沿用同一事务，失败时回滚幂等记录。
- 6 项 MySQL 定向集成和 1 项 HTTP 回归通过，覆盖不同键并发、同键重放、异参冲突、关联初始化失败回滚、资料授权及执行受理。重新部署隔离候选包，经真实
  HTTPS 复验 20 对不同键并发请求，40 次成功且有 40 个唯一会话；8 个同键并发请求成功并返回同一个会话。受控模型建连 24 ms，首预览
  694 ms，首耐久文本 715 ms，终态 `SUCCEEDED/SETTLED`，重放 65 条连续事件。

**R7 站内文章投影批处理与 HTTP 长测入场（2026-11-25）**

- 站内增量任务每轮最多取 24 项，分两批并行，每批最多 12 项。批内复用借还连接、空间状态和索引代次，文章与当前修订在同一个查询读取。ES
  写入在数据库事务外，活动与重建代次仍双写，继续使用现有 bulk 字节边界。首轮批次失败后按任务单项重试，完成通过各自原有围栏和租约核对。公开发布仍每轮最多
  12 项、逐项处理。
- 同一隔离 Compose，8 个 R2DBC 连接、3 秒获取期限、投影轮询 250 ms，后端／MySQL／ES／Nginx 限额 768／512／640／128 MiB。100 个
  HTTPS 客户端持续 60 秒，五路比例保持 20／20／30／25／5，检索按同一历史关键字触发扫描上限。原实现、单批实现及优化单批快照分别推进
  148／573／605 项，窗口最后一次采样待处理 776／426／444。两个单批候选在下一轮的 12 秒索引烟测未通过。

| 两批并行复验 | 实发／最终成功 | 窗口成功 QPS | 检索 p99 | 写入／窗口内最后一次采样投影推进 | 最高待处理／最后待处理 |
|--------------|---------------:|-------------:|---------:|---------------------------------:|-----------------------:|
| 第 1 轮      | 20,602／20,602 |       341.70 | 1,279 ms |                       1,030／979 |                 75／32 |
| 第 2 轮      | 22,799／22,799 |       378.32 |   938 ms |                     1,140／1,064 |                 81／74 |

- 两轮负载结束后均在 10 秒内采样到投影清空。R2DBC 借出峰值 8、等待峰值 98／100。实际四条 Netty HTTP 事件循环的 p99 为
  116–125 ms，直接内存峰值 3,104,768／3,170,304 字节，后端 cgroup 采样峰值 726,429,696／698,155,008 字节。无 OOM、合法请求 400
  或客户端超时。2 项 MySQL 实库回归和 1 项 HTTP 回归通过，覆盖批次失败、逐项补偿、快照和过期租约。真实 ES 显式写阻断两轮共创建
  12 篇，失败均释放租约并待重试，解除后 6.106／5.212 秒查到全部新写文章，任务均第二次完成。原只读允许删除标志的一次尝试未形成写拒绝；此处以显式写阻断结果验收。
- 先冻结同一合成空间和五路构成的 HTTP 长测分项。保持 100 并发 30 分钟、8 秒单请求硬期限、零正常错误或超时。全窗完成速率至少
  300 QPS，每个完整 60 秒窗口至少 250 QPS。整体 p99 ≤2 秒，检索 p99 ≤2.5 秒，其余路由各 ≤1 秒。实际 HTTP 事件循环各自 p99
  ≤200 ms，池借出 ≤8、采样等待 ≤112，Netty 直接内存 ≤4 MiB，后端 cgroup ≤768 MiB，零 OOM 和重启。每 10
  秒采集索引任务，连续三次采样待处理及运行合计超过 128 即中止，失败任务为 0，发压结束后 12 秒内采到排空。另记录源端透视的实际速率、池等待和
  ES 搜索／写入在途。其余流量构成、千条 SSE 及混合故障保留各自的冻结条件。

**R7 第一轮 HTTP 30 分钟长测（2026-11-25）**

- 在提交 `9cc3f36c` 的同一隔离配置按冻结条件运行 1,800 秒。100 在途采样 17,927／17,929 次。实发 667,117 次，最终符合工作负载契约
  666,339 次，窗口整体成功 370.13 QPS。实际最小滚动 60 秒成功 13,431 次（223.85 QPS），低于冻结的 250 QPS。整体 p99 为 0.972
  秒，索引检索 p99 为 1.154 秒，其他路由 p99 不高于 0.252 秒。
- 共记录 705 次合法检索返回 SQL 降级模式、67 次 HTTP 503、6 次工作区接口 HTTP 500。零客户端超时和合法检索 400。ES 进程在第
  20、26、29 分钟分别重新启动，第三次 Docker 同窗记录到 OOM 和退出码 137。ES 容器限额 640 MiB、堆 256 MiB。后端和 MySQL
  未重启。数据库与 ES 巡检在第一次 ES 拒绝连接时退出，后端资源探针持续覆盖完整窗口。该样本的全窗正常流量错误率、最小吞吐和
  ES 稳定性未通过，保留已冻结判据。
- 后端池借出峰值 8、等待峰值 101，四条实际 HTTP 事件循环 p99 为 107–108 ms，直接内存峰值 3,203,072 字节，cgroup 采样峰值约
  677 MiB。首次 ES 重启前的 122 次周期采样中投影待处理和运行合计峰值 91。停压后约 12 秒实库共有 43,663 篇文章且对应投影全部
  `DONE`，ES 已打开搜索上下文为 0。投影追平已定点核实，后半段连续资源采样和 ES 限额需随下一轮复验补齐。

**R7 千条 SSE 连接池对照（2026-11-25）**

- 保持原 128 MiB 代理、千条观看分组、20 ms 建连间隔和两条受控执行，仅将隔离 R2DBC 上限由 8 调为 16。两轮应用观看峰值
  664／685，后端 TCP 峰值 1,001／997，建连 p99 为 14.935／13.565 秒。HTTP 503 分别为 129／151，HTTP 500 为 30／34，流内错误为
  37／66。R2DBC 借出峰值均为 16，等待峰值 605／689。
- 两轮各通过 20 次历史补读，结束采样时监听器和池等待均已归零。直接内存峰值 3,645,440／3,678,208 字节。扩池候选与前两轮 8
  连接对比没有改善有效观看和建连时延，正式千条 SSE 阈值继续待冻结。

**R7 千条 SSE 耐久事件并发读取对照（2026-11-25）**

- 回到同一隔离 8 连接上限。候选仅合并同一已提交提示、归属及游标的进行中读取，逐连接授权、首次补读和终态确认仍独立。65
  项定向测试通过，3 项按既有条件跳过。
- 第一轮应用观看峰值 667，建连 p99 14.872 秒，124 次 HTTP 503、47 次 HTTP 500 和 46 次流内错误。第二轮后端 TCP 峰值
  1,000，应用监听器采样峰值 720，压测结束后的耐久补读返回 503，客户端完整统计缺失。两轮池等待峰值 574／583，进程直接内存峰值均为
  3,481,600 字节。
- 合并读取候选未改善入场结果，已撤销。扩大池或合并已授权读页均未消除建连、定时复核与耐久补读对同一池的集中等待。保留千条 SSE
  长测待验收，后续需分别采集这些路径的池获取等待和持有时间，再定位吞吐限制。

**R7 HTTP 长测 ES 内存复验配置（2026-11-25）**

- 仅将隔离 ES cgroup 从 640 调至 896 MiB，仍用 Elasticsearch 9.4.9＋IK、256 MiB 堆、原数据卷、8 连接应用池和相同五路负载。256
  MiB 增量来自首轮故障前 Docker VM 采样仍有约 878 MiB 可用内存的预算。该配置用于本机复验。
- 两轮短测各成功 18,353／20,805 次，窗口成功 304.22／345.08 QPS，检索 p99 1.786／1.016 秒，投影均在结束后 10 秒内采到清空。ES
  cgroup 峰值 905,797,632 字节，零 OOM，VM 最低可用内存 806,632 KiB。继续使用原 HTTP 时延、错误率、吞吐和投影冻结判据，ES
  cgroup 限额 896 MiB，验证全窗无 ES OOM 或重启。增加连续 Docker 生命周期事件采集，依赖探针暂时不可达时保留对照记录并继续采样。

**R7 第二轮 HTTP 30 分钟长测通过（2026-11-25）**

- 按提交 `486f88c1` 的隔离配置运行 1,800 秒。100 在途采样为 17,930／17,932 次。实发及最终成功均为 672,245，窗口发出 373.47
  QPS、完成和成功均为 373.41 QPS，最小滚动 60 秒成功速率为 364.33 QPS。窗口后收齐 100 个在途请求，零超时、降级、拒绝和业务错误。合法检索无
  400，非法参数对照仍为 400。
- 整体 p50／p95／p99 为 96／844／900 ms，在线、工作区、文章读、索引检索、新建路由的 p99 分别为 159／224／239／952／247 ms。四条实际
  HTTP 事件循环 p99 约 111–112 ms。R2DBC 借出峰值 8、等待峰值 101，Netty 直接内存峰值 3,449,856 字节，后端 cgroup 峰值
  727,777,280 字节。
- 174 个窗口内 SQL 投影采样的待处理及运行合计峰值为 87。停压约 12 秒后，实库从 45,623 篇增至 79,234 篇，其中 33,610
  篇来自长测写入，1 篇为索引烟测哨兵。全部投影为 `DONE`，无失败或租约积压，ES 打开的搜索上下文为 0。175 次 ES 运行内存采样峰值
  771,596,288 字节，独立 Docker 事件监控未见隔离容器 OOM 或重启，依赖采样覆盖全窗。该五路 HTTP 分项达到已冻结阈值。

**R7 八连接 R2DBC 池耗尽定向复验（2026-11-25）**

- 在第二轮 HTTP 长测的隔离配置下做两轮。每轮仅短时持有文章表写锁，8 个经认证的 SQL 检索进入表锁等待，MySQL 和应用采样均确认占满
  8 个连接。应用等待峰值为 10／9，独立在线状态请求分别在 4.021／4.008 秒返回 HTTP 503／`PLATFORM_AUTHORITY_UNAVAILABLE`。
- 解除表锁后，16 个原检索均返回 200，首个工作区恢复请求耗时 7／8 ms，池等待回到 0。无 400、500 或客户端超时。沿用 4.5 秒明确拒绝及
  1.5 秒首次恢复轮询的本机定向界值，隔离池耗尽分项通过。

**R7 ES 429 与投影追平定向复验（2026-11-25）**

- 在 896 MiB 隔离 ES 上做两轮。暂时关闭该实例自动解除水位写保护的检查，为活动文章索引设置只读允许删除。对已存在的验收文档使用只允许创建的对照请求确认两轮实际
  HTTP 429，再经应用各新建 6 篇文章。首次投影均转为 `PENDING/INDEX_UNAVAILABLE`，无活动租约。
- 解除限制后，12 项投影均在第二次尝试转为 `DONE`，前台真实索引命中全部新文章，两轮耗时 3.630／6.222 秒。从解除限制起保留 12
  秒以内全部命中、任务完成和无残留租约的本机定向判据。已核对临时集群设置和活动索引限制恢复。这两轮覆盖单独 ES 429
  恢复，混合故障矩阵与新环境发布仍按对应条件验收。

**R7 千条 SSE 连接池归因（2026-11-25）**

- 全栈冷启动曾卡在后端健康检查，Docker `_ping`、版本和容器列表查询也超时。恢复后首轮 100 条校准达到 100 条有效观看，但后端 1
  秒采样出现 28.7 秒缺口，建连 p99 为 28.155 秒。第二轮登录超过 8 秒且同期 `_ping` 连续三次超过 3 秒。两次可查到的 Docker
  OOM 事件均来自隔离项目之外，其中一次与首轮采样恢复在同一秒。采样结果不用于冻结全栈阈值。
- 为测量应用路径，暂时停止本项目 ES 和 Draw.io，保留 MySQL、Redis、前后端及受控模型。维持八连接池、128 MiB
  代理和原观看分组。探针在实际池获取及连接归还订阅处记时，用 Reactor Context 标识请求阶段，在测试窗口按获取开始时间汇总。探针仅用于隔离验收包，SQL
  计数按创建语句数记录，不含事务协议往返。100 条校准建连 p99 为 67 ms，20 次历史补读、2 次结束后重放全部成功，零连接、流内或序列错误。
- 相同诊断拓扑下两轮各发起 1,000 条观看及 20 次历史补读，客户端有效观看峰值 616／667，建连 p99 为 15.330／11.243 秒，池等待峰值
  613／724。两轮历史补读及结束后重放均成功，已收到的耐久事件序列无缺口。两轮分别有 180／174 次 HTTP 503、47／51 次 HTTP 500 和
  63／195 次流内错误，结束采样时池等待与监听器均为 0。

| SSE 阶段       | 两轮成功获取等待 p99 | 两轮成功归还连接的累计持有时间 |
|----------------|----------------------|--------------------------------|
| HTTP 认证      | 3.103／3.306 秒      | 28.27／33.44 连接秒            |
| 初始读授权     | 6.419／6.049 秒      | 30.22／27.24 连接秒            |
| 定时授权复核   | 6.410／5.595 秒      | 50.94／42.80 连接秒            |
| 事件通知后授权 | 2.857／2.998 秒      | 13.62／9.95 连接秒             |
| 建连前游标校验 | 6.307／5.802 秒      | 15.41／10.76 连接秒            |
| 耐久事件补读   | 2.663／5.050 秒      | 11.92／22.45 连接秒            |

- 定时复核的累计持有时间在已标记的 SSE 阶段中均最高，每次完成的复核创建 4 条 SQL
  语句。优先缩短同一事务内的账户与稳定主体读取，再按同一负载对照池等待和有效观看数。保持逐连接的授权、撤权期限、归属校验和耐久重放语义。1,000
  条有效观看、30 分钟 SSE、全量故障矩阵及新环境发布验收仍待完成。

**R7 SSE 同事务身份读取对照（2026-11-25）**

- 隔离候选包用一条查询在同一事务快照内读取活跃账户和稳定主体绑定，保留名称精确匹配、账户创建时间和身份冲突检查。64
  项定向测试通过，3 项按既有条件跳过。100 条校准零连接或流内错误，20 次历史补读和 2 次结束后重放均通过，定时授权复核由每次 4
  条 SQL 减为 3 条。
- 相同诊断资源下第一轮千条短测峰值 671 条有效观看，池等待峰值 697，建连 p99 15.128 秒。定时复核等待 p99 为 6.861 秒、持有
  p95 为 349.5 ms，均未优于两轮基线。收到 128 次 HTTP 503、60 次 HTTP 500 和 64 次流内错误。20 次历史补读及 2 次结束后重放通过。
- 第二轮有效观看峰值 486、池等待峰值 635，建连 p99 18.899 秒。只完成 5 次历史补读，未收到实时预览。实库确认同期两条受控调用收敛到
  `UNKNOWN/INVOCATION_TIMED_OUT`，因此该轮模型输出和预览不可直接与基线比较。两轮 Docker `_ping` 未超时，最后三次采样池等待和监听器均为
  0。
- 该候选减少了语句数，池等待和连接占用仍未稳定改善，有效观看与执行恢复未达到入场条件。保留原实现及现有负载门槛，后续须在有稳定资源余量的环境区分底层
  SQL／事务往返与应用调度延迟，再复验全栈。

**R7 SSE 堆与垃圾回收对照（2026-11-25）**

- 恢复原实现，在同一诊断拓扑记录 JVM GC、安全点、连接借出与归还时间。JDK 21 在 768 MiB 容器和 256 MiB 最大堆配置下选用
  Serial GC。一轮千条短测出现 56 次 Full GC，合计 15.658 秒、最长 406 ms。424 次成功归还且持有至少 150 ms 的连接，持有区间与
  Full GC 均有至少 100 ms 重叠。监听器和池等待结束时归零。MySQL 使用 `performance_schema=OFF`，本轮无服务器语句耗时数据，不能把持有时间当作
  SQL 执行时间。
- 保持最大堆、容器上限及连接池不变，仅显式选用 G1 后，两个短测分别发生 31／5 次 Full GC，有效观看峰值 788／744，池等待峰值
  548／542。两轮 20 次历史补读均通过，但各有 126／209 次 HTTP 503，建连 p99 为 18.996／8.469 秒。G1 在 256 MiB
  堆下仍出现疏散失败，单独替换收集器不足以满足正式入场条件。
- 在隔离后端 768 MiB 容器上限内将 G1 最大堆调为 352 MiB。单轮有 1 次 Full GC（187.5 ms），有效观看峰值 982，池等待峰值 447，建连
  p99 为 5.262 秒。20 次历史补读和 2 次结束后重放通过，零流内错误或事件序列缺口，仍有 18 次 HTTP 503。后端 cgroup 峰值
  761,319,424 字节，结束时池等待和监听器归零。第二轮启动前 VM 可用内存为 302,876 KiB，随后三次为 339,392／331,484／316,744
  KiB，均低于本轮探针的 352 MiB 起跑余量，未发压。
- 352 MiB 结果用于确定下一轮资源配置候选。上述 JVM 对照期间暂停了隔离 ES 和 Draw.io，正式阈值需要全栈稳定、有重复样本且达到
  1,000 条有效观看、零正常流量错误。千条 30 分钟长测、其余故障组合及新环境正式发布继续待验收。七牛私有 Bucket 按既有约定待验收。

**R7 隔离全栈复启与烟测（2026-11-26）**

- 恢复 MySQL、Redis、ES 9.4.9＋IK、Draw.io、前后端及受控模型。后端沿用 G1／352 MiB 堆、768 MiB 容器和八连接池。首次就绪时 Docker
  VM 可用内存为 1,086,132 KiB。冷启动后 Docker 记录隔离 Redis 在 80 MiB 限额下 OOM 退出并重启。将该隔离 Redis 容器限额调整至
  128 MiB 并复用原卷，复验未见新的重启或 cgroup 内存限额事件。
- 旧文章哨兵在 INDEXED 首屏等候 60 秒未命中。物理索引仍可按 ID 找到文档，投影为 `DONE` 且源版本与应用版本均为
  1。按实际继续游标查前两页均返回 `scanLimited=true` 和下一游标。新建唯一哨兵，按同一接口校验 SQL 和真实 ES 均命中，ES 轮询用时
  134 ms，随后用新哨兵完成全栈烟测。
- 公钥、登录、在线、工作区和文章读取正常，匿名请求 401、已移除路由 404。MCP 初始化、四项工具目录及
  `article.v1.list_collections` 调用通过。受控模型经 HTTPS 观看，建连 34 ms、首预览 791 ms、首耐久文本 817 ms，权威终态
  `SUCCEEDED/SETTLED`，66 条耐久事件连续。上述为烟测记录，千条入场和 30 分钟容量继续按对应负载验收。

**R7 全栈千条 SSE 入场短测（2026-11-26）**

- 同一隔离全栈按原构成连续测两轮。每轮 200 条活跃、50 条慢读、750 条首次文本延迟 22 秒的观看，按 20 ms 间隔建连，另发 20
  次历史补读。两轮均达到 1,000 条有效观看，额外补读不计入峰值。建连 p99 为 119／108 ms，历史补读 p99 为 492／457 ms。共 2,000
  次计划取消、40 次历史补读和 4 次结束后补读完成，零 HTTP 或流内错误，已收到的耐久序号无缺口。四次模型调用实库均为
  `SUCCEEDED`，每轮两条调用分别写入 51、7 条连续事件。
- 两轮池借出峰值均为 8，等待峰值 284／708，最后均归零。直接内存峰值 3,186,688／3,219,456 字节，后端 cgroup 峰值
  805,122,048／794,251,264 字节。自本轮后端创建累计触及内存限额 693 次，零 OOM kill；短测连续 Docker 事件采样未见隔离服务
  OOM 或重启。G1 两轮各 4 次 Full GC，最长 209.4／187.6 ms。
- 千条入场短测通过。继续在全栈测连续会话轮转、观看重连、每次模型终态与资源回落，再据重复样本冻结 30 分钟长测阈值。保留 1,000
  条有效观看、原模型并发、正常流量零错误和耐久重放零缺口要求。

**R7 千条 SSE 滚动预检与换接压力（2026-11-26）**

- 在相同 768 MiB 容器／352 MiB 堆及八连接池下新增滚动预检。每 100 ms 记录 200 条活跃、50 条慢消费者、750 条空闲分组的有效观看。按每
  20 ms 一条换接到后继调用，收到 `connected` 才取消原观看。每轮并行做同调用排他游标续读、历史补读、状态读取，并核对受控模型的预算终态及完整历史。
- 首轮与修正后的复验各持续 105 秒，窗口分别有 1,045 和 1,044 次有效观看采样，均为 1,000 条。两轮各通过 60 次同调用续读和 60
  次历史补读，分别换接 2,428／2,547 次。首轮探针的停压后 45 秒等待早于最后一批执行期限，另用同一 API 复核 8 次调用均
  `SUCCEEDED/SETTLED` 和历史连续。之后按受理后的 90 秒执行期限等待并留出结果读取时间，复验的 8 次调用全自动通过。
- 后续一轮未达到完整窗口。滚动到第三次换接时仍采到 1,000 条有效观看，有 225 个连接处于准备或旧连接清理，出现空闲观看在替代流就绪前正常结束。该轮
  R2DBC 等待峰值为 1,312，后端 cgroup 峰值为 805,298,176 字节，接近 768 MiB 硬上限。事后从权威 API 观察到 1 次
  `INTERRUPTED/WORKER_LEASE_EXPIRED`，另有调用仍在运行，保留失败样本。
- 正式阈值暂缓冻结。后续对照扩大隔离后端的堆及容器余量，并让后继调用在换接前持续接受状态采样，给正常模型结束保留换接余量。逐连接授权、执行及观看期限、模型并发和
  1,000 条有效观看门槛保持原验收判据。

**R7 千条 SSE 长测阈值冻结（2026-11-26）**

- 隔离全栈使用 8 虚拟 CPU 的 Docker VM、八连接池、G1／416 MiB 最大堆、896 MiB 后端容器、128 MiB Nginx、128 MiB Redis 和 896
  MiB ES。其余依赖沿用上轮。在后继调用受理后即采样状态，完成初始建连后按前一批最早观测到的运行时点安排换接，滚动换接通常从该时点后
  15 秒开始。保留每 20 ms 发起一条观看、收到新 `connected` 才取消旧连接的口径，模型端最多同时运行两次调用。
- 同配置两轮各连续 150 秒，分别 1,494 次采样均为 1,000 条有效观看。两轮各通过 80 次同调用续读、80 次历史补读和 10
  次模型结算及完整重放，换接 3,846／3,872 次，零观看 HTTP、流内或序列错误。三个分组建连 p99 的最大值为 690／346
  ms，活跃及慢读的首预览或首耐久文本 p99 最大为 34.510／36.115 秒，空闲组最大为 46.664／47.619 秒。历史补读 p99 为
  1.260／0.942 秒。首文本时延从各自观看请求发起计时，包含替代执行在并发预算内的等待。
- 池等待峰值 875／787，直接内存峰值均为 3,252,224 字节，稳定窗口后端 cgroup 峰值 873,652,224／893,890,560 字节。实际 Netty
  事件循环 p99 最高 158.2／102.5 ms，窗口结束后 0.182／30.188 秒采到预览监听和池等待同时归零。VM 最低可用内存
  374,160／365,780 KiB，两轮无隔离容器 OOM 或重启。
- 正式窗口持续至少 1,800 秒。每 100 ms 核对有效观看构成 200 活跃、50 慢读、750 空闲，采样间隔上限 250
  ms。轮换期间继续受理、读取状态、按排他游标重连及历史补读。正常请求和流零错误，耐久事件无缺口，全部受控执行
  `SUCCEEDED/SETTLED`。各组建连 p99 ≤1 秒，保留 8 秒单次建连期限。首预览和首耐久文本 p99 活跃／慢读 ≤45 秒、空闲 ≤55 秒。心跳
  p99 活跃／空闲 ≤25 秒、慢读 ≤30 秒，历史补读 p99 ≤2 秒。保持现有 60 秒观看期限。
- 按实测峰值取可复验余量，池借出 ≤8、采样等待 ≤1,024，实际事件循环各自 p99 ≤200 ms，直接内存 ≤4 MiB，后端 cgroup ≤896
  MiB。单连接预览仍使用现有 1,024 条及 128 KiB 双上限，持续采集淘汰计数。窗口结束后 65 秒内池等待和预览监听归零，最后一次验收
  HTTP 完成后 65 秒内后端 TCP 样本归零。全窗零隔离容器 OOM 或重启，保留后台 Outbox、投影、PIT 及其他资源曲线。此冻结仅覆盖上述
  SSE 负载和隔离配置。

**R7 千条 SSE 正式长测首轮中止（2026-11-26）**

- 按冻结配置执行。持续 691.140 秒的 6,862 次窗口采样均为 1,000 条有效观看，完成 15,095 次轮换、320 次同调用续读和 320
  次历史补读。三个分组最高建连 p99 为 241 ms，历史补读 p99 为 289 ms。池等待峰值 914，直接内存峰值 3,317,760 字节，后端
  cgroup 峰值 898,289,664 字节。无隔离容器 OOM 或重启。
- 探针发现一条受控调用超过执行期限仍未确认终态，按既定判据中止。34 次受理中，停压时已有 28 次通过结算和全量耐久重放。Worker
  在中止前对两个不同调用记录 `WORKER_INFRASTRUCTURE_FAILURE`，异常栈均指向 `FluxInterval` 的 `OverflowException`，派发没有
  ACK。实库同时查到仍处于 `RUNNING` 的调用和未投递 Dispatch Outbox，其中包含 `MAY_HAVE_EXECUTED` 的
  Attempt，保留既有租约恢复、预算与核对规则。
- 进入定向修复前保留原始失败样本。重点复现取消读取或租约续期慢于定时提示的情况，验证提示积压不会取消正在执行的调用，真实续期、取消和失去租约仍由权威记录决定。沿用既有长测阈值及
  1,800 秒窗口复验。

**R7 Worker 定时提示背压修复（2026-11-26）**

- 定向回归将首次持久化取消读取延迟 550 ms，定时提示间隔 100 ms。原实现出现同样的 `FluxInterval` 溢出，Worker
  在取消读取继续完成前退出，派发未确认。
- 取消读取、Attempt 续期和 Dispatch Outbox 续期的定时源合并积压提示，后续数据库操作仍串行执行。取消继续读取同一份耐久事实，续期仍校验当前租约与
  fencing，存储错误继续触发现有失败和恢复。未调整轮询间隔、租约期限或执行期限。
- 派发、Worker、HTTP／SSE 和工具定向回归共 115 项，112 项通过、3 项按既有条件跳过。隔离全栈重新烟测通过。两次对
  `arte_ai_operation` 持写表锁 3.5 秒，MySQL 分别采到 10／12 次取消查询等待样本。两次模型均只外发一次并成功，权威终态
  `SUCCEEDED/SETTLED`，各重放 60 条连续事件，实库 Dispatch Outbox 均已 ACK，修复包无 `OverflowException` 日志。

**R7 长测复跑的结算探针纠偏（2026-11-26）**

- Worker 修复部署后，按冻结资源通过 150 秒滚动预检，10 次模型调用均结算和完整重放。随后复跑正式窗口，停压前连续 532.948 秒的
  5,306 次采样均为 1,000 条有效观看。池等待峰值 794，直接内存峰值 3,317,760 字节，后端 cgroup 峰值 885,108,736 字节，隔离容器无
  OOM 或重启。
- 探针读到 `SUCCEEDED/RESERVED` 即停压。对照同一调用，生成终态日志在 11:54:36.459，结算 `SETTLED` 在 11:54:36.468，MySQL 对应
  Dispatch Outbox 已确认。该样本命中了现有终态与结算提交之间的短暂中间态。停压后的零连接样本属于测试主动清理。
- 复跑仍要求每次受控执行在既有等待窗口内确认 `SUCCEEDED/SETTLED` 后才能完成验收。探针对 `SUCCEEDED/RESERVED`
  继续读取，对其他异常终态仍立即失败，同时保留中间态计数。正式 1,800 秒和已冻结的容量判据继续执行。

**R7 千条 SSE 长测第三轮与执行期限（2026-11-26）**

- 按同一阈值复跑。9,139 次有效观看采样均为 1,000 条，覆盖 918.162 秒。完成 20,000 次轮换、400 次同调用续读及 400 次历史补读，停压前
  38 次调用通过完整结算和重放。池等待峰值 837，直接内存峰值 3,317,760 字节，后端 cgroup 峰值 892,366,848 字节。无隔离容器
  OOM 或重启，修复部署日志中无 `OverflowException`。
- 一次慢模型调用受理后约 43.9 秒发出供应商请求，供应商流再运行约 46.2 秒时触及原 90 秒执行期限。调用进入
  `UNKNOWN/INVOCATION_TIMED_OUT`，预算为 `PENDING_RECONCILIATION`，触发正常负载门槛停压。MySQL 确认该调用只有一个
  Attempt、一份预留和一条 `UNKNOWN_COST` 核对记录，Dispatch Outbox 已 ACK，实库保存 51 条事件且序号边界一致。受控服务本轮共启动
  42 次、完成 41 次、取消 1 次，最终在途为 0。
- 停压后复验 HTTPS 登录、工作区、文章索引和 MCP。待处理 Dispatch Outbox、文章投影及会话投影均回到 0。保留本轮配置、采样和隔离数据卷。30
  分钟验收仍待通过，后续需复验滚动换接时两组调用的排队时间及模型执行余量，保持 1,000
  条有效观看、两次模型并发和现有期限。剩余故障组合与新环境发布继续待验收，七牛按此前约定保留待验收。

**R7 分组 SSE 换接与执行余量复验（2026-11-26）**

- 活跃与慢读共用一条模型执行，空闲组使用另一条。受控供应商按调用记录实际开始和结束时点，两个换接时钟分别从各自前一条执行的实际开始计时。活跃／慢读组
  26 秒后受理后继调用，空闲组 18 秒后受理，首次千条建连完成后进入滚动换接。两组共享每 20 ms 一个建连位置，新流收到
  `connected` 后取消旧流。每次执行继续使用 90 秒期限，模型最多两次并发，§8.8 冻结阈值沿用。
- 两轮各约 150 秒，1,490／1,489 次采样均为 1,000 条有效观看。完成 3,588／3,808 次轮换，每轮各 80 次同调用续读和 80 次历史补读。共
  20 次执行均通过 `SUCCEEDED/SETTLED`、耐久序号及 MySQL Dispatch Outbox 确认。按 MySQL 受理时点到受控供应商实际开始计，活跃组最长排队
  20.600／21.134 秒，空闲组 31.437／27.221 秒。按实际截止时点减去 MySQL 终态提交时间计，最少余量分别为活跃组 23.231／22.731
  秒、空闲组 14.411／18.658 秒。
- 建连最高分组 p99 为 329／294 ms，活跃和慢读组首预览及首耐久文本 p99 最高 22.010／22.524 秒，空闲组最高 49.947／45.453
  秒。池等待峰值 767／763，事件循环 p99 最高 44.597／51.488 ms。两轮均无隔离容器 OOM 或重启，其他已冻结的观看和资源入场判据均通过。短测通过后按同一配置进入正式
  30 分钟窗口。

**R7 分组换接正式长测中止（2026-11-26）**

- 连续 1,304.018 秒内的 12,955 次采样均为 1,000 条有效观看。完成 28,449 次换接、580 次同调用续读和 580
  次历史补读。客户端报告超时后停压。活跃和慢读组首耐久文本 p99 最高 31.613 秒，空闲组首预览／首耐久文本 p99 为 56.920／57.266
  秒，超过原 55 秒阈值。池等待峰值 830，直接内存峰值 3,284,992 字节，后端 cgroup 峰值 894,803,968 字节。隔离容器无 OOM 或重启。
- 停压后实库复核 60 次受控调用均为 `SUCCEEDED`，Dispatch Outbox 均已确认，供应商计数显示每次只执行一次，最终在途为
  0。活跃组最长排队 30.639 秒，提交终态时最少剩 12.948 秒。空闲组最长排队 40.457 秒，最少剩 5.429 秒。将客户端超时与模型执行期限分开登记。
- 最后一段空闲组两次换接波的开始时间相隔约 58.5 秒，接近客户端单次观看的 59
  秒。该轮客户端只记录了通用超时，尚不能确认具体计时器。下轮为探针标记超时来源，按原排他游标在旧观看临近期满时续读，并试验缩短空闲组受理后的前置排队。90
  秒执行期限、1,000 条有效观看与冻结阈值沿用。

**R7 空闲组受理时点与观看期满保护复验（2026-11-26）**

- 按该组前一次模型的实际开始时点，空闲组改在 23 秒后受理后继调用。活跃与慢读组沿用 26 秒，两组共享原 20 ms
  建连间隔。探针为建连与观看期限超时分别标记来源，现有观看达到 53 秒而后继仍未就绪时，按同一调用的排他游标作续读。测试服务继续执行
  60 秒观看期限和 90 秒模型执行期限。
- 150 秒及 240 秒两轮分别采样 1,485 和 2,375 次，始终为 1,000 条有效观看。24 次模型均已结算、完整重放及确认 Outbox，两轮分别完成
  80／120 次计划续读与相同数量的历史补读。短测中连接均在 53 秒保护时点前完成正常换接。空闲组最长排队 26.432／28.042
  秒，提交终态时最少剩 19.437／17.820 秒。活跃组最长排队 23.454／22.585 秒，最少剩 20.195／21.021 秒。
- 空闲组首耐久文本 p99 为 48.185／49.680 秒，建连最高分组 p99 为 331／627 ms，池等待峰值 765／769，事件循环 p99 最高
  44.055／59.690 ms。正常流量零错误，无隔离容器 OOM 或重启，已冻结的短测入场判据通过。正式窗口沿用同一调度和原阈值。

**R7 空闲组正常结束前的换接中止（2026-11-26）**

- 同配置复跑正式窗口，346.044 秒内 3,426 次采样均为 1,000 条有效观看，完成 7,894 次轮换、160 次历史补读及 200 次同调用续读，其中
  40 次由期满保护触发。空闲组首耐久文本 p99 为 48.743 秒，池等待峰值 788，无隔离容器 OOM 或重启。
- 一条空闲观看在年龄 46.348 秒时正常返回流结束，替代流尚未就绪，探针立即停压。对应旧空闲模型在 13:35:34.141 结束，后继空闲调用在
  13:35:13.184 受理。两组换接波在此窗口重叠并共享建连位置。停压后 18 次调用结算及 Outbox 确认通过。空闲组最长排队 27.375
  秒、提交终态最少剩 18.436 秒，活跃组分别为 25.159 和 18.508 秒。
- 保留模型与观看期限。下一组在相同建连速率下，以旧模型实际运行时点推导的结束边界决定两个换接波及期满保护的建连顺序，再复验连续覆盖与冷读时延。

**R7 按截止时点换接的重叠边界复验（2026-11-26）**

- 保持 20 ms 建连间隔、90 秒 AI 执行期限和原阈值，建连按旧模型预计结束与观看过期中较早一项排序。420 秒入场复验在约 70
  秒时因旧空闲流结束而停压，停前 696 次采样均为 1,000 条有效观看，采样最大间隔 108 ms。空闲组首耐久文本 p99 为 46.265
  秒，无隔离容器 OOM 或重启。
- 两组后继受理相差 49 ms，先结束的旧活跃模型获优先，完成 250 条换接，空闲组仅启动 742／750 条。空闲波从后继受理至旧模型结束约
  20.8 秒。两组共 1,000 条，仅按 20 ms 间隔排发已有约 20 秒，余量还需覆盖探针调度和新流就绪。停压后 6 次模型调用均成功并确认
  Dispatch Outbox，活跃／空闲组最长排队 21.176／24.267 秒，提交终态最少剩 22.558／21.628 秒。
- 短测未通过。本轮实测支持在相同建连间隔下提前两组换接，为重叠窗口保留发起和新流就绪时间，再按原阈值复验。

**R7 提前分组换接的 420 秒入场复验（2026-11-26）**

- 按活跃／空闲组旧模型的实际启动时点加 22／21 秒分别受理后继调用，建连仍按原结束边界排序，每 20 ms 最多发起一次换接。连续 420
  秒的 4,154 次采样均为 200 活跃、50 慢读和 750 空闲，最大采样间隔 108 ms。完成 9,246 次轮换、200 次历史补读及 240 次同调用续读，其中
  40 次由期满保护触发。
- 22 次调用均 `SUCCEEDED/SETTLED`，完整耐久重放和 Dispatch Outbox 确认通过。活跃／空闲组最长排队 28.213／31.620 秒，真实上游最长运行
  46.336／44.058 秒，提交终态最少仍剩 15.500／14.211 秒。保留 90 秒执行期限、60 秒观看期限及两次模型并发上限。
- 分组建连 p99 最大 383 ms，空闲组首耐久文本 p99 为 51.708 秒，活跃及慢读的首预览或首耐久文本 p99 最大 29.315 秒，历史补读
  p99 为 522 ms。池等待峰值 777，直接内存峰值 3,252,224 字节，后端 cgroup 峰值 903,004,160 字节，事件循环 p99 最大 46.766
  ms，隔离容器无 OOM 或重启。短测通过，按原冻结阈值进入 1,800 秒复跑。

**R7 提前分组换接的正式长测中止（2026-11-26）**

- 同配置复跑，连续 490.413 秒的 4,851 次采样均为 1,000 条有效观看，采样最大间隔 109 ms。完成 10,742 次轮换、220 次历史补读及
  919 次同调用续读，其中 699 次由期满保护触发。一条空闲观看在 59.001 秒触发探针的 59 秒期限时替代流尚未就绪，立即停压，当时空闲组已启动
  492／750 条轮换。30 分钟窗口未通过。
- 停压前空闲组首耐久文本 p99 为 51.958 秒，活跃及慢读首文本 p99 最大 29.580 秒，分组建连 p99 最大 452 ms，池等待峰值
  765，事件循环 p99 最大 23.407 ms，无 OOM 或重启。停压后外发 24 次全部成功、零取消、最大并发 2。活跃／空闲组最长排队
  31.553／32.507 秒，提交终态最少剩 12.261／13.300 秒，24 条 Dispatch Outbox 均已确认。探针退出后 60 秒内 TCP 样本归零，ES
  打开的检索上下文为 0。
- 保持 90 秒执行期限、60 秒服务端观看期限、59
  秒客户端探针期限和原冻结阈值。剩余阻塞是大批期满续读与跨调用换接重叠时仍有空闲观看逾期。后续复验须记录每条观看的旧流期限、入队、发起、替代流就绪以及占用共享位置的续读次数，定位遗漏位置后再跑正式窗口。全新环境发布仍待容量及剩余故障验收，七牛私有
  Bucket 保持待验收。

**R7 Redis 全 miss、批量失效与同步边界定向回归（2026-11-26）**

- 使用 JDK 21，在本轮隔离 Compose 的实际 Redis 上执行现有 `RedissonReactiveCacheIT`，8 项通过，零跳过。独立命名空间预置 128
  项命中，批量清理后全部转冷，批量读取只触发 1 次加载并回填 128 项，下一次全量命中。清理到回填耗时实测 131
  ms，采用测试自清理与临时回环连接，无新增运行依赖。
- `ReactiveWorkspaceOperationsTest` 5 项通过，零跳过。定向占满一个执行位和一个等待位后，下一条请求返回
  `AUTHORITY_UNAVAILABLE`，未启动身份与授权调用。以上是实 Redis 组件回归及有界调度器测试，混合流量下的缓存失效和同步边界饱和仍待部署级验收。

**R7 慢模型跨 Worker 强制重启复验（2026-11-26）**

- 受控慢模型已外发且已读到首批耐久文本后，强制停止并启动同一隔离后端。故障发起后 6.471 秒恢复 HTTPS 登录与调用状态读取。两份旧租约均到期后
  440 ms 提交 `UNKNOWN/WORKER_LEASE_EXPIRED`，预算为 `PENDING_RECONCILIATION`。此处计时使用既有 Attempt 和 Outbox
  租约，模型执行期限仍为 90 秒。
- 供应商只收到一次外发，并记录一次连接取消，重启后无重复外发。实库仅 1 个 Attempt、1 份预留、1 条 `UNKNOWN_COST`，fencing
  token 增长，Dispatch Outbox 已确认。6 条耐久事件连续，按重启前游标 4 重放余下 2 条。新模型调用随后 `SUCCEEDED/SETTLED`，重放
  66 条事件，HTTPS、文章 ES 检索及 MCP 烟测通过，待处理 Outbox 和两个索引投影队列归零。
- 本组覆盖单后端的慢模型跨重启恢复。多实例竞争及混合流量下的故障矩阵仍待验收。当前 SSE 长测未达 30 分钟，全新环境发布保持待验收，七牛私有
  Bucket 保留待验收记录。

**R7 空闲观看逐条追踪基线（2026-11-26）**

- 全栈烟测通过后按原策略运行，逐条关联空闲位置、旧流开始及到期、后继换接可入队、实际入队、获准、请求发起和替代流就绪。同一模板的
  4,655 次采样在 474.246 秒内持续维持 1,000 条有效观看。原先的 59 秒空闲流逾期这次未先发生，首个中止为替代流建连返回 HTTP
  503 `PLATFORM_AUTHORITY_UNAVAILABLE`。
- 失败位置的旧观看在探针时钟 497.373 秒到期，替代请求在 484.168 秒入队、484.192 秒发起，在 490.925 秒返回 503。服务端同期出现连续
  GC 停顿，最长一次 Full GC 605.579 ms，事件循环 p99 最差为 2,693.874 ms。停压前最后 8 秒内空闲组发起 382 个替代请求，仅 20
  个就绪，同时最多记录到 1,361 条物理观看。本轮确认部分失败发生在发起后，保留 503 和超出事件循环阈值的失败记录。
-
原调度把同批候选逐个加入共享队列，排在后面的候选截止时点对队列不可见。同一位置的续读与换接分别申请建连位置，有时在取得位置后还需等待原替代请求。后续对照将可发起的需求按位置合并并统一按到期时点发起，同时以实测的未就绪累积作为探针在途控制依据。模型、观看期限和原冻结判据保持原值。

**R7 合并续读和换接后的 540 秒对照（2026-11-26）**

- `deploy/tests/r7-watch-scheduler.cjs` 把整批跨调用换接和续读加入同一按观看位置去重的队列。已排队的跨调用换接覆盖同位置尚未发起的续读，正在建连的单个位置不占其他位置的发起时点。保持每
  20 ms 最多发起一个替代请求，50 个尚未收到 `connected` 的发起请求达到上限时等待已有请求完成，仍按原期限判错。两项定向测试验证到期排序、合并、独立进展和在途上限。
- 连续 540.009 秒的 5,368 次采样均达到 1,000 条有效观看。750 个空闲位置共有 49,308 条逐条记录，9,000 次跨调用换接、137
  次同调用续读均在旧观看期限前就绪，最小余量 6.750 秒，5 个位置避免了重复排队。物理观看峰值从基线的 1,361 降至 1,050，最高分组建连
  p99 为 758 ms，空闲首耐久文本 p99 为 50.355 秒，事件循环 p99 最大 96.300 ms。本轮无 SSE 逾期、授权 503 或容器重启。
- 短测仍未通过模型结算门槛。停压后 25 次调用中 24 次成功、1 次 `UNKNOWN/INVOCATION_TIMED_OUT`，全部 Dispatch Outbox
  最终确认。活跃组异常调用排队 69.797 秒后才外发，触及原执行期限。其前序调用已经成功结算，但释放限额许可时，按主键释放与按过期时间清理在
  `arte_ai_dispatch_permit` 的主键和 `idx_dispatch_expiry` 之间发生 MySQL 死锁，释放事务回滚。后继请求继续等待许可，直至另一调用释放空位。此生产问题有隔离库和
  Worker 日志证据，先单独修复并重做短测，保留 90 秒执行期限与原冻结阈值。

**R7 AI 派发许可锁顺序修复与入场复验（2026-11-26）**

- R2DBC 的许可获取和过期清理、按 fencing token 释放、DISPATCH 心跳续期统一先取得同一个固定窗口锁。获取和续期随后锁 Outbox
  再改许可行，避免过期索引范围清理与按主键修改互等。原代码在持锁对照中提前完成释放或续期，修复后两者均等待持锁事务提交。3 项实
  MySQL 回归和 48 项派发、Worker 回归通过。新包在隔离 Compose 通过 HTTPS、文章 ES 检索及 MCP 烟测。
- 按同配置复验 540.010 秒，5,370 次采样均为 1,000 条有效观看，50 个新连接未就绪上限保持，完成 12,000 次轮换、240 次历史补读、378
  次同调用续读。空闲组 49,920 条记录包含 140 次期满续读，续读可入队到实际入队最长 99 ms，11 个位置避免了重复排队，新流就绪距旧流期限最少余
  5.138 秒。无 SSE 逾期或 HTTP 错误。
- 26 次模型调用全部 `SUCCEEDED/SETTLED`，连续耐久重放与 Dispatch Outbox 确认通过。活跃／空闲组最长排队 31.909／33.653
  秒，提交终态最少剩 11.587／12.096 秒。MySQL 死锁计数保持 1。空闲首耐久文本 p99 52.780 秒，池等待峰值 969，事件循环 p99 最高
  140.202 ms，直接内存峰值 3,284,992 字节，预览监听与池等待在窗口结束后首个归零采样为 484 ms，TCP 归零采样为最后一次验收请求结束后
  62 秒，ES 检索上下文为 0。短测通过，按原 90 秒模型期限及冻结阈值复跑 30 分钟。

**R7 千条有效 SSE 跑满 30 分钟，连接池等待超阈（2026-11-26）**

- 沿用许可修复包及冻结配置，持续 1,800.004 秒。17,899 次采样均为 200 活跃、50 慢读和 750 空闲观看，最大采样间隔 145
  ms，物理观看峰值 1,050。39,000 次换接、1,976 次同调用续读、800 次历史补读完成，全窗无观看逾期或 HTTP 错误。空闲组 155,308
  条记录覆盖 29,250 次跨调用换接和 896 次期满续读，33 个位置避免重复排队，期满续读最长 120 ms 入队，替代流在旧流到期前最少
  4.614 秒就绪。
- 80 次模型调用均 `SUCCEEDED/SETTLED`，每次只外发一次、零取消、上游最大并发 2，耐久重放连续，Dispatch Outbox 全部确认。活跃／空闲组最长排队
  34.874／36.862 秒，提交终态最少剩 8.641／8.973 秒，保持 90 秒执行期限。MySQL 死锁计数保持 1。最高分组建连 p99 为 785
  ms，活跃及慢读首耐久文本 p99 最大 35.495 秒，空闲首耐久文本 p99 为 52.434 秒，历史补读 p99 为 1.455 秒。
- 正式验收仍未通过，唯一失败项为第 1,294.898 秒，1,800 个连接池采样中有 1 次等待达 1,090，超过冻结上限 1,024。相邻采样为
  758，当时没有新的空闲替代流发起。按连接获取观测重算，该时点约有 1,076 个 `watchInvocation` 请求链的连接获取和 16
  个其他连接获取在等待。当前探针区分到观看链，尚不足以在峰值上区分定时授权复核、事件唤醒和耐久补读。按相同负载补齐阶段标记后再对照，保持八连接池、逐连接授权、撤权与重放语义和原阈值。
- 其余冻结指标通过。事件循环 p99 最大 132.503 ms，直接内存峰值 3,350,528 字节，后端 cgroup 峰值 904,761,344 字节。窗口结束后
  745 ms 首次采到预览监听和池等待同时归零，最后一次验收请求结束后 62 秒采到 TCP 归零，ES 检索上下文为 0，无容器 OOM 或重启。停压后
  HTTPS、文章 ES 检索及 MCP 烟测通过，待处理 Outbox、文章投影和会话投影均为 0。全新环境发布仍以容量和剩余故障验收通过为前提，七牛私有
  Bucket 继续待验收。

**R7 分阶段定位观看池等待及换接重叠（2026-11-26）**

- 在隔离验收包中为定时授权、通知授权、耐久补读、空页终态检查和预算读取分别打标。首轮采集人为中断，1,037.916 秒内 10,292 次采样均为
  1,000 条有效观看，池等待峰值 776。重新从零复跑后，578.808 秒内 5,735 次采样均维持 1,000 条有效观看，578 个池样本峰值
  782。峰值时重建约 715 个耐久补读、32 个空页终态检查、31 个定时授权和 10 个其他连接获取。六个最高采样点均以耐久补读为主。上轮
  1,090 的超阈样本保留，未在本轮重现。
- 复跑因旧空闲模型正常结束而停压。两组受理相差 1.521 秒，空闲组这一轮可换接时间约 22.9 秒。到旧流结束，空闲组已就绪 736／750
  条，约余 13 条等待发起、1 条已发起未就绪。失败位置在探针时钟 576.908 秒入队，599.922 秒旧流结束，期间未获准发起，原客户端观看期限为
  608.534 秒。最长建连耗时 4.742 秒，未就绪数曾达到 50，物理观看峰值 1,050。采样间隔最大 296 ms，超过冻结上限 250 ms。
- 停压后 28 次模型均 `SUCCEEDED`，Dispatch Outbox 全部确认。活跃／空闲组最长排队 29.792／31.528 秒，提交终态最少剩
  13.832／14.330 秒，无新增 MySQL 死锁或容器 OOM。下一对照只提前 250 条活跃组的换接受理，优先减少与 750
  条空闲组的发起重叠，模型执行期限、观看期限、建连速率、在途数和冻结阈值保持原值。

**R7 活跃组提前受理的 660 秒复验（2026-11-26）**

- 活跃组后继受理从旧模型实际启动后 22 秒改为 19 秒，空闲组仍为 21 秒。保留 90 秒执行期限、原观看期限、20 ms 建连间隔、50
  个未就绪请求上限和原冻结阈值。连续 660 秒共 6,559 次采样全部为 1,000 条有效观看，最大间隔 111 ms，物理观看峰值
  1,043。空闲组完成 10,781 次跨调用换接和 175 次期满续读，替代流最少提前 5.248 秒就绪，无观看错误。
- 32 次模型调用成功结算、全量耐久重放及 Dispatch Outbox 确认通过。活跃／空闲组最长排队 35.700／34.038 秒，提交终态最少剩
  7.907／11.807 秒。建连分组 p99 最大 516 ms，空闲首耐久文本 p99 51.928 秒，历史补读 p99 422 ms。
- 池等待峰值 800，同一采样的阶段重建以 642 个耐久补读和 99 个空页终态检查为主，同时有 41 个定时授权。事件循环 p99 最高
  58.965 ms，预览监听和池等待在窗口后 114 ms 首次同时归零，TCP 在最后一次验收请求后 62 秒归零，ES 检索上下文为 0。MySQL
  未新增死锁。短测通过后用同一策略与冻结判据进入 30 分钟复跑。

**R7 活跃组提前换接的正式长测中止（2026-11-26）**

- 保持短测配置，1,148.160 秒内 11,414 次采样均为 1,000 条有效观看，最大采样间隔 133 ms。空闲组完成 18,750 次跨调用换接和
  1,013 次期满续读，替代流最少提前 5.101 秒就绪。空闲首耐久文本 p99 51.973 秒，物理观看峰值 1,052。1,149 个池采样最高为
  813，重建由 526 个耐久补读、194 个空页终态检查、81 个定时授权和 12 个其他连接获取组成。事件循环 p99 最高 121.418 ms，无容器
  OOM 或重启。
- 活跃组一条调用在 43 次许可推迟后外发，实际排队 44.436 秒，收到上游流约 45.530 秒时触及原执行期限，收敛为
  `UNKNOWN/INVOCATION_TIMED_OUT` 与 `PENDING_RECONCILIATION`。期间后受理的空闲调用先获得释放的并发许可。该异常调用只外发一次，实库有
  1 个 Attempt、1 份预留、1 条 `UNKNOWN_COST`，Dispatch Outbox 已确认，MySQL 死锁计数未增加。停压后其余 51 次调用均成功并确认
  Outbox。已成功的活跃／空闲组提交终态最少剩 1.077／2.265 秒。
- 本轮未通过 30 分钟及全量结算判据。保留 90
  秒执行期限、八连接池和全部冻结阈值。后续对照须同时记录两组在途模型的实际开始、结束、等待许可次数和预计外发余量，验证模型启动发生错位时的换接安排。容量及剩余故障通过后再进入新环境发布，七牛私有
  Bucket 继续待验收。

**R7 Redis 展示缓存批量失效和全 miss 复验（2026-11-26）**

- 同一隔离 Compose 仅为本组开启既有平台 Outbox 开关。预热 22 个菜单、1 个角色和 1 个用户缓存项。以 8 请求/秒持续 40
  秒混合读取在线状态、工作区、ES 文章检索及 AI 调用状态，第 5 秒经 HTTP 更新合成菜单名称。
- 从写请求发起至首次采到三个命名空间均清空耗时 439 ms，全部 24 项回填且读取到更新后的名称耗时 561 ms。3 条
  `CACHE_INVALIDATE` 记录均确认投递，320 个混合请求全部成功，p99 为 85 ms。该结果覆盖单后端、开启 Outbox
  的实际批量失效与冷读恢复。多实例竞争、同步边界部署级饱和和其余混合故障仍按既定口径验收。

**R7 按模型在途时点计算受理窗口（2026-11-26）**

- 仅调整验收探针。保留活跃／空闲组基准受理时点 19／21 秒，按两组已观察启动的模型预计最迟结束时点，给 90
  秒执行期限预留实际运行及结算时间。每组还检查旧流预计结束前的建连时间，两个窗口不相交时判为失败。活跃／空闲组执行预算取
  48／45 秒，依据先前观测到的最长受控上游耗时，另预留 2.5 秒结算和调度余量。仍按 20 ms 建连间隔和原冻结阈值验收。
- `deploy/tests/r7-model-admission.cjs` 的三个定向用例通过，覆盖模型按时启动、重放前次空闲组晚启动 19.407 秒的相对时间线及窗口冲突。本轮
  30 次运行时规划均沿用基准点，晚启动后推迟受理分支由定向用例覆盖，正式窗口继续记录发生次数。
- 660.009 秒内 6,560 次采样均维持 1,000 条有效观看。空闲组替代流最少提前 5.108 秒就绪，32 次模型调用均成功、完整耐久重放及
  Dispatch Outbox 确认通过。活跃／空闲最长排队 36.071／34.099 秒，提交终态最少剩 7.475／11.752 秒。池等待峰值 788、采样间隔最大
  123 ms、事件循环 p99 最高 99.711 ms，未新增死锁。监听和等待 355 ms 首次共同归零，TCP 回落为 62 秒，ES 查询上下文为
  0。短测通过，进入 30 分钟复跑。

**R7 1,000 条有效 SSE 正式长测通过（2026-11-26）**

- 同一隔离 Compose 沿用八连接池、90 秒模型期限和原冻结阈值，连续 1,800.000 秒。17,866 次采样均为 200 活跃、50 慢读、750
  空闲，最大间隔 214 ms。完成 39,000 次跨调用换接、526 次同调用续读和 800 次历史补读。空闲组替代流距旧流到期最少剩 5.051
  秒，无观看逾期或 HTTP 错误。78 次受理规划均走基准时点，错位后的推迟分支有定向回归覆盖。
- 80 次模型调用均 `SUCCEEDED/SETTLED`，单次外发、最大并发 2、零取消，耐久重放连续，Dispatch Outbox 全部确认。活跃／空闲组最长排队
  34.130／32.337 秒，提交终态最少剩 9.466／13.450 秒。各组建连 p99 最大 597 ms，活跃及慢读首耐久文本 p99 最大 33.584
  秒，空闲首耐久文本 p99 47.014 秒，历史补读 p99 1.123 秒。MySQL 无新增死锁。
- 1,800 个池采样等待峰值 969，无超阈。其中峰值时按轨迹重建约 635 个通知授权、216 个空页终态检查、110 个耐久补读及 10
  个其他连接获取。事件循环 p99 最高 83.570 ms，直接内存峰值 3,284,992 字节，后端 cgroup 峰值 901,697,536 字节。预览监听与池等待在窗口后
  641 ms 首次共同归零，最后验收请求后 62 秒采到后端 TCP 归零，ES 检索上下文为 0。无 OOM 或重启。
- 停压后 HTTPS、文章 ES 检索和 MCP 烟测通过，Outbox 与文章、会话投影三个待处理计数均为 0。该结果确认本机隔离 Compose
  的正式容量窗口。剩余部署级故障通过后再做新环境发布验收，七牛私有 Bucket 继续待验收。

**R7 双实例共享预算与并发受理复验（2026-11-26）**

- 同一隔离 Compose 启动两个后端实例，共用 MySQL、Redis、ES 和受控模型，上限合计仍为 896 MiB、八条 R2DBC 连接。每实例 448
  MiB、四连接、一个 Worker 执行位、一个 JVM 可用处理器。160 MiB 堆的首轮副实例发生 cgroup OOM 并以 137 退出。将验收配置改为每实例
  128 MiB 堆和 64 MiB 代码缓存后，两实例就绪并完成复验。复验后内存采样分别为 469,688,320 和 468,512,768 字节，接近单实例上限，零重启或
  OOM。
- 向两个实例分别并发发送两组同键会话创建和同键轮次受理请求，每组均得到同一个会话 ID 和调用 ID。两个不同 Worker
  各领取一个调用，上游实际外发 2 次，最大并发 2，零取消。每个调用只有 1 个 Attempt、1 份预留和 1 条结算事实，2 条 Dispatch
  Outbox 均确认。两个实例独立读取的序号一致，分别可完整重放 57、66 条事件。匿名请求副实例返回 401。
- 本组通过同一总预算下的定向实例竞争与跨实例防重。双实例配置仅用于本组定向验收，正式容量以以上单实例窗口为准。同步边界部署级饱和及其余混合故障仍须按
  §8.8.3 验收，七牛继续待验收。

**R7 PDF 同步边界单槽故障基线（2026-11-26）**

- 恢复单后端 896 MiB 与八连接池，仅在隔离环境将 Reactor 共享弹性调度器故障注入为 1 个执行位、1 个等待位。既有 12 页 PDF
  的元数据入场请求达到 15 秒客户端期限，未进入计划的并发渲染。隔离 JVM 无 OOM 或重启，匿名公钥请求仍为 HTTP 200。
- JVM 栈显示唯一弹性执行线程停在 `PdfController.saveTemporary` 的 `SubscriberInputStream.await`。磁盘 multipart 源文件
  799,597 字节和空输出暂存文件留在临时目录，同期使用共享调度器的投影任务出现 `ReactorRejectedExecutionException`
  。本轮确认上传持有工作位时还依赖同一调度资源读取磁盘 multipart。同步边界未通过，下一组先消除该自等待，再验证 PDF
  拒绝、取消和临时文件回落。

**R7 PDF 独立工作位与饱和回落复验（2026-11-26）**

- PDF 元数据、渲染、抽页、拆页和合并统一移到独立 `pdf-work` 调度器，实际文件读取仍由原 WebFlux 调度器供给，避免工作位循环等待。沿用累计
  10 MiB、文件类型检查及实际转换结束后的删除逻辑。应用关闭时释放 PDF 调度器。`PdfUtilTest` 与真实磁盘 multipart 取消回归共
  5 项通过。复验原单执行位、单等待位解码注入，12 页 PDF 元数据在 155 ms 返回，临时文件归零。
- 使用默认 WebFlux 解码资源，对两个正在渲染的 12 页任务注入 12 个元数据请求。2 个渲染任务均完成，元数据 4 个成功、8 个在
  37–58 ms 返回 HTTP 503。48 个混合公钥与受保护工作区读请求均成功，p99 为 107 ms；临时文件峰值 3,198,388 字节，完成后为
  0，后续元数据请求 35 ms。另一次在第 1 页已开始渲染时取消，实际输出 12 页，临时文件在取消后 415 ms 归零，后续元数据 34
  ms。隔离后端无 OOM 或重启。
- 共享 WebFlux 解码器人为缩到 1 个执行位和 1 个等待位时，两份磁盘上传同时到达仍有 1 次进入 PDF 前的 HTTP 503，且观测到 1 份
  multipart 解码文件残留。此情形与上段实际 PDF 工作位饱和分别记录，共享解码器在极端注入下的拒绝后清理及剩余混合故障仍待验收。

**R7 multipart 写盘饱和与回收复验（2026-11-26）**

- 在 896 MiB 后端、八连接池的隔离 Compose 中，将旧包的共享弹性调度器缩到 1 个执行位和 1 个等待位。以同一份 799,597 字节 PDF
  连续三轮各并发上传 8 次，旧包每轮 1 次成功、7 次 HTTP 503。三轮后留下 4 个文件，其中两个分别为 266,488 和 270,336
  字节，另两个为空。额外等待 5 秒仍未清除。Spring 7.0.10 在 Part 的写盘任务被拒绝时跳过该状态的写完回调，部分文件尚未交付给交换对象，常规
  Part 清理无法处理它。
- 修复包保持同一故障注入，原样复跑三轮，每轮 6 次成功、2 次在 14–26 ms 内返回 HTTP 503。三轮完成后临时文件数均为 0。另一次以
  6 条尚未写完的上传占住工作位，在 HTTPS 代理后确实观察到 6 个磁盘文件，超额上传在 4 ms 内返回 503，公钥和工作区仍可读取。取消
  6 条上传后 21 ms 内清空，重新上传在 33 ms 成功。全程无后端 OOM 或重启。
- 维持 2 个实际 PDF 渲染任务，再加入 12 个元数据请求，渲染均产生 12 页，元数据 4 次成功、8 次明确返回 HTTP 503，48
  个公钥及工作区混合读取全成功，p99 为 17 ms。临时输入峰值 3,198,388 字节，全部完成后文件数为 0。另一轮渲染起步后取消，451 ms
  内临时输入归零，后续元数据在 34 ms 成功。原 4 MiB 峰值、断开后 1 秒归零及后续元数据成功的判据保持。

**R7 ES 整停叠加定速 HTTP、文章积压及在途模型复验（2026-11-26）**

- 恢复默认共享调度器，保持 896 MiB 后端、8 个 R2DBC 连接、Redis 128 MiB、ES 9.4.9＋IK 与 HTTPS 代理。旧检索哨兵有一次 60 秒内返回
  INDEXED 模式但零匹配，另一次并行探针登录后原会话收到 401。串行重新建立会话，使用唯一新文章验证 SQL 和 INDEXED 均命中，HTTPS
  登录、MCP 工具目录与真实调用均通过。默认配置下另两轮各持有 6 条未完成上传，超额分别在 2／3 ms 返回 503，取消后分别在 12／11
  ms 清空，后续元数据成功。
- 使用在线状态、工作区、文章读、索引查和新建文章的 20／20／30／25／5 比例，以 8 请求/秒持续 76 秒。确认真实 INDEXED
  命中且受控模型已经输出耐久事件后，执行隔离 ES 整停。608 个定速请求全成功，49 个后台检索响应走 SQL。故障段另发的 10 条
  INDEXED 检索均正确降级并命中，最慢 2.225 秒，直接 SQL 对照和停机时的新文章写入成功。合法检索零 400，非法参数对照返回 400。
- 从 Docker 启动确认到原文章及停机新写分别在 18.033／46.050 秒通过实际索引查询。本轮 32 项文章投影最终均为
  DONE，未遗留租约；文章积压、会话投影积压、未投递 Outbox 和 ES 打开的搜索上下文在后续采样均为 0。慢模型只外发一次，未取消，权威终态为
  SUCCEEDED／SETTLED。实库有 1 个 Attempt、1 份预算预留、1 笔结算、1 条已确认的 Dispatch Outbox，完整 51 条耐久事件与排他续读的
  47 条一致。
- 池借出峰值 3、等待峰值 0，结束样本的池借出、等待和预览监听均为 0。Netty 直接内存峰值 3,186,688 字节，后端 cgroup 峰值
  576,761,856 字节，实际事件循环 p99 最大 2.667 ms，无异常 OOM 或重启。原冻结阈值保持，本组覆盖 ES 整停叠加前台／模型及后台恢复。

**R7 Redis 与 MySQL 复合停启叠加定速 HTTP 及在途模型复验（2026-11-26）**

- 同一隔离 Compose 沿用五路比例和 8 请求/秒，持续 73 秒。确认慢模型已有耐久输出后，同时停启 Redis 与 MySQL，停稳至重新启动确认约
  4.3 秒。584 个请求全部实际发出，526 个成功，58 个返回 HTTP 503／`PLATFORM_AUTHORITY_UNAVAILABLE`，最慢 4.017 秒。12 个故障期定向
  SQL／INDEXED 探针全为 503；两依赖健康后，原 Bearer 的首次实际 INDEXED 查询在 18 ms 内命中，后段 346 个定速请求全成功。合法检索未再出现
  400，非法参数对照为 400。历史偶发 400 的原因仍未证实。
- 已经外发的调用只启动 1 次，上游连接结束且无二次外发。自 Docker 启动确认起最迟 101.728 秒，读取到
  `UNKNOWN/PENDING_RECONCILIATION` 与 `WORKER_LEASE_EXPIRED`，完整重放 15 条，按故障前游标续读的 11 条与全量后缀一致。实库有
  1 个 Attempt、1 份预留、1 条 `UNKNOWN_COST` 及 1 条已确认的 Dispatch Outbox。25 项本轮文章投影全部 DONE
  且无残留租约，文章／会话待处理、未投递 Outbox、ES 打开的搜索上下文均为 0。
- 池借出峰值 1、等待峰值 0，末次池等待与监听均为 0。直接内存峰值 3,186,688 字节，后端 cgroup 峰值 590,921,728 字节，实际事件循环
  p99 最大 3.999 ms。无异常 OOM 或重启。沿用 4.5 秒明确拒绝、1.5 秒恢复轮询及 130 秒原调用租约收敛阈值。

**R7 ES 429 与池耗尽叠加定速 HTTP 复验（2026-11-26）**

- 在同一套资源下保持五路 8 请求/秒，共 49 秒，依次注入 ES 429 和八连接池耗尽。对既有文档的 ES 对照写入返回 429。经应用新建的
  6 篇文章正常落库，投影首次进入 `PENDING/INDEX_UNAVAILABLE` 且未持有租约。解除写限制后 2.529 秒内通过实际 INDEXED 查询命中全部
  6 篇，投影均 DONE，无残留租约，满足原 12 秒界值。ES 的临时索引及集群设置均已恢复。
- MySQL 实际观测到 8 条文章表锁等待，应用池借出达到 8。独立在线探针在 4.009 秒返回 HTTP 503，释放锁后 307 ms 内工作区读恢复，8
  条持锁期间发起的 SQL 查询均返回正确文章。392 个定速请求全部发出，388 个成功，其余 4 个均为
  `503/PLATFORM_AUTHORITY_UNAVAILABLE`，最慢 4.009 秒，恢复尾段 267 个请求全成功。合法检索零 400，非法参数对照为 400。沿用
  4.5 秒拒绝及 1.5 秒恢复界值。
- 池等待峰值 42，末次池等待、预览监听为 0。Netty 直接内存峰值 3,186,688 字节，后端 cgroup 峰值 586,764,288 字节，实际事件循环
  p99 最大 3.203 ms。文章及会话投影待处理、Outbox 未投递和表锁等待均归零，无异常 OOM 或重启。结合本节已有双实例争用、缓存批量失效、慢模型
  Worker 重启、两项 30 分钟长测及前述故障组合，本机容量与故障矩阵通过，进入新环境发布验收。七牛私有 Bucket 单独保持待验收。

#### 8.8.3 正式容量与故障场景

1. 普通读写接口按冻结构成执行至少 100 并发混合负载，持续 30 分钟，报告实际到达与完成 QPS。
2. 1,000 条 SSE 按已冻结活跃/补读/空闲/慢消费者构成持续 30 分钟，叠加既有 AI
   受理、状态读取与后台任务，并执行取消观看和重连；模型调用并发受其独立预算限制，不把观看连接数当作模型并发数。
3. 在同一套资源预算内分别注入多实例竞争、Redis 断线/全 miss/批量失效、ES 限流、数据库池耗尽、模型慢响应、worker
   重启和同步边界饱和。故障期间允许明确拒绝，不允许越权、重复副作用或无界积压；恢复后在已冻结窗口满足前台与追平目标。
4. 每项都核对正常/拒绝/故障响应和权威业务状态，并保存 CPU、堆/直接内存、线程、池等待、连接、队列、SSE 缓冲、Outbox、PIT
   与临时文件曲线。任何适用阈值或业务不变量失败，该项不通过，不能用其他平均指标抵消。
5. 本次不预设响应式更快，也不把额外性能重构列为完成条件。仅当实测定位到瓶颈时，在相同新环境、数据、负载与测量方法下比较调整前后，并验证无功能/资源回归；无测量依据不写“已优化”。

### 8.9 执行与验收结果

基础命令在迁移分支执行：

```shell
mvn -f backend/pom.xml clean verify
mvn -f backend/pom.xml clean verify -Pdev,arte-reactive-it
mvn -f backend/pom.xml dependency:tree -Dscope=runtime
mvn -f backend/pom.xml dependency:tree -Dscope=test
```

- 第一条命令只覆盖默认单测与构建；正式全量验收必须执行第二条已配置的 arte-reactive-it profile，由 Failsafe
  执行已归类的集成测试。profile 未实现、服务缺失、未发现清单中的测试或仅单测成功，都不能声明全量通过；不允许叠加
  workspace-baseline 限制编译测试源码。
- 保存各模块 Surefire/Failsafe 报告、运行时依赖树、启动 Bean/路由检查、MCP tools/list 与调用结果、压测脚本及指标。
- 测试服务地址与凭据从环境注入；验收结果清理 Token、密码、正文和用户身份信息。
- 每阶段列出通过、失败、待执行三种状态及原因。只有静态扫描、Mock 或 H2 通过时，不能替代真实 MySQL、Redis、ES 和 MCP 协议验收。
- 新环境验收结果包含目标提交、JDK、应用/依赖/镜像版本、测试数据集、目标配置、执行时间和结果，不要求保存旧部署制品、配置或备份。

每个适用验收点必须映射到以下记录，空白记录不能计为通过：

| 字段                     | 填写与判定规则                                                                                                         |
|--------------------------|------------------------------------------------------------------------------------------------------------------------|
| 验收点/阶段/调用链       | 对应 8.1—8.8 的具体场景，列 HTTP/MCP 路径或后台任务及相关存储；无该功能时给出不适用依据，不默默删项                    |
| 测试类/方法/脚本/profile | 必须能复跑，记录实际 Surefire/Failsafe 执行数；纯 Mock、真实数据库、可控外部端点、真实供应商分别标明                   |
| 前置数据与注入           | 列身份/范围、业务规模、并发/到达速率、触发顺序及故障位置；敏感值用测试标识，不保存真实凭据/正文                        |
| 预期信号与状态           | 明确值/empty/error/cancel、现有 HTTP/MCP 错误映射、最终 SQL/账本/Outbox 状态以及外呼次数；必须同时检查响应与业务副作用 |
| 阈值与证据               | 引用 8.8 的已冻结阈值、配置/提交、命令输出及指标窗口；没有阈值的容量项保持待验收                                       |
| 结果                     | 通过/失败/待执行及原因；无依据跳过、漏发现、仅静态扫描或只有构建成功不得计为通过                                       |

**R7 默认构建复验（2026-11-24）**

- 用 JDK 21 从干净输出目录执行 Maven 默认 `clean verify`。更新旧测试对公共 JSON 结构、现行工具路由和测试 Mapper 的断言。增量
  DDL 对照聚焦各自变更范围，预算 DDL 对照保留新旧结构和存量行为验证。将仍用 Servlet 夹具调用响应式异常处理的 AI／文章测试改用
  WebTestClient，以响应式文件部件复验日志读取边界。将首页解析的联网测试换成本地回环样本，保留目录层次、摘要回退、转义和 URL
  格式化断言。
- 使用允许绑定回环端口的本地环境执行。四模块默认构建通过，Surefire 共发现 1,438 项，通过 1,391 项，按条件跳过 47
  项，无失败或错误。核心、AI、文章、应用分别通过 291、809、61、230 项。默认任务中的实库用例和显式运行的基线保留各自触发条件，真实依赖回归另由
  `arte-reactive-it` 确认。

**R7 AI 集成复验（2026-11-24）**

- 修正会话检索、再生成与核对、工具调用的 WebFlux HTTP 夹具。付费工具 Run 先通过子执行的预算与范围校验，再用子执行上下文重新准备当前授权。修复前复用父
  Run 的准备结果会因上下文不匹配拒绝子调用。定向 Failsafe 共 131 项通过，无失败或跳过，覆盖重启续跑、不同币种分别结算、并发费用上限、审批以及拒绝后不产生外发。
- 在空卷初始化的独立 MySQL 8.4.11、Redis 7.4 和 ES 9.4.9＋IK 中，`SearchQualityAcceptanceTest` 固定标注集的 74
  个排序样本全部进入前五、93 次消息定位通过，共投影 1,132 个文档。两路检索背景流量下，一次提交十组、共 30 条事件，默认 250
  ms／10 条扫描配置下，用户消息、助手回复、标题改名的可见性 p95 分别为 60.105、2.186、62.888 秒。用户消息和标题超过 30
  秒，记录为该配置下的容量缺口。此夹具使用测试授权来源，真实权限与目标容量仍按对应矩阵验收。

**R7 应用集成复验（2026-11-24）**

- 首轮隔离 MySQL 触发 512 MiB 的 cgroup 限额并自动重启。仅将该测试服务调整为 1 GiB，保留既有测试数据、数据库版本和 TLS
  连接。复验窗口内 OOM 计数为 0。测试数据库继续从隔离实例创建、清理，凭据沿用环境变量注入方式。
- 将模型、工作区、动作配置、资源标签、文章能力和分享会话的 HTTP 夹具迁到 WebFlux。复验方法鉴权、未知路由的 HTTP 404、文章分享
  Cookie 的路径和安全属性、匿名读取与到期行为。按数据库类型执行夹具清理，保留存量 DDL 对照用例。
- 应用层分批回归覆盖 418 项 Failsafe 用例，首次定向复验通过 409 项，修复后对另外 8 项逐一复验通过。剩余 1 项由外部模型条件控制。真实
  R2DBC 矩阵覆盖其中的 175 项，174 项通过。工具权限 33 项实库测试及全局异常与 WebFlux 安全链 14
  项定向单测通过。此处汇总分批证据，严格全量以一次不忽略失败的 `clean verify -Pdev,arte-reactive-it` 判定。
- 运行时依赖树与启动包确认无 MVC、Spring 旧同步 SQL、MyBatis、旧同步 SQL 驱动、旧数据库组件 或 HikariCP。测试树使用 JUnit
  Jupiter 6.0.3，没有
  JUnit 4 或 Vintage。
- 修复应用集成回归发现的问题后再次执行默认 `clean verify`，共发现 1,439 项，通过 1,392 项，按条件跳过 47 项，无失败或错误。

**R7 严格 profile 首轮及定向复验（2026-11-24）**

- 执行 `clean verify -Pdev,arte-reactive-it`，Surefire 共 1,439 项，1,399 项通过、40 项按条件跳过。AI Failsafe 557 项全部通过。应用
  Failsafe 613 项，563 项通过、1 项按外部模型条件跳过、49 项未通过。
- 失败涉及工具 HTTP 的 Servlet 夹具、预算对照表的 H2 专用 DDL、文章 AI 的接口替身及旧 旧同步 SQL 对照的 SQL 数量。共用工具夹具改用
  WebTestClient、现行 WebFlux 错误处理和观测过滤器，仍通过真实 MySQL 校验调用权限、账本、审批与结果。预算夹具改用 MySQL 与 H2
  兼容的 `LONGTEXT`。文章 AI 保留实际事务，并显式使用接口代理进行校验。
- 分组复验的 96 项 Failsafe 中有 95 项通过。剩余观测用例继续采样，在冷启动 旧同步 SQL 兼容夹具实测派发准备 33 条、受理提交写入阶段
  20 条 SQL。调整对照断言后，复验 HTTP 与 SQL 观测归因、原追踪及重放通过。工具基线 4 项 Surefire 通过。隔离 MySQL 摘要表曾达到
  10,000 条上限，重启同一隔离容器后重新采集，数据卷保留。
- 严格复跑的固定语料再次通过搜索功能判据。默认扫描配置下，三类新鲜度 p95 为用户消息 59.385 秒、助手回复 3.230 秒、标题
  64.292 秒。正式容量仍按 §8.8 的配置、数据量和窗口验收。

**R7 严格全量复验（2026-11-24）**

- 用 JDK 21、独立 MySQL 8.4.11、Redis 7.4 和 ES 9.4.9＋IK 从干净输出目录重跑 `clean verify -Pdev,arte-reactive-it`。同一次构建返回
  `BUILD SUCCESS`，Surefire 发现 1,439 项、通过 1,399 项、按条件跳过 40 项。Failsafe 发现 1,170 项，AI 557 项全部通过，应用
  612 项通过、1 项按外部模型条件跳过。无失败或错误。真实 MySQL 的 R2DBC、Redis 缓存、ES 检索与索引和工具执行均有对应报告。
- 同轮固定标注集的默认扫描配置继续出现新鲜度差距。用户消息、助手回复与标题 p95 分别为 60.988、2.127 与 48.936
  秒。目标规模下的会话可见性、正式容量与故障以及发布验收继续按 §8.8 和第 9 节执行。

**R7 最终发布代码严格全量回归（2026-11-26）**

- 首两次从发布提交 `e197b5a58` 的干净源码执行严格回归，均在索引回切用例停下。定向诊断发现归档文档和待处理任务已清空，部分样本在第
  22 轮后仍有校准检查点未完成，分别在第 25、28 轮达到 `READY`。提交 `9259c1b7f` 将测试驱动改为最多推进 40 轮并检查真实 `
  READY)，保留别名、PIT 与归档删除断言。
- 一次使用全局 JVM 配置的复跑覆盖了默认配置断言，同轮改名标题最慢 30.901 秒，保留为失败样本。提交 `8fa9700d4` 让固定语料夹具通过
  Spring Boot 解析发布用 `SPRING_APPLICATION_JSON`，默认配置用例继续走各自的默认入口。定向复验 13 项通过，三类样本均在 30
  秒内可见。
- 从 `8fa9700d4` 导出干净源码，用 JDK 21.0.8、隔离 MySQL 8.4.11、Redis 7.4.9 与 ES 9.4.9＋IK 执行
  `mvn -B -o -ntp -f backend/pom.xml clean verify -Pdev,arte-reactive-it`。与 `e197b5a58` 相比，候选提交只调整两个测试夹具。一次构建耗时
  17 分 26 秒，返回 `BUILD SUCCESS`。Surefire 发现 1,440 项，通过 1,400 项，按原条件跳过 40 项。Failsafe 发现 1,173 项，AI 558
  项全过，应用通过 614 项，1 项按外部模型条件跳过。失败和错误均为 0。
- 同次构建的固定语料复用 §9.5 的发布配置，`tick=100ms`、`idle-max=250ms`、`work-per-tick=20`。用户消息、助手回复和改名标题各取
  10 个样本，各组最大值分别为 26.363、1.648、27.470 秒，均达到原 30 秒判据。打包扫描确认 WebFlux、Reactor Netty、R2DBC、Redisson
  4.8.0、ES Java Client 和 Spring AI MCP WebFlux 仍在运行包中，旧 MVC、Spring 旧同步 SQL、MyBatis
  和旧池依赖未进入运行包。测试结束后已恢复本机隔离发布栈并通过
  HTTPS 公钥探针。

**R7 点击发送至首段正文上屏补充实测（2026-11-26）**

- 使用本机隔离 Compose 的发布后端及 HTTPS 代理配置，前端从提交 `5585409c6` 重建后通过临时代理运行。使用前台 Chrome
  158.0.8127.88 在实际 Chat 页面单用户串行发送合成短提示。每组先登录，每次在空会话和模型均已就绪后，由 Chrome DevTools
  驱动页面按钮点击。真实组使用 DeepSeek Flash，对照组的受控端点收到模型请求后约 250 ms 发出首段正文。两组各预热 5 次，随后各采集
  100 次正式样本。两组各 100 次均上屏并完成回复。
- 起点为浏览器收到真实「发送」点击事件，终点为第一段可见助手正文的 Chrome `PerformanceElementTiming.renderTime`。同时记录正文首次进入
  DOM 的时间。统计按升序取第 `ceil(n × p)` 个样本作为分位值，最小值、最大值与分布均按各组正式样本计算。

| 点击至上屏指标 | 真实 DeepSeek Flash（ms） | 受控模型（ms） |
|----------------|--------------------------:|---------------:|
| 最小值         |                     868.1 |          910.6 |
| p50            |                   1,171.9 |        1,046.0 |
| p95            |                   1,610.6 |        1,427.5 |
| p99            |                  28,869.3 |       32,425.9 |
| 最大值         |                  32,468.4 |       33,069.2 |
| 平均值         |                   2,322.3 |        2,555.0 |

| 点击至上屏区间 | 真实 DeepSeek Flash（次） | 受控模型（次） |
|----------------|--------------------------:|---------------:|
| ≤1 秒          |                        18 |             24 |
| >1 至 1.5 秒   |                        66 |             71 |
| >1.5 至 2 秒   |                        11 |              0 |
| >2 至 3 秒     |                         1 |              0 |
| >3 秒          |                         4 |              5 |

- 长尾在各组内每隔 20 个正式样本出现。DeepSeek Flash 的第 29、49、69、89 次分别耗时 28.429、26.654、28.869、32.468 秒。受控组的第
  4、24、44、64、84 次分别耗时 26.982、32.426、33.069、31.451、31.026 秒。
- 9 个长尾样本从正文进入 DOM 到 Chrome 绘制耗时 6.9–29.1 ms，主要等待发生在正文进入 DOM 前。周期性长尾根因待定位。本节为单用户端到端补充测量，§8.8
  已冻结的 R7 验收负载、计时口径及阈值继续适用。

## 9. 全新环境部署与发布

### 9.1 部署范围

完全按目标架构部署新环境，不做旧环境升级、历史数据导入、新旧混部、旧部署备份/留档或回退到旧环境。源码改造、既有业务规则和测试迁移仍按本文完成，它们不要求存在旧运行环境。

### 9.2 初始化与部署顺序

1. 按冻结版本创建 MySQL、Redis、ES 9/IK 和对象存储等依赖，配置网络、TLS、权限、持久化目录和资源上限。
2. 按 5.3.1 的现有入口与清单只初始化 arte 库，完成表、索引、约束和必要平台/RBAC/控制配置。脚本可重复执行或明确检测初始化状态，不依赖历史升级脚本链或旧库数据。开通
   AI 时，向对应运维账号显式分配 `aiConfiguration:manage` 与 `aiSecurity:manageEgress` 所需权限，再通过现有入口发布平台模型出口、目录与空间配置。
3. 初始化 ES 模板、mapping、索引与别名；Redis 使用目标 key/codec/TTL，不导入旧缓存。
4. 构建目标制品和镜像，注入本环境配置与凭据，启动唯一 WebFlux 服务端，验证单数据库连接、共享客户端生命周期和健康状态。
5. 执行第 8 节功能、事务、权限、MCP、容量和故障验收，全部满足后开放正式访问。
6. 更新新环境部署、配置、初始化和运维说明；版本与配置围绕本次目标制品管理，无旧部署留存要求。

### 9.3 新环境故障处置

- 初始化、启动或验收失败时不开放正式访问，修复配置/代码后重新构建、部署和验收。
- 运行故障按影响范围停止入口或任务，保留事务回滚、幂等、Outbox、租约与恢复语义；修复后在本环境恢复运行。
- 缓存和 ES 投影按本环境权威数据恢复，不以恢复旧部署、旧数据库或旧集群作为处置路线。
- 修复重部署不自动清空已产生的业务数据，数据变更仍遵守授权与事务约束。
- 未完成真实服务验收时保持“待验收”，不增加旧版本回退演练、备份或旧环境留档条件。

### 9.4 R7 隔离环境部署预检（2026-11-24）

- 从空卷按 Compose 初始化 MySQL 8.4.11，`arte` 具备 175 张表。Redis 7.4.9、ES 9.4.9 和同版本 IK、后端与 Nginx 均健康。MySQL
  探针通过 TLS 连接，R2DBC 使用 `sslMode=REQUIRED`。HTTPS 客户端校验本地验收证书。ES 使用隔离网络内部 HTTP，ES 客户端 TLS
  的验证记录见 R5。后端使用仓库代码和示例配置构建，代理使用仓库模板，前端静态制品复用本机已有镜像。
- 首次启动暴露四个部署问题。默认 Compose 的前端需等待后端健康，容器回环探针需直连，日志需写入挂载卷，已开启的模型管理需传入本环境的
  `ARTE_MODEL_CREDENTIAL_KEY`。同时将示例中的可选外发 MCP 健康检查默认关闭，启用前明确配置端点和允许来源。入站 MCP 继续采用
  Spring AI 的 ASYNC／STREAMABLE。文章检索烟测同时开启写作、组织、协作与检索，使用本地文件存储。
- HTTPS 实测通过首次改密、登录、在线状态、个人工作区初始化、文章写读、索引命中、匿名 401 和已移除路由 404。新写文章提交后开始轮询，2.259
  秒命中索引，样本数为 1。MCP 使用协议 `2025-11-25`，初始化 200、初始化通知 202，四项工具目录及 `article.v1.list_collections`
  调用均通过。
- 停止隔离后端时，原代理等待超过客户端 10 秒期限。将连接上游的超时设为 3 秒后，复验在 3.005 秒返回 504。后端在 2.673 秒退出，状态
  143，无 OOM。重建后端与代理后，复验同一登录凭据、公钥、工作区、文章、索引和 MCP，无需清空业务数据。
- 重建后的隔离栈执行单波 100 并发，20 个在线状态读、20 个工作区读、30 个文章读、25 个文章检索和 5 个新建文章。100 个请求均成功，窗口
  948 ms，请求 p95 为 931 ms、p99 为 940 ms。该次数值用于确认本机预检可启动。§8.8.3 的 30 分钟 HTTP、1,000 条
  SSE、目标数据量和完整故障组合仍待执行。外部发布及真实七牛私有 Bucket 继续待验收。

### 9.5 R7 本机全新环境发布复验（2026-11-26）

- §8.8 容量与混合故障矩阵通过后，用提交 `efacde935cb9a79e21bdb253e210b4ed18ed3919` 的源码离线打包并构建后端。构建 JDK 为
  21.0.8，运行时 Temurin 为 21.0.12.1。后端 Boot JAR SHA-256 为
  `3a8a05d49887f33234e162cf5dcfbcc54a04a54dfa54c138621dce1e35cd228c`，验收镜像 ID 为
  `sha256:8fda2b3248864dc4fefe0767537ab48107ef5f1b2092bdbe0420c5b03ed616da`。前端复用 §9.4 的镜像制品，镜像 ID 为
  `sha256:9c21c225473671dcde191b0c0b77fe20339a962090f15c420171256c7610bcba`。
- 隔离项目从空卷和独立凭据启动单一 `arte` 库，MySQL 8.4.11 上有 175 张表，经 TLS 查询；Redis 7.4.9、ES 9.4.9＋IK 与 Draw.io
  均就绪。ES 客户端在隔离网络使用 HTTP，ES TLS 证据见 R5。首次离线组装时，镜像中引导文件的读取权限导致非 root 后端无法加载
  `DeploymentSecrets`。修正镜像组装权限并保留刚初始化的库后，约 22 秒确认整个栈健康。
- 首次 HTTPS 烟测通过公钥、改密、登录、个人工作区创建、文章写读、匿名 401 和退役路由 404。新写入经 INDEXED 查询 2.507 秒可见。MCP
  协议 `2025-11-25` 的初始化、初始化通知、4 项工具列出及 `article.v1.list_collections` 调用均通过。
- 空库分别验证平台 AI 目录及模型出口接口初始拒绝。使用现有用户权限分配接口，保留原操作并为验收账号显式授予
  `aiConfiguration:manage` 与 `aiSecurity:manageEgress`，重新登录后两处均由 403 转为 200，可从版本 0 按现有入口配置受控模型与预算。
- 实际受理后，受控模型只外发一次，经 HTTPS SSE 建连 56 ms、首预览 632 ms、首耐久文本 660 ms，权威结果为 `SUCCEEDED/SETTLED`
  。客户端接收序号 1–68，HTTP 耐久重放返回同一序列，实库留有一笔 `PROVIDER_BILL`。
- 后端在 2.571 秒退出，状态 143，无 OOM。停机时代理在 3.010 秒明确返回 504。重建同一隔离项目的后端及代理后，原公钥、改密后的登录、2
  篇文章、真实索引命中和 MCP 调用均通过。同一模型结算与 68 条连续耐久事件可重新读取；12 页 PDF 上传的元数据在 153 ms
  成功返回，容器临时目录无 multipart 或 PDF 暂存文件，ES 打开的搜索上下文为 0。文章待投影、Outbox 未投递均为 0。
- 本轮完成 R7 本机隔离环境的容量、故障矩阵及全新部署与重部署验收。原冻结判据继续适用。历史偶发文章检索 400 未复现，保留待定位记录；七牛私有
  Bucket 保留待验收。

## 10. 完成定义

只有同时满足以下条件，才能将本次改造标记完成：

1. 生产请求服务端仅为 WebFlux/Reactor Netty，所有强制数据依赖使用非阻塞访问。
2. Redisson 4.8.0 的缓存、协调、通知与 Outbox 链路已迁移，已确认问题完成修复，异常/取消/竞争与容量语义有证据；额外性能调整必须有实测依据，不以“已优化”作为不可判定的交付项。
3. ES 已运行在本文核定的 9.x 基线，索引与 IK、客户端、权限和恢复完成真实验收。
4. MCP 内置默认异步，使用 Spring AI 官方实现，工具完整注册、身份与业务边界正确。
5. 数据库事务、授权、预算、幂等、恢复、文件与外部 API 行为无未解决回归。
6. 阻塞例外仅限已登记的计算/文件/外部 SDK 边界，受独立有界资源控制。
7. 依赖、配置、运维和测试已清理，全新环境初始化、部署、容量/故障测试和修复重部署验收通过。
8. 旧线程局部上下文工具已完成删除或必要的响应式改造；框架已有的认证、事务、请求和可观测能力直接复用，无重复身份来源或不必要的自建
   Context 框架。
9. 仅保留 app 单业务数据源；chlorophyll、双数据源及配置/注入/测试依赖全部清理，新环境单库结构与保留业务验收通过。
10. 关键 SPI/逐表/事务调用链清单已落实；8.8 的全部适用预算在正式验收前冻结，且正常、降级、恢复及资源回落均有对应执行证据，无“未冻结但判通过”的项目。

## 11. 后续身份能力的通用扩展边界

本次仅改造现有站点、MCP 与后台执行链路，已知后续会增加认证授权能力，但不预设其协议、端点、权限范围、部署拓扑或交付阶段。响应式改造独立实施和验收，不以后续功能的设计或上线为前提。

本次保留以下通用边界：

1. 入口通过 Spring Security 原生响应式机制取得已认证身份，进入应用服务前解析为平台稳定主体/TrustedActor；业务不依赖具体登录
   DTO、原始 Token 或同步 Holder。
2. 认证适配与业务授权分开，现有账号资格、成员关系、资源 ACL、外发政策、预算和幂等语义保持。未来身份接入可以增加入口适配，不要求重写领域授权。
3. HTTP/MCP 适配层与应用服务职责分离，当前接口和工具保持既有契约；后续新增入口或能力另行设计，本次不提前增加未定义路径、凭据类型或工具目录。
4. 使用框架上下文和必要业务参数传递可信事实，不跨请求缓存认证上下文，不把敏感凭据写入日志或任务队列；后台任务依赖可信执行记录。
5. 对外路径、错误语义、稳定主体映射和授权服务调用边界有可回归契约；不为未知功能预建空字段、通用 Context 框架或第二套身份存储。

本次交付依赖版本、配置、身份解析边界、现有接口/工具契约和验收证据，供后续能力在其设计与实现阶段使用。后续功能的独立验收不能反过来成为本次完成条件。

## 12. 官方依据

以下链接用于核对实现与配套版本；具体版本以本次冻结表为准，后续官方文档可能切换默认版本。

1. [Spring Boot 4.1.2 发布](https://github.com/spring-projects/spring-boot/releases/tag/v4.1.2)
   与 [依赖版本表](https://docs.spring.io/spring-boot/appendix/dependency-versions/coordinates.html)。
2. [Spring Boot 配置属性](https://docs.spring.io/spring-boot/appendix/application-properties/index.html)
   ：WebFlux、R2DBC、codec、multipart 与连接属性。
3. [Spring WebFlux 选型与并发模型](https://docs.spring.io/spring-framework/reference/web/webflux/new-framework.html)。
4. [Spring R2DBC](https://docs.spring.io/spring-framework/reference/data-access/r2dbc.html)
   与 [响应式事务](https://docs.spring.io/spring-framework/reference/data-access/transaction/programmatic.html)。
5. [R2DBC MySQL 驱动](https://github.com/asyncer-io/r2dbc-mysql/releases)。
6. [Spring Security WebFlux](https://docs.spring.io/spring-security/reference/reactive/configuration/webflux.html)。
7. [Redisson 4.8.0](https://github.com/redisson/redisson/releases/tag/redisson-4.8.0)、[响应式 API](https://redisson.pro/docs/api-models/#reactive-api)
   与 [锁与同步器](https://redisson.pro/docs/data-and-services/locks-and-synchronizers/)。
8. [Spring Data Elasticsearch 版本矩阵](https://docs.spring.io/spring-data/elasticsearch/reference/elasticsearch/versions.html)、[客户端配置](https://docs.spring.io/spring-data/elasticsearch/reference/elasticsearch/clients.html)
   与 [响应式操作](https://docs.spring.io/spring-data/elasticsearch/reference/elasticsearch/reactive-template.html)。
9. [Elastic Java Client 兼容策略](https://www.elastic.co/docs/reference/elasticsearch/clients/java)
   与 [9.4.9 发布](https://www.elastic.co/blog/elastic-stack-9-4-9-released)。
10. [Spring AI 2.0.2](https://github.com/spring-projects/spring-ai/releases/tag/v2.0.2)、[MCP Starter](https://docs.spring.io/spring-ai/reference/api/mcp/mcp-server-boot-starter-docs.html)
    与 [注解/异步方法过滤](https://docs.spring.io/spring-ai/reference/api/mcp/mcp-annotations-server.html)。
11.

工具库核查来源：[七牛 SDK](https://github.com/qiniu/java-sdk/releases)、[OkHttp](https://github.com/lysine-dev/okhttp/blob/main/CHANGELOG.md)、[嵌入模型模块](https://central.sonatype.com/artifact/dev.langchain4j/langchain4j-embeddings-bge-small-zh-v15)、[jsoup](https://jsoup.org/news/)、[CommonMark](https://github.com/commonmark/commonmark-java/releases)、[Commons Text](https://commons.apache.org/proper/commons-text/download_text.cgi)、[Hutool](https://github.com/chinabugotech/hutool/releases)、[Fastjson2](https://github.com/alibaba/fastjson2/releases)、[Bouncy Castle](https://www.bouncycastle.org/download/bouncy-castle-java/)、[ZXing](https://github.com/zxing/zxing/releases)、[PDFBox](https://pdfbox.apache.org/download.html)。

12. [JUnit 官方指南](https://docs.junit.org/current/user-guide/)：Jupiter/Platform、JUnit 4 迁移及 Vintage 临时兼容定位；具体
    JUnit 版本仍由本次 Boot BOM 冻结，不跟随指南默认版本浮动。
13. [ReactiveSecurityContextHolder](https://docs.spring.io/spring-security/reference/api/java/org/springframework/security/core/context/ReactiveSecurityContextHolder.html)
    ：直接在 Reactor Context 中管理 Spring Security 上下文；响应式事务仍参照第 4 项 Spring 官方事务资料。
14. [JUnit 6.0.3 Maven 支持](https://docs.junit.org/6.0.3/running-tests/build-support.html)、[Surefire 3.6.1](https://maven.apache.org/surefire/download.cgi)
    与 [Failsafe 执行方式](https://maven.apache.org/surefire/maven-failsafe-plugin/usage.html)：插件版本与执行阶段依据，不代表本项目用例已经通过。
