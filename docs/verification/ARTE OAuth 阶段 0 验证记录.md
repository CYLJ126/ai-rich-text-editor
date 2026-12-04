# ARTE OAuth 阶段 0 验证记录

2026-12-04。首个试点客户端为本机 Inspector。阶段 0 在全新隔离环境使用 Nginx、合成账号与资源。旧 `/arte/mcp` 仅保留已登记调用方，本轮验证新路径及其与旧路径的隔离。历史客户端兼容、实际网络范围、容量和公网安全留待各自专项验收。阶段 1A、1B 暂缓。

## 0.1 前置交付与版本基线

以提交 `541823b2eb67a9492a73ea46c66c534313df68fa` 为应用基线。用 JDK 21、Maven 离线构建及发布配置模板重新打包，五个 reactor 项目均成功。`arte-app-boot.jar` SHA‑256 为 `0fb3248ef86fbe2a357cb23506a6971aa9fc9eef97f865445e5e157ad6a3712b`。JAR 内解析出的依赖为 Boot 4.1.2、Spring WebFlux 7.0.10、Spring Security Web 7.1.2、Spring AI WebFlux MCP 2.0.2、MCP Java SDK 2.1.0。

本机 Inspector 源码提交为 `2069a1a4`，实际启动器报告 `2.17.0`，依赖的 MCP Client SDK 为 `2.4.0`。以 `2025-11-25`、授权码、PKCE S256 和预注册为首期兼容候选，按实际客户端探针确认。

响应式前置证据包括 S14 隔离恢复、S1a 登录与会话撤销、S1b 账号改名和 S2a 跨实例交付保护。正式生产接流仍按发布门槛签核。现行应用的 WebFlux base path 为 `/arte`，Spring AI 使用异步 Streamable HTTP。新入口使用精确路径 `/arte/mcp/article`，探针单独配置代理及发现路径。[响应式前置验收](ARTE%20响应式持久层改造任务清单.md#生产放行准备) · [账号与跨实例联验](../design/security/ARTE%20S1a%20认证会话开工记录.md#目标环境与成员邀请复验) · [OAuth 专项](../design/security/ARTE%20授权认证.md#4-实施阶段与验收)
