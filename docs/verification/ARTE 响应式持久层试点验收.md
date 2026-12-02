# ARTE 响应式持久层试点验收

> 当前状态：功能验证通过，本地回退通过，生产放行待验。
>
> 首批验收日期 2026-12-01 · 业务源码基准 `37bb0852b` · 范围为默认工作空间查询、退出工作空间和文章搜索投影

首批试点按 [ARTE 响应式持久层设计](../architecture/ARTE%20响应式持久层设计.md) 验证调用契约、事务一致性和跨存储恢复。评审分别判断试点功能、后续开发范围和生产灰度条件。通过隔离环境的功能用例后，可以在开发或测试环境继续试做同类单表只读查询。生产灰度与全面扩围仍需要目标环境的容量、告警和回退证据。

## 验收环境与覆盖范围

真实服务回归使用 JDK 21、回环地址上的独立 MySQL 8.4.11、Redis 7.4 和 Elasticsearch 9.4.9（含 IK）。目录采样使用 4 个连接、101 个候选，按 100% 和 10% 两种可见比例及 1、8、32 三档并发运行，每组 32 个样本。这里的样本用来比较 SQL 形状和次数。延迟与故障结果适用于此次隔离环境。

**最终定向回归通过 17 个单测和 9 个真实服务集成用例，零失败、零跳过。** 首轮 401 候选回源超过 90 秒的测试等待上限，放宽测试等待时间后复验通过。第二轮未查到满足 `PENDING`、`INDEX_UNAVAILABLE` 及租约清空条件的工作项。测试随后改为按租户、工作空间、投影类型和资源 ID 读取该行，再逐项断言这三个条件，以便失败时判断是哪项状态有偏差。单独复跑和最终整轮回归均通过了索引故障恢复、代次重建和迟到写入。第二轮断言波动的原因尚未定位。

| 操作 | 回归覆盖 | 主要证据 |
| --- | --- | --- |
| 默认工作空间查询 | 浏览及兼容分页正确标记默认空间。缺少偏好时可正常读取目录。另一连接删除偏好时原只读快照仍可见旧结果，下一个快照看到缺失。目录仍按当前授权过滤。 | [目录 SQL 基准](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/WorkspaceDirectoryBaselineTest.java)与 MySQL 目录集成用例。 |
| 退出工作空间 | 负责人被拒绝。成员或空间版本不符返回冲突。同键不同摘要被拒绝，并发重放只得到一份生效结果。空间邀请被撤销，同一主体的租户级邀请仍待处理。强制失败时成员、邀请、空间版本、审计、Outbox 和回执一起回滚。 | MySQL 退出用例和共享成员治理、当前读取、回执及审计用例。 |
| 文章搜索投影 | 正式修订、授权、投影工作项及回执一起提交。索引写入失败后工作项保留并可恢复。新 Worker 接管后旧 Worker 的迟到写入无法覆盖新版确认或索引撤销标记。同版本回放及索引重建通过。查询复核当前权限，回源保留扫描上限和续页语义。 | [MySQL 与 Elasticsearch 集成用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)中的投影、权限与回源断言。 |

工作空间并发命令使用独立事务，投影接管用例在同一测试进程中运行两个 Worker，通过独立领取和可控时钟制造迟到写入。目标部署中的多实例切换、入口流控和依赖故障容量需要单独验证。

## 实现边界评审

- 默认空间读取通过 `WorkspaceDefaultScopeStore` 共用两列映射，目录服务仍控制授权、读事务和分页。这个接口适用于业务语义明确且有多个调用入口的查询。 [查询接口](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/WorkspaceDefaultScopeStore.java) · [目录服务](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcWorkspaceDirectoryService.java)
- 退出命令将成员、邀请和工作空间版本更新的 SQL 集中到模块内的 Store。写服务仍编排鉴权、锁、幂等回执以及审计和 Outbox，同一命令由现有事务执行器管理。后续写操作的拆分成本主要在梳理调用顺序和补足失败、重放与并发证据。 [退出存储实现](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcWorkspaceLeaveStore.java) · [写服务](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcWorkspaceWriteService.java)
- 读取与写入沿用 `Mono` 和 R2DBC。试点未引入通用 CRUD 接口、SQL 框架、依赖或 Schema 变更。文章阶段验证现有异步投影和权限复核，发现故障回源的容量成本需要单独评估。

## 改造前后与回源成本

| 目录浏览实现 | 样本数 | 默认偏好 SQL | 整次浏览的应用 SQL |
| --- | ---: | --- | --- |
| 改造前直接查询 | 192 | 1 条，两列为 `default_tenant_id` 和 `default_workspace_id` | 8 或 10 条 |
| Spring Data R2DBC 对照 | 192 | 1 条、同样两列 | 8 或 10 条 |
| 改造后 `DatabaseClient` | 192 | 1 条、同样两列 | 8 或 10 条 |

Spring Data R2DBC 对照与 `DatabaseClient` 的读取形状、快照及缺失语义一致。保留 `DatabaseClient`，它可在现有依赖下直接表达这条两列查询。兼容分页已通过功能回归。前序对照产物为 `workspace-directory-before-store-browse.json`、`workspace-directory-default-scope-entity-template.json` 和 `workspace-directory-default-scope-final.json`，由对应阶段的测试写入 `backend/arte-app/target`。第 5 步的三次复跑均在 `DROP DATABASE` 清理步骤报出 10 秒等待超时，未生成新 JSON。

| 文章检索场景 | 应用 SQL 实测 | 结果 |
| --- | ---: | --- |
| 单篇命中，索引正常 | 19 条 | 返回授权结果。 |
| 同一单篇命中，索引故障后回源 | 18 条 | 返回相同结果。 |
| 401 个候选均不可见，索引故障后回源 | 828 条 | 含索引尝试时 1 次候选查询和后续 SQL 回源的 8 批。返回空结果及有效续页游标，标记达到扫描上限。 |

计数来自实际执行的应用语句，包含身份校验、索引尝试前的数据库读取、授权及匹配查询。单篇结果对应这组数据的调用形状。401 个候选的样本说明八批上限仍可能带来数百条应用 SQL，故障期间需要把搜索回源和前台关键写入放到同一 MySQL 容量模型内核算。本批保留既有搜索故障响应。影响对外行为的回源策略由所属设计和发布评审决定。

## 第 6 步回归证据补验

目录采样按阶段记录启动、快照检查、采样、产物写入和清理。自动资源关闭会保留主流程异常，并把清理失败附在主异常下。按原时限复跑时，首先在 `ResourceDatabasePopulator` 初始化测试 Schema 时超过 30 秒，随后 `DROP DATABASE` 超过 10 秒，采样尚未开始。测试夹具的 Schema 创建、初始化和清理由 `platform.workspace.baseline.fixture-timeout-seconds` 控制，默认 120 秒，目录请求与扫描预算沿用原值。

调整测试夹具时限后，采样用例通过并完成临时 Schema 清理。本轮 `workspace-directory-s6-browse.json` 共 192 个样本，每个样本均执行一次默认偏好 SQL，仅投影 `default_tenant_id` 和 `default_workspace_id`。整次浏览为 8 或 10 条应用 SQL，与原对照一致。

真实索引故障用例捕获 Worker 领取后的 `RUNNING`、重试次数、令牌和租约。它验证 Worker 发往受阻索引的实际写入收到 HTTP 429，再核对工作项回到 `PENDING`、写入 `INDEX_UNAVAILABLE` 并释放租约。移除索引写入限制后，复核重试完成、错误码和租约清空。对应日志前缀为 `ARTICLE_PROJECTION_RECOVERY`。

本轮定向回归通过 17 个单测和 9 个真实服务集成用例，零失败、零跳过。投影任务实测从 `PENDING` 领取为 `RUNNING`，在真实 HTTP 429 后回到无租约的 `PENDING`，重试进入 `DONE`。领取令牌依次为 1、2、3，失败回写时仍为 2。前次状态断言波动本轮未复现，历史原因仍未确认。迟到写入保护和索引代次重建均通过。401 候选回源再次测得 828 条应用 SQL。

## 第 7 步搜索回源容量与降级

容量用例从真实的文章搜索服务和工作空间改名服务入口发起，不同主体和工作空间共用一个 MySQL 连接池。搜索范围有 401 个当前主体无权阅读的候选，其中一个候选带有可被真实索引命中的陈旧投影。每次成功响应均检查权限、扫描上限和续页游标。写入使用独立的操作键，校验提交回执，并在每档结束后按数据库版本核对未确认提交。

先采只写，然后以相同的数据和写入到达速率比较真实 Elasticsearch 与 HTTP 503 故障。503 由回环 HTTP 端点返回，请求仍经过应用 Elasticsearch 客户端。恢复窗口重新使用真实索引。负载按 1、4、8 个闭环搜索执行单元逐档采集，默认每秒安排一次写入。写入串行提交，延迟和 40 秒请求期限均从计划到达时计算。每档独立保存成功、异常、回源次数、搜索 SQL 和实际完成吞吐。压测池预热 4 个连接，`maxAcquireTime` 配置为 3 秒，每 50 毫秒采样待获取与已借出连接数，同时分别计时搜索和写入获得连接的耗时。成功请求的 P95/P99 采用最邻近秩，样本数较少时接近最大值。

这是单进程服务层对照。生产发布需要以目标环境的资源、峰值与故障模型、写入延迟目标和持续时间复验。依赖超时、Redis 故障、Worker 竞争和多实例流量需要在对应放行场景实测。

主机端口转发的试跑出现 MySQL 握手和 Elasticsearch 健康检查超时。正常索引混合档也出现超时，同账号并发还出现账号行锁等待。最初的每秒 4 次写入试跑在第一个正常混合窗口超时，诊断表采用随后每秒 1 次写入的记录。表中 SQL 包含该档全部已执行的搜索 SQL，吞吐按包含排空的档位总时长计算。

| 诊断档位 | 搜索成功／异常 | 成功搜索 QPS | 搜索 SQL | 写入成功／安排 | 最大连接池排队 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 只写 | 0／0 | 0 | 0 | 10／10 | 0 |
| 正常索引，并发 1 | 0／1 | 0 | 11 | 1／10 | 0 |
| HTTP 503，并发 4 | 2／4 | 0.08 | 1,654 | 0／10 | 3 |
| 正常索引，并发 8 | 359／0 | 30.01 | 26,566 | 0／10 | 5 |
| HTTP 503，并发 8 | 16／12 | 0.32 | 13,258 | 0／10 | 5 |

成功的故障档响应均走 SQL 回源，权限过滤、扫描上限和续页断言通过。只写档写入 P95/P99 均为 1,200 毫秒。主机混合档的写入样本和环境稳定性不足以估算故障对写入 P95/P99 的影响。完整八档原始记录保存在 `backend/arte-app/target/article-search-capacity-s7.json`。

在同一专用 Docker 网络内使用 Elasticsearch 镜像自带的 JVM（`27.0.1.0.3`）执行由 JDK 21 编译的同一个 JUnit 用例，并改用不同主体以减少基准中的账号行锁竞争。以下为正常对照中的部分观测值。

| 同网对照档位 | 搜索成功／异常 | 搜索 P95/P99 | 写入成功／安排 | 写入 P95/P99 | 最大连接池排队 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 只写 | 0／0 | — | 10／10 | 890／890 ms | 0 |
| 正常索引，并发 4 | 143／3 | 332／930 ms | 0／10 | — | 1 |
| 正常索引，并发 8 | 7／5 | 11,989／11,989 ms | 9／10 | 9,863／9,863 ms | 5 |
| 恢复真实索引，并发 4 | 1／4 | 31,662／31,662 ms | 10／10 | 31,190／31,190 ms | 1 |

同网复跑的三个 503 测量档均未向故障端点发出请求，异常发生在依赖匹配前。功能降级证据来自预检和主机试跑的实际 503。两轮的正常混合档均有写入超时或事务创建失败，连接池和账号锁的现有记录不足以解释完整的延迟链路。同网记录保存在 `backend/arte-app/target/article-search-capacity-s7-linux.json`。

两组各八档的请求计数、百分位样本数和连接池采样均已核对。容量用例编译通过，搜索错误响应、目录浏览和工作空间写入副作用的 7 个定向单测通过。主机侧容量用例未通过。同网复跑已取得完整采样，执行器在采样后的恢复复核阶段没有返回最终 JUnit 通过结果。

**本轮功能降级已验证，容量放行未通过。** 目前无法从混合负载证据确定生产回源 QPS、并发上限或写入 P95/P99 的允许增幅。目标等价环境应先取得连续稳定的正常混合负载数据，再以相同写入到达率和热点分布比较故障档，分别记录连接获取、事务执行和锁等待。使用目标业务的写入延迟与错误率预算决定回源限流阈值。

## 第 8 步自动回源控制

第 7 步证明了自动回源会放大 SQL 开销，且正常混合负载仍有写入超时。本步将同一实例的站内自动回源统一放在 SQL 快照之前控制。覆盖关键词索引失败、索引未配置，以及语义组件提供的关键词首屏失败。显式 SQL、原有 SQL 标题检索、公开检索和语义续页沿用各自的入口契约。索引健康时查询仍走索引和当前权限复核，自动回源才使用此预算。

| `arte.article.search.fallback.mode` | 行为 |
| --- | --- |
| `LEGACY`（默认） | 沿用原有自动回源行为，供兼容和实例回退。 |
| `REJECT` | 自动回源分支直接返回 `503 INDEX_NOT_READY`。可在尚未确定回源预算的发布批次中显式选择。 |
| `LIMITED` | 需同时填写正数 `concurrency` 和正时长 `interval`。两者分别限制在途回源数和相邻两次启动的最小间隔，任一耗尽都立即返回 `503 INDEX_NOT_READY`。 |

准入发生在开启回源快照之前，拒绝也会保留此前索引尝试所需的身份和候选读取。控制器立即沿用现有 503 错误契约，客户端自行决定何时重试。许可覆盖整个回源事务。客户端取消只终止对响应的等待，已获准的有界查询继续到事务终止后释放许可，避免利用反复断开叠加在途回源。权限复核和扫描上限继续适用于获准请求。

开关随实例启动生效。限额是单实例预算，按最大同时在线实例数和滚动发布额外实例计算总量。若有 `N` 个限额实例，每实例最多 `C` 个在途回源，启动间隔为 `T` 秒，则持续速率预算最高约为 `N/T` 次每秒，在途上界为 `N×C`，并计入同一主库上的其他读写。混部期间单独统计仍按 `LEGACY` 接流的实例，全量限额预算在 `LIMITED` 和 `REJECT` 覆盖所有接流实例后生效。发布仍需确认实测预算、超限响应、告警和回退。

拒绝会按实例节流记录 `ARTICLE_SEARCH_FALLBACK_REJECTED` 和累计拒绝量，原因分为 `disabled`、`rate` 和 `concurrency`。在 `LIMITED` 或 `REJECT` 模式下，部署提供唯一或主用 `MeterRegistry` 时，上报 `arte.article.search.fallback.admitted`、`arte.article.search.fallback.rejected` 和 `arte.article.search.fallback.inflight`。接入目标告警时用拒绝持续增长和关键写入超预算联合判断，并分别演练索引恢复与告警送达。索引恢复后请求自动回到索引分支。

本轮通过 24 个定向单测和 2 个真实 MySQL 集成用例。单篇命中夹具中，获准回源执行 18 条应用 SQL，超限只执行了 8 条索引前置 SQL，且未执行 SQL 关键词匹配。索引故障由测试注入，同一额度耗尽时切回健康索引分支仍返回授权结果。兼容模式下，401 个不可见候选的回源再次测得 828 条应用 SQL。两份 Compose 均验证了配置透传。此轮验证了控制行为、日志和指标注册，生产写入延迟、限额取值及告警送达仍需在目标环境确认。

## 第 9 步多实例灰度与回退

演练以试点改造前的 `16e0b75ae` 为回退包，以第 8 步的 `53696c450` 为灰度包。两份源码分别归档，以 JDK 21 构建 Spring Boot 应用包。两版安装脚本无差异，实例共用一套隔离 MySQL、Redis 和 Elasticsearch。单一 HTTP 入口按测试请求头定向分流，摘流后将请求全部交给旧实例。灰度实例以 `REJECT` 启动，旧包走原有自动回源。

| 应用包 | SHA-256 |
| --- | --- |
| 回退包 `16e0b75ae` | `6e0702f919e2629cd6bf000762ee65cf84091a0bd73a5b79cabd30a85e528817` |
| 灰度包 `53696c450` | `53e3e63819fe03d0d6d57c2776bdf8dcc3c2998f2e99c7a98bc9ecf987c0f37a` |

2026-12-01 的隔离演练中，两版应用均完成启动，各自通过 HTTP 初始化一个个人工作空间。通过主机映射端口访问依赖时，首次目录请求及其八次复验均在业务控制器之前返回 `503 PLATFORM_AUTHORITY_UNAVAILABLE`。依赖日志显示，权限查询期间部分 MySQL 往返已用时数秒。

将原包迁入同一专用容器网络后，两版均能返回公钥就绪探针。使用容器镜像自带的 JVM `27.0.1.0.3` 运行，测试期间观测到 Docker DNS 对 Redis 的 UDP 和 TCP 解析均超时。为三个本轮容器配置专用内部地址映射后，入口能收到登录响应，其中一次响应为 `FAIL_AUTH`，服务端对应日志为 `CannotCreateTransactionException`。一次从主机新建 JDBC 连接并执行 `SELECT 1` 的诊断共耗时 23.39 秒，该值包含连接建立时间。

| 验收项 | 本轮结果 |
| --- | --- |
| 两版独立构建、启动和共享 Schema | 通过。两份原包分别初始化个人工作空间。 |
| 混部目录、跨实例同键并发 | 受阻。目录请求未完成，未进入并发写入用例。 |
| 索引故障下的两版降级、摘流和旧版接管 | 未执行。 |
| 原回执重放、Outbox 和投影接管 | 未执行。 |

**2026-12-01 首次演练未通过。** 本轮隔离容器、网络和一次性数据卷已删除，诊断摘要保存在 `backend/arte-app/target/reactive-canary-s9.json`。第 11 步记录本地复跑的结果与剩余放行条件。

复跑按以下顺序核对结果。两版沿用同一套测试会话和索引游标密钥。每条写命令保存原请求体、操作键与回执，用三者核对回退后的重放。

1. 两版同时接流，比较同一账号的工作空间列表和默认标记。向两个实际实例并发提交相同的 `renameWorkspace` 请求，核对同一操作 ID、一次业务版本递增、一条回执、一条审计和一条 Outbox。
2. 分别从两版执行同一文章索引查询。在 Elasticsearch HTTP 代理对搜索和批写返回 503 后，核对灰度实例的 `INDEX_NOT_READY`、旧实例的 SQL 回源，以及灰度实例新建文章留下的持久化投影工作项。
3. 令入口代理在读完灰度实例的 `leaveWorkspace` 成功回执后断开客户端连接。摘除灰度实例，以原键原请求在旧实例重试并比对回执。另以同键不同请求验证冲突响应，核对成员撤销、可见目录、邀请范围、审计和 Outbox。
4. 启动新的旧版实例接流。保留 MySQL、Redis 和 Elasticsearch，开启旧版 Outbox 发布，移除对索引的故障注入。核对积压投影的源版本、应用版本、领取代次和租约，核对 Redis 发布确认状态，再通过旧版检索和原键重放读取灰度实例此前提交的文章。

## 第 10 步小流量灰度与扩围评审

**功能验证通过，本地回退通过，终态投影恢复专项通过，生产放行待验。** S14 完成隔离公网入口的 30 分钟试点、摘流、写入对账和 Redis 恢复。修复后，以专用回退版接流和修复版备用 Worker 的组合完成持续 503 复验，从 Elasticsearch 恢复到索引可见性核对耗时 31.653 秒。值班告警送达和七牛实环境均标为待验收，本轮暂不处理。[多实例-10 实测记录](ARTE%20响应式持久层改造任务清单.md#多实例-10-本地容量观测与入口摘流验收) · [S14 终态投影恢复复验](#s14-elasticsearch-终态投影恢复复验)

| 放行项 | 本批次证据与缺口 |
| --- | --- |
| 流量分配与业务就绪 | 使用仓库示例环境成功渲染标准和外置依赖两份 Compose。两者各定义一个后端服务，前端都指向一个后端上游，配置未提供新旧版本的独立分流和摘流。后端健康检查调用公开公钥接口。第 9 步出现该探针通过而受保护请求失败的情况，接流前还需验证登录、鉴权和默认空间查询。 |
| 写入一致性与回退 | S14 在公网入口核对两版请求分配，实际停止候选，回退版继续写入并按原键返回同一回执。测试库对账回执、审计、Outbox 和文章投影。 |
| 正常与故障容量 | S14 以每秒 2 写、4 查完成最终 30 分钟正常窗口。持续故障期间关键写入、降级返回和 Redis 恢复达标。最终轮发现混部故障窗口客户端调度超预算，以及耗尽重试的终态投影滞留。修复后在云端专项清空全部 200 条待恢复投影，满足 60 秒门槛。正式发布组合和入口容量仍需复核。 |
| 可观测性和发布安全 | S14 记录按版本请求和回源拒绝计数，云端测试接收器收到告警触发及恢复。正式 AMD64 镜像为 0 项严重和 0 项高危。生产入站追踪配置仍需核对，正式值班告警送达标为待验收，本轮暂不处理。 |

[标准 Compose](../../deploy/docker-compose.yml) · [外置依赖 Compose](../../deploy/docker-compose.external.yml) · [前端代理配置](../../deploy/frontend/nginx.conf.template) · [镜像发布流程](../../.github/workflows/docker-publish.yml)

| 范围 | 评审决定 |
| --- | --- |
| 同类单表只读查询 | 可在开发或测试环境继续单项试验。候选需有固定租户和资源谓词、明确投影，并能与既有 SQL 比对语义、往返次数和授权结果。 |
| 退出工作空间及其他事务写入 | 暂缓生产扩围。已有本地跨版本原键重放和回退接管证据，后续每条命令仍需核对事务、副作用和重放授权，并在进入生产前验收目标环境。 |
| 搜索回源、跨存储投影和跨模块迁移 | 暂缓扩围。回源需满足正常和故障下的写入预算，投影需核对积压恢复和旧 Worker 的延迟写入防护。AI 受理、预算与执行记录继续独立评审。 |

具备目标或明确等价环境后，先验证业务就绪、容量、告警和第 9 步回退，再让可单独摘流的灰度实例接收限定用户组的请求。发布记录应填写新旧包或镜像摘要、用户组或流量上限、比较窗口及实测阈值。按同一口径比较两版的请求量、延迟、业务错误率、关键写入、回源、连接池等待和异步积压。达到停止阈值，或发现越权、已确认写入丢失、旧投影覆盖新版本时，立即摘流并对账。扩大范围须依据已完成观察窗口的数据。

### 目标环境放行复验记录

2026-12-02 完成本地制品预检。候选包 `49791e3cb` 与专用回退包 `9c63a9257` 的 SHA-256 分别匹配多实例-07 的已知摘要，两版 Schema 来源无差异。通过[制品预检脚本](../../deploy/tests/reactive-baseline/release-artifact-preflight.py) 传入两版 JAR、源提交和来自发布记录的校验摘要，保存 JSON。制品配对用于本地复跑。当前状态为**功能验证通过，本地回退通过，生产放行待验**。

包含附件对象 Worker 事务边界改造的候选包新增了 `arte_article_attachment_storage_lease`。应为实际发布制品复验 AC3 DDL 安装、兼容读写和对象 Worker 切换顺序。[附件存储部署要求](../../backend/arte-article/AC3.md)

| 顺序 | 目标环境执行项 | 验收记录须填写 |
| --- | --- | --- |
| 1 | 确认实际候选、回退制品与上线范围，复验 Schema 兼容和依赖安全。 | 候选及回退镜像摘要、对应源码、MySQL 初始化或迁移记录、SBOM 和漏洞处置结论。 |
| 2 | 验证候选和回退池的业务就绪、正常及降级容量。分别注入 Elasticsearch 与 Redis 故障。 | 登录、鉴权、默认工作空间结果。两池合计连接上限与预留、请求和热点分布、写入延迟与错误率、回源及连接池等待、积压追平、数据恢复点和预计恢复时间。填写实测预算与停线阈值。 |
| 3 | 在实际入口按版分流，模拟故障并演练摘流、原键重放和恢复。验证监控与值班通知。 | 分流上限、接流和摘流时间、两版请求计数、故障告警及恢复送达记录、关键写入回执、审计、Outbox 与索引对账。 |
| 4 | 通过前述验收后，接入限定用户组，观察一个约定窗口再评审。 | 观察开始与结束时间、用户组或流量上限、两版对照数据、停线或扩围决定及负责人。 |

若实际制品的 Schema 有差异，补记新增、回填、校验、读写切换和收缩的顺序及混部兼容证据。放行签字记录使用实际目标环境数据。

#### 云主机隔离环境复验

- 2026-12-02 在用户提供的 Linux x86_64 云主机验证免密 SSH、Docker 和 Compose。主机有 4 核、约 7.5 GiB 内存。本轮在 `macTest` 下使用独立 Compose、回环入口及一次性 MySQL、Redis 和 Elasticsearch 数据卷。故障由验收代理注入，仅作用于该项目。
- 候选 `109f38f3a` 与专用回退包 `9c63a9257` 在远端分别核对 SHA-256。以回退版脚本建库，再应用候选 AC3 DDL，确认 `arte_article_attachment_storage_lease` 从无到有。两个版本在迁移后的 Schema 上通过登录、鉴权、共享会话、默认空间读取及索引查询。
- 独立 Elasticsearch 的首次配置只包含 IK 插件目录，日志显示批次 HTTP 200 内含词典缺失引发的单项 500。补齐 `config/analysis-ik` 后，以真实写入和搜索确认索引就绪。验收需执行索引读写，容器健康和插件列表仅作为启动信号。
- 隔离入口持续 13.576 秒向索引搜索和批写注入 HTTP 503。候选版与回退版都返回 `503 INDEX_NOT_READY`。候选版提交退出工作空间后客户端断连，切换入口后 0.113 秒取得原回执，原键异参返回 409。停止候选容器后，回退包仍能提交并重放改名，同时重放候选版文章创建。解除故障后 10.601 秒恢复索引查询，投影进入 `DONE`，改名和退出的 Outbox 均完成确认。
- 容量探针按每秒 4 写、8 查运行时，正常窗口触及测试驱动 24 个在途请求上限，该档未通过。以相同容器限制复跑每秒 1 写、2 查。正常混部、索引故障混部、故障时仅回退版接流和恢复四个窗口各 15 秒，共确认 60 笔文章写入、120 次搜索。两段故障窗口的 60 次搜索全部按契约返回 503，回源放行计数为 0。
- 每实例 R2DBC 连接上限为 8，混部窗口末 MySQL 观测到 17 条连接，池等待的 100 ms 采样峰值为 0。正常窗口写入和搜索 p99 分别为 122 ms 和 157 ms，样本量分别为 15 和 30。解除索引故障时有 31 条待处理投影，17.663 秒完成对账。测试接收器收到告警触发与恢复通知。数据用于本次资源限制和合成负载的复验，生产写入预算仍待确认。容量证据为 `backend/arte-app/target/s13-cloud-release-capacity.json`。
- 独立 Redis 暂停处理命令 9.5 秒。在线身份、工作空间读取和改名约 4.01 秒返回 `503 PLATFORM_AUTHORITY_UNAVAILABLE`，期间未写入命令记录。Redis 恢复后，原键只提交一次改名，重放返回原回执。首轮的 Outbox 确认超过 20 秒观察窗，随后查到已确认。复跑从恢复后发出改名到观察到 Outbox 确认为 31.539 秒。目标环境需按实际异步积压预算评估该时延。
- 脱敏证据为 `backend/arte-app/target/s13-cloud-release-cutover.json`。本次 AC3 证据覆盖 DDL 安装和两版兼容启动。实际发布批次仍需核验对象 Worker 的暂停与恢复顺序、生产分流入口、值班告警通道及镜像安全检查。
- 复验完成后清理了专用容器、网络、数据卷和远端工作子目录。清理后检查既有 Nginx 与 Elasticsearch 容器均在线，Elasticsearch 回环接口仍返回预期的未认证响应。

#### 生产放行预演与暂行预算

2026-12-02 复用云主机上的 Nginx 容器，临时新增只监听回环地址的验收入口。候选 `109f38f3a` 和专用回退 `9c63a9257` 分别封装为云主机本地镜像，并核对镜像内 JAR 的 SHA-256。预演镜像基于主机现有的后端运行镜像。仓库 `git pull --ff-only` 后仍为 `2637ed8c`。制品来源、镜像 ID 和 JAR 摘要见 `backend/arte-app/target/s13-release-artifact-manifest.json`。

| 检查项 | 本轮暂行预算 | 实测 |
| --- | --- | --- |
| 客户端调度 | 从每秒 1 写 2 查逐档升至 4 写 8 查，开始延迟 p99 ≤ 100 ms | 共六个 15 秒窗口，最高调度 p99 为 6.190 ms，峰值 4 个在途请求 |
| 请求与对账 | 写入 p99 ≤ 600 ms，搜索 p99 ≤ 750 ms，意外状态和未对账写入均为 0 | 正常 4 写 8 查时 HTTP 写入和搜索 p99 为 177.046 ms 和 216.637 ms，Nginx 上游对应 176 ms 和 215 ms。六个窗口 285 笔写入全部对账，索引故障窗口 240 次搜索均返回预期的 503 |
| 连接及锁 | 每实例 8 条，窗口末 MySQL 连接 ≤ 24，池等待采样峰值 ≤ 2 | 窗口末最大 9 条，池等待 100 ms 采样峰值 1。受控竞争观测到一次 MySQL 行锁等待 |
| 摘流与恢复 | 摘流就绪 ≤ 5 秒，索引及 Outbox 恢复各 ≤ 60 秒 | Nginx 0.312 秒进入仅回退版接流，停止候选后原键重放取得相同回执。122 条待处理投影在解除故障后 24.347 秒完成对账。Outbox 恢复由 Redis 专项计时 |
| 告警 | 故障触发和恢复分别有记录 | 回环接收器各记录一次触发和恢复。按本轮范围将告警留在测试记录中 |

暂行预算适用于本次容器资源限制和合成样本。实际生产预算还需要结合用户负载与恢复目标确认。复跑使用 [现有 Nginx 验收脚本](../../deploy/tests/reactive-baseline/nginx-release-preflight.py) 和 [容量采样器](../../deploy/tests/reactive-baseline/CapacityTelemetryFixture.java)，验收退出时清除自身配置并比较现有 Nginx 配置摘要。证据为 `backend/arte-app/target/s13-release-nginx-capacity.json`。

- **附件对象 Worker 双向切换通过。** 给合成租户和空间开通附件创建后，在共享本地对象适配器上依次运行旧版、候选版和回退版。切换前核对待转交附件的重试状态已提交且无有效领取，停止旧容器后才启动对端。两端各接回一件待重试附件，并读取对端此前成功迁移的附件。原完成键均重放同一回执，最终仍为四个对象，每个成功路径各写一次，两个故障路径各在原对象键上写两次。实际七牛接入按本轮范围保留待验。
- **Redis 恢复满足暂行预算。** Redis 短时暂停时，在线身份、空间读取及改名约 4 秒返回 503，故障期间无命令写入。恢复后原键只提交一次改名，重放返回原回执，从恢复后发出改名到观察到 Outbox 确认为 32.030 秒。Worker 与 Redis 证据为 `backend/arte-app/target/s13-release-worker-and-redis.json`。
- **制品安全门禁待处置。** 使用 [Trivy 官方发行版](https://github.com/aquasecurity/trivy/releases/tag/v0.76.2) 和校验过的漏洞库离线匹配两份镜像的 Ubuntu 24.04 系统包及各 201 个 Java 应用包组件。每份制品均发现 2 项严重、4 项高危、10 项中危 Java 依赖发现，系统包为 55 项中危、15 项低危。Java 严重发现均涉及 `bcprov-jdk18on:1.77`，两份镜像的 `/app/bootstrap` 同时含有该版本。高危发现还涉及 Hutool 和 Jsoup。实际调用可达性、修复制品及复扫结论待安全专项处理。SBOM 与扫描明细见 `backend/arte-app/target/s13-release-security-summary.json`。[CVE-2025-14813](https://nvd.nist.gov/vuln/detail/CVE-2025-14813) · [厂商 CVE-2026-8763 公告](https://github.com/bcgit/bc-java/wiki/CVE%E2%80%902026%E2%80%908763)
- **放行决定**为隔离预演功能门禁通过、安全门禁待处置、生产放行待验。后续需确认正式制品、安全处置、生产预算、值班告警方式和获准接流的用户组。
- 预演后清理了两份临时镜像、专用容器、网络、数据卷和工作子目录。已有 Nginx 配置的摘要核对通过，Nginx 与 Elasticsearch 均在线。

#### 高危 Java 依赖整改复验

- 候选源码 `0fef01d82` 将 Bouncy Castle 统一为 `1.87`，Hutool 统一为 `5.8.48`，jsoup 更新到 `1.23.2`。jsoup `1.24.1` 移除了资讯抓取当前使用的 HTTPS 接口，`1.23.2` 覆盖本轮告警的修复版本并保留调用契约。[Bouncy Castle 1.87](https://www.bouncycastle.org/resources/new-release-bouncy-castle-java-1-87/) · [Hutool 发行记录](https://github.com/chinabugotech/hutool/releases) · [jsoup 1.23.2](https://jsoup.org/news/release-1.23.2) · [jsoup API 变更](https://jsoup.org/apidocs/deprecated-list)
- 在专用回退基线 `9c63a9257` 上应用同一依赖及镜像构建补丁，得到本地分支 `codex/s13-secure-rollback` 的 `a4fc9ab20`。两版均从各自构建的应用包提取 Bouncy Castle 到镜像启动目录，核对镜像内外 JAR 摘要、启动与应用的 Provider 字节一致，并验证两份本机 ARM64 验收镜像可原样读写既有合成 SM2、JWT 启动凭据。
- 两版各通过 32 项 Maven 专项测试，36 项外部资讯测试按既有开关跳过。回环 HTTPS 页面另外通过实际抓取和字段解析。两版共享一次性 MySQL 与 Redis，通过同会话固定修订互读与撤权、幂等重放、版本竞争和副作用对账。
- 使用放行预演同一份 Trivy 漏洞库复扫两份应用包，各识别 201 个 Java 组件。原有 2 项严重、4 项高危发现均消除，两份制品均无新增严重、高危发现。各剩 1 项中危，涉及 `io.opentelemetry:opentelemetry-api`。复扫汇总和回归证明分别为 `backend/arte-app/target/s13-dependency-fix-security-summary.json`、`backend/arte-app/target/s13-dependency-fix-regression.json`。正式发布需从上述两份源码构建目标架构镜像并复扫，然后按既定流程评审小流量接入。

#### 正式 AMD64 镜像构建与复扫

- 2026-12-02 在云主机 x86_64 上核对两份源码归档的 SHA-256，分别从 `0fef01d82` 和 `a4fc9ab20` 使用仓库正式 Dockerfile 原生构建。两份镜像的 Jar、启动目录 Provider、AMD64 平台清单摘要、镜像索引摘要及 Maven、Temurin 基础镜像摘要均有记录。镜像保留在云主机本地，标签分别为 `arte-s13-release-candidate:0fef01d82` 和 `arte-s13-release-rollback:a4fc9ab20`。
- 从每份实际镜像提取应用包和启动目录，确认唯一外置 Provider 为 `bcprov-jdk18on-1.87.jar`，字节与应用包内相同。分别复扫各 201 个 Java 组件和实际 Ubuntu 24.04 系统包。两版均为 0 项严重、0 项高危，Java 各有 1 项中危，系统包各有 55 项中危、15 项低危。制品记录、CycloneDX SBOM 和扫描明细在 `backend/arte-app/target/s13-amd64-release/`。
- 剩余 Java 中危 `CVE-2026-118259` 命中 Elasticsearch Java 客户端传递引入的 `opentelemetry-api:1.62.0`。应用现有源码及构建装配中未发现入站 W3C Trace Context 提取或内置 OpenTelemetry Agent。正式接流时仍需核对实际挂载和 JVM 启动参数，若部署启用入站追踪提取，应先升级到已修复版本并复扫。[OpenTelemetry 厂商公告](https://github.com/open-telemetry/opentelemetry-java/security/advisories/GHSA-ccrj-gw8r-854m)

#### 正式 AMD64 镜像运行复验

2026-12-02 在云主机的隔离 Compose 环境，使用现有 Nginx 的临时回环入口验证两份正式镜像。两版均使用镜像自带的 `/app/docker-entrypoint.sh` 启动。本轮 JVM 启动参数未携带 `-javaagent`。在专用回退版 Schema 上先应用候选 AC3 追加表，两版随后均通过真实登录、共享会话和受保护范围读取。

| 正式制品 | AMD64 平台清单 SHA-256 |
| --- | --- |
| `arte-s13-release-candidate:0fef01d82` | `6bf18242b79a6f1e389fee152574ec4347d3454119f2406e01b6cc3126ed58d3` |
| `arte-s13-release-rollback:a4fc9ab20` | `0a2a5da3490539dc4aa3beb74eefceb0fd52c4b0e39c470db39480c1a9a7a049` |

- **冷启动观测。** 首轮在分块索引刚创建时收到 Elasticsearch 503，受保护搜索返回 `503 INDEX_NOT_READY`。等待主分片就绪后的第二轮完成故障和恢复对账，但首档只有 15 笔写入，p99 为 684.019 ms，超出 600 ms 暂行预算。第三轮先重启双实例。候选与回退的首笔就绪写入分别为 2747.133 ms、1631.609 ms，之后两版各连续两次通过写入 ≤ 600 ms、索引可见查询 ≤ 750 ms。接流门槛应同时检查主分片和两版受保护写入、搜索，保留前两轮的失败记录。
- **热身后容量与摘流通过。** 沿用原暂行预算完成六个 15 秒窗口，最高每秒 4 写、8 查。正常窗口写入和搜索 p99 分别为 240.429 ms、172.999 ms，各窗口最高为 484.108 ms、651.885 ms。最大客户端调度 p99 为 6.784 ms，单实例池上限为 8，窗口末 MySQL 最大连接数为 9，池等待采样峰值为 1。Nginx 在 0.280 秒进入仅回退版接流。索引持续故障期间 240 次搜索均为预期 503，SQL 回源接纳为 0，285 笔文章写入全部对账，候选原键在回退版重放同一回执。解除故障后 120 条待处理投影在 25.129 秒内完成对账。回环接收器各记录一次告警触发和恢复。
- **附件对象 Worker 双向切换通过。** 在共享本地对象适配器上，确认切换时活跃领取为 0，停止原实例后由对端接手。两版分别接回对端一笔待重试附件，均能读取对端已有对象，完成请求以原键重放原回执。最终对账四个对象，其中两条重试路径各在原对象键上传两次。实际七牛服务验收按本轮范围跳过。
- **Redis 故障恢复通过。** 隔离 Redis 暂停时，在线身份、工作空间读取和改名均约 4.01 秒返回 `503 PLATFORM_AUTHORITY_UNAVAILABLE`，期间没有成功写入。恢复后原键发出的改名只提交一次，后续重放返回原回执。从恢复后发出改名到 Outbox 确认为 31.887 秒，满足 60 秒暂行预算。

第三轮数据支持本次隔离环境的短时暂行预算。生产放行待验，实际入口分流、持续容量、值班告警和试点范围留待放行评审。本轮只使用回环入口和合成数据。两份正式镜像保留在云主机本地，专用容器、网络、数据卷、临时 Nginx 配置和工作子目录均已清理。原有 Nginx 和 Elasticsearch 继续运行。镜像清单、冷启动记录、受保护就绪、第三轮容量、附件接管和 Redis 恢复证据见 `backend/arte-app/target/s13-amd64-release/`。

### S14 本地单节点收口

2026-12-02 从已提交源码 `f36994c1e` 构建本地候选。该提交的 `backend` 和 `deploy` 文件树与正式 AMD64 候选源码 `0fef01d82` 一致。在 JDK 21 和独立 Docker 项目的 MySQL 8.4、Redis 7.4、Elasticsearch 9.4.9 + IK 上验证。候选 `arte-app-boot.jar` 的 SHA-256 为 `8ae1917d527ce4420269cea51882a1e56f42f01f72acf35ec2df60e86ca8b1b5`。

- 四模块主回归共 1,186 项通过、46 项按条件跳过，零失败、零错误。另启用真实依赖专项，文章全文及语义索引、成员邀请 Schema 和 TOOL MySQL 迁移合计 7 项通过。主回归包含 7 项定向真实 MySQL 和 8 项真实 Redis 用例，覆盖事务、回执、附件 Worker 重试与围栏、预算和会话。
- Docker 初始化与外置初始化得到相同的 175 张表、1,347 个列定义和 864 条索引列定义。实际候选 JAR 通过 6 个持久格式 HTTP 用例，以及 13 个会话搜索 HTTP 用例，覆盖原键回执、主体隔离、分页、标题重投影和历史锚点。
- 会话搜索首轮沿用 S13 候选参数，有一条标题改名耗时 30.160 秒。调整本地候选参数为 `tick=100ms`、`idle-max=100ms`、`work-per-tick=40`，扫描批次继续为 20，连接池上限继续为 8。按原固定语料和 30 秒判据连续复跑两轮。每轮 10 条用户消息、10 条助手耐久回复和 10 条标题改名全部达标。两轮均完成 1,132 条索引回填、74 条前五命中和 93 次定位，回填分别耗时 94.632 秒和 90.403 秒。

| 会话搜索复验轮次 | 用户消息 P95 | 助手回复 P95 | 标题改名 P95 |
| --- | ---: | ---: | ---: |
| 首轮 `100ms / 250ms / 20` | 29.039 秒 | 1.706 秒 | 30.160 秒 |
| 调整后第一轮 | 29.527 秒 | 1.669 秒 | 28.483 秒 |
| 调整后第二轮 | 28.062 秒 | 1.133 秒 | 28.078 秒 |

各类型每轮 10 个样本，最近秩 P95 等于该类最大值。固定语料验证使用候选源码编译后的类，抽取并核对 JAR 内搜索核心类的字节一致。实际打包入口另读取运行时属性并通过 HTTP 用例。扫描参数作为本地候选显式配置，待用目标规模复验可见性及容量。

候选 JAR、`search-config.json`、`acceptance.json`、三轮搜索报告和运行时绑定证据保存在 `backend/arte-app/target/s14-single-node/`。本轮专用容器、网络和数据卷已清理。当前为本地单节点收口通过，多实例剩余用例及云服务器真实环境验收留待后续阶段。

### S14 本地多实例集中验收

2026-12-02 在本机 Docker 专用项目复验多实例-01 至 11。业务场景使用两个独立的回环 JVM，共用该场景的 MySQL、Redis 及需要的 Elasticsearch。复用单节点已核验的候选 `f36994c1e`。混部场景使用专用回退 `a4fc9ab20`，核对两份实际 JAR 摘要后启动。会话搜索沿用单节点候选的 `100ms / 100ms / 40` 配置。

| 编号 | 验收结果 |
| --- | --- |
| 01 当前读取与撤权 | 工作空间成员撤权、摘要和便笺权限、文章草稿、固定历史、回收站隐藏、导出状态和下载均在另一实例即时复核。成员失去目标授权后，原会话及对照资源仍可用。 |
| 02 断连与原键重放 | 工作空间改名、偏好和文章正式修订在成功提交后断开响应，另一实例以原键返回同一回执。同键不同请求冲突，MySQL 对账各命令的回执和一次业务变更。 |
| 03 锁与版本竞争 | 工作空间父行观测到两条等待，偏好观测到一条等待。不同键竞争同一版本分别得到一次 200 和一次 409。文章只增加一版，失败命令没有留下回执。成员撤权按预期推进版本和授权纪元，保留成员代次。 |
| 04 Redis、会话和游标 | 目录游标跨实例续读顺序一致，撤权后过滤目标，过期返回 410。Redis 暂停时受保护查询和命令重放约 4.01 秒返回 503，恢复后原回执、缓存回填和单会话退出均通过。三轮各八个并发回填请求，每轮实际查库一次。 |
| 05 Outbox 与 Worker | 工作空间 Outbox 先投递后丢失确认，接管后两次投递共享相同事件 ID 和载荷，新领取确认成功，旧领取的迟到确认被拒绝。AI 外发后恢复为 `UNKNOWN`，预算保持待对账。文章投影、导出、对象和空间关闭的接管与围栏通过，空 Outbox 专项验证下游失败重试。 |
| 06 搜索降级和恢复 | Elasticsearch 持续 503 时，文章检索按 `REJECT` 拒绝回源，会话检索返回 `205048`，当前 MySQL 元数据仍可读取。停止 A 后，B 恢复会话索引并检出最新标题，实测 1.620 秒，文章索引恢复到最新版本。 |
| 07 新旧持久格式 | 候选与专用回退验证双向目录游标、工作空间和会话原键回执、文章修订互读。候选在索引故障中停止后，回退版可重放已提交写入并接续索引。 |
| 08 对象和外部副作用 | 本地对象适配器通过同键接管、分片读回失败和退役删除重试。导出下载断连后，从另一实例获取同一作业的完整文件，摘要一致。真实 ModelScope 只读调用及回环 MCP 外发后中断另有对账。 |
| 09 权限、凭据和发布 | 文章授权、匿名链接和发布的撤回、模型凭据撤销、助手按固定版本执行及撤权通过。账户停用后另一实例拒绝原会话。两个独立应用上下文共享真实 MySQL，审批时重查资格，403 后保持待审状态且无领域写入。 |
| 10 本地容量及摘流 | 4 写/秒、8 查/秒的正常、混部故障、仅回退和恢复窗口各 15 秒，240 笔写入全部对账，故障窗口的 240 次搜索均返回约定 503，回源接纳为 0。 |
| 11 SSE 与耐久事件 | 从 A 断开后在 B 按原序号续读，72 条积压事件与六页 HTTP 耐久结果一致。Redis 实时预览不推进游标，撤权后新请求被拒绝，已打开连接关闭且未收到下一条事件。 |

真实 ModelScope 路径中，A 领取后在外发前退出，B 等自然租约到期后获得代次 2，完成一次实际只读检索。原键重放返回同一执行 ID 和结果，数据库只有一次尝试、一条结果及零预算预留。另用回环 MCP 服务在实际收到 `tools/call` 后扣留响应并终止 A。约 119.797 秒后，B 将该调用恢复为 `UNKNOWN`。原键仍关联同一执行 ID，回环服务只收到一次请求，数据库保留一次尝试和零结果。

本地容量从两版通过受保护写入和搜索热身后开始计时。各窗口最高写入 p99 为 53.797 ms，搜索 p99 为 53.279 ms。每实例连接上限 8，窗口末 MySQL 最大连接数 17，池等待采样峰值 0。解除故障后 124 条待处理投影在 23.521 秒内完成对账。回环接收器记录了告警触发和恢复。实际部署的持续容量、入口摘流、告警送达及外网出口仍按目标环境验收。

本轮覆盖 25 组验收，包含 11 项真实存储专项。各组结果及制品摘要在 `backend/arte-app/target/s14-multi-instance/acceptance.json` 和同目录的场景报告中。专用进程、容器、网络和数据卷均已清理。本地对象适配器通过，七牛实环境按本轮约定跳过。当前为本地多实例验收通过，下一阶段是云服务器真实环境验收，生产放行待验。

### S14 云服务器真实入口验收

2026 年 12 月 2–3 日在用户提供的 4 核、约 7.5 GiB 内存 AMD64 云主机复验，使用现有 Nginx 和公网 8000 的临时 TLS 入口。应用和数据依赖使用本轮专用 Compose、合成账号及一次性数据卷。公网监听绑定云主机业务网卡，同一 Nginx 服务块提供同机压测入口。会话搜索沿用 S14 的 `100ms / 100ms / 40` 参数。

- 正式候选 `arte-s13-release-candidate:0fef01d82` 和专用回退 `arte-s13-release-rollback:a4fc9ab20` 的实际镜像 ID 与制品清单一致。两版使用默认 `/app/docker-entrypoint.sh`，启动参数未加载 Java Agent。沿用同一摘要的 2026-12-02 扫描结果，系统包与 Java 依赖均为 0 项严重、0 项高危。Java 各有 1 项 OpenTelemetry 中危，正式部署仍需核对实际入站追踪配置。[正式制品平台摘要](#正式-amd64-镜像运行复验)
- 在回退版 Schema 应用候选 AC3 追加表后，两版通过真实登录、共享会话、默认空间和受保护读写。启用 AI 时使用隔离库的 SM4 密钥。两版并行启动曾因共用可写密钥目录争用 `security.properties.tmp`，改用独立可写目录并注入相同密钥后通过。公网探针和压测分别使用独立账号，避免同账号新登录替换另一条链路的会话。
- 从云主机外验证 TLS 1.3。缺少验收令牌和错误令牌返回 403，未开放路径返回 404，外部访问告警路径返回 403。合成账号在实际公网 TLS 入口登录，混部时两版各服务三次受保护读取。候选提交改名、回退版按原键返回同一回执。候选实际停止后，公网读取和原键回执均由回退版返回。
- 同机经这组 Nginx TLS 入口发压。两版先通过连续两次受保护文章写入与检索的热身，再分档升至每秒 4 写、8 查。五分钟正常窗口完成 1,200 笔文章写入、2,400 次搜索，写入和搜索 p99 分别为 179.866 ms、182.412 ms。公网功能探针另观测到一笔改名耗时 654.189 ms，持续窗口的延迟统计采用同机发压口径。
- 首轮回退配额为 0.85 核。正常、两个 45 秒故障窗口及 90 秒恢复窗口和分档合计 1,965 笔文章写入全部对账。720 次故障搜索均返回预期 503，回源接纳为 0。Nginx 切至仅回退版耗时 0.404 秒，Redis 恢复后 Outbox 在 31.997 秒确认。370 条待处理投影在 63.154 秒完成对账，超过 60 秒预算。回退容器的 cgroup 采样观察到 CPU 节流，文章投影使用固定的领取上限、3 秒轮询和失败退避。
- 仅将回退配额提高到 1.25 核后按原负载复跑。正常窗口写入和搜索 p99 为 144.191 ms、138.828 ms，连接池等待采样峰值为 1，窗口末 MySQL 连接数最高为 15。切至仅回退版耗时 0.381 秒，Redis 恢复后 Outbox 在 32.527 秒确认。1,965 笔写入再次全部对账，720 次故障搜索全部按契约拒绝。360 条待处理投影耗时 67.178 秒，单纯提高 CPU 配额仍未满足恢复预算。
- 用两份正式镜像从各自回环业务接口复验 10 个合成会话。候选写入后回退版可搜索新标题，回退版改名后候选可搜索新标题。20 次可见性观测均在 30 秒内，最慢 3.064 秒，记录为本轮小语料的云端实测。

本轮以每实例连接池上限 8、等待采样峰值不超过 2、各窗口末 MySQL 连接数不超过 24 为暂行预算。写入和搜索 p99 门槛为 600 ms、750 ms，客户端发压调度 p99 门槛为 100 ms，摘流门槛为 5 秒。恢复后待处理索引投影全部确认和 Redis 恢复后代表性 Outbox 确认均以 60 秒为门槛。Redis 暂停时，身份、工作空间读取和写入在约 4 秒内返回 `503 PLATFORM_AUTHORITY_UNAVAILABLE`。故障期没有完成写入，恢复后原键提交与重放只产生一次变更。故障期间的回源拒绝计数和恢复结果触发了验收脚本的告警及恢复事件，通过同一 Nginx 的回环路径在 3–4 ms 内收到。此记录覆盖测试接收器，值班告警送达随实际发布批次验收。

专项恢复复验使用同一回退镜像预热额外实例，暂停后保留在隔离环境内。公网 Nginx 仍只分流候选和主回退实例。索引故障期间沿用两段各 45 秒的每秒 4 写、8 查，候选实际停止，主回退继续接流。解除 503 后恢复备用实例以参与投影领取，同时继续向主回退发压 90 秒。该轮正常窗口为 30 秒，持续正常容量以此前两轮各五分钟的数据为准。

- 主回退和备用实例配额分别为 1.25 核、0.85 核。解除 503 后 0.059 秒启用备用实例，360 条积压投影在 34.637 秒完成对账，源版本与应用版本一致，错误和租约清空，并经索引检出候选在故障期提交的代表性文章。含恢复期新写入在内的 885 笔文章全部对账，耗时从解除故障起计 93.033 秒，包含完整的 90 秒持续写入窗口。
- 故障期 720 次搜索均返回 `503 INDEX_NOT_READY`，自动 SQL 回源接纳为 0。Nginx 摘流就绪为 0.346 秒。各窗口最高写入和搜索 p99 为 292.372 ms、179.847 ms，池等待采样峰值为 1，窗口末 MySQL 连接数最高为 21，主机采样的最低可用内存约为 1.28 GiB。Redis 恢复后代表性 Outbox 确认为 30.720 秒。三轮公网改名各对账一条回执、一条审计和一条已确认的 Outbox。

**云服务器真实入口验收有条件通过。** 在本轮每秒 4 写、8 查和约 360 条故障积压下，60 秒索引恢复预算要求按已验证的资源配额预热备用回退实例，并在 Elasticsearch 恢复时启用它。采用单回退实例的部署仍未通过这项预算。生产放行待验，实际发布批次需验证恢复实例的编排和触发方式、正式入口的分流与限流、共享依赖的基线负载及入站追踪配置。值班告警送达和七牛实环境列为待验收，本轮暂不处理。

首批试点范围已确认为 1 个试点空间及 1–3 名内部用户，先覆盖文章写入与索引查询。发布记录待登记实际账号标识、试点空间标识、获准入口及可接流的值守时段。实际接流仍待放行。

首批起始预算已确认为候选版每秒合计 2 笔文章写入、4 次索引查询，观察 30 分钟。两轮各五分钟实测的每秒 4 写、8 查用于确定起始速率。沿用写入 p99 不超过 600 ms、搜索 p99 不超过 750 ms、积压投影在 60 秒内恢复的门槛。正式接流前按同等资源与请求结构核对共享依赖的基线负载，并验证入口限流生效。

脱敏结果见 `backend/arte-app/target/s14-cloud-acceptance/acceptance.json`。同目录保留 0.85 核首轮数据、`rollback-1.25cpu/` 复跑和 `recovery-replica/` 专项数据，以及公网探针、告警与清理记录。专用容器、网络、数据卷、临时 Nginx 配置、证书与工作子目录已清理。云主机保留两份正式镜像，原有 Nginx 和 Elasticsearch 继续运行，8000 临时监听已关闭。

### S14 最终云端试点验收

2026-12-03 复用同一对正式 AMD64 镜像、同一云主机和公网 8000 临时 Nginx HTTPS 入口，重建专用 MySQL、Redis 和 Elasticsearch。在回退版 Schema 应用候选 AC3 迁移。一个合成账号在一个隔离空间承载负载，另两个合成账号用于独立公网探针和非试点拦截检查。持续请求由云主机发往公网映射使用的业务网卡监听，外部工作站通过公网 IP 在第 5、17、25 分钟复核 TLS 和候选版受保护读取。

| 检查项 | 最终实测 |
| --- | --- |
| 入口与限流 | 候选与回退均完成受保护工作空间、文章写入和索引检索热身。短突发检查中，写入和检索各 12 次请求分别有 10 次在 Nginx 返回 429。非试点会话及缺少会话的文章调用在到达上游前返回 403。持续上限为合计每秒 2 写、4 查，每条路由允许 1 个短突发请求。 |
| 30 分钟观察 | 上海时间 00:18:40.999 至 00:48:41.203，3,600 笔写入、7,200 次搜索全部返回 200 并由 Nginx 日志核对到候选版。写入和搜索 p99 为 107.022 ms、129.928 ms，逐分钟最高为 192.340 ms、235.798 ms。连接池等待采样峰值为 1，MySQL 逐分钟采样最多 23 条连接。 |
| 持续 503 与摘流 | 两段各 45 秒的故障窗口共 360 次搜索均返回 `503 INDEX_NOT_READY`，SQL 回源接纳为 0。Nginx 摘流就绪为 0.375 秒，候选容器实际停止。公网原键重放返回同一回执，数据库只有一条回执、一条审计及一条已确认的 Outbox。四个窗口合计 3,960 笔文章写入和回执全部对账。混部故障窗口客户端写入调度 p99 为 157.544 ms，超过调度门槛 100 ms。该窗口写入 HTTP p99 为 156.463 ms，满足 600 ms 门槛。 |
| Redis 恢复 | 在仅回退版的 HTTPS 入口补验。Redis 暂停时，身份、工作空间读取、写入均返回约定 503，故障期无成功写入。恢复后原键只提交一次，Outbox 在 32.269 秒内确认。 |
| 文章索引自动恢复 | 解除 503 后，批量写入就绪探针通过，备用回退 Worker 启用。等待 130 秒仍有 28 条工作项留在 `FAILED / INDEX_UNAVAILABLE`，全部已用完 6 次重试。正常窗口末尾的 2 条记录和混部故障窗口的 26 条记录进入终态。两台 Worker 的领取条件只覆盖待处理记录和租约过期的运行中记录，终态投影依旧遗漏。60 秒自动恢复门槛未通过。 |

既有回退版的工作空间索引重建接口可以将终态失败重新入队。隔离空间发起重建后，同键请求返回同一回执，28 条工作项在 2.241 秒内恢复到无租约、无错误且版本一致的 `DONE`，10.944 秒内逐篇确认索引可检索。新代次在 320.245 秒内重建 3,965 篇文章并切为 `READY`，切换后再次核对代表性文章。上述计时均从发起重建开始。[投影领取与重试](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleProjectionWorkStore.java) · [重建与重新入队](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleRevisionProjections.java)

**最终结论为 30 分钟试点、摘流、回执重放和 Redis 恢复通过，生产放行因索引自动恢复超时暂缓。** 需补齐依赖恢复后终态投影的重新入队路径，再用持续 503 和 60 秒恢复门槛复验。值班告警送达和七牛实环境继续标为待验收。真实用户接流随正式发布审批。

脱敏证据见 `backend/arte-app/target/s14-final-cloud/acceptance.json` 及同目录的逐分钟采样、Nginx 日志、终态补救和清理记录。已清理临时 8000 监听、专用容器、网络、数据卷和工作子目录。原有 Nginx、Elasticsearch 及候选和回退镜像均已核对。

### S14 Elasticsearch 终态投影恢复复验

响应式 Worker 在常规投影批次之后，单独从队列领取耗尽普通重试且原因为 `INDEX_UNAVAILABLE` 的终态记录。每轮每实例最多探测 12 条私有投影、4 条公开投影。兼容旧制品写入的重试时间，从上一次失败起以 15 秒为再次探测间隔。探测使用同一投影和目标代次执行真实索引写入。持续故障时保留终态及普通重试次数，写入成功才确认 `DONE`。

终态记录在探测中保留 `FAILED`，由短事务按源版本和领取代次取得租约。旧 Worker 会继续跳过这些记录。新 Worker 在事务外写索引，以同一租约和代次确认，过期租约可由另一实例接管。恢复路径沿用既有表、错误码和 Elasticsearch 客户端。定向 MySQL 回归通过 1 项，覆盖旧格式记录、15 秒间隔、503 保持终态、并发领取防重以及 `RETRY_LIMIT` 记录排除。

2026-12-03 使用当前 AMD64 云主机和隔离 MySQL、Redis、Elasticsearch 复验。修复镜像 `arte-s14-projection-recovery:e6f915603d2b` 以仓库 Dockerfile 构建。候选和备用 Worker 使用该镜像，接流回退使用原专用回退镜像 `a4fc9ab20`。本轮从云主机调用实际应用 HTTP 接口，按每秒 2 写、4 查持续两段负载。候选容器在 503 持续时实际停止，旧版重放候选已提交的原键，修复版备用 Worker 在故障期间接手探测。

| 检查项 | 实测 |
| --- | --- |
| 持续故障 | Elasticsearch 搜索和批写连续注入 503 共 102.947 秒。400 次业务检索均返回预期 503，SQL 回源接纳为 0，200 笔关键写入及回执全部对账。 |
| 终态和防重 | 恢复时有 59 条实际耗尽普通重试的 `FAILED / INDEX_UNAVAILABLE` 和 141 条 `PENDING`。其中 22 条终态记录在 503 期间被重新领取并在探测失败后保持终态。全部 59 条终态记录在恢复后推进了领取代次。独立的 `FAILED / RETRY_LIMIT` 对照记录全程保持原状态和代次。 |
| 恢复账与查询 | 以解除注入为计时起点，实际批写探针在 0.024 秒通过，200 条投影在 31.305 秒全部进入无租约、无错误、已应用版本等于源版本的 `DONE`。经旧版找到 3 篇来自终态积压的代表性文章，总耗时 31.653 秒。自动恢复过程无需触发重建。 |

**终态投影恢复专项满足 60 秒门槛。** 本轮通过的回退组合包含修复版备用 Worker。生产接流仍待实际发布组合及入口评审。脱敏证据、镜像 ID、补丁摘要、本地测试摘要和资源清理记录见 `backend/arte-app/target/s14-projection-recovery/`。已清理本地和云端的专项容器、数据卷及云端工作目录，云端保留专项镜像供复跑。

## 第 11 步展示授权只读查询与回退复验

本批选择工作空间展示授权对 `arte_platform_workspace_preference` 的批量默认范围查询。它从同一只读快照中取得个人租户的已核验主体，按主体去重后一次查询。入口为 `/workspace/access/checkWorkspaceAccess` 和 `/workspace/access/batchCheckWorkspaceAccess`，资源和预算的展示权限链复用同一服务。完整工作空间偏好读取包含当前读和父记录锁，策略查询复用多条读写授权链，本批保留这两个候选供单项评估。

基线先在旧实现上通过，随后将批量 SQL 归入目录已使用的 `WorkspaceDefaultScopeStore`，复用单条查询的范围映射。两版均在实际查询上观察到，对同一主体的多次限制动作只执行一次查询，投影为 `subject_id`、`default_tenant_id` 和 `default_workspace_id`；普通权限读取执行零次偏好查询；缺少偏好继续返回授权不可用。展示决策顺序、权限复核和快照边界沿用原契约。最终候选通过 25 个定向单测、12 个真实服务集成用例，零失败、零跳过。改造前基线另有 1 个真实 MySQL 用例通过。

### 本地多实例回退复验

2026-12-02 分别用两个 JDK 21 JVM 启动候选包和旧包，通过回环 HTTP 入口路由，使用独立 Compose 项目的 MySQL、Redis 和 Elasticsearch。候选为 `8105a7591`，回退包为 `16e0b75ae`。版本化建表脚本无差异。合成用户通过真实登录建立会话。两版在混部时各连续通过三次受保护目录查询。初始两版暂停 Outbox 发布以保留积压，新启动的旧包开启发布。两份应用包及校验清单固定在 `backend/arte-app/target/reactive-s11-releases`。

| 应用包 | SHA-256 |
| --- | --- |
| 回退包 `16e0b75ae` | `6e0702f919e2629cd6bf000762ee65cf84091a0bd73a5b79cabd30a85e528817` |
| 候选包 `8105a7591` | `c31e8a5f5415d3a7b38d04b7a58ddbb810e4d2fd832ec8f0809d4dfa2ac8ef2b` |

| 场景 | 实测 |
| --- | --- |
| 混部目录、展示权限和并发幂等 | 两版以共享会话读取相同的默认空间和目录。两次同键改名得到一个首次提交和一个重放，共用同一操作 ID，业务版本增加一次，回执、审计和 Outbox 各一条。 |
| 索引故障与修复 | 初版候选的真实 HTTP 503 被 Elasticsearch 客户端作为受检异常发出，绕过了全文索引的错误分类。最终候选把两类索引读取中的异常转换为索引不可用，投影写入失败也能进入原重试流程。在 `REJECT` 模式下实测对外返回 `503 INDEX_NOT_READY`，同时记录 `ARTICLE_SEARCH_FALLBACK_REJECTED`。原旧包遇到搜索 HTTP 503 返回 HTTP 200 和错误码 `301001`，改注入 HTTP 429 时才完成 SQL 回源。 |
| 提交后断连与摘流 | 代理读完候选版退出空间的成功响应后关闭客户端连接。旧版收到原键原请求后重放原回执，同键不同请求返回 409。成员资格只撤销一次，仅撤销该空间邀请，租户邀请保留。旧版目录移除已退出空间，仍可按原操作 ID 查询回执。 |
| 新进程恢复与对账 | 新启动的旧包接管后重放原退出回执。取消索引阻断后，候选写入的文章投影从 `PENDING / INDEX_UNAVAILABLE` 恢复为 `DONE`，源版本和应用版本均为 1，领取代次从 1 增至 3，租约清空。旧包能经索引读取该文章，原键重放保留文章 ID 和操作 ID。两条代表性 Outbox 均确认发布，Redis Stream 中各有一条事件。 |

使用固定校验的两份包复验时，本地摘流到首次成功重放用时 25 毫秒，旧包新进程启动到探针可用为 4.116 秒。这两项为单次本地观测。第 9 步的摘流、回执重放和数据恢复已在本地通过。旧包面对索引原生 HTTP 503 的响应差异仍需纳入目标回退处置和发布评审。已删除本轮隔离容器、网络与一次性数据卷。诊断摘要保存在 `backend/arte-app/target/reactive-canary-s11.json`。

### 本地回源容量补测

沿用第 7 步的 401 个不可见候选和四连接池。单服务进程每档运行 5 秒，安排每秒一次写入，分别比较健康索引和 Elasticsearch HTTP 503 下的自动 SQL 回源。八档全部结束，40 次计划写入均完成，未观察到未确认提交。并发 4、8 的故障档分别完成 24、28 次 SQL 回源，对应 19,848、23,156 条搜索应用 SQL。

| 搜索并发 | 健康索引写入 P95 | HTTP 503 自动回源写入 P95 |
| ---: | ---: | ---: |
| 1 | 21.9 ms | 14.5 ms |
| 4 | 48.3 ms | 843.0 ms |
| 8 | 36.9 ms | 1,646.3 ms |

每档只有 5 次写入，P95 和 P99 均等于该档最大值。结果用于确认故障期间的写入影响，生产阈值仍须按目标环境的持续混合负载和写入预算测定。八档数据保存在 `backend/arte-app/target/article-search-capacity-s11.json`。第 10 步仍缺目标分流、容量、告警及发布安全证据。

## 第 12 步持续索引故障下的双实例摘流

2026-12-02 在 Docker Desktop 建立专用 Compose 项目和一次性数据卷。两个 JDK 21 进程通过同一回环入口接流，共用隔离 MySQL、Redis 和 Elasticsearch。候选包启用 `REJECT`。专用回退包以 `16e0b75ae` 为基线，沿用该版的工作空间实现，启动时沿用 `LEGACY` 环境变量验证其固定 `REJECT` 行为。两份包的版本化建表脚本一致。

| 应用包 | SHA-256 |
| --- | --- |
| 候选包 `8105a7591` | `c31e8a5f5415d3a7b38d04b7a58ddbb810e4d2fd832ec8f0809d4dfa2ac8ef2b` |
| 专用回退包 `9c63a9257` | `4873d477bad8aae0175f61d2b6c2521c5e50a008a02ba249ddaa0c426fb64353` |

| 阶段 | 实测结果 |
| --- | --- |
| 混部与注入故障 | 两版以同一合成会话通过目录和展示权限检查，并对同一篇文章返回 `INDEXED`。随后由 Elasticsearch HTTP 代理对搜索和批写持续返回 503。候选包对外返回 `503 INDEX_NOT_READY`，故障期间创建的文章提交成功，投影进入 `PENDING / INDEX_UNAVAILABLE` 并释放租约。 |
| 提交后断连与摘流 | 入口取得候选包已提交的退出工作空间回执后断开客户端连接，随后把流量全部切到专用回退包。回退包从首次故障查询到解除故障前都返回 `503 INDEX_NOT_READY`。原键原请求重放同一操作 ID、时间和结果版本。同键不同请求返回 409。只撤销一次成员资格，仅撤销空间邀请，保留租户邀请，目录不再展示已退出空间。 |
| 持续故障下的写入 | 停止候选进程后，专用回退包完成工作空间改名，同键重放只产生一次版本变更、回执、审计和 Outbox。回退包还重放了候选版故障期间提交的文章，保留原文章 ID。该文章投影在专用回退进程中再次收到批写 503，保持 `PENDING`，释放租约，领取代次由首次的 1 增至 3。 |
| 解除故障与恢复 | 移除注入后，同一回退进程将文章投影推进到 `DONE`，源版本和应用版本均为 1，领取代次为 4，错误和租约均清空。经实际索引找回候选版提交的文章。退出和改名各有一条 Outbox 确认，Redis Stream 中各收到一条事件。两版均记录 `ARTICLE_SEARCH_FALLBACK_REJECTED`。 |

搜索和批写的故障标记从开启到解除连续保持 10.537 秒，代理实际返回了 3 次搜索 503 和 5 次批写 503。故障窗口内摘流后的 9 个 HTTP 请求均落在专用回退包。切换到首次成功重放经过 67 毫秒，包含一次故障查询。解除故障到文章重新可经索引查询经过 10.116 秒。上述耗时为单次本地功能演练数据。隔离进程、容器、网络和一次性数据卷已清理，脱敏记录保存在 `backend/arte-app/target/reactive-canary-s12-cutover.json`。

**本地摘流、持续故障拒绝回源及数据恢复均通过。** 本轮使用合成账号和定向请求。第 10 步的目标流量、容量、告警送达和发布安全验收仍待完成。

## 放行结论与回退

**功能验证通过。** 首批试点和第 11 步定向回归已通过。开发和测试环境可继续逐项验证同类单表只读查询。写入扩围、搜索回源和跨模块迁移各自评审。

**本地回退通过。** 第 12 步在持续索引 HTTP 503 下，从候选包 `8105a7591` 摘流到专用回退包 `9c63a9257`，验证了关键写入、同键重放和索引恢复。

**生产放行待验。** S14 已完成隔离公网入口的 30 分钟试点、实际摘流、原键重放和 Redis 恢复。终态投影修复专项满足 60 秒自动恢复门槛。接入真实小流量前需明确发布时的修复版备用 Worker、正式入口和获准用户组，并复核入口容量及发布安全。值班告警送达和七牛实环境标为待验收，本轮暂不处理。发布记录应包含连接池总预算、搜索回源 QPS／并发上限、查询延迟与错误率目标、积压和索引新鲜度阈值、超限响应及 RTO／RPO。

试点沿用现有 Schema、HTTP 契约、回执、Outbox 及索引格式。若后续获准实例灰度，越权、已确认写入丢失或旧投影覆盖新结果时立即停止扩批。达到容量或错误率停线条件时先摘除灰度流量，按已验证的旧应用包和配置恢复，核对在途命令及其原操作键、回执、Outbox 和投影工作项。回退应用时保留已提交数据与待处理记录，按现有回执和重放规则核对结果。实际演练结果记录在对应发布批次。

## 复跑方法

使用 [响应式基线的独立服务启动方式](../../deploy/tests/reactive-baseline/README.md#复现)，在仓库根目录执行。由隔离环境提供以下变量，数据库和服务地址使用实际回环端口，凭据通过临时环境注入。

| 用途 | 环境变量或参数 |
| --- | --- |
| MySQL 集成回归 | `ARTE_R2_TEST_R2DBC_URL` 指向隔离 `arte` 库，使用 `sslMode=REQUIRED`。另设 `ARTE_R2_TEST_MYSQL_USER` 和 `ARTE_R2_TEST_MYSQL_PASSWORD`。 |
| Redis 游标 | `ARTE_R3_TEST_REDIS_URL` 指向隔离 Redis。 |
| 真实 Elasticsearch | 设置 `ARTE_SEARCH_IT_ES_URL`、`ARTE_SEARCH_IT_ES_USERNAME` 和 `ARTE_SEARCH_IT_ES_PASSWORD`，确保实际执行真实索引子场景。 |
| 目录采样 | `PLATFORM_TEST_MYSQL` 为隔离 MySQL 的管理库 R2DBC URL，库名为 `mysql`。设置 `ARTE_R4_MYSQL_ADMIN_PASSWORD`，采样器创建并清理独立 Schema。 |

定向回归用同一次 Maven 执行覆盖三条链路。若测试 JVM 无法动态加载 Mockito，可按本地依赖路径通过 Maven `argLine` 显式传入 Mockito Java agent。复验使用 `-Darte.reactive.it.acquire-timeout=45s`、`-Darte.reactive.it.fixture-timeout-seconds=120`、`-Darte.reactive.it.operation-timeout-seconds=240`，这些参数只作用于测试。

```sh
workspace_cases='workspaceListAndCountScanMultipleBatchesAndCountOnlyCurrentMembers+workspaceDirectoryUsesCompositeKeysAndCurrentCapabilitiesBetweenPages+workspaceLeaveRevokesPendingInvitationsAndReplaysOnlyWhileMembershipRemainsRevoked+ownershipTransfersAndMembershipRemovalsPreserveScopeAndAtomicity+workspaceRenameCurrentReceiptSeesCommitAfterTheCallerSnapshotWasEstablished+workspaceRenameReauthorizesReplayAndCommitsOrRollsBackAllWrites'
article_cases='privateArticleIndexesRecheckCurrentAclGenerationAndSemanticFence+articleIncrementalProjectionKeepsSourceSnapshotAndLeaseFence+articleRevisionsKeepAclBindingsProjectionsAndReceiptsAtomic'
units='WorkspaceDirectoryBrowserTest,ReactiveWorkspaceOperationsTest,R2dbcWorkspaceMutationEffectsTest,ArticleSearchFailureHttpTest,ArticleSemanticSearchTest'
mvn -B -ntp -f backend/pom.xml -pl arte-app -am -Pdev,arte-reactive-it \
  "-Dtest=$units" "-Dit.test=R2dbcMySqlIT#$workspace_cases+$article_cases" \
  -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false verify

mvn -B -ntp -f backend/pom.xml -pl arte-app -am -Pdev,workspace-baseline \
  -Dtest=WorkspaceDirectoryBaselineTest -Dsurefire.failIfNoSpecifiedTests=false \
  -Dplatform.workspace.baseline=true -Dplatform.workspace.baseline.mode=browse \
  -Dplatform.workspace.baseline.sizes=100 -Dplatform.workspace.baseline.workers=4 \
  "-Dplatform.test.mysql=$PLATFORM_TEST_MYSQL" "-Dplatform.test.redis=$ARTE_R3_TEST_REDIS_URL" \
  "-Dplatform.workspace.baseline.output=$PWD/backend/arte-app/target/workspace-directory-s6-browse.json" test
```

单测和集成测试的 XML 生成在各模块 `target/surefire-reports` 和 `target/failsafe-reports`。真实投影恢复、迟到写入和 SQL 计数分别查看 `ARTICLE_PROJECTION_RECOVERY`、`ARTICLE_PROJECTION_LATE_WRITE` 与 `ARTICLE_SEARCH_SQL_COST`。目录采样成功时生成 `backend/arte-app/target/workspace-directory-s6-browse.json`，`WORKSPACE_BASELINE_PHASE` 记录采样和清理阶段。

使用同一组隔离服务变量单独复跑容量采样。每档默认为 10 秒，停止提交新请求后排空已安排的工作。以下连接获取时限只用于集成夹具初始化，压力用例另外使用 3 秒的池。

```sh
mvn -B -ntp -f backend/pom.xml -pl arte-app -am -Pdev,arte-reactive-it \
  -Dtest=NoUnitTestsSelected -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false \
  '-Dit.test=R2dbcMySqlIT#privateSearchFallbackCapacityUnderWorkspaceWrites' \
  -Darte.article.capacity=true -Darte.article.capacity.seconds=10 -Darte.article.capacity.writes-per-second=1 \
  -Darte.reactive.it.fixture-timeout-seconds=240 -Darte.reactive.it.acquire-timeout=45s -Darte.reactive.it.operation-timeout-seconds=180 \
  "-Darte.article.capacity.output=$PWD/backend/arte-app/target/article-search-capacity-s7.json" verify
```

使用隔离 MySQL 验证第 8 步。索引故障由测试在客户端边界注入，输出 `ARTICLE_SEARCH_FALLBACK_CONTROL` 中的获准和拒绝 SQL 次数。

```sh
mvn -B -ntp -f backend/pom.xml -pl arte-app -am -Pdev,arte-reactive-it \
  -Dtest=ArticleSearchFallbackGateTest,ArticleSearchFailureHttpTest \
  '-Dit.test=R2dbcMySqlIT#privateArticleFallbackBudgetRejectsBeforeSqlAndLetsTheIndexRecover' \
  -Darte.reactive.it.acquire-timeout=45s -Darte.reactive.it.fixture-timeout-seconds=150 \
  -Dsurefire.failIfNoSpecifiedTests=false -Dfailsafe.failIfNoSpecifiedTests=false verify
```
