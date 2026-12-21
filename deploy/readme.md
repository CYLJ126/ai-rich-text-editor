# Docker 部署

全新数据库统一从 `mysql/sql/arte-current-schema.sql` 依次加载站点基础与首页、RBAC、平台、AI 和文章 SQL。
站点建表使用 `backend/arte-app/scripts/arte-site-init-mysql.sql`。RBAC、平台和 arte-app 的 AI 各有一份 DDL 和一份 DML，
由清单按组先建表、再写入种子数据。
发布包包含初始化清单引用的 `backend/arte-*/scripts` SQL，解压时保留与 deploy 相邻的目录结构。
SQL 出错会停止初始化。

Compose 默认使用镜像自带的 BGE Small，开启 AI 时装配本地 Embedding。
聊天模型通过当前模型管理流程配置连接、发布、空间启用和本人预算。验收范围和实测结果见 [ARTE AI 部署验收](../docs/verification/ARTE%20AI%20部署验收.md)。

这套部署采用成熟开源项目常见的“CI 构建镜像，Compose 只负责运行”模式：

- GitHub Release 发布时，GitHub Actions 构建 linux/amd64、linux/arm64 镜像并推送到 GHCR。
- Release 同时附带完整的 deploy 压缩包。
- 使用者不需要 Java、Node.js、Maven 或 npm，只需要 Docker Engine / Docker Desktop 和 Compose 插件。
- 仓库开发者可用一个参数切换为本地源码构建，产出的运行结构与发布镜像一致。

## 一键启动

首次启动前，在 `deploy` 目录将 `.env.example` 复制为 `.env`。默认开启 AI，请在 `.env` 中填写
`ARTE_MODEL_CREDENTIAL_KEY`。全新库可用 `openssl rand -base64 16` 生成密钥，已有库需使用其原密钥。后端入口会校验它能否解码为 16 字节 SM4 密钥。需要 Worker 领取工具任务时，在同一个 `.env` 填写已审核的 `ARTE_AI_EXECUTION_SCHEDULING_TOOL_MANIFEST`。仅部署基础功能时，可设置 `ARTE_AI_ENABLED=false`。

准备好 `.env` 后，在 `deploy` 目录运行以下命令。

    # Windows PowerShell
    .\compose-up.ps1

    # Linux / macOS
    ./compose-up.sh

脚本等待 MySQL、Redis、Elasticsearch、后端和前端全部健康后返回成功。随后访问以下地址。

    http://localhost:8000

.env.example 中的数据库等服务密码是本机验证默认值，部署到公网前必须修改 MySQL、Elasticsearch 及可选 Kibana 的密码。SM2 和 JWT 密钥无需手工编写，首次启动自动生成并持久化。

标准版和外部依赖版默认开启 AI、文章工作台、白板、MCP、Elasticsearch 投影、语义检索、AI 自动化及 Agent。
附件默认使用 `local`，首页为 `/Article`。各开关的依赖和覆盖方式见 [配置参考](#compose-env-reference)。
内置 Nginx 在 `/arte/mcp` 按 Streamable HTTP 转发。客户端使用 MCP `2026-07-28`，每次请求携带有效的 ARTE 站点令牌。Inspector 可用 `--protocol-era modern`。部署额外的反向代理时，同样关闭该路径的响应缓冲和压缩。

## 初始化与首次登录

全新数据库会导入管理员 `admin`，初始密码为 `Aa111111`，以及启用状态的角色和菜单。首次登录后请立即修改密码。通过后台管理创建新用户前，在部署环境设置
`JWT_DEFAULT_PASSWORD`。它只用于新用户的初始密码。登录会话默认有效 2 小时，认证通过时刷新有效期。

全新初始化按当前平台、AI 与 article Schema 建表，模型和文章内容通过现行应用入口创建。初始化仅在空 MySQL
数据卷执行，脚本出错立即停止。已有数据库由使用者按自己的数据处置方案准备，应用启动不会删除数据或自动导入历史内容。
内置 MySQL 从 `MYSQL_DATABASE` 和 `MYSQL_USER` 创建数据库和应用账号，后端默认使用同一组值连接。

空库初始化会直接向默认 `admin` 账号授予 `aiConfiguration:manage` 和 `aiSecurity:manageEgress`，由该账号完成 AI 首次配置。
将相关工作交给其他账号时，通过系统管理按职责分配模型目录或出口策略操作。

全新数据库初始化会预置四个默认工具。启用 AI 的后端启动时自动预检并发布 Unicode 码点统计、文章编辑预览、工作空间信息修改和
ModelScope Bing 搜索。文章编辑预览在启用 `arte.article.writing.enabled` 后发布。工作空间信息修改仍需请求人本人确认，重启会保留已发布、已弃用和已停用的版本。

已有数据库可使用下列命令补发布。部署须启用 `arte.ai.enabled` 和 `arte.article.writing.enabled`。 传入管理员可管理的租户和工作空间
ID，并在提示时输入管理员访问令牌。自动化部署可通过环境变量 `ARTE_TOOL_INIT_TOKEN` 注入令牌。

```sh
python3 deploy/backend/init-tools.py http://localhost:8000 TENANT_ID WORKSPACE_ID
```

## SM2 / JWT 密钥自动生成

在 `.env` 中留空 `SECURITY_SM2_PRIVATE_KEY`、`SECURITY_SM2_PUBLIC_KEY`、`JWT_BASE64_SECRET_KEY` 即可。后端首次启动生成 SM2 密钥对和 64 字节随机 JWT 签名密钥，保存在 `backend-secrets` 数据卷中；镜像构建、重启和容器重建都复用原值，不会每次更换。不同新安装生成不同密钥，私密文件仅文件所有者可读写，不进入镜像或日志。

已有 `.env` 显式指定的密钥仍会导入并保存，升级不会偷偷轮换旧密钥。只指定 SM2 私钥也可自动推导公钥；同时指定时会检查是否配对。请将 `backend-secrets` 与数据库一起备份；删除该卷且不提供原密钥会导致重新生成、旧登录令牌失效。更改 Compose 项目名也会切换到另一组数据卷。

直接运行 JAR 时，在运行目录的 `config/application.properties` 设置 `jwt.base64-secret-key`，或者注入环境变量
`JWT_BASE64_SECRET_KEY`。首次部署可用 `openssl rand 64 | openssl base64 -A` 生成单行密钥。新建用户的初始密码可用
`jwt.default-password` 或 `JWT_DEFAULT_PASSWORD` 提供。需要调整会话时长时，可在外置配置中设置 `jwt.session-ttl`，例如 `2h`。

## 自带 HTTPS 证书，同时保留 HTTP

将 PEM 格式的完整证书链和未加密私钥放在 `deploy/certs/`（已被 Git 忽略），在 `.env` 设置：

```dotenv
ARTE_PORT=8000
ARTE_HTTPS_PORT=8443
ARTE_TLS_CERT_FILE=./certs/fullchain.pem
ARTE_TLS_KEY_FILE=./certs/privkey.pem
```

证书在其他目录时填写绝对路径，Windows 建议使用正斜杠。证书需匹配实际访问域名。启动命令：

    .\compose-up.ps1 -Https
    ./compose-up.sh --https

本地源码构建时加上 `-BuildLocal` / `--build-local`。HTTP 仍通过 `http://localhost:8000` 访问；HTTPS 使用 `https://你的域名:8443`，端口均可修改。不强制将 HTTP 跳转到 HTTPS；如只允许内网使用 HTTP，请通过防火墙限制该端口。未传 HTTPS 参数时不需要证书。

HTTPS 使用 TLS 1.2/1.3，网页、接口和 WebSocket 共用同一个 Nginx 入口。证书续期由使用者负责；替换证书后重建前端容器，让只读挂载重新读取文件：

    docker compose -f docker-compose.yml -f docker-compose.https.yml -f docker-compose.logging.yml up -d --no-deps --force-recreate frontend

源码构建部署需在 HTTPS 文件前再加 `-f docker-compose.build.yml`。之后更新或重建前端也必须携带 HTTPS 覆盖文件，否则会移除 HTTPS 配置。参考 [Nginx 官方 HTTPS 配置](https://nginx.org/en/docs/http/configuring_https_servers.html)。

## 从当前源码构建

尚未发布 GHCR 镜像，或者需要验证当前修改时：

    .\compose-up.ps1 -BuildLocal

    ./compose-up.sh --build-local

本地构建使用 docker-compose.build.yml 覆盖镜像来源。后端与前端都在多阶段 Dockerfile 中编译，宿主机不需要安装构建工具。

## 使用现有 MySQL 和 Elasticsearch

外部依赖模式启动后端、前端、Redis 和 Draw.io。先用 MySQL 客户端向已创建的空数据库导入基础、RBAC 和各模块表。在
`deploy` 目录运行下方命令。`arte` 为目标库名，连接参数由 MySQL 客户端读取。

    sh ./mysql/init-external.sh arte --host=db.example.com --user=deploy_admin --password --ssl-mode=REQUIRED

执行命令的环境需有 `sh` 和 `mysql`，Windows 可使用 WSL。用于导入的账号需有目标库的建表等权限。准备可访问的
Elasticsearch 后再启动应用。默认开启的文章投影和检索需要外部 Elasticsearch 安装与自身版本匹配的 `analysis-ik`。
后端默认从源码仓库的 `backend/profile/app.properties` 读取 `spring.r2dbc.*`
和 `elasticsearch.*`，以及文章 Elasticsearch 命名空间、AI 会话索引读写别名、代次前缀和同步代次；其余容器配置由 Compose 管理。

    .\compose-up.ps1 -External
    ./compose-up.sh --external

本地源码构建：

    .\compose-up.ps1 -External -BuildLocal
    ./compose-up.sh --external --build-local

配置文件在其他位置时，在 `.env` 设置 `ARTE_BACKEND_CONFIG_FILE`；Release 部署包不包含你的私有后端配置，因此必须提供该文件。容器需能访问配置中的 MySQL/Elasticsearch 地址；如果服务在 Docker 宿主机上，请在配置中使用 `host.docker.internal` 或宿主机局域网 IP，不要使用 `localhost`。

多套应用共享 Elasticsearch 时，可在上述文件中为每套环境设置独立的索引名称，例如：

```properties
arte.article.search.elasticsearch.namespace=stable
arte.ai-search.index.read-alias=conversation-stable-read
arte.ai-search.index.write-alias=conversation-stable-write
arte.ai-search.index.generation-prefix=conversation-stable-v2
arte.ai-search.sync.generation=conversation-stable-v2-g01
```

会话搜索代次必须以配置的 `generation-prefix` 加 `-` 开头。使用含本功能的后端镜像，修改文件后重建后端容器；直接运行 JAR 时，
`dev` 构建会把这些值过滤进制品，或可通过 Spring 运行时属性覆盖。

## 已有数据库升级文章标签与目录位置

旧库如有 `arte_article_tag`、`arte_article_document_tag` 和 `arte_article_folder_membership`，在启动新版前先备份并停掉所有应用写入。
使用 MySQL 客户端的批处理模式依次执行以下步骤。新库只使用空库初始化入口。

1. 执行 [数据回填 SQL](../backend/arte-article/scripts/arte-article-tags-location-upgrade-mysql.sql)。它会保留旧表，把目录代次回填到
   `arte_article_location.membership_generation`，并把旧标签和绑定分别迁入 `arte_platform_tag`、`arte_platform_resource_tag`。
   同空间同规范名沿用平台标签及其现有状态，已归档标签不会被重新激活，历史绑定仍可查询。
2. 确认回填成功后启动新版，核对文章标签、按标签筛选、目录共享及匿名链接。使用 Elasticsearch 的工作空间需要从文章主页的索引管理发起
   一次重建，使索引中旧标签 ID 和名称与迁移结果一致。
3. 所有节点切换且验收通过后，执行 [旧表清理 SQL](../backend/arte-article/scripts/arte-article-tags-location-retire-mysql.sql) 删除三张旧表。
   回填 DDL 会先提交，标签和代次回填在一个事务内提交。回填失败时修复报错后可在停写期间重试。新版开始写入后，如需回滚，请使用升级前的备份和恢复方案，
   旧表中的数据不会随新写入同步。

## 附件保留升级与隔离恢复

已有数据库升级时先执行[附件保留增量 SQL](../backend/arte-ai/scripts/arte-ai-attachment-retention-migration.sql)，再启动新版后端。新装由基线执行该脚本。

恢复旧备份时使用独立的数据库、媒体卷和 Compose 项目。完成 MySQL 日志重放后，用 `docker-compose.recovery.yml` 覆盖文件启动单个校验后端，并通过 `ARTE_RECOVERY_CHECKPOINT_FILE` 提供独立归档的可信检查点。证据缺失、数据库身份不符或日志未重放到检查点时，校验后端拒绝启动。校验和批准完成后才切换入口。[图片保留、检查点与重放契约](../docs/design/ai/ARTE%20AI%20多模态与图片生成.md#47-图片元数据与备份的保留和删除)

## 可选 Kibana

    .\compose-up.ps1 -Observability

    ./compose-up.sh --observability

Kibana 默认只监听 127.0.0.1:5601。Compose 会自动设置 kibana_system 密码，不需要再手工运行 Elasticsearch 初始化脚本。

本地源码构建并同时启动 Kibana：

    .\compose-up.ps1 -BuildLocal -Observability

## 挂载 BGE Large 模型

把 ONNX 权重和分词器放在宿主机同一个目录下，例如 `deploy/models`。按实际文件名设置 `.env`。

```dotenv
ARTE_AI_LOCAL_EMBEDDING_PROVIDER=bge-large
ARTE_AI_LOCAL_EMBEDDING_MODEL_DIR=./models
ARTE_AI_LOCAL_EMBEDDING_MODEL_URI=file:/app/models/model.onnx
ARTE_AI_LOCAL_EMBEDDING_TOKENIZER_URI=file:/app/models/tokenizer.json
```

Linux 或 macOS 用 `./compose-up.sh --embedding-models`，Windows 用 `.\compose-up.ps1 -EmbeddingModels`。
该选项把已有的宿主机目录只读挂载到 `/app/models`，可与外部依赖、源码构建和 HTTPS 选项叠加。
直接调用 Compose 时，在对应的基础文件后追加 `-f docker-compose.embedding.yml`。

<a id="compose-env-reference"></a>

## `.env` 配置参考

下表覆盖 [`.env.example`](.env.example) 中的 52 项。默认值是源码示例中的值，标为“留空”时仍按各行的条件生效。
标为“注释”的三项按用途启用。密码和 Kibana 密钥的示例值用于本地验证，正式部署应为每套环境设置独立值。
修改 `.env` 后重新运行对应模式的启动脚本，让 Compose 应用新配置。

### 镜像、端口与运行资源

| 配置 | 默认值 | 用途与生效条件 |
| --- | --- | --- |
| `ARTE_REGISTRY` | `ghcr.io/cylj126` | 发布镜像的 registry 和命名空间。使用发布镜像时生效。 |
| `ARTE_IMAGE_NAME` | `ai-rich-text-editor` | 发布镜像的名称前缀。Compose 为后端、前端和 Elasticsearch 自动追加服务后缀。 |
| `ARTE_VERSION` | `latest` | ARTE 发布镜像标签。Release 部署包默认使用同次发布的 `sha-<完整提交 SHA>` 标签。可显式设置为对应镜像的其他已发布标签。 |
| `ARTE_BIND_ADDRESS` | `0.0.0.0` | 前端映射到宿主机时的监听地址，适用于 HTTP 和可选 HTTPS。仅供本机访问时用 `127.0.0.1`。 |
| `ARTE_PORT` | `8000` | 宿主机 HTTP 端口，映射到前端容器的 `8080`。 |
| `ARTE_HTTPS_PORT` | `8443` | 宿主机 HTTPS 端口。加载 HTTPS 覆盖文件时映射到前端容器的 `8443`。 |
| `ARTE_TLS_CERT_FILE` | `./certs/fullchain.pem` | PEM 完整证书链的宿主机路径。仅 HTTPS 模式使用，相对路径以 `deploy` 为基准。 |
| `ARTE_TLS_KEY_FILE` | `./certs/privkey.pem` | 与证书匹配的未加密 PEM 私钥路径。仅 HTTPS 模式使用，相对路径以 `deploy` 为基准。 |
| `TZ` | `Asia/Shanghai` | 后端、前端等接收此变量的容器使用的时区。数据库会话时区由 MySQL 和 R2DBC 连接参数控制。 |
| `JAVA_OPTS` | `-Xms512m -Xmx2g` | 两种 Compose 模式的后端 JVM 参数，可在内存参数后追加 JVM 系统属性。 |
| `ES_JAVA_OPTS` | `-Xms1g -Xmx1g` | 内置 Elasticsearch 的 JVM 参数。连接外部 Elasticsearch 时在其自身部署中调节。 |

### 数据库与平台

| 配置                           | 默认值            | 用途与生效条件                                                                                                                                                                                                     |
|--------------------------------|-------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `ARTE_BACKEND_CONFIG_FILE`     | 注释              | 外部依赖模式使用的宿主机配置文件。省略时使用源码中的 `../backend/profile/app.properties`。入口读取 `spring.r2dbc.*`、`elasticsearch.*` 和指定的文章及 AI 会话索引隔离配置；其他设置仍由 Compose 或运行时参数提供。 |
| `MYSQL_DATABASE`               | `arte`            | 内置 MySQL 在空数据卷首启时创建的数据库，也是后端默认 R2DBC URL 的库名。                                                                                                                                           |
| `MYSQL_ROOT_PASSWORD`          | `arte_root_2026`  | 内置 MySQL 的 root 密码。在空数据卷首启时设置，后续健康检查使用此值。                                                                                                                                              |
| `MYSQL_USER`                   | `arte`            | 内置 MySQL 在空数据卷首启时创建的应用账号，标准版后端也以此账号连接。                                                                                                                                              |
| `MYSQL_PASSWORD`               | `arte_mysql_2026` | 内置 MySQL 的应用账号密码。在空数据卷首启时设置，标准版后端也用它认证。已有库修改密码时，两边需同步。                                                                                                              |
| `ARTE_DB_R2DBC_MAX_SIZE`       | `12`              | 每个后端实例的 R2DBC 连接池上限，API 与后台 Worker 共用。两种模式均传入，外部文件可用 `spring.r2dbc.pool.max-size` 直接覆盖。                                                                                      |
| `ARTE_DB_R2DBC_URL`            | 注释              | 标准版后端的 R2DBC URL。省略时连接 `mysql:3306` 的 `MYSQL_DATABASE`，启用 TLS 并使用 `Asia/Shanghai` 会话时区。外部依赖版使用外置文件的 `spring.r2dbc.url`。                                                       |
| `ARTE_PLATFORM_OUTBOX_ENABLED` | `true`            | 平台 Outbox 投递开关。两种模式均生效，按平台事件消费者的需要设置。                                                                                                                                                 |

### Elasticsearch 与 Kibana

| 配置 | 默认值 | 用途与生效条件 |
| --- | --- | --- |
| `ELASTIC_PASSWORD` | `arte_elastic_2026` | 内置 Elasticsearch 的 `elastic` 用户密码。标准版后端和 Kibana 初始化服务用它访问 Elasticsearch，外部版的连接凭据来自外置文件。 |
| `KIBANA_PASSWORD` | `arte_kibana_2026` | `kibana_system` 服务账号的密码。仅标准版启用 `observability` profile 时用于初始化并连接 Elasticsearch。 |
| `KB_ENC_KEY` | `arte-encrypted-saved-objects-key-2026` | Kibana 保存对象的加密密钥。启用 `observability` 时生效，同一部署应持续使用同一个值。 |
| `KB_REPORTING_KEY` | `arte-reporting-encryption-key-2026` | Kibana 报表任务的加密密钥。启用 `observability` 时生效，同一部署应持续使用同一个值。 |
| `KB_SEC_KEY` | `arte-security-encryption-key-2026` | Kibana 安全会话的加密密钥。启用 `observability` 时生效，同一部署应持续使用同一个值。 |
| `KIBANA_BIND_ADDRESS` | `127.0.0.1` | Kibana 在宿主机的监听地址。仅启用 `observability` 时使用。 |
| `KIBANA_PORT` | `5601` | Kibana 的宿主机端口，映射到容器的 `5601`。仅启用 `observability` 时使用。 |

### 文章与 AI 功能

| 配置                                        | 默认值   | 用途与生效条件                                                                                  |
|---------------------------------------------|----------|-------------------------------------------------------------------------------------------------|
| `ARTE_AI_ENABLED`                           | `true`   | AI 总开关。开启时后端入口要求提供 `ARTE_MODEL_CREDENTIAL_KEY`。基础文章写作由独立开关控制。     |
| `ARTE_ARTICLE_WRITING_ENABLED`              | `true`   | 启用文章工作台及基础 SQL 检索。文章 AI 还需要 `ARTE_AI_ENABLED=true`。                          |
| `ARTE_ARTICLE_CANVAS_ENABLED`               | `true`   | 启用文章白板和手绘，需要文章写作开启。白板 AI 还需要 AI 开启。                                  |
| `ARTE_ARTICLE_MCP_ENABLED`                  | `true`   | 启用 `/arte/mcp` 上的文章 MCP 服务和工具。文章写作与 AI 均需开启。                              |
| `ARTE_ARTICLE_SEARCH_ELASTICSEARCH_ENABLED` | `true`   | 启用文章 Elasticsearch 索引投影和相关检索，需要文章写作开启且 Elasticsearch 可访问。            |
| `ARTE_ARTICLE_SEARCH_SEMANTIC_ENABLED`      | `true`   | 启用文章语义检索，需要文章写作、Elasticsearch 投影、AI 和可用的本地 Embedding provider。        |
| `ARTE_ARTICLE_SEARCH_CHAT_ENABLED`          | 未设置   | 设为 `true` 或 `false` 可覆盖后端的 `arte.article.search.chat.enabled`。省略时沿用后端配置。    |
| `ARTE_ARTICLE_SEARCH_FALLBACK_MODE`         | `LEGACY` | 站内关键词搜索自动回源。`LEGACY` 沿用旧行为，`REJECT` 返回 503，`LIMITED` 按下列实例预算放行。  |
| `ARTE_ARTICLE_SEARCH_FALLBACK_CONCURRENCY`  | 空       | `LIMITED` 必填，填写单个应用实例允许的最大在途自动回源数。                                      |
| `ARTE_ARTICLE_SEARCH_FALLBACK_INTERVAL`     | 空       | `LIMITED` 必填，填写单个实例连续两次自动回源启动的最小间隔，使用带单位的 Spring 时长，如 `2s`。 |
| `ARTE_AI_AUTOMATION_ENABLED`                | `true`   | 启用 AI 工作流运行时，需要 AI 开启。文章工作台中的工作流入口还需要文章写作开启。                |
| `ARTE_AI_AUTOMATION_AGENT_ENABLED`          | `true`   | 启用证据审阅 Agent，需要 AI 和 AI 自动化均开启。                                                |

### AI 事件、Embedding 与 Worker

| 配置 | 默认值 | 用途与生效条件 |
| --- | --- | --- |
| `ARTE_AI_EVENTS_TRANSPORT` | `local` | AI 事件通知方式。`local` 在当前进程内发布，`redis` 复用应用的 Redis 客户端跨实例传输。AI 开启时生效。 |
| `ARTE_AI_LOCAL_EMBEDDING_PROVIDER` | `bge-small` | AI 开启时使用镜像自带的 BGE Small。可显式设为空以关闭，或选 `bge-large` 使用挂载的模型和分词器。 |
| `ARTE_AI_LOCAL_EMBEDDING_MODEL_DIR` | 注释 | 加载 Embedding 挂载覆盖文件时使用的宿主机目录，默认 `./models`，相对路径以 `deploy` 为基准。只读挂载到 `/app/models`。 |
| `ARTE_AI_LOCAL_EMBEDDING_MODEL_URI` | 留空 | `bge-large` 的模型权重 URI。使用容器可读的本地文件，例如挂载后的 `file:/app/models/model.onnx`。 |
| `ARTE_AI_LOCAL_EMBEDDING_TOKENIZER_URI` | 留空 | `bge-large` 的分词器 URI。使用容器可读的本地文件，例如挂载后的 `file:/app/models/tokenizer.json`。 |
| `ARTE_AI_LOCAL_EMBEDDING_GPU_DEVICE_ID` | `-1` | `bge-large` 的计算设备。`-1` 使用 CPU，支持 GPU 的运行环境可填设备编号，例如 `0`。 |
| `ARTE_AI_EXECUTION_SCHEDULING_TOOL_MANIFEST` | 留空 | 已审核的工具发现清单 SHA-256 摘要。AI Worker 领取工具任务时需要此值与当前节点的发现摘要一致。 |

### 登录与模型凭据

| 配置 | 默认值 | 用途与生效条件 |
| --- | --- | --- |
| `ARTE_MODEL_CREDENTIAL_KEY` | 留空 | 数据库中模型供应商凭据的加密密钥。开启 AI 时必填，值为 Base64 编码的 16 字节 SM4 密钥。已有库须使用保存凭据时的原密钥。 |
| `JWT_BASE64_SECRET_KEY` | 留空 | JWT 签名密钥。留空时后端首次启动生成 64 字节随机值并保存在 `backend-secrets`。显式提供时须是至少 64 字节的 Base64 编码值。 |
| `JWT_DEFAULT_PASSWORD` | 留空 | 后台创建新用户时采用的初始密码。只在使用该管理操作前填写。 |
| `SECURITY_SM2_PRIVATE_KEY` | 留空 | 登录用 SM2 私钥。留空时后端首次启动生成密钥对并持久化。显式指定十六进制私钥时可从它推导公钥。 |
| `SECURITY_SM2_PUBLIC_KEY` | 留空 | 登录用 SM2 公钥。通常留空并由私钥推导。显式填写时必须与实际使用的私钥配对。 |

### Nginx 与资讯出站代理

| 配置 | 默认值 | 用途与生效条件 |
| --- | --- | --- |
| `NGINX_SERVER_NAME` | `_` | 前端 Nginx 的 `server_name`。按访问域名调整，适用于 HTTP 和可选 HTTPS。 |
| `NGINX_CLIENT_MAX_BODY_SIZE` | `50m` | Nginx 的通用请求体大小上限。附件 `completeUpload` 路由单独固定为 `512m`，上传还受外层代理和应用限制。 |
| `NGINX_ROOT_REDIRECT` | `/Article` | 访问前端根路径 `/` 时返回的重定向目标。 |
| `NGINX_SPA_FALLBACK` | `/Welcome/index.html` | 前端路由找不到对应静态文件时加载的镜像内 HTML 路径。 |
| `HTTP_PROXY_HOST` | 留空 | 后端资讯抓取使用的 HTTP 代理主机。需要代理的资讯站点应填写容器可访问的主机并配套设置端口。 |
| `HTTP_PROXY_PORT` | `0` | 后端资讯抓取使用的 HTTP 代理端口。配置代理时设为 `1` 至 `65535`。 |

### ICP 备案信息

按需在 `deploy/.env` 中设置以下两项，标准版和外部依赖版使用相同配置。

| 配置 | 默认值 | 用途 |
| --- | --- | --- |
| `ARTE_ICP_NUMBER` | 留空 | 本站完整的 ICP 备案号，包含网站序号。 |
| `ARTE_ICP_DOMAINS` | 留空 | 允许展示的主机名，用英文逗号分隔，例如 `example.com,www.example.com`。不含协议、端口或路径。 |

两项均有值且访问主机名精确匹配时，登录页、首页、文章列表底部和展开的侧栏显示备案链接。
匹配忽略大小写及列表项两端的空格。根域名不会自动匹配子域名。
前端容器启动时生成公开的 `/scripts/arte-icp.js`，只写入上述两项。外层代理或 CDN 应对该路径禁用缓存。
真实值保存在 Git 忽略的 `.env` 中，`.env.example` 保持留空。本地开发见[前端说明](../frontend/README.zh-CN.md#本地预览-icp-备案号)。

首次使用需更新到包含此功能的前端镜像。以后修改配置，在 `deploy/` 下沿用部署时的项目名和 Compose 文件组合，
重新创建前端容器并刷新页面即可，无需重新构建镜像。单独执行 `restart` 不会重新读取 `.env`。

```sh
# 标准版预构建镜像
docker compose -f docker-compose.yml -f docker-compose.logging.yml up -d --no-deps --no-build --force-recreate frontend
# 外部依赖版预构建镜像
docker compose -f docker-compose.external.yml -f docker-compose.logging.yml up -d --no-deps --no-build --force-recreate frontend
```

使用本地构建镜像时，在基础文件后保留对应的 `-f docker-compose.build.yml` 或 `-f docker-compose.external.build.yml`。
启用 HTTPS 时也保留 `-f docker-compose.https.yml`。

## 更新和运维

更新已发布镜像：

    docker compose pull
    docker compose -f docker-compose.yml -f docker-compose.logging.yml up -d --wait

查看状态和日志：

    docker compose ps
    docker compose logs -f backend

停止服务并保留数据：

    docker compose down

删除数据卷会永久删除数据库（含本地附件）、索引和自动生成的密钥：

    docker compose down -v

MySQL 初始化 SQL 只会在全新 mysql-data volume 上运行。部署采用当前模块初始化清单，历史系统的数据处置由使用者独立安排。

## 容器日志轮转

启动脚本会加载 [`docker-compose.logging.yml`](docker-compose.logging.yml)。标准版和外部依赖版都为 `backend`、`frontend`、`redis` 和 `drawio` 的标准输出与标准错误使用 `json-file`。每个日志文件达到 `20m` 时轮转，每个容器最多保留 `5` 个文件。应用写入 `backend-logs` 卷的文件由应用日志配置管理。

直接调用 Compose 时，在原有 `-f` 参数后追加 `-f docker-compose.logging.yml`。源码构建部署在 `up --build` 完成镜像构建后，将日志配置应用到创建或重建的容器。升级已有部署时，沿用原 Compose 项目名和其他覆盖文件，重新执行原启动命令。Compose 会重建日志配置发生变化的容器，服务可能短暂中断。

在容器创建后，将 `CONTAINER_NAME` 替换为实际容器名来查看轮转配置。

```sh
docker inspect --format '{{.Name}} {{json .HostConfig.LogConfig}}' CONTAINER_NAME
```

## 镜像发布

.github/workflows/docker-publish.yml 在 GitHub Release 发布后生成以下镜像：

- ghcr.io/cylj126/ai-rich-text-editor-backend
- ghcr.io/cylj126/ai-rich-text-editor-frontend
- ghcr.io/cylj126/ai-rich-text-editor-elasticsearch

镜像包含版本标签和提交 SHA 标签，并附带 SBOM 与 provenance。正式 Release 还会更新 `latest`。
每个 Release 部署包中的示例和 Compose 默认值固定为同次发布的完整提交 SHA 标签，使初始化 SQL 和镜像来自同一次发布。
首次发布后，需要在 GitHub Packages 设置中把三个包改为 Public，匿名用户才能直接拉取。

## 常见问题

- 请使用 docker compose，不要使用已废弃的 docker-compose。
- docker compose up --wait 返回非零时，先运行 docker compose ps 和 docker compose logs SERVICE。
- Docker Desktop 拉取 Docker Hub 出现 EOF 时，检查 Docker Desktop 的代理设置；这是引擎网络问题，不应把临时镜像站地址提交进 Compose。
- 数据库和 Elasticsearch 不暴露宿主机端口。需要排查时使用 docker compose exec。
