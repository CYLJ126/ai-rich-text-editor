# AI 会话目录和诊断验收记录

> 历史记录。保存 2026-10-10 至 2026-10-15
> 的诊断、回填验证和性能基线。复现命令对应当时的构建。现行接口和初始化入口见 [AI 会话 HTTP 接口](../../docs/api/conversation-http-api.md)。

## 历史诊断验收（2026-10-10 至 2026-10-11）

新增 H2 故障测试分别移除会话表、`owner_key` 列和 `workspace_snapshot` 列，验证实际 SQL 异常、SQLState、完整堆栈、跨 MVC
异步派发的请求标识，以及日志未输出认证头和操作键；另验证正常空列表的分页响应。只修改各测试自己的临时数据库：

```sh
mvn -o -f backend/pom.xml -pl arte-ai -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  '-Dtest=ConversationHttpIntegrationTest#diagnostics*' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

2026-10-10：上述 3 项诊断测试与模块编译通过。会话／持久化完整回归另发现已有 XML 占位符 `workspaceSnapshot` 与 Java
`@Param("snapshot")` 不一致，52 项中 47 项失败；本次日志改动未修改 Mapper SQL、DDL 或实际数据库。该绑定问题与生产列表查询的
SQL 语法异常应分别按新日志定位。

2026-10-11 修复与核对：

- 本机 22:31 日志确认列表失败于 `AdmissionMapper.conversationSnapshots`，SQL 使用 `SELECT workspaceSnapshot`，MySQL 报
  `Unknown column 'workspaceSnapshot' in 'field list'`（SQLState `42S22`、错误码 `1054`）；预算读取也有同类错误。当前源码的读取列已为
  `workspace_snapshot`，必须重新构建并重启，不能继续使用旧进程中的 Mapper。
- 本批将会话、执行、事件、预算与字节存储的数据库列统一为 `workspace_snapshot`，对应 Java 参数／投影字段为 `workspaceSnapshot`
  ，XML 值占位符使用 `#{workspaceSnapshot}`，与 `@Param("workspaceSnapshot")` 对齐。修复事件写入残留的驼峰列名，并恢复上下文投影的
  `context-snapshot` 类型别名；已有快照 JSON 和类型别名不因持久化参数改名而改变。
- 已只读核对 `backend/profile/app.properties` 指向的实际 MySQL：9 张快照表的 `workspace_snapshot` 列存在，计数、分页快照和预算快照
  SQL 可执行；该连接下的结算表仍为 `snapshot`
  。若实际运行也使用此连接，发布时执行[结算列名迁移](../../scripts/arte-ai-settlement-snapshot-migration.sql)
  ；仅在旧列存在且新列不存在时执行，已改名的库跳过。此轮没有修改实际数据库。
- 按 `workspace_snapshot`／`workspaceSnapshot` 统一后，AI 全包回归 292 项中 288 项通过、4 项因未配置隔离 Redis 而跳过；其中持久化回归
  44 项全部通过，验证迁移保留结算事实、原回执重放和后续结算不重复计费。测试使用隔离 H2／本机模拟 HTTP，未调用真实模型。
- `arte-app` 及依赖模块离线打包通过，生成 `backend/arte-app/target/arte-app-boot.jar`；结算列名迁移与应用重启尚未执行。

完整AI 回归：

```sh
mvn -o -f backend/pom.xml -pl arte-ai -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  '-Dtest=com/arte/ai/**/*Test' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

本机 HTTP／SSE 模拟服务需要允许绑定回环端口；Redis 条件测试需要其声明的隔离测试实例。只读 SQL 核对不代表部署后 HTTP
或真实模型链路已经验收。

## 当时的 HTTP 契约回归

已增加真实 MVC + H2 MySQL 模式集成测试，覆盖参数绑定、序列化、响应语言、幂等、分页、空页、 历史顺序、真实受理后的轮次引用、跨用户隔离、版本冲突和
MVC 身份捕获。 测试不访问用户数据库、不使用真实供应商凭据、不调用模型。

```sh
mvn -o -f backend/pom.xml -pl arte-ai -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  -Dslf4j.provider=ch.qos.logback.classic.spi.LogbackServiceProvider \
  '-Dtest=ConversationHttpIntegrationTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

## 旧版回填功能的历史验证（2026-10-15）

当时的部署区分全量 DDL 与[会话元数据增量 DDL](../../scripts/arte-ai-conversation-metadata-migration.sql)
。现行安装顺序见 [会话元数据表](../../docs/api/conversation-http-api.md#元数据表与历史会话)。

- 现象：消息区从原会话记录恢复了“新会话10142202”，新列表接口返回空窗口。日志显示 10:26／10:35 曾因缺少元数据表返回 500，10:36
  建表后返回 200。
- 只读核查当时的开发库，原会话 9 条，元数据 0 条，缺失投影 9 条，任务 0 条。建表后旧会话尚未注册，项目过滤配置当时缺少回填开关的映射。
- 补齐配置模板和安全默认值，并调用现有持久化适配器的 `backfillConversationMetadata(10)` 执行有界、幂等回填；未执行
  DDL，未修改原会话名称或消息正文。
- 16 批后完成：缺失投影 0、待处理任务 0。实际适配器查询该会话所属空间的数据库第一页返回普通会话 3 条，包含目标会话；目标用户消息数为
  1、statisticsReady=true。
- 配置映射及旧库回填专项 3 项通过，IDE 定向编译通过。本次确认的是当前开发库修复，页面需显式刷新列表；浏览器连接／权限限制下未直接完成页面验收。

## 本阶段验证记录（2026-10-15）

- 专项 93 项通过：会话 HTTP 16、聊天 HTTP 13、持久化 52、存储工厂 4、错误映射 7、列表成本 1。 包含真实并发第 7
  位争抢、拒绝／成功回执重放、人工／自动竞争、活动聊天中的版本隔离、跨午夜默认名、 19／20／21、29／30／31 及带肤色组合
  emoji、投影回滚、旧库增量迁移、历史裁剪时未知日期、游标范围和窗口锚点。
- 扩展AI 回归共 339 项，335 通过、4 项按原 Redis 等环境条件跳过。使用本地模拟 HTTP 服务和隔离 H2，无真实供应商调用。 命令排除了
  ProfileConfigurationTest：原工作区 PLATFORM 模式缺少 ExecutionAuthorizationResolver Bean， 该类另行完整运行的 3 项中 2
  项装配失败、1 项通过；本次没有改动相关平台实现或配置来掩盖失败。
- 回归中修复一个时间精度边缘：新会话 createdAt 可包含纳秒，数据库时钟为毫秒，快速受理／改名的 updatedAt 不能早于锁内已有时间。
  该保护不改变列表的消息生成时间口径。

```sh
# 专项
mvn -o -f backend/pom.xml -pl arte-ai -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  '-Dtest=MybatisExecutionPersistenceTest,ConversationHttpIntegrationTest,ConversationListPerformanceTest,ExecutionSqlSessionFactoryTest,AdmissionExceptionTest,ChatHttpIntegrationTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test

# AI 回归，本地模拟 HTTP 需允许回环端口
mvn -o -f backend/pom.xml -pl arte-ai -am \
  -Dmaven.compiler.proc=full -Dmaven.compiler.release=21 \
  '-Dtest=com/arte/ai/**/*Test,!ProfileConfigurationTest' \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

列表基线环境：本机 macOS arm64，Maven 3.9.16，运行 JDK 26.0.2.1，编译 release 21；隔离 H2 MySQL 模式。 数据为单 owner
的合成轻量元数据；测试移除历史／会话快照表，以确认目录完全不依赖历史读取。 每组预热 10 次、测量 30 次续页（20
条），无硬编码的机器速度断言；以下取扩展回归这一次的观测值：

| 会话数 | 置顶数 | P50 ms | P95 ms | 首个 20 条 Page 字节数 |
|--------|--------|--------|--------|------------------------|
| 1,000  | 0      | 1.456  | 2.324  | 6,643                  |
| 1,000  | 7      | 1.598  | 3.565  | 6,642                  |
| 10,000 | 0      | 4.240  | 6.307  | 6,644                  |
| 10,000 | 7      | 5.442  | 9.985  | 6,643                  |

有 total 的第一页 2 条 SQL，续页 1 条；完整窗口读取 4 条（带锚点另 1 条），窗口两区合计不超过 100 条。 H2 EXPLAIN
确认命中目录索引。这是本地查询结构和成本基线，不代表真实 MySQL、网络／鉴权端到端延迟或浏览器滚动验收； 上线前仍需在目标 MySQL
数据规模及实际消息历史下检查 EXPLAIN 与延迟。

