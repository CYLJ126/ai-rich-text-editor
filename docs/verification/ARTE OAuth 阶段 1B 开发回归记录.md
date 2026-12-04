# ARTE OAuth 阶段 1B 开发回归记录

2026-12-04。S10 实现文章 OAuth MCP 资源端，按 `2026-07-28` 使用异步、无 MCP 会话的传输。`/arte/mcp/article` 默认关闭，开发回归通过临时配置启用。站点 `/arte/mcp` 使用既有站点令牌和四项工具目录。阶段 2 记录首个无人值守用例，端到端验收安排在两阶段编码完成后。[OAuth 专项设计](../design/security/ARTE%20授权认证.md)

## 开发环境与复验

配置 `arte.article.mcp.oauth.enabled` 和 `arte.article.mcp.oauth.issuer`。默认从发行者的 `/oauth2/jwks` 通过 HTTPS 取得公钥，可用 `arte.article.mcp.oauth.jwk-set-uri` 指定受信的内部 HTTPS 地址。资源端使用现有 `arte-app` 的 R2DBC 数据源，并以只读权限查询 OAuth grant 和客户端状态。两个节点配置同一 `arte.article.search.cursor-key`。站点仍使用其普通认证链。

启用 OAuth 需要现有文章写作和 AI 文章来源组件。站点 MCP 启用开关独立于 OAuth，关闭 OAuth 会对资源路径和发现路径返回 `404`。

外部资源发现路径为 `/.well-known/oauth-protected-resource/arte/mcp/article`。代理在启用试点后将该路径转发为主应用 base path 下的 `/arte/.well-known/oauth-protected-resource/arte/mcp/article`。令牌受众使用对外规范资源 URI。Nginx 及相关代理配置仅在开发夹具中临时生成。

```bash
INSPECTOR_DIR=/path/to/MCP_Inspector JAVA_HOME=/path/to/jdk-21 \
  bash backend/arte-auth/src/test/fixtures/oauth-1a/run.sh \
    /path/to/arte-app-boot.jar /path/to/arte-auth-1.0-SNAPSHOT.jar local-arte-backend:tag 1b
```

脚本用本地 Docker 创建全新 MySQL 8.4、Redis 7.4、Nginx、1A 授权端及两套真实 `arte-app`，通过站点接口创建测试账号、空间、文章、集合和共享关系。浏览器使用 1A 的 PKCE 登录和同意，程序化 MCP 验证使用实际签发的访问令牌。临时私钥及数据随脚本清理。[隔离脚本](../../backend/arte-auth/src/test/fixtures/oauth-1a/run.sh)

开发回归的站点 JAR SHA-256 为 `7102bda19ca5807a2ea9f8096c8bc5f2df12f07a161435a086427e9c78d95da0`。后端回归通过 1,192 项，47 项按测试条件跳过，运行参数沿用 S8 已复现的 11 项基线断言排除。最终制品定向回归通过 22 项，覆盖默认关闭、站点认证、OAuth 输出 Schema 及交付前撤权。[基线验证记录](ARTE%20OAuth%20阶段%200%20验证记录.md#MCP-2026-07-28-升级验证)

## 开发回归范围

| 范围 | 已验证结果 |
| --- | --- |
| 协议与入口 | 缺少令牌返回带资源发现信息的 `401`。错误 issuer、audience、过期及另一入口的令牌均拒绝，scope 不足返回 `403`。两个节点均只有三项 OAuth 只读工具，编辑预检无法直接调用。站点四项工具继续正常发现。 |
| 外发与分页 | 正式版本、摘要校验及选区通过。站点可读的共享文章因缺少外发权限而在 OAuth 入口不可见。禁用空间外发后搜索和集合返回空页且无续页提示，站点仍可读取。集合只返回标识和名称，不披露描述和计数。续页可跨节点，另一 grant 无法复用游标。 |
| 撤权与依赖故障 | 单笔 grant 撤销、成员移除和真实站点改密后，两节点均拒绝旧令牌。撤销单笔时独立 grant 继续可用。grant 存储不可读返回 `503`，站点 MCP 可用，恢复后独立 grant 可继续调用。定向回归验证准备好的正文在交付前发现 grant 失效时被丢弃。 |
| 有界执行 | 单工具墙钟预算 12 秒，每节点最多 8 个并发工具调用。请求和业务结果 JSON 各限 64 KiB，SDK 协议包装与文本兼容副本另计。搜索和集合扫描窗口内无法确认下一条可披露结果时省略 `nextCursor`。实际容量和公网安全继续暂缓。 |
| 1A 兼容 | 同一站点制品复跑共用脚本的 `1a` 模式，Inspector 按原流程调用合成工具，签发事务、并发兑换、改密和重启恢复回归通过。 |

## 剩余工作

阶段 2 的首期方案为 `arte-catalog-check` 定时巡检，以 `SERVICE` 主体调用计划中的目录 MCP 服务，scope 为 `mcp:article-catalog:read`。阶段 2 仍需实现 Client Credentials、服务主体和目录入口。整体编码完成后集中验证真实 Inspector 的文章端到端调用、服务主体生命周期、多资源受众隔离及回归矩阵。目标环境签核、容量和公网安全按专项门槛办理，试点继续关闭。[阶段 2 首个用例](../design/security/ARTE%20授权认证.md#阶段-2-首个无人值守用例)
