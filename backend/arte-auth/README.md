# ARTE OAuth 授权服务

`arte-auth` 用 Spring Security 的 Servlet 授权服务器实现 MCP 试点的授权端。它独立启动，复用 `arte-app` 的账号、稳定主体及成员资格。文章 Inspector 公开客户端使用授权码和 PKCE S256，文章 OAuth 资源端由 1B 接入。

阶段 2 增加独立的 `arte-catalog-check` 机密客户端，使用 `client_secret_basic` 和 Client Credentials 访问一个工作空间的目录元数据。S12 增加 `arte-inspector-tools` 公开客户端，使用授权码和 PKCE S256 调用固定的本地文本统计工具。三个客户端各自绑定资源受众和 scope。

## 本地构建与隔离验收

从仓库根目录使用 JDK 21 构建。`arte-app` 使用仓库约定的打包配置。验收需要装好前端依赖、已构建的 Inspector checkout 及其 Playwright 依赖，以及可用的 Chrome 或 `ARTE_PROBE_BROWSER` 指定的 Chromium。

```bash
mvn -f backend/pom.xml -pl arte-auth -am package
INSPECTOR_DIR=/path/to/MCP_Inspector JAVA_HOME=/path/to/jdk-21 \
  bash backend/arte-auth/src/test/fixtures/oauth-1a/run.sh \
    /path/to/arte-app-boot.jar backend/arte-auth/target/arte-auth-1.0-SNAPSHOT.jar local-arte-backend:tag
```

第三个参数使用本机带标准 Arte 入口脚本的后端镜像。隔离脚本需要已缓存的 `mysql:8.4`、`redis:7.4-alpine`、`nginx:1.27-alpine` 和 `eclipse-temurin:21-jre-noble`。脚本新建容器和合成账号，使用仅发布在回环的 HTTPS 代理和临时签名密钥，退出时删除本轮容器、网络、存储和凭据。故障注入只针对脚本新建的数据库。

## 配置与数据所有权

| 设置 | 契约 |
| --- | --- |
| `ARTE_AUTH_ISSUER` | 对外 HTTPS origin。公开文章资源 URI 派生为 `${ARTE_AUTH_ISSUER}/arte/mcp/article`。 |
| `ARTE_AUTH_CLIENT_ID`、`ARTE_AUTH_CALLBACK` | 默认客户端 ID 为 `arte-inspector`。按完整 `http://127.0.0.1:<port>/oauth/callback` 登记回调，端口随试点环境登记。 |
| `ARTE_AUTH_SIGNING_JWK` | 私有 JWK Set 文件路径，使用单个带唯一 `kid` 的 RSA 签名密钥，算法 `RS256`。公开端点 `/oauth2/jwks` 仅返回公钥。 |
| `ARTE_AUTH_DB_URL`、`ARTE_AUTH_DB_USER`、`ARTE_AUTH_DB_PASSWORD` | 独立账号连接到与站点相同的权威 MySQL。JDBC URL 使用 `preserveInstants=true&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true`。 |
| `ARTE_AUTH_RBAC_SESSION_ZONE` | 填写 `arte-app` 读取 RBAC 创建时间所用的 MySQL 会话时区，默认 `Asia/Shanghai`。MySQL 须支持该时区，授权端用它核对稳定主体绑定的原始时间。 |
| `ARTE_AUTH_BIND`、`ARTE_AUTH_PORT` | 默认 `127.0.0.1:12637`。使用转发头时只允许受信代理连接服务，并由代理覆盖对外 host、scheme、port 及来源，清除客户端提供的 `Forwarded` 等头。 |

在全新数据库完成平台初始化后，由管理账号显式执行 [OAuth MySQL DDL](scripts/arte-oauth-ddl-mysql.sql)。授权端仅查询平台账号及成员事实，写入框架授权、同意及业务 grant。列级授权示例见[隔离验收脚本](src/test/fixtures/oauth-1a/run.sh)。使用同库单连接配置，使框架授权码及业务 grant 的更新在同一 MySQL 事务内提交。待授权请求保留 10 分钟供用户同意，授权码有效期 60 秒，访问令牌 5 分钟，grant 最长 8 小时。初始客户端登记在启动时事务写入，后续启用或停用归受控数据库运维角色。

在受控环境停用已登记客户端时，运维方执行带 `enabled = TRUE` 条件的单条更新，将 `enabled` 置为 `FALSE` 并将 `disable_epoch` 加一。恢复时只改 `enabled`，保留代次。用户可在 `/oauth2/grants` 撤销自己的单笔授权。浏览器会话在授权进程维护，空闲期 15 分钟，绝对期限 8 小时。密钥轮换、浏览器跨实例策略、告警和试点接流按目标环境验收。

## 目录 SERVICE 主体与巡检任务

1. 在现有平台和 OAuth 表之后，显式执行 [目录主体 DDL](scripts/arte-oauth-catalog-ddl-mysql.sql)。授权端数据库账号对目录主体表使用 `SELECT, INSERT`，资源端使用 `SELECT`。变更状态由独立运维账号负责。
2. 通过 `ARTE_AUTH_CATALOG_ENABLED=true` 开启签发，配置 `ARTE_AUTH_CATALOG_TENANT_ID`、`ARTE_AUTH_CATALOG_WORKSPACE_ID` 和 `ARTE_AUTH_CATALOG_SECRET_FILE`。文件使用权限受控的 32～64 字符 base64url 秘密。启动时事务登记固定客户端、独立 `SERVICE` 主体和唯一授权空间。秘密以 BCrypt 摘要存储，重复启动核对现有注册并保留停用状态。
3. 查询和停用使用 [运维命令](scripts/catalog-subject-admin.sh)。传入包含受限运维凭据的 MySQL 选项文件及数据库名。`status` 输出主体 ID、空间及当前代次，`disable` 和 `enable` 管理主体，`disable-client` 和 `enable-client` 管理客户端。停用原子递增对应代次，恢复不会使旧令牌重新有效。
4. 资源端启用 `arte.article.mcp.oauth.catalog-enabled` 并配置相同发行者、JWK 和文章游标密钥。公开目录位于 `/arte/mcp/article-catalog`，对应发现地址为 `/.well-known/oauth-protected-resource/arte/mcp/article-catalog`。代理把发现请求转发到应用 base path `/arte` 下的同名路径。
5. 周期性调用 `node backend/arte-auth/tools/arte-catalog-check.cjs`。任务进程配置 `ARTE_CATALOG_ISSUER`、`ARTE_CATALOG_TENANT_ID`、`ARTE_CATALOG_WORKSPACE_ID`、`ARTE_CATALOG_CLIENT_SECRET_FILE` 并信任发行者 HTTPS 证书。每次取新令牌并校验目录分页，最多 10 页、45 秒。巡检只输出 `status` 和 `elapsedMs`，失败非零退出。

隔离脚本末尾传 `2` 执行目录开发回归，传 `joint` 集中验证 1B 与阶段 2。生产调度、代理启用、凭据轮换和发布签核按目标环境办理。[阶段 2 契约](../../docs/design/security/ARTE%20授权认证.md#阶段-2-首个无人值守用例)

## S12 互动文本工具

授权端通过 `ARTE_AUTH_TOOLS_ENABLED=true` 启用固定客户端 `arte-inspector-tools`，与文章 Inspector 使用相同登记回调。资源端通过 `arte.article.mcp.oauth.tools-enabled=true` 启用 `/arte/mcp/tools`，使用相同 HTTPS issuer 和 JWK。两个开关默认关闭。代理将 `/.well-known/oauth-protected-resource/arte/mcp/tools` 转发到应用 base path `/arte` 下的同名路径。

工具令牌受众为 `{issuer}/arte/mcp/tools`，scope 为 `mcp:tools:invoke`。每笔授权绑定用户选择的一个工作空间。工具调用需提供 `scope`、本人当前文本工具 `bindingId`、`operationId` 和 `text`。先通过现有站点工具管理发布 `text.countCodePoints@v1` 并准备该空间内的个人绑定。执行使用原有免费策略和工具 Worker，Worker 配置经审核的工具清单摘要。[现有工具部署路径](../arte-ai/docs/runbooks/tool-deployment.md)

`text.countCodePoints` 返回 `succeeded` 和 `codePoints`，或返回 `pending`。收到 `pending` 时在同一授权下使用相同 `operationId` 和参数重试以读取原调用，操作键不延长总执行期限。受理、派发、调用本地适配器和结果交付均复核当前授权。请求的工具文本按现有 Invocation 快照策略保存，审计日志记录授权和调用关联字段。

隔离脚本末尾传 `3` 验证实际 Inspector 调用、同一授权内的幂等重放和排队撤权。用 `ToolManifestCalculatorTest` 计算清单时同时设置 `ARTE_AI_ENABLED=true` 和 `ARTE_ARTICLE_WRITING_ENABLED=true`。将该轮摘要传给 `ARTE_AI_EXECUTION_SCHEDULING_TOOL_MANIFEST`，与两个测试节点的实际工具清单保持一致。试点放行前另核对目标环境的工具发布、本人绑定、代理及运行保障。[S12 验证记录](../../docs/verification/ARTE%20OAuth%20S12%20文本工具隔离验证记录.md)
