# ARTE 后端工程

ARTE 后端使用 Java 21、Spring Boot WebFlux 和 R2DBC。`arte-app` 负责启动与装配，其他模块提供平台契约、AI
与文章能力。[ARTE 运行架构](../docs/architecture/ARTE%20运行架构.md)

## 模块文档

| 模块                                         | 查阅内容                                       |
|----------------------------------------------|------------------------------------------------|
| [arte-ai](arte-ai/README.md)                 | 会话、模型与工具执行、预算、搜索接口和专项验收 |
| [arte-app](arte-app/docs/README.md)          | 宿主装配、身份和授权、环境配置与运维           |
| [arte-auth](arte-auth/README.md)              | 独立 OAuth 授权端、数据契约和 1A 隔离验收       |
| [arte-article](arte-article/README.md)       | 文章 AC0–AC11、公共契约和验收证据              |
| [arte-core](arte-core/PLATFORM_CONTRACTS.md) | 主体、作用域、授权和公共事务契约               |

## 启动与配置

- 容器启动、初始化、健康检查、升级与回退见 [Docker 部署](../deploy/readme.md)。Compose 管理服务启停，首次启动生成并持久保存
  SM2 和 JWT 密钥。[密钥持久化说明](../deploy/readme.md#sm2--jwt-密钥自动生成)
- 本地源码调试使用 JDK 21 和 Maven。根据 [配置示例](profile/app.properties.example) 准备本地
  `profile/app.properties`，配置已初始化的 MySQL、Redis 和
  Elasticsearch。全新数据库使用[当前初始化清单](../deploy/mysql/sql/arte-current-schema.sql)
  ，运行参数见 [应用配置](arte-app/src/main/resources/application.yml)。
- JWT 密钥可配置在 `profile/app.properties` 的 `jwt.base64-secret-key` 中，修改后需重新执行 Maven
  资源过滤并重启。该值会写入构建产物；也可在启动时通过环境变量 `JWT_BASE64_SECRET_KEY`、外置 Spring
  配置或参数 `--jwt.base64-secret-key=...` 提供并覆盖构建值。
- 本地创建用户的初始密码取自 `profile/common.properties`，可在 `profile/app.properties` 设置 `jwt.default-password` 覆盖。
  修改后重新执行 Maven `process-resources` 并重启 IDEA 中的后端。该值会写入本地构建资源，运行时环境变量 `JWT_DEFAULT_PASSWORD` 优先。
  Docker Compose 部署可在 `deploy/.env` 设置 `JWT_DEFAULT_PASSWORD`。
- 从仓库根目录运行以下打包命令，制品位于 `backend/arte-app/target/arte-app-boot.jar`。调试配置经 Maven
  过滤写入构建资源，本地制品按本机配置管理。发布镜像构建见 [Docker 源码构建](../deploy/readme.md#从当前源码构建)。

```sh
mvn -f backend/pom.xml -pl arte-app -am -Pdev -DskipTests package
```

### SQL 日志

默认关闭。在 `backend/profile/app.properties` 添加以下配置，重新生成 Maven 资源并重启。Docker 外部依赖模式也会在 容器启动时读取挂载的
`app.properties` 中这些配置。

```properties
arte.observability.sql-log.enabled=true
arte.observability.sql-log.slow-threshold=0ms
```

`0ms` 记录所有执行。设置 `100ms` 等正值时，只记录达到阈值的查询及非成功执行。启动时可以覆盖这些设置，例如：

```sh
java -jar backend/arte-app/target/arte-app-boot.jar \
  --arte.observability.sql-log.enabled=true \
  --arte.observability.sql-log.slow-threshold=100ms
```

也可以传 JVM 参数 `-Darte.observability.sql-log.enabled=true`（放在 `-jar` 前），或用
`ARTE_SQL_LOG_ENABLED=true` 和 `ARTE_SQL_LOG_SLOW_THRESHOLD=100ms` 覆盖打包默认值。对于已打包的应用，独立的
`app.properties` 可通过 `--spring.config.additional-location=file:/path/to/app.properties` 加载。 命令行参数优先于 JVM
系统属性及文件。外置文件中显式配置的同名 Spring 属性优先于打包配置中的环境变量占位符。

日志按查询执行写入 `${ARTE_LOG_PATH:-./logs}/sql.log`，包含 UTC 起止时间、应用侧执行耗时、SQL 模板、连接 ID 和结果状态。 AI
HTTP 查询在上下文可用时记录 `traceId`。可用 `arte.observability.sql-log.trace-id` 只记录指定 trace。
参数值默认脱敏。本地需要打印特定值时，须同时配置 `log-bind-values=true`、`bind-value-sql`（与日志中的 SQL 模板完全一致） 和
`bind-value-indexes`（逗号分隔的零基参数位置），均使用 `arte.observability.sql-log.` 前缀。后两个键通过启动参数或
外置配置文件提供。二进制等复杂类型保持脱敏。执行时间不含连接池等待。

## 验证入口

模块回归通过 Maven
执行。MySQL、Redis、搜索及真实模型使用隔离服务，已有验证环境、结果和复跑入口见 [ARTE AI 部署验收](../docs/verification/ARTE%20AI%20部署验收.md)
。专项用例和原件从各模块索引进入。
