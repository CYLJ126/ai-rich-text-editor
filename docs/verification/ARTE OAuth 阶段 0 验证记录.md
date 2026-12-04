# ARTE OAuth 阶段 0 验证记录

2026-12-04。首个试点客户端为本机 Inspector。当前协议升级与隔离验证见下节，0.1～0.5 保留首次探针证据。阶段 1A、1B、容量和公网安全继续暂缓。

## MCP 2026-07-28 升级验证

先以候选依赖跑通 Inspector 探针，再升级 Arte。JDK 21 构建的交付包使用 Spring Boot `4.2.0`、Spring WebFlux `7.1.0`、Spring Security Web `7.2.0`、Spring AI MCP WebFlux `2.1.0` 和 MCP Java SDK `2.2.0`。应用入站 MCP 与隔离探针均使用异步 Modern Streamable HTTP，固定协议 `2026-07-28`。正式应用的 `/arte/mcp` 每次请求使用站点令牌，经已有身份与权限校验后进入文章工具，并在结果交付前复核当前会话和资源权限。Arte 作为客户端访问外部工具时沿用对应工具的连接契约。[协议版本](https://modelcontextprotocol.io/specification/2026-07-28/basic/versioning) · [Spring AI 版本](https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now/)

本轮隔离制品 `arte-app-boot.jar` 的 SHA-256 为 `a1c9850e1b7342bf2ebd78eb4d2d3de1ecc7eeec9f07093ad86f9df0bbac9b22`。

| 验证范围 | 隔离观测 |
| --- | --- |
| Inspector 与隔离 HTTPS | 实际 CLI 使用 Modern 协议完成资源发现、预注册、PKCE S256、浏览器回调、工具列表与 `probe.status` 调用。缺失或无效令牌返回 `401`，scope 不足返回 `403`，相邻路由返回 `404`。同一有效令牌交替调用 A、B 节点四次，响应均无 MCP 会话 ID。 |
| 模拟签发 | 错误回调、PKCE、资源均返回 `400`。拒绝同意返回 `access_denied`。同码并发仅一次兑换成功，重放被拒绝。停用后，探针路由及资源发现均返回 `404`。 |
| 真实 Arte 双节点 | 使用隔离 MySQL 和 Redis，以站点令牌在两个节点分别调用 `/arte/mcp` 的搜索、固定版本读取、集合列表及编辑预检。同一令牌在两个节点交替搜索，撤销工作空间成员后另一节点停止返回共享文章，所有者仍可读取。退出后原站点令牌返回 `401`。独立实例集成用例验证交付前复核。 |
| 框架回归 | 补齐延迟 SSE 身份传递、请求追踪及预览 UTF-8 字节预算回归。新版 WebFlux 在 `data:` 后写入空格，预算现按实际帧格式计算。 |

后端隔离回归通过 1,189 项，47 项按测试条件跳过。隔离命令排除了在升级前已复现的 10 项 DDL 文本一致性断言和 1 项模型路由列表断言，仓库内的这些断言保持原样。MCP 相关 MySQL 集成另通过 5 项，1 项外部供应商测试按配置跳过。

仓库当前脚本使用升级后的 JAR。末尾传 `docker-https` 运行 Nginx 与双资源节点，省略时走隔离 HTTP。脚本自动清理本轮合成凭据与容器。

```bash
INSPECTOR_DIR=/path/to/MCP_Inspector JAVA_HOME=/path/to/jdk-21 \
  bash backend/arte-app/src/test/fixtures/oauth-phase0/run.sh /path/to/arte-app-boot.jar docker-https
```

OAuth 授权端及 `/arte/mcp/article` 使用阶段 0 合成夹具验证。1A 真实签发事务和 1B 真实 OAuth 资源授权仍按专项门槛验收。[OAuth 实施与验收](../design/security/ARTE%20授权认证.md#4-实施阶段与验收)

## 0.1 前置交付与版本基线

以提交 `541823b2eb67a9492a73ea46c66c534313df68fa` 为应用基线。用 JDK 21、Maven 离线构建及发布配置模板重新打包，五个 reactor 项目均成功。`arte-app-boot.jar` SHA‑256 为 `0fb3248ef86fbe2a357cb23506a6971aa9fc9eef97f865445e5e157ad6a3712b`。JAR 内解析出的依赖为 Boot 4.1.2、Spring WebFlux 7.0.10、Spring Security Web 7.1.2、Spring AI WebFlux MCP 2.0.2、MCP Java SDK 2.1.0。

本机 Inspector 源码提交为 `2069a1a4`，实际启动器报告 `2.17.0`，依赖的 MCP Client SDK 为 `2.4.0`。以 `2025-11-25`、授权码、PKCE S256 和预注册为首期兼容候选，按实际客户端探针确认。

响应式前置证据包括 S14 隔离恢复、S1a 登录与会话撤销、S1b 账号改名和 S2a 跨实例交付保护。正式生产接流仍按发布门槛签核。现行应用的 WebFlux base path 为 `/arte`，Spring AI 使用异步 Streamable HTTP。新入口使用精确路径 `/arte/mcp/article`，探针单独配置代理及发现路径。[响应式前置验收](ARTE%20响应式持久层改造任务清单.md#生产放行准备) · [账号与跨实例联验](../design/security/ARTE%20S1a%20认证会话开工记录.md#目标环境与成员邀请复验) · [OAuth 专项](../design/security/ARTE%20授权认证.md#4-实施阶段与验收)

## 0.2 Inspector 协议探针

用 JAR 内的实际依赖编译独立 Java WebFlux 夹具。Inspector CLI 本体收到 `401` 后发现资源和模拟授权端，使用预注册的公开客户端及 PKCE S256。隔离 Chromium 完成合成同意并回调 Inspector 的独立回环端口，校验回调的 `state`、`iss`。Inspector 兑换临时签名令牌后发现并调用 `probe.status`，返回 `arte-phase0-ok`。WebFlux 观察到实际协商的 `2025-11-25` 和后续请求携带 MCP 会话标识。发现、回调和调用均通过真实 HTTP。模拟授权端、合成工具及临时密钥仅用于测试。

复验历史 `2025-11-25` 结果时，使用提交 `96f7817c1` 的脚本和 0.1 对应的 Arte 交付 JAR。运行需要 JDK 21、Node、Python 3、OpenSSL、`curl`、`unzip`，以及 Inspector Web checkout 中安装的 Playwright。macOS 默认使用已安装的 Google Chrome，可通过 `ARTE_PROBE_BROWSER` 指定隔离测试用 Chromium。脚本退出后删除本轮浏览器及客户端临时凭据。

```bash
INSPECTOR_DIR=/path/to/MCP_Inspector JAVA_HOME=/path/to/jdk-21 \
  bash backend/arte-app/src/test/fixtures/oauth-phase0/run.sh /path/to/arte-app-boot.jar
```

## 0.3 Docker Nginx 隔离 HTTPS

同一探针以一个模拟授权端、两个 WebFlux 资源节点和一个 Nginx 进程运行。资源和授权节点位于 Docker 内部网络，只有代理发布到宿主回环。Node 和 curl 信任本轮证书。Chromium 仅对本轮测试证书公钥使用进程内信任例外。临时证书和密钥随探针退出清理。

| 检查 | 观测 |
| --- | --- |
| 发现及浏览器回调 | 无令牌返回 `401`，发现元数据中的 `resource` 与代理 URL 一致，授权元数据的 `issuer`、回调 `iss` 及 JWT 的 `iss`、`aud` 对齐。Inspector 经 HTTPS 完成授权、换码、工具发现和调用。 |
| 路由及授权边界 | 夹具拒绝站点类型凭据、错误 `iss`／`aud` 和过期令牌，均返回 `401`。有效签名但 scope 不足返回 `403`。未知工具直接调用被拒绝。旧路径及新路径的额外子路径在此隔离代理均返回 `404`。 |
| 跨节点 MCP 会话 | 节点 A 的现有会话在节点 B 返回 `404`，B 可重新初始化。仅有会话标识而缺少令牌仍返回 `401`。生产会话绑定、路由和撤权由 1B 验收。 |
| 停用探针 | 重载代理后，携带本轮有效令牌访问新路由仍返回 `404`，对应的资源发现路径也返回 `404`。 |

复验时在 0.2 命令末尾增加 `docker-https`。使用本机已缓存的 `node:22-alpine`、`eclipse-temurin:21-jre-noble` 和 `nginx:1.27-alpine`。仓库的生产 Nginx、旧 MCP 路由及网络配置维持现状。

## 0.4 签发、身份和数据契约

隔离 HTTPS 通过了模拟签发的拒绝检查。错误 PKCE、回调、资源均返回 `400`，拒绝同意返回 `access_denied`，同码并发兑换只获得一个 `200`，另一个及后续重放均返回 `400`。成功响应包含 5 分钟访问令牌，无刷新令牌。

已记录账号与稳定主体复用、客户端停用及成员代次、业务 grant、JWT 和浏览器会话参数、失败语义与两应用责任。核对 Spring Security 7.1.2 的正式换码和响应实现后，已将同码串行化、框架授权和业务 grant 的原子提交、重放触发撤销及响应丢失写入 1A 的真实 MySQL 验收。[已定接口和数据契约](../design/security/ARTE%20授权认证.md#68-阶段-0-已定接口和数据契约)

## 0.5 结论与后续门槛

阶段 0 技术工作完成。验收复用了实际包内的异步 MCP 传输和指定的 Inspector CLI。两种模式均运行真实浏览器回调，HTTPS 模式额外运行代理及双节点会话用例。隔离 HTTPS 使用本轮证书，真实试点地址、对外证书和部署权限随实际环境签核。合成工具与已有站点业务数据隔离，探针退出后临时 Docker 资源和凭据已回收。

| 项目 | 已形成的交付与后续条件 |
| --- | --- |
| 版本与探针 | S7 基线 `df929b62f`、客户端协议探针 `803e81001`、隔离 HTTPS `59ac668d`、契约与拒绝用例 `52886b9a`。可按 0.2 的命令重跑。 |
| 1A | 启动前单独确认。按已定契约实现授权应用、真实 MySQL 的签发事务及账号事件复核，并验证数据库最小权限和依赖故障时的拒绝行为。 |
| 1B | 通过 1A 的适用门槛后，再实现真实文章资源入口、三个只读工具、外发校验及跨节点撤权。旧路径是否可达由实际开放范围决定，沿用现有登记调用方。 |
| 试点放行 | 容量与公网安全继续暂缓。目标制品、实际域名证书、最终入口范围、真实授权生命周期和生产签核保留为放行条件。 |

[OAuth 实施顺序与首期门槛](../design/security/ARTE%20授权认证.md#4-实施阶段与验收)
