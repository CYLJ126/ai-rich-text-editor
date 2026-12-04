# ARTE S1a 认证会话开工记录

2026-12-04 · S1a 开工基线 `1a2b170b7`。四项实施决定已收口，首轮 S0 入口盘点和定向回归通过。S1a
站点会话主链已实现，迁入账号已通过隔离新库联验。OAuth 1B 与阶段 2
已通过集中隔离功能验收，试点仍关闭。容量与公网安全验收暂缓。[集中验收记录](../../verification/ARTE%20OAuth%201B%20与阶段%202%20集中验收记录.md)

## 四项实施决定

1. **改密事务以当前会话代次为条件。** 安全链给出经过验证的站点会话身份及签发代次。旧密码认证从同一账号行取得哈希和代次。两个身份、账号创建时间和代次必须一致。身份不一致返回 `403`，重新认证通过后的代次冲突返回 `409`。事务内按账号 ID、创建时间、有效状态、已验证的旧哈希及同一 `security_epoch` 原子更新密码并递增代次，影响一行才写入审计。条件落空返回 `409`，零次递增和零条成功审计。验收覆盖密码哈希未变但账号停用后恢复的交错、两次并发改密和审计失败回滚。
2. **统一状态转换和结构化审计。** 两个管理入口保留各自授权门控，在现有写事务内复核操作者当前账号代次和管理资格，锁定目标账号后读取其状态。仅有效状态 `1` 转为非有效状态时递增代次。专用停用将其置为 `3`，已处于 `3` 时返回成功且不再更新、递增或写成功审计；恢复及其他实际状态变更记录审计并保留当前代次。账号不存在沿用各入口原有返回语义。复用 `arte_platform_audit`，新装和升级添加可空 `details JSON`，既有动作的记录可继续为空。账号安全事件写 `targetAccountId`、`targetAccountCreatedAt`、`securityEpochBefore`、`securityEpochAfter`、`result`，结果为 `SUCCESS`；账号 ID 和代次以十进制字符串表示，创建时间统一为 UTC。`actor_subject_id` 用平台稳定主体，以现有身份绑定规则在同事务内取得，初次自助改密可在账号锁下建立绑定。先解析操作者再改变账号状态；目标账号以原有 ID 和创建时间记录。`action` 区分改密、停用和状态变更，`operation_id` 复用请求操作标识并支持查证。失败的事务不产生成功审计。
3. **改密入口自行处理 HTTP 结果。** 服务调用采用局部 `skipErrorHandler` 以避免通用弹窗。`200` 和失效会话 `401` 执行本地会话清理及重新登录，复用现有账号缓存清理和用户状态更新方式。`400`、`403`、`409` 展示对应提示并保留弹窗。改密命令返回 `503 PLATFORM_AUTHORITY_UNAVAILABLE` 时，错误详情附 `commitStatus=NOT_COMMITTED` 或 `UNKNOWN`，并固定 `retryableWithSameKey=false`。前置认证失败时命令未执行。客户端遇到未带可信结果标记的 `503`、网关错误、超时或断线，均按 `UNKNOWN` 显示。事务明确未提交时由用户重新操作，未知时提示用新密码登录核对，禁止自动重送。测试覆盖状态、包装、只出现一次提示及本地状态清理。
4. **保留默认单点登录并按账号原子替换。** 公共构建配置为 `login.single-login=true`。单点模式在新 Redis 命名空间按已验证 JWT 中的账号 ID 和创建时间定位一个会话记录，记录含签发代次及 Bearer 的 SHA-256 摘要。Redis 原子比较代次并写入记录和 TTL，低代次不得替换高代次，同代次以最后一次成功原子安装为准。读取、续期和退出只对摘要匹配的记录生效，续期、退出的比较与变更须原子完成。代次比较按完整 `BIGINT` 值，避免浮点截断。多会话模式继续按令牌摘要定位各自记录。模式与命名空间按部署固定，用户在新应用重新登录。两种模式都以 MySQL 当前代次决定资格，无须扫描在线键。[公共构建配置](../../../backend/profile/common.properties)

## S0 入口盘点

| 入口或来源 | 当前路径及 S1a 边界 |
| --- | --- |
| `POST /auth/login`、`/auth/getPubKey` | `AuthorizationController` 处理凭据登录及现有公钥。`UserServiceImpl` 和 `R2dbcRbacUserStore` 读账号，`OnlineServiceImpl` 安装 Redis 会话。登录加入签发前条件复核，保留现有凭据传输。 |
| 普通受保护请求、`/auth/onlineInfo`、续期、`/auth/logout` | 安全链恢复认证，`ReactiveOnlineSessions` 查找、续期和退出。旧文章 MCP 的调用身份和已有连接的后续交付按 S2a 入口核对。安全链保留 WebSocket 路径规则，当前仓库未定位对应服务端处理器。 |
| `POST /auth/changePassword` | `PasswordChangeController` 到 `UserServiceImpl.changePassword`，密码写入 `R2dbcRbacUserStore.updatePassword`。现有旧哈希条件、缓存失效及端到端响应纳入回归。 |
| `POST /rbac/user/updateUser` | `RbacGrantAdministration` 校验 `admin` 或 `rbac:grant`，`R2dbcRbacUserStore.update` 可写账号状态和用户名。审批、状态转换、代次和审计在同源事务落实。用户名仍按既有账号匹配规则处理。 |
| `POST /rbac/user/deactivateUser` | `R2dbcRbacAccountService` 在事务内复核 `admin` 或 `user:delete`，经独立 SQL 写入停用状态，与通用入口共享状态转换和审计规则。 |
| `POST /rbac/user/addUser`、MySQL 初始化 | 应用新增和 `arte-rbac-dml-mysql.sql` 为已定位的账号创建来源，使用 `security_epoch` 默认值，禁止复用已退休身份。本次按同版本 deploy 清单创建新库，通过迁移工具导入历史账号。 |

在当前生产源码和仓库部署 SQL 中，状态及密码的既有业务写入集中于上表三条变更路径。未定位独立管理员重置、硬删除或账号自助注销写入口。测试夹具的直接 SQL 单列，不视为生产入口。外部运维与批处理需在目标环境发布清单核实。目标部署还要记录 `login.single-login` 的实际值、会话命名空间及数据库版本。[站点入口](../../../backend/arte-app/src/main/java/com/arte/app/web/controller/rbac/AuthorizationController.java) · [账号管理入口](../../../backend/arte-app/src/main/java/com/arte/app/web/controller/rbac/UserController.java) · [账号存储](../../../backend/arte-app/src/main/java/com/arte/app/service/rbac/R2dbcRbacUserStore.java) · [专用停用](../../../backend/arte-app/src/main/java/com/arte/app/platform/identity/R2dbcRbacAccountService.java) · [新装 SQL 清单](../../../deploy/mysql/sql/arte-current-schema.sql)

## 基线证据

JDK 21、Maven `-Pdev,arte-reactive-it` 定向 `verify` 通过 45 项，失败、错误及跳过均为 0。41 项覆盖响应式安全链、会话身份、H2 账号绑定及既有 MCP 配置和工具适配。另有 2 项 MySQL 回归覆盖会话重查当前账号和改密条件更新及回滚，2 项 Redis 回归覆盖登录存储、续期和退出。真实存储使用本机回环随机端口的临时 MySQL 8.4 和 Redis 7.4，用后清理。另行重跑 `PlatformMcpToolIntegrationTest`，4 项本地测试通过，1 项外部供应商测试按配置跳过。首次运行的回环监听问题在获准的本机执行中消失。

S1a 实现后在本机临时 MySQL、Redis 和两个独立 WebFlux HTTP 监听上复验。审计故障使改密回滚并返回 `NOT_COMMITTED`。提交后的响应在客户端测试夹具中丢弃，两个节点上的旧会话均被拒绝，新密码可登录，数据库只推进一次代次并写一条成功审计。定向用例也覆盖账号停用与恢复、并发改密、单点替换、旧会话续期与退出和 Redis 恢复命名空间隔离。既有库升级脚本曾在隔离结构上验证检查、迁移及重跑。

### 独立复核后的回归与放行条件

隔离回归覆盖签发前复核与改密的两种交错、两个管理入口的授权与审计失败回滚、停用恢复期间的登录及改密，以及 `200`、`400`、`401`、`403`、`409`、`503` 的改密响应和界面行为。提交阶段断开数据库连接时返回 `UNKNOWN`。迟到的改密响应保留新登录的会话。登录依赖故障返回 `503 PLATFORM_AUTHORITY_UNAVAILABLE`。容器回环就绪探针在迁移字段缺失或 Redis 会话操作失败时返回 `503`。

- 本次采用新代码和全新数据库。已对本轮选定账号和个人数据完成隔离导入、对账及应用验证。实际发布仍须核对同版本清单、导入范围、MySQL 主库、Redis 脚本权限、独立会话命名空间和单点登录配置。[历史数据迁移](../../../migration/README.md)
- 按目标拓扑验证认证限流、密码计算争用、鉴权延迟和故障容量，检查凭据脱敏及真实告警送达。公网放行仍需高权限 MFA 和恢复、会话绝对有效期、密钥轮换及实际发布制品的安全扫描。

## 后续阶段开工决定

- S1b 保留 `rbac:grant` 的既有受信管理员权限。高权写入在事务内复核当前账号、会话代次及权限，并记录同源审计。新建账号、默认标签、菜单和操作权限同事务完成。
- 账号改名保留同一账号的 RBAC 绑定，递增代次，保留旧登录名并写入结构化审计。改名、绑定迁移、审计和缓存失效同事务提交。绑定校验来源存在及目标启用状态。隔离回归覆盖审计失败回滚、旧名大小写变体拒绝、无效绑定和停用与授权交错。
- S2a 按交付配置核对当前数据交付入口。受保护流在适用的撤权后停止交付；已经受理的后台任务继续按执行及费用契约处理。
- S2b 按交付 Compose 的默认启用入口验收，包括旧文章 MCP、AI 自动化和 Agent，工具沿用现有风险审批。容量和公网安全验收暂缓，历史导入沿用现有迁移工具。

## 目标环境与成员邀请复验

本机 Docker 使用提交 `7bd82dff4` 构建 JAR，两节点共用隔离 MySQL 8.4 和 Redis 7.4，经 Nginx 分别访问。源库为只读，测试资源在验收后回收。

- S1a 迁入 `zhangsc` 账号、个人默认空间、136 个标签、48 条便笺和 21 条便笺标签关联，所选范围对账无阻断和警告。节点 A 改密，两节点旧令牌返回 401，旧密码登录被拒绝，节点 B 可用新密码登录。
- S1b 隔离账号改名后保留原账号 ID 和两条操作授权，旧令牌失效，旧名不可复用，数据库有一条对应的结构化审计。
- S2a 节点 A 正式移除测试成员后，节点 B 保留登录会话，但正文、历史版本和附件 Range 请求返回 404，复用的 MCP 会话停止交付该文章。延迟 Outbox 并确认发布尝试为 0 后复验通过。
- S2a 首轮邀请请求返回 400。另用发布配置复现，原因是查重 SQL 的时间参数超出微秒精度。修复提交 `4c67a0df4` 通过 3 项 MySQL 邀请用例和 12 项空间装配用例。双节点 HTTP 复验中，默认到期的成员邀请和显式到期的访客邀请均返回 200，使用原幂等键重放返回原邀请，换新键重复邀请返回 409，已过期输入返回 400。节点 B 接受后能读取空间，节点 A 移除后节点 B 读取返回 404。
- S2b 使用合成文本验证 `deepseek-flash`。Arte 账户上限 1 元，预检 0.00112 元，供应商报告 10 个输入和 3 个输出 token。数据库记录一次执行尝试，应用账本结算 0.000095 元，冻结归零，测试凭据已在应用中撤销。实际出账与外部工具按启用条件验收。

剩余条件及暂缓项见[总设计验收与放行](ARTE%20身份、访问控制与安全治理设计.md#本轮验收与后续放行)。

## OAuth 阶段 0

以本地 Inspector 2.17.0 所带的客户端 SDK 2.4.0 和应用现有 Spring AI 2.0.2／Java SDK 2.1.0 运行探针。模拟授权端及元数据，客户端收到 `401` 后完成资源与授权端发现，生成预注册客户端的授权 URL，用测试回执走完 PKCE S256 换码。客户端带探针令牌通过临时 Java WebFlux 的真实回环 HTTP 路由完成初始化、`tools/list` 和 `tools/call`。

Java WebFlux 探针声明支持 `2024-11-05`、`2025-03-26`、`2025-06-18`、`2025-11-25`。后续 S7 在隔离 Docker Nginx HTTPS 上使用真实
Inspector CLI 完成浏览器回调、协议协商及合成工具调用，该轮记录的协议为 `2025-11-25`。S8 固定经过新一轮探针的 `2026-07-28`
。S9 使用站点实际改密入口验证旧 OAuth 浏览器会话失效、改密前发出的授权码不可兑换。S11
集中验收确认改密后两个资源节点均拒绝旧访问令牌。[阶段 0 证据](../../verification/ARTE%20OAuth%20阶段%200%20验证记录.md) · [1A 验证记录](../../verification/ARTE%20OAuth%20阶段%201A%20验证记录.md) · [集中验收记录](../../verification/ARTE%20OAuth%201B%20与阶段%202%20集中验收记录.md)
