# Arte 运行架构

> 状态：现行 · 适用范围：仓库的 Docker Compose 部署及后端运行配置 · 最后核对：2026-11-29

本文说明服务的运行边界、持久化位置和验证入口。业务模块、授权及主要操作链路见 [架构总览](ARTE%20架构总览.md)
。安装参数、HTTPS、镜像发布和具体运维命令见 [Docker 部署](../../deploy/readme.md)。

## 服务组成

| 组件           | 仓库部署基线                                                           | 主要职责                                                                         |
|----------------|------------------------------------------------------------------------|----------------------------------------------------------------------------------|
| 前端与反向代理 | Node.js 22 构建，Nginx 1.27 运行，容器 HTTP 端口 `8080`                | 提供静态页面和页面路由回退，转发后端 API、流式响应、WebSocket 与 Draw.io         |
| 后端应用       | Java 21、Spring Boot 4.1.2、WebFlux 与 Reactor Netty，容器端口 `12636` | 处理身份、文章、AI、MCP 与公共平台请求，按配置启用后台任务                       |
| MySQL          | MySQL 8.4，默认数据库 `arte`                                           | 保存业务状态、授权、受理回执、执行、预算和 Outbox，应用通过一个 R2DBC 连接池访问 |
| Redis          | Redis 7.4，后端使用 Redisson 4.8.0                                     | 保存在线状态、缓存、搜索会话及运行协调数据，按配置承担跨节点事件通知             |
| Elasticsearch  | 9.4.9 与同版本 IK，由仓库 Dockerfile 固定构建                          | 保存文章和会话检索投影，提供全文检索与搜索游标                                   |
| Draw.io        | Docker Compose 中的独立容器                                            | 通过前端的 `/drawio/` 路径提供画布编辑服务                                       |

版本来自 [Maven 父配置](../../backend/pom.xml)、[前端 Dockerfile](../../deploy/frontend/Dockerfile)、[ES Dockerfile](../../deploy/elasticsearch/Dockerfile)
及[部署 Compose](../../deploy/docker-compose.yml)。容器实际使用的镜像和端口以目标环境解析出的 Compose 配置为准。

## 部署方式与入口

- **随应用部署基础设施。** [主 Compose](../../deploy/docker-compose.yml) 启动
  MySQL、Redis、Elasticsearch、Draw.io、后端与前端。后端启动依赖 MySQL、Redis 和 Elasticsearch 健康，前端由 Nginx 提供。宿主机的
  HTTP 入口由 `ARTE_PORT` 决定，默认 `8000`。HTTPS 使用独立的 Compose
  覆盖文件。参见 [HTTPS 部署](../../deploy/readme.md#自带-https-证书同时保留-http)。
- **使用已有 MySQL 和 Elasticsearch。** [外部依赖 Compose](../../deploy/docker-compose.external.yml) 启动后端、前端、Redis
  和 Draw.io。目标库需先准备当前表结构，后端从挂载的配置获取 MySQL 和 Elasticsearch
  地址。参见 [外部依赖部署说明](../../deploy/readme.md#使用现有-mysql-和-elasticsearch)。
- **构建方式。** 一键脚本默认使用发布镜像。使用 `--build-local`
  从当前源码构建，适用的命令和覆盖文件统一在 [Docker 部署](../../deploy/readme.md) 维护。

浏览器默认访问前端入口，Nginx 把 `/arte` 请求转给后端。AI 的 `/arte/ai/` 路径有单独的代理配置，关闭响应缓冲与缓存以支持
SSE。前端路由、附件、WebSocket 和 Draw.io 的代理规则见 [Nginx 配置模板](../../deploy/frontend/nginx.conf.template)。

## 初始化、配置与状态保存

### 初始化与连接

空 MySQL 数据卷依次执行数据库、基础表、首页、RBAC 种子及当前模块 SQL 清单。初始化入口由 Compose 挂载，模块 SQL
由 [当前清单](../../deploy/mysql/sql/arte-current-schema.sql) 按顺序加载。已有数据卷继续使用其现有结构，升级时按目标版本明确处理
Schema。应用配置包含对部分已启用能力所需表结构的启动检查，例如 [AI 自动化存储检查](../../backend/arte-app/src/main/java/com/arte/app/config/R2dbcTransactionConfiguration.java)。

后端以响应式模式启动。Boot 装配的 `ConnectionFactory`、`DatabaseClient` 和响应式事务管理器共享 R2DBC 连接池，公共事务由
`PublicTransactionRunner` 加入同一事务连接。连接地址和账号来自 `ARTE_DB_R2DBC_URL`、`ARTE_DB_USERNAME`、`ARTE_DB_PASSWORD`
，可用 `ARTE_DB_R2DBC_MAX_SIZE`
调整池上限。连接获取和创建超时由 [宿主应用配置](../../backend/arte-app/src/main/resources/application.yml) 定义。

### 配置归属

| 配置类别                                           | 来源                                                                                                                                                                                               |
|----------------------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 连接地址、池容量、运行开关和部署上限               | Compose 环境变量、挂载配置和 [宿主应用模板](../../backend/arte-app/src/main/resources/application.yml)                                                                                             |
| AI 能力、执行和通知开关                            | [AI 配置模板](../../backend/arte-ai/src/main/resources/ai/config/application.properties)                                                                                                           |
| 搜索读写开关、索引代际、轮询和校准                 | [会话搜索配置模板](../../backend/arte-ai/src/main/resources/ai/config/conversation-search.properties)与[索引初始化说明](../../backend/arte-ai/docs/runbooks/conversation-search-initialization.md) |
| 模型连接、出口策略、发布版本、费率、空间选择及预算 | [数据库控制面](../../backend/arte-app/docs/ai/ai-database-only.md)，按平台和工作空间治理权限配置                                                                                                   |

### 持久化与恢复来源

| 位置                                 | 保存内容与恢复关系                                                                                                                          |
|--------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------|
| `mysql-data` 或外部 MySQL            | 业务状态、授权、受理回执、耐久事件、结算与检索源数据。应用通过原操作键、调用 ID 和事件序号恢复读取。                                        |
| `redis-data`                         | 在线状态、缓存、搜索会话及协作协调数据，Compose 启用 AOF。流式显示和节点通知中断后，客户端可从耐久状态接口续读。                            |
| `es-data` 或外部 Elasticsearch       | 检索索引和代际。按索引初始化、回填和校准流程恢复投影。                                                                                      |
| `backend-uploads` 或所配置的对象存储 | 附件和文件内容。附件的引用、授权及业务记录随文章数据维护。                                                                                  |
| `backend-secrets` 与部署密钥配置     | 自动生成的登录签名和加密材料由密钥卷持久保存。模型凭据的加密密钥通过 `ARTE_MODEL_CREDENTIAL_KEY` 提供，部署重建继续使用与数据库匹配的密钥。 |
| `backend-logs`                       | 按 Log4j2 规则输出的后端日志，用于定位 HTTP、执行、调度和持久化问题。                                                                       |

卷挂载和备份口径见 [部署更新与运维](../../deploy/readme.md#更新和运维)、[密钥持久化](../../deploy/DOCKER_DEPLOY.md#persistent-encryption-keys)
及[文章附件说明](../../backend/arte-article/AC3.md)。

## 后台执行与连接恢复

- **AI 派发与确认。** 启用执行和 Worker
  后，后台从耐久工作记录领取任务，按租约及版本推进。模型或工具调用发生在数据库事务之外，完成证据、执行状态和费用按持久化契约确认。无法确认远端结果时进入待核对流程。参见 [执行存储与预算事务](../../backend/arte-ai/docs/contracts/distributed-persistence.md)
  和[AI 配置模板](../../backend/arte-ai/src/main/resources/ai/config/application.properties)。
- **实时输出与耐久重放。** SSE 通知可以包含实时文本预览，耐久事件通过已持久化的序号定位。断线后以已有序号和原调用读取遗漏事件，等待受理的操作使用原操作键确认。通知传输支持进程内
  `local` 和跨节点 `redis`，多实例设置见 [调用及事件接口](../../backend/arte-ai/docs/api/invocation-http-api.md)。
- **索引投影。**
  会话搜索查询和后台扫描有独立开关。扫描保持耐久检查点并分批推进，查询按当前可见性复核命中数据。服务健康、索引就绪和内容新鲜度分别验证。参见 [索引初始化与排障](../../backend/arte-ai/docs/runbooks/conversation-search-initialization.md)
  及 [S5 验收](../../backend/arte-ai/acceptance/conversation-search/s05-acceptance.md)。

## 验证入口

| 检查范围       | 检查方式                                                                                                                                                                                                                                                                                                                              |
|----------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 容器和代理入口 | 查看目标 Compose 项目的服务健康状态。后端探针向 `POST /arte/auth/getPubKey` 请求登录公钥，前端探针读取 Nginx 首页。                                                                                                                                                                                                                   |
| 数据库及权限   | 用实际登录验证权限，核对正式 `Chat` 菜单、文章创建和目标空间访问。真实事务与 Redis 回归见 [R2dbcMySqlIT](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)和 [RedissonReactiveCacheIT](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/RedissonReactiveCacheIT.java)。 |
| 搜索及投影     | 使用隔离 MySQL、Redis、ES 与仓库 [S5 验收脚本](../../backend/arte-ai/scripts/verify-conversation-search-s5.sh)。分别复核中文检索、分页、索引回填和新鲜度。                                                                                                                                                                            |
| 真实模型与重启 | 在隔离环境配置允许的供应商、模型与预算，验证发送、重新生成、停止、结算及重启后读回原回执。现有结论见 [ARTE AI 部署验收](../verification/ARTE%20AI%20部署验收.md)。                                                                                                                                                                    |

运行基线和各阶段技术证据可追溯至 [响应式改造记录](../archive/reactive-refactor/ARTE%20响应式改造记录.md)。
