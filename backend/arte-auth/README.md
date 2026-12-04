# ARTE OAuth 授权服务

`arte-auth` 用 Spring Security 的 Servlet 授权服务器实现文章 MCP 试点的授权端。它独立启动，复用 `arte-app` 的账号、稳定主体及成员资格。首期只登记一个 Inspector 公开客户端，使用授权码和 PKCE S256。授权端职责止于签发和 grant 生命周期，文章 OAuth 资源端由 1B 接入。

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
