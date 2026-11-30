# ARTE 响应式改造 R0

源码起点为 e5dbd7ff，实施依据见 [ARTE 响应式改造记录](../../../docs/archive/reactive-refactor/ARTE%20响应式改造记录.md)。

| 对象          | 版本与证据                                                                                                                                                                                      |
|---------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Java 和 Maven | JDK 21.0.8、Maven 3.9.16、ARM64，四个业务模块通过 clean compile                                                                                                                                 |
| Maven 依赖    | [整理后的历史依赖树](dependency-tree.txt) 来自 dependency:tree -Dscope=test。R1 指定的 Boot 4.1.2、Spring AI 2.0.2、Redisson 4.8.0 和 Surefire/Failsafe 3.6.1 均已在 Maven Central 查到构件 POM |
| MySQL         | 8.4.11，utf8mb4、utf8mb4_unicode_ci，会话 +08:00。应用账号仅见 arte 和系统信息库，175 张表从空卷创建，均与初始化清单中的建表定义对应                                                            |
| 种子          | 菜单 21 条、菜单操作 47 条、角色 2 条，首页表为空。只记录数量                                                                                                                                   |
| Redis         | 7.4.9，独立空卷，启用 AOF，PING 返回 PONG                                                                                                                                                       |
| Elasticsearch | ES 9.4.9 官方镜像与同版本 IK 通过固定摘要构建。插件列表显示 analysis-ik 9.4.9，ik_smart 产生“响应、式、文章、检索”，article-metadata-v2 和 article-chunks-v3 的现有 mapping 均创建成功          |
| 功能验证环境  | Docker Desktop 29.9.2，Docker VM 8 CPU、8,319,770,624 字节内存。ES 验证节点堆 512 MiB，处理器设置为 2                                                                                           |

空库入口沿用 [部署 Compose](../../docker-compose.yml) 的挂载顺序及 [模块 SQL 清单](../../mysql/sql/arte-current-schema.sql)。测试初始化默认使用 arte，MySQL 客户端 SOURCE 命令逐条占一行。当前清单中名称含 migration 的成员均可从空库顺序执行。以全新 Compose 项目和卷复验，已初始化的数据卷再次启动时由 Docker MySQL 入口检测并跳过初始化。

[表清单](mysql-tables.tsv) 记录每张表的引擎、主键与唯一键、SQL 外键、定义文件和源码引用。DDL 为列类型、精度、可空性、默认值和约束的依据。主键生成方式、定点金额、JSON、逻辑删除和业务归属沿用原定义。各链改造时以 DDL 和实际 Mapper/ResultSet 对照逐列冻结时间、枚举及空值映射。

## 接口与事务调用链

外部路径、DTO、状态码、错误体和幂等字段沿用入口源码与现有契约样本。R6 在真实 HTTP 服务验证前缀和协议。

| 既有入口及其依赖                                                                                                                                                      | 阶段与冻结契约                                                                                                                                    | 验收依据                                                                                                                          |
|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------|
| /auth/login、/auth/logout、/rbac/user 及菜单、角色、操作 → AuthenticationTokenFilter、OnlineService、RBAC 服务 → 账号与权限关系                                       | R2 迁移账号和权限链，R3 切换 Redis 登录态与展示缓存，R6 替换安全过滤器。保留账号创建身份校验，当前权限仍由 MySQL 核验                             | RbacAccountReaderTest、OnlineServiceImpl 的既有测试、8.2/8.4 的过期权限和撤销场景                                                 |
| /workspace、/workspace/access 和既有工作空间 AI 配置、邀请/生命周期 → 平台服务 → PublicTransactionRunner → Store                                                      | R2 原位迁移事务 SPI。权限核验、版本、业务变更、回执、审计和 Outbox 同一连接提交。只读快照在无外层事务时开启。R4 结束移除业务 旧同步 SQL           | PlatformWorkspaceAssemblyIntegrationTest、WorkspaceHttpIntegrationTest、ResourceAclIntegrationTest 与真实 MySQL 事务矩阵          |
| Article HTTP/知识 MCP → Article 应用服务 → 正式版本、ACL、附件与发布存储 → 索引投影                                                                                   | R4 按完整事务迁移，R5 切换搜索，R6 切换入口和附件。保持版本摘要、排序分页、下载范围和取消                                                         | ArticleContractTest、ArticleKnowledgeMcpToolsTest、ArticleElasticsearchIndexTest、ArticleElasticsearchSemanticIndexTest           |
| /ai/invocation/{cancelInvocation,getInvocationStatus,getInvocationSnapshots,getInvocationResult,invocationEvent,watchInvocation}、聊天及工具受理 → 执行/预算/权限存储 | R4 迁移原子受理、版本、预算，R6 保留协议。POST 观看先发 connected，耐久 id 为已持久化 sequence，text-delta 不推进游标，心跳 15 秒。断开只结束观看 | InvocationApiContractsTest、InvocationHttpIntegrationTest、ChatHttpIntegrationTest、DispatchBillingContractTest 与 5.8.1 状态矩阵 |
| 派发、对账、恢复、定时工具 → 事务领取/确认 → 模型 HTTP、外部 MCP                                                                                                      | R3 切换 Redis 协调，R4 迁移存储，R6 回归外呼。提交领取后派发，fencing/version 条件确认，预算幂等，UNKNOWN 保持既有核对路径                        | DispatchWorkerIntegrationTest、RegenerationReconciliationIntegrationTest、ToolSchedulingIntegrationTest                           |
| 同库 Outbox → Redis Stream/Pub/Sub、ES 投影                                                                                                                           | 发布 R3、存储 R4、投影 R5。短事务领取、外部发布及短事务确认，重复事件幂等                                                                         | RedisPlatformPersistenceIntegrationTest、SearchSyncInfrastructureIntegrationTest 与真实服务断线恢复                               |

[源码索引](source-inventory.tsv) 已归档退役存储的引用，按文件和行列出
HTTP/MCP、SQL、Redis、ES、同步等待、线程上下文、外呼/文件及生命周期候选。请求链逐项检查 Web/安全、缓存、Mapper/旧同步 SQL、ES
和文件/HTTP。后台检查轮询、Outbox、索引与 AI 执行。启动期检查装配、预热和监听器。静态候选需按调用点区分；测试源码另有清单。未发现
com.arte.chlorophyll.dao 实现包，R1 删除路由、装配和部署残留。

MCP 固定现有 endpoint、名称、Streamable HTTP、DELETE 策略和身份来源。tools/list 的协议级 Schema 与异步结果在 R6 与这些签名逐项核对。

| 工具 | 现有业务参数 |
|---|---|
| article.v1.search | Scope、keyword、limit、可选 cursor |
| article.v1.read_version | Scope、ResourceVersionRef |
| article.v1.list_collections | Scope、page、size |
| article.v1.prepare_edit | ArticleEditPlan，含固定版本和有界树操作 |

## 测试及容量口径

[测试清单](test-inventory.tsv) 含 288 个测试文件、2,361 处源码测试注解，137 个文件采用 JUnit 4 的 @Test。按目标发现规则，Surefire 211 个文件，Failsafe 70 个文件，手工 7 个文件。执行数另从报告确认，继承、参数化、工厂和跳过会影响计数。

- AiManualIT 读取实际数据库配置并写入业务数据。R1 从 Failsafe 自动发现中显式排除，保留隔离环境手工验证。
- ToolBrowserAcceptance 及 *BrowserAcceptanceTest 是手工浏览器桥，监听本地端口并等候外部观察。R1 将其从自动发现中排除，保留显式运行。迁移入口时用现有测试覆盖。
- 默认 Maven 测试在 PdfUtilTest 的 fork 退出 134。以无界面方式重跑后 core 完成 290 例，PlatformPackageBoundaryTest 失败 1 例，指向已有 TenantDirectoryViews 内嵌枚举。源码清单与此原始失败均保留。

功能数据集为新库结构、脚本种子与隔离 ES 索引验证。压力口径采用主文档 8.8 的 100 个 HTTP 并发及 1,000 条 SSE 持续 30 分钟。请求构成、到达速率、活跃生成比例、真实模型预算和容量阈值待测。后续用连接持有时长、连接缓冲字节、回源负载及积压净消化速率校准并冻结。

## 复现

以下 env 文件应只包含系统生成的隔离环境随机密码。配置 ARTE_R0_MYSQL_ROOT_PASSWORD、ARTE_R0_MYSQL_PASSWORD 和 ARTE_R0_ES_PASSWORD。

```sh
docker compose --env-file /path/to/test.env -p arte-015-r0 \
  -f deploy/docker-compose.yml -f deploy/tests/reactive-baseline.compose.yml \
  up -d --build --wait mysql redis elasticsearch
mvn -B -ntp -f backend/pom.xml dependency:tree -Dscope=test
mvn -B -ntp -f backend/pom.xml -Dmaven.test.skip=true clean compile
mvn -B -ntp -f backend/pom.xml -DargLine=-Djava.awt.headless=true test
```

应用账号查询 information_schema 的 TABLES、STATISTICS、KEY_COLUMN_USAGE 并比较种子计数。Redis 检查 PING、INFO server。ES 检查 /_cat/plugins、/_analyze 及真实 mapping 建表。Compose 仅发布回环地址上的随机端口，项目与卷独立。待测容量和全量业务验收按后续阶段的出口判定。
