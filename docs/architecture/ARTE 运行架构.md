# ARTE 运行架构

仓库提供单套 Compose 部署基线，另支持接入已有 MySQL 和
Elasticsearch。健康探针证明对应入口可以响应。多实例容量、故障切换、数据备份和恢复需在实际拓扑中验证。各能力的范围见 [架构总览](ARTE%20架构总览.md)
，安装、HTTPS、发布及运维步骤见 [Docker 部署](../../deploy/readme.md)。

## 部署拓扑与入口

| 组件           | 仓库基线                                                             | 职责                                                           |
|----------------|----------------------------------------------------------------------|----------------------------------------------------------------|
| 前端与反向代理 | Node.js 22 构建，Nginx 1.27 运行，容器 HTTP 端口 `8080`              | 提供静态站点与路由回退，转发 API、SSE、WebSocket 和 Draw.io    |
| 后端           | Java 21、Spring Boot 4.1.2、WebFlux、Reactor Netty，容器端口 `12636` | 装配公共平台、文章、AI、MCP 和各自配置启用的后台任务           |
| MySQL          | MySQL 8.4，默认库 `arte`                                             | 保存源业务状态、授权、回执、耐久事件、费用和 Outbox            |
| Redis          | Redis 7.4，应用使用 Redisson 4.8.0                                   | 提供登录在线状态、缓存、搜索会话和运行协调，按配置通知其他节点 |
| Elasticsearch  | 仓库镜像以 ES 9.4.9 配同版本 IK 构建                                 | 提供全文及相关索引能力，保存文章与会话投影                     |
| Draw.io        | 独立容器，默认镜像标签 `31.4.2`                                      | 经前端 `/drawio/` 提供画布编辑入口                             |

版本以目标环境的 Compose
渲染结果和已运行镜像为准。[前端 Dockerfile](../../deploy/frontend/Dockerfile) · [后端 Maven 基线](../../backend/pom.xml) · [ES Dockerfile](../../deploy/elasticsearch/Dockerfile)

- **内置依赖部署**由主 Compose 启动上述组件。后端依赖 MySQL、Redis、Elasticsearch 健康。前端依赖后端健康及 Draw.io 已启动。宿主
  HTTP 端口由 `ARTE_PORT` 指定，默认
  `8000`。[主 Compose](../../deploy/docker-compose.yml) · [HTTPS 部署](../../deploy/readme.md#自带-https-证书同时保留-http)
- **外部依赖部署**仍启动 Redis、Draw.io、后端和前端。外部 MySQL 须事先准备目标版本的表结构，应用从挂载配置取得
  MySQL、Elasticsearch
  地址及相关设置。[外部 Compose](../../deploy/docker-compose.external.yml) · [部署步骤](../../deploy/readme.md#使用现有-mysql-和-elasticsearch)
- **镜像来源**由部署脚本及 Compose 选择。脚本默认用发布镜像，`--build-local` 从源码构建，后端 Dockerfile 使用仓库示例
  profile 构建。[部署脚本](../../deploy/compose-up.sh) · [后端 Dockerfile](../../deploy/backend/Dockerfile)

浏览器通过 Nginx 进入站点，`/arte` 请求转到后端。`/arte/ai/` 的代理关闭响应缓冲、缓存与压缩，以便转发
SSE。WebSocket、附件上传和流式下载各有匹配规则。[Nginx 模板](../../deploy/frontend/nginx.conf.template)

## 初始化与配置

空 MySQL 数据卷按挂载顺序执行基础表和种子，再按清单加载公共平台、AI、文章与菜单相关
SQL。已有数据卷保留已有结构，升级按来源版本选择适用迁移。后端启动会校验若干已启用能力所需的存储条件，仍须核对应用实际配置与目标
Schema。[初始化清单](../../deploy/mysql/sql/arte-current-schema.sql) · [启动检查入口](../../backend/arte-app/src/main/java/com/arte/app/config/R2dbcTransactionConfiguration.java)

Boot 配置的共享 `ConnectionFactory`、`DatabaseClient` 和 R2DBC 事务管理器支撑公共平台、文章与 AI 的同源事务。内置部署通过
`ARTE_DB_R2DBC_URL`、`ARTE_DB_USERNAME`、`ARTE_DB_PASSWORD` 等传入连接设置，`ARTE_DB_R2DBC_MAX_SIZE`
可调整默认池上限。[宿主应用配置](../../backend/arte-app/src/main/resources/application.yml)

| 配置归属  | 核对内容                                                                                                               |
|-----------|------------------------------------------------------------------------------------------------------------------------|
| 部署配置  | 连接、池容量、发布标识、资源上限及各模块功能开关。查看生效属性和构建 profile。页面或接口的代码存在时，仍需核对对应开关 |
| AI 执行   | 分别核对 AI、执行 Worker、工具和通知传输。SSE 支持 `local` 或 `redis`，跨节点通知需相应配置                            |
| 搜索      | 会话搜索分别控制查询、扫描、回填和校准。文章全文需相应索引与开关，语义检索还需本地推理、向量投影与目标数据回填         |
| AI 控制面 | 数据库保存出口政策、连接、审核方案、实际模型发布、空间选型及预算。应用配置提供运行上限、连接和密钥等部署条件           |

[AI 配置模板](../../backend/arte-ai/src/main/resources/ai/config/application.properties) · [会话搜索配置](../../backend/arte-ai/src/main/resources/ai/config/conversation-search.properties) · [文章搜索配置](../../backend/arte-article/AC7.md) · [数据库控制面](../../backend/arte-app/docs/ai/ai-database-only.md)

## 持久化与恢复来源

| 位置                                | 内容与恢复关系                                                                                                               |
|-------------------------------------|------------------------------------------------------------------------------------------------------------------------------|
| `mysql-data` 或外部 MySQL           | 业务状态、授权、修订、受理回执、耐久事件、结果与账本。默认文章附件字节以分块保存在文章数据库。恢复时同时核对业务引用和原操作 |
| 七牛私有桶                          | 启用七牛时，已完成迁移的文章附件分块依赖对应私有桶与 HTTPS 域名。元数据、权限和对象引用仍由 MySQL 管理                       |
| `redis-data`                        | 登录在线状态、缓存、搜索会话和运行协调数据。Compose 开启 AOF。实时通知中断后可按接口回读已持久化的状态及事件                 |
| `es-data` 或外部 Elasticsearch      | 按代次保存检索投影。根据各索引的初始化、回填和校准流程重建，并验证可查询范围与新鲜度                                         |
| `backend-secrets` 与外部密钥配置    | 密钥卷保留登录使用的 JWT 签名与 SM2 材料。模型凭据加密密钥通过 `ARTE_MODEL_CREDENTIAL_KEY` 提供，恢复数据库时使用匹配的密钥  |
| `backend-logs` 和 `backend-uploads` | 日志卷用于查询后端运行日志。Compose 另保留后端上传目录挂载，文章附件恢复按上表的 MySQL 或私有桶来源核对                      |

[文章附件存储](../../backend/arte-article/AC3.md) · [密钥持久化](../../deploy/DOCKER_DEPLOY.md#persistent-encryption-keys) · [更新与运维](../../deploy/readme.md#更新和运维)

## 后台执行与故障边界

- **派发与结果确认。** 已启用的 Worker 从耐久记录领取工作，以租约或条件更新维持竞争安全。AI
  外部调用在数据库事务之外执行，完成事实、费用和结果按对应契约登记。无法确认远端状态时按原调用核对。
- **流中断与重启。** 实时预览随通知传输，连续恢复以现存的耐久事件、调用状态和结果为准。受理响应丢失用原操作键确认。客户端重连只恢复观察，已发出的供应商请求根据相应的调用与核对契约处理。
- **投影滞后。** 已提交的业务状态与搜索可见性分开判断。检查查询开关、后台工作、索引代次、检查点及数据水位，再判断是否需要回填或重建。受保护的数据仍按当前授权交付。

[执行存储与预算事务](../../backend/arte-ai/docs/contracts/distributed-persistence.md) · [调用和事件契约](../../backend/arte-ai/docs/api/invocation-http-api.md) · [会话索引运行手册](../../backend/arte-ai/docs/runbooks/conversation-search-initialization.md)

## 验证入口

| 检查项         | 可执行验证与已有证据                                                                                                                                                                                                                                                                                                                |
|----------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 服务入口       | 查看目标 Compose 的健康状态。后端探针向 `POST /arte/auth/getPubKey` 请求登录公钥，前端探针检查 Nginx 首页。再实际登录，复核菜单、空间身份和文章读写                                                                                                                                                                                 |
| 数据与附件     | 确认初始化或迁移、R2DBC 事务及 Redis 运行状况。按所用附件模式核对上传、下载、权限和重启后的读回。[MySQL 集成测试](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java) · [Redis 集成测试](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/RedissonReactiveCacheIT.java) |
| 搜索投影       | 分别核实查询就绪、回填和新鲜度。人工复核可见性及命中定位。[会话搜索 S5](../../backend/arte-ai/acceptance/conversation-search/s05-acceptance.md) · [文章搜索 AC7](../../backend/arte-article/AC7.md)                                                                                                                                 |
| 真实模型与恢复 | 隔离环境已有 DeepSeek、Qwen 发送、重新生成、结算及重启后读回调用终态的证据。目标环境仍需独立验证重启后结果正文、在途工作、跨节点通知及实际用户入口。[AI 部署验收](../verification/ARTE%20AI%20部署验收.md)                                                                                                                          |
| 生产运行       | 按目标拓扑验证备份恢复、故障切换、容量与长期稳定性，记录数据库、对象、密钥及索引恢复的依赖关系和耗时                                                                                                                                                                                                                                |
