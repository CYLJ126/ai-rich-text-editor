# ARTE 响应式持久层改造任务清单

> 盘点基线 `d1dad305d` · 盘点日期 2026-12-02
>
> **持久层改造完成、技术验收通过、生产接流待放行** · S14 收口日期 2026-12-03

本清单记录业务入口、Worker 和公共适配器的持久层改造。任务 01–43 的改造或保留验证记录在单节点清单，跨实例技术验收见多实例清单和 S14 收口结论。[响应式持久层设计](../architecture/ARTE%20响应式持久层设计.md) · [试点验收记录](ARTE%20响应式持久层试点验收.md)

## 完成标记

- `[ ]` 表示待确认基线、待实施或待验收。完成代码和单节点验收后改为 `[x]`，在该项下记录提交、验收入口、环境和证据链接。已有实现经对照满足设计时，也可逐项记录保留理由和验证结果后勾选。
- 单节点使用真实业务入口及独立存储。读取检查返回、空值、权限、SQL 投影和往返次数，写入检查版本、锁顺序、回滚、回执及实际副作用。需要跨存储的项，使用独立 Redis、Elasticsearch 或对象存储验证对应路径，逐项说明实测范围。
- 自任务 17 起，按现行契约验收候选版功能和实际副作用。改造前后包对照与新旧版兼容验收移出本批次，既有历史记录保留。
- 任务编号用于跟踪一个可独立验收的边界。若任务包含数条需分开提交的命令，实施前在该任务下为这些命令增列子项。已完成记录保留，后续新增调用面另列任务。
- 单节点与多实例分别勾选。多实例记录应标明通过的任务编号和验证过的包版本。S12 的通过范围以当时的候选包 `8105a7591` 与回退包 `9c63a9257` 为准。

每项记录格式如下。

```text
提交或保留理由 · 待填
对照入口与基线 · 待填
单节点证据及结论 · 待填
关联多实例编号及当前证据 · 待填
```

## 已完成的基线与试点

- [x] **候选入口盘点。** 核对当前 HTTP、MCP、Worker 和 R2DBC 装配，形成下列任务及多实例验收表。本次仅完成静态盘点。
- [x] **默认工作空间查询。** 目录默认范围读入 Store，保留复合范围、权限复核和单次两列偏好查询。证据见提交 `152c96eb2` 与试点验收第 6 步。
- [x] **退出工作空间。** 固定成员与空间版本、受影响邀请、审计、Outbox 与回执同事务写入。证据见试点验收及第 12 步。
- [x] **首批文章投影和自动回源。** 已验证权限复核、失败重试、代次、容量诊断和回源拒绝行为。证据见试点验收第 4、6、7、8、11 步。
- [x] **展示授权默认范围批查。** 复用默认范围 Store，保护三列投影、批次顺序、缺失偏好语义和授权快照。证据见第 11 步。
- [x] **首批本地混部与回退。** S12 在持续 Elasticsearch 503 下验证摘流、关键写入、同键重放和索引恢复。证据见第 12 步。

## S14 收口结论

**持久层改造完成、技术验收通过、生产接流待放行。** 任务 01–43 的单节点条目全部完成，多实例-01 至 11 的集中验收全部通过。云端隔离入口的 30 分钟试点、终态投影恢复、混部调度与发布回退组合均已有实测证据。

生产接流随正式发布批次确认部署、入口、试点账号范围和时段。值班告警送达和七牛实环境继续标为待验收。旧会话统一撤销由认证专项交付。下列分项记录中的待验状态反映各阶段当时的情况。

### 阶段验收证据

**S14 本地单节点收口通过。** 已固定候选源码、JAR 摘要和会话搜索生效配置。两轮固定语料复验满足 30 秒可见性判据，候选 JAR 通过持久格式和会话搜索 HTTP 回归。[S14 单节点收口记录](ARTE%20响应式持久层试点验收.md#s14-本地单节点收口)

**S14 本地多实例集中验收通过。** 多实例-01 至 11 已针对冻结候选及适用的专用回退完成本地复验。分项历史记录保留当时结论。[S14 多实例验收记录](ARTE%20响应式持久层试点验收.md#s14-本地多实例集中验收)

**S14 云服务器隔离入口早期复验。** 正式 AMD64 镜像通过公网隔离入口摘流、原键重放、每秒 4 写和 8 查、Redis 故障与恢复。单回退实例两次超过 60 秒索引恢复预算。启用预热备用回退 Worker 后，360 条积压在 34.637 秒对账。首批按 1 个试点空间、1–3 名内部用户、每秒合计 2 写和 4 查、观察 30 分钟准备。[S14 云服务器实测](ARTE%20响应式持久层试点验收.md#s14-云服务器真实入口验收)

**S14 最终云端试点已执行。** 每秒 2 写、4 查的 30 分钟窗口及公网摘流、同键重放和 Redis 恢复均通过。该轮发现 28 条文章索引投影达到重试上限后停在终态，超出 60 秒自动恢复预算。现有重建接口恢复了 28 篇文章的检索。[S14 最终云端试点验收](ARTE%20响应式持久层试点验收.md#s14-最终云端试点验收)

**S14 终态投影恢复改造和云端专项通过，生产放行待验。** 持续 503 后，由修复版备用 Worker 和接流回退版在 31.653 秒内完成 200 条投影对账和代表性文章检索验证，其中 59 条已达到终态。值班告警送达和七牛实环境仍标为待验收。[S14 终态投影恢复复验](ARTE%20响应式持久层试点验收.md#s14-elasticsearch-终态投影恢复复验)

**S14 混部调度和发布回退组合复验通过。** 两段混部写入调度 p99 分别为 2.814 ms、5.087 ms。现有专用回退镜像接流、修复版备用 Worker 独立运行的组合在真实云主机隔离入口通过，在 31.359 秒完成第二段 503 的索引恢复和旧版检索核对。持久层改造交付收口，生产接流仍待按发布批次放行。[两项复验记录](ARTE%20响应式持久层试点验收.md#s14-混部调度与发布回退组合复验)

| 候选 | 排序依据 |
| --- | --- |
| 01 文章草稿列表 | 租户、工作空间、文章和主体四个边界明确；仅返回本人编辑中草稿摘要；有真实 MySQL 用例可扩展。 |
| 02 文章固定修订读取 | 权限链与 01 相近，固定修订投影包含正文 JSON，需单独核对映射、大小上限和不可变版本。 |
| 03 文章导出状态 | 状态行范围明确，同时受工作区与导出权限约束，并与下载共用校验。 |
| 04 摘要读取 | 一条按目标 ID 和类型查询的 SQL。HTTP 层目前按全局操作授权，实施前需核对业务归属与历史数据。 |
| 05 个人便笺读取 | 详情会在同一快照补查标签，列表还有可选计数、排序与标签过滤，适合在首个对照完成后独立验证。 |

### 01 的行为基线与验收

- 调用链为 `ArticleWritingController.drafts → R2dbcArticleWritingQueries.drafts → inArticle → arte_article_draft`。保留 `transactions.required`、当前主体解析、`articles.requireRead` 的顺序，以及现行失败响应。
- 读取列为 `id`、`draft_revision`、`base_article_version`、`base_revision`、`state` 和 `updated_at`。保留 `tenant_id`、`workspace_id`、`article_id`、`subject_id` 等值限制、`EDITING` 过滤、`updated_at DESC, id DESC` 排序及 50 条上限。
- 将草稿投影和映射移入 `R2dbcArticleDraftListStore`。查询入口继续在 `inArticle` 授权后调用 Store，并使用同一 `DatabaseClient` 和事务上下文。源码见 [草稿列表 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleDraftListStore.java)。
- 2026-12-02 用 JDK 21 分别运行基线包 `8105a7591` 和基于 `d1dad305d` 加入本项变更的候选包。两版依次接入同一套隔离 Docker MySQL 和 Redis，使用合成账号、真实登录与正文读取授权。58 条草稿夹具包含 55 条本人编辑中草稿、1 条成员草稿、2 条本人终态草稿。通过隔离 MySQL 执行日志统计应用账号的 SELECT 和总语句数，总数包含连接会话设置及事务控制语句。
- 7 组请求的 HTTP 状态、业务码、返回数据和 SQL 计数均一致。另有 9 个文章契约与文档编解码单测及 1 个真实 MySQL 草稿、修订、ACL 联合用例通过，零失败、零跳过。脱敏证据见 `backend/arte-app/target/article-draft-list-01.json`。
- **多实例-01 已验。** 同包双实例验证草稿创建、保存、提交与成员撤权后的首笔读取。实际发布制品的混部返回结构和可见性随放行组合复验。

| 行为对照 | HTTP 与业务结果 | 整条请求 SELECT / 总语句 | 草稿投影 |
| --- | --- | ---: | ---: |
| 本人草稿 | 200，按更新时间和 ID 降序取 50 条，排除终态及他人草稿 | 15 / 24 | 1 |
| 已获正文权限的另一成员 | 200，只返回该成员的 1 条草稿 | 15 / 24 | 1 |
| 可读文章无草稿 | 200，空列表 | 15 / 24 | 1 |
| 跨空间、跨租户 | 分别返回 404 `NOT_FOUND` | 各 12 / 21 | 0 |
| 成员资格撤销 | 404 `NOT_FOUND` | 11 / 20 | 0 |
| 未登录 | 401 `PLATFORM_UNAUTHENTICATED` | 0 / 0 | 0 |

源码依据 [文章 HTTP 入口](../../backend/arte-article/src/main/java/com/arte/article/transport/ArticleWritingController.java) · [宿主查询实现](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleWritingQueries.java) · [草稿表结构](../../backend/arte-article/scripts/arte-article-ac0-ddl-mysql.sql) · [真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。

### 02 的行为基线与验收

- `POST /article/revisions/get` 继续在 `inArticle` 的响应式事务中解析当前主体、校验正文权限，再调用 Store。Store 使用同一 `DatabaseClient`，绑定租户、工作空间、文章和修订号；授权通过且修订不存在时，由查询入口返回 `NOT_FOUND`。[固定修订读取 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleRevisionReadStore.java) · [宿主查询实现](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleWritingQueries.java)。
- `arte_article_revision` 的投影仍为 `revision_no`、`metadata_snapshot`、`origin_kind`、`created_by`、`created_at`、`document_schema` 和 `canonical_json`。标题和元数据取自指定修订的快照，正文 Schema 和 JSON 取自同一行。正文详情和历史列表共用迁移后的摘要映射，各自的查询 SQL 保持原样，入口验收归任务 18。
- 2026-12-02 用 JDK 21 依次运行基线包 `465d8c68c` 和应用本项变更后的候选包，共用隔离 Docker MySQL 和 Redis。通过真实登录、写入和授权接口构造三个正式修订，验证第 1、2 版的 1,920,874 字节 UTF-8 正文与持久化内容的 SHA-256 一致，第 2 版返回其独有的元数据，第 3 版返回 144 字节的新正文。仅在隔离数据中撤销和恢复测试成员资格。
- 两版在连接预热后对照 10 组 HTTP 请求，状态、业务码、业务数据摘要、查询列与 SQL 次数全部一致。语句数按隔离 MySQL 执行日志中的应用账号统计，包含会话设置和事务控制。另通过 9 个文章契约和编解码单测及 1 个真实 MySQL 修订、正文详情、历史列表和 ACL 联合用例，零失败、零跳过。脱敏证据见 `backend/arte-app/target/article-fixed-revision-02.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、07 本地已验。** 同一候选包和候选／专用回退包两组均通过交替写入、指定修订互读、撤权后首读及同一会话恢复。实际发布制品组合随放行复验。

| 行为对照 | HTTP 与业务结果 | 整条请求 SELECT / 总语句 | 固定修订投影 |
| --- | --- | ---: | ---: |
| 所有者读取三个修订、获授权成员读取第 1 版 | 各 200，返回指定版本 | 各 15 / 24 | 各 1 |
| 修订号不存在 | 404 `NOT_FOUND` | 15 / 24 | 1 |
| 跨空间、跨租户 | 各 404 `NOT_FOUND` | 各 12 / 21 | 0 |
| 成员无文章正文权限 | 404 `NOT_FOUND` | 14 / 23 | 0 |
| 成员资格撤销 | 404 `NOT_FOUND` | 11 / 20 | 0 |
| 未登录 | 401 `PLATFORM_UNAUTHENTICATED` | 0 / 0 | 0 |

### 03 的行为基线与验收

- `POST /article/exports/status` 与 `GET /article/exports/download` 共用 `authorizedExport`。解析当前主体后，在 `displayRead` 的只读快照中按租户、空间、作业 ID 和请求主体查作业。查不到作业返回 `NOT_FOUND`；找到后复核当前工作空间可见性及文章 `article:read`、`article:export` 权限，拒绝时返回 `ACCESS_DENIED`。[HTTP 入口](../../backend/arte-article/src/main/java/com/arte/article/transport/ArticleCollaborationController.java) · [宿主查询实现](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleWritingQueries.java)。
- 状态投影仅含 `article_id`、`revision_no`、`format`、`state`。下载在授权通过且状态为 `READY` 时用同一组范围和主体条件读取 `payload`，SQL 再检查 `READY` 和 `payload IS NOT NULL`。两段读取及映射归入同一个 Store，权限、错误响应和文件响应仍由原调用链处理。[导出读取 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleExportReadStore.java)。
- 2026-12-02 用 JDK 21 依次运行基线包 `ff0ffd769` 与候选包，共用隔离 Docker MySQL 和 Redis。通过真实接口创建固定修订的导出作业，使用 Worker 实际生成的 24 字节 Markdown 对照下载内容的 SHA-256、文件名、媒体类型和缓存响应头。在隔离数据库中构造其余状态和缺失文件，并切换工作空间导出策略验证权限撤销与恢复。
- 两版在连接预热后对照 17 组真实 HTTP 请求，状态码、业务数据、下载文件和响应头、SQL 投影及执行次数一致。表中总语句包含会话和事务控制，统计窗口避开后台作业轮询。另通过 10 个单元测试和 1 个真实 MySQL 导出用例，覆盖创建、回放、文件生成和授权撤销。脱敏证据见 `backend/arte-app/target/article-export-status-03.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、05、08 已验。** 跨实例撤权和恢复、Worker 接管、下载断连后用原作业跨实例完整重读均已通过。

| 行为对照 | HTTP 与业务结果 | 整条请求 SELECT / 总语句 | 状态 / 文件投影 |
| --- | --- | ---: | ---: |
| 查询四种作业状态、权限恢复后查询 | 200，返回作业的固定修订、格式及 `PENDING`、`READY`、`DENIED` 或 `FAILED` | 各 13 / 27 | 各 1 / 0 |
| 下载已就绪文件 | 200，按固定修订返回文件 | 14 / 28 | 1 / 1 |
| 下载状态为 `FAILED` 或 `DENIED` 的作业文件 | 404 `NOT_FOUND` | 各 13 / 27 | 各 1 / 0 |
| 作业已就绪但无文件 | 404 `NOT_FOUND` | 14 / 28 | 1 / 1 |
| 作业不存在，或主体、空间、租户不匹配 | 404 `NOT_FOUND` | 各 9 / 23 | 各 1 / 0 |
| 当前导出策略撤权后查询或下载 | 403 `ACCESS_DENIED` | 各 13 / 27 | 各 1 / 0 |
| 未登录 | 401 `PLATFORM_UNAUTHENTICATED` | 0 / 0 | 0 / 0 |

### 04 的行为基线与验收

- `POST /base/summary/getSummaryByTargetIdAndType` 是站点摘要的全局读取入口。表 `arte_base_summary` 以 `(target_id, type)` 为唯一键，表内没有主体、租户、工作空间或目标外键。接口从当前会话取全局操作权限，要求 `admin` 或 `summary:list`。仓库内前端调用的是同一控制器的格式化入口，两条路径使用各自的操作授权。[摘要控制器](../../backend/arte-app/src/main/java/com/arte/app/web/controller/base/SummaryController.java) · [站点表结构](../../backend/arte-app/scripts/arte-site-init-mysql.sql) · [前端调用](../../frontend/src/services/ant-design-pro/base.ts)。
- 将四列投影 `id`、`target_id`、`type`、`content` 的参数化 SQL 和映射移入 `R2dbcSummaryReadStore`。保留 `type` 的原有等值匹配和存量字符串读取，查询缺失时由控制器返回成功且 `data: null`。保存继续使用原事务与锁定 SQL，归任务 06 独立验收。[摘要读取 Store](../../backend/arte-app/src/main/java/com/arte/app/service/base/R2dbcSummaryReadStore.java)。
- 2026-12-02 用 JDK 21 依次运行基线包 `76a67f9a8` 和候选包，共用隔离 Docker MySQL 与 Redis。用三个真实登录会话和七条合成历史记录对照 17 组 HTTP 请求。响应与 SQL 次数一致，覆盖相同目标的不同类型、相同类型的不同目标、空类型、含单引号类型、空正文、历史负值目标 ID 和正文的换行及 Unicode 字符。统计窗口预热连接并避开后台轮询，总语句包含会话及事务控制。
- 另通过 2 个格式化单元测试及 1 个真实 MySQL 保存回归，覆盖自然键、显式主键不匹配、空正文更新和调用方事务回滚。脱敏证据见 `backend/arte-app/target/summary-read-04.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01 已补验。** A 保存摘要后，B 读取同一自然键的新正文。A 通过正式 RBAC 入口撤销、恢复 `summary:list`，B 的原会话随当前权限拒绝或恢复读取。

| 行为对照 | HTTP 与业务结果 | 整条请求 SELECT / 总语句 | 摘要投影 |
| --- | --- | ---: | ---: |
| 授权命中、读取历史行、恢复权限后查询 | 200，按目标 ID 和类型返回记录 | 各 4 / 9 | 各 1 |
| 目标或类型没有对应记录 | 200，成功且 `data: null` | 各 4 / 9 | 各 1 |
| 缺少 `targetId` 或 `type` | 200，业务失败 `300000` | 各 3 / 8 | 0 |
| 只有格式化权限，或同一会话撤销列表权限后读取 | 403 `PLATFORM_ACCESS_DENIED` | 各 3 / 8 | 0 |
| 未登录 | 401 `PLATFORM_UNAUTHENTICATED` | 0 / 0 | 0 |
| 使用格式化权限调用格式化入口 | 200，返回格式化结果 | 3 / 8 | 0 |

### 05 的行为基线与验收

- `/dw/sticky/getStickyById` 和 `/dw/sticky/listStickies` 均要求 `admin` 或 `sticky:list`，并以 `Authentication.getName()` 对数据库创建账号作二进制等值匹配。管理员也只能读取本人便笺。详情按主键和账号读取，命中后按绑定 ID 顺序追加本人创建的 `sticky` 标签。已关闭的本人便笺可以读详情，列表排除关闭记录。[便笺 HTTP 入口](../../backend/arte-app/src/main/java/com/arte/app/web/controller/dw/StickyController.java)。
- 将详情、标签、计数、分页 SQL 和行映射归入专用 Store。服务继续在 `readOnly` 中组合详情与标签、计数与列表。计数和列表共用 ID、标题、正文、结束日期下限与标签条件，任一本人 `sticky` 标签匹配即纳入结果。列表排序沿用列白名单，并以主键处理同值。创建便笺后的回读共用主键投影，仍在原写事务内完成。[便笺读取 Store](../../backend/arte-app/src/main/java/com/arte/app/service/dw/R2dbcStickyReadStore.java) · [服务编排](../../backend/arte-app/src/main/java/com/arte/app/service/dw/StickyServiceImpl.java)。
- 2026-12-02 用 JDK 21 依次运行基线包 `24d4a1068` 和候选包，共用隔离 Docker MySQL 与 Redis，使用 3 个真实登录会话、6 条合成便笺与 7 条标签关联。29 组真实 HTTP 请求的状态码、业务数据、业务 SQL 和总语句数一致。通过 MySQL 日志的连接 ID 与事务边界，确认详情与标签、计数与列表分别共用可重复读的只读事务。表中总语句含会话和事务控制，统计窗口避开后台轮询。
- 另通过 2 个分页单元测试和 1 个真实 MySQL 便笺读写回归，覆盖创建回读、主体与标签类型隔离、更新和调用方回滚。脱敏证据见 `backend/arte-app/target/sticky-read-05.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01 已补验。** A 保存、关闭便笺后，B 立即读到新详情且列表隐藏关闭记录。撤销与恢复 `sticky:list` 后，B 原会话按当前权限返回。实际发布制品兼容性随放行复验。

| 行为对照 | HTTP 与业务结果 | 整条请求 SELECT / 总语句 | 便笺与标签查询 |
| --- | --- | ---: | --- |
| 本人详情 | 200，标签按绑定 ID 排序，无匹配标签时为空值 | 5 / 15 | 主键＋标签 |
| ID 不存在、便笺归他人或创建账号大小写不同 | 200，`data: null` | 4 / 14 | 主键 |
| 正常分页、筛选、白名单排序 | 200，计数及分页记录；排序同值按主键 | 5 / 15 | 计数＋列表 |
| 计数开启时的空页或零页大小 | 200，返回总数和空列表 | 4 / 14 | 计数 |
| 跳过计数或负页大小 | 200，`total: 0`，负页大小走原无分页分支 | 4 / 14 | 列表 |
| 跳过计数且页大小为零 | 200，`total: 0` 和空列表 | 3 / 13 | 0 |
| 详情请求省略 ID | 200，业务失败 `301001` | 3 / 8 | 0 |
| 有结果的列表请求使用非法排序列 | 200，业务失败 `301001` | 4 / 14 | 计数 |
| 同一会话撤销列表权限后再查询 | 403 `PLATFORM_ACCESS_DENIED` | 3 / 8 | 0 |
| 未登录 | 401 `PLATFORM_UNAUTHENTICATED` | 0 / 0 | 0 |

### 06 的行为基线与验收

- 摘要 `/base/summary/saveSummary` 由 `admin` 或 `summary:add` 授权。服务在同一写事务中用 `FOR UPDATE` 检查自然键 `(target_id, type)`，显式主键参与匹配。命中后按已锁定的 ID 更新，空正文参数转为空字符串。未命中时按原分支插入，正文为 `null` 时拒绝。自然键或显式主键冲突沿用现有失败响应。锁定、插入与更新 SQL 归入专用 Store。[摘要写入 Store](../../backend/arte-app/src/main/java/com/arte/app/service/base/R2dbcSummaryWriteStore.java)。
- 便笺写入口包括 `addSticky`、`updateSticky`、`resizeSticky`、`orderSticky`、`foldSticky`、`switchThemeColor` 与 `deleteSticky`，按入口由 `admin` 或 `sticky:add`、`sticky:update`、`sticky:delete` 授权。创建取当前账号和数据库生成的 ID，并在同一写事务内复用读取投影。更新与关闭按便笺 ID 和当前账号匹配，账号采用二进制等值条件。写入相应字段时一并记录更新人和更新时间。关闭以更新 `status = '3'` 完成。摘要保存与便笺更新各自在受影响行数为 1 时返回 `true`。[便笺写入 Store](../../backend/arte-app/src/main/java/com/arte/app/service/dw/R2dbcStickyWriteStore.java) · [便笺服务](../../backend/arte-app/src/main/java/com/arte/app/service/dw/StickyServiceImpl.java)。
- 2026-12-02 用 JDK 21 依次运行基线包 `707ed8a46` 和候选包，共用隔离 Docker MySQL 与 Redis。用三个真实登录会话对照 41 组 HTTP 请求，其中摘要保存 16 组、便笺写入 25 组。比较 HTTP 状态、业务响应、实际执行的业务 SQL 和提交后的表数据，生成时间字段单独核验。用 MySQL 日志的连接 ID 校验带业务 SQL 的请求在同一个写事务中完成，并区分提交和回滚。
- 4 个摘要格式化与分页单元测试和 2 个真实 MySQL 集成测试通过。集成测试验证摘要更新和便笺多次更新在调用方事务主动失败时一并回滚。脱敏证据见 `backend/arte-app/target/summary-sticky-write-06.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-02、03 待验。** 跨节点模拟提交后断连与重试，并按现有写接口对账数据库结果。双节点并发更新同一摘要自然键或同一便笺时，核对锁等待、冲突响应和事务回滚。

| 行为对照 | HTTP 与业务结果 | 业务 SQL 与结果 |
| --- | --- | --- |
| 摘要首次保存、指定主键插入 | 200，`true` | 锁定后插入，提交一条记录 |
| 摘要更新、同键重复写相同内容 | 200，`true` | 锁定后更新，保留原主键 |
| 新摘要正文为 `null` | 200，业务失败 `301001` | 锁定后回滚 |
| 摘要自然键冲突或显式主键冲突 | 200，业务失败 `301001` | 锁定后尝试插入，回滚并保留原记录 |
| 创建便笺 | 200，返回便笺和数据库生成的 ID | 插入后按账号与 ID 回读，同事务提交 |
| 更新内容、大小、排序、折叠、主题或关闭本人便笺 | 200，`true` | 单条更新，按字段对照数据，关闭后保留原有修改行为 |
| 修改他人便笺、创建账号大小写不同或 ID 不存在 | 200，`false` | 单条更新命中零行，数据原样保留 |
| 创建缺少标题或更新传入空结束日期 | 200，业务失败 `301001` | 缺标题时参数绑定失败，空结束日期触发数据库回滚 |
| 摘要缺目标或类型、便笺更新缺 ID | 200，业务失败 `300000` | 业务表 SQL 执行 0 次 |
| 未登录、缺少或撤销写权限 | 401 或 403 | 业务表 SQL 执行 0 次 |

### 07 的行为基线与验收

- `/base/tag/*` 和 `/tag-relation/*` 使用各入口的全局操作权限，并以当前账号对标签创建人作二进制等值匹配。平铺与递归查询按 `order_id, id` 排序。递归查询以显式父节点或按类型描述找到的本人标签为入口，在可重复读的只读事务内展开本人子树并计算勾选状态。状态筛选应用于递归起始节点，后代按账号过滤。树的勾选按 `source_id` 读取本人关联，关联列表另按指定类型过滤，并以标签 ID 排序。[标签入口](../../backend/arte-app/src/main/java/com/arte/app/web/controller/base/TagController.java) · [关联入口](../../backend/arte-app/src/main/java/com/arte/app/web/controller/base/TagRelationController.java)。
- 标签和关联的 SQL 归入两个 Store，服务层保留事务和业务判断。新增、编辑、排序与递归删除先锁定当前账号行。新增校验父节点归属，缺省顺序取同级最大值加一。移动校验父节点归属和环路，重排先核对整批 ID。递归删除按 ID 锁定本人子树，先删关联再删标签，一并提交或回滚。[标签 Store](../../backend/arte-app/src/main/java/com/arte/app/service/base/R2dbcPrivateTagStore.java) · [关联 Store](../../backend/arte-app/src/main/java/com/arte/app/service/base/R2dbcPrivateTagRelationStore.java)。
- 新增关联先锁定本人标签，再锁定 `(source_id, tag_id)` 对应的关联。同类型重复绑定沿用成功空值，换类型重复绑定返回原冲突响应。查询和条件删除按标签归属、来源、类型及可选的标签 ID 限定。平台资源标签由任务 16 验收。
- 2026-12-02 用 JDK 21 依次运行基线包 `d1cb3247e` 和候选包，共用隔离 Docker MySQL 与 Redis。两版用两个真实登录会话和同一组合成数据完成 49 组 HTTP 对照，归一化响应、业务 SQL、事务结果和落库数据一致。MySQL 日志确认树读取各步在同一只读快照，递归删除和关联写入按原顺序在同一写事务中执行。2 个模块边界检查及 3 个真实 MySQL 集成测试通过，覆盖批次校验、子树和关联回滚以及便笺回归。脱敏证据见 `backend/arte-app/target/private-tag-relations-07.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、03 待验。** 在实例 A 撤权或删除标签后，从实例 B 验证列表、便笺可见性和新旧版本输出。双实例竞争绑定、排序或删除同一子树时，核对锁等待、冲突和回滚。

| 行为对照 | HTTP 与业务结果 | 执行的业务 SQL |
| --- | --- | ---: |
| 标签平铺、关联列表 | 200，按本人范围和请求条件返回 | 1 |
| 递归树、类型入口查询与勾选 | 200，按原层级组树 | 1–3 |
| 标签新增、更新与重排 | 200，校验通过后写入，环路和跨账号请求沿用原失败或 `false` | 0–4 |
| 首次关联、同类型重复、换类型重复 | 分别为 200 返回 `true`、成功空值、业务失败 `301001` | 3 / 2 / 2 |
| 按来源和类型删除本人关联 | 200，按是否有记录被删除返回布尔结果 | 1 |
| 递归删除本人标签树 | 200 返回 `true`，本人子树和关联移除 | 4 |
| 删除后的便笺回归 | 200，详情和普通列表仍能读到便笺，已删标签从详情消失，按该标签筛选为空 | 详情 2，普通列表 2，按标签筛选 1 |
| 未登录或撤销列表权限 | 分别返回 401 或 403 | 0 |

### 08 的行为基线与验收

- 将 `arte_home_website_info` 的启用站点查询、Logo 回源按主键读取及 20 列映射归入 Store。手动刷新、启动刷新和定时入口沿用同一刷新流程。资讯列表从 Redis 读取站点分组与资讯，按 `website_order` 排序，Logo 缓存未命中时以数据库当前 URL 为准。[站点读取 Store](../../backend/arte-app/src/main/java/com/arte/app/service/home/R2dbcWebsiteInfoStore.java) · [刷新服务](../../backend/arte-app/src/main/java/com/arte/app/service/home/WebsiteInfoServiceImpl.java)。
- 基线 `12a7e3c2b` 和候选包用 JDK 21 依次接入同一套隔离 MySQL、Redis 和回环资讯源。用三条启用站点与一条停用站点完成 19 组真实 HTTP 对照，响应、数据库投影、源站请求次数和 Logo 字节一致。某分组全部来源失败时，沿用上一快照和原 TTL。有站点成功时，本轮成功站点替换该分组。重复刷新更新资讯内容。
- 6 个本地单元测试及 2 个真实存储集成测试通过，覆盖站点 Logo 的 MySQL 回源、定时入口调用、重复刷新、分组排序和缺少资讯缓存。另有 14 个需访问外部真实资讯源的测试按既有条件跳过。脱敏证据见 `backend/arte-app/target/website-news-08.json`。[Redis 回归](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/RedissonReactiveCacheIT.java) · [MySQL 回归](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-05、08 待验。** 核对双实例刷新竞争、外部请求中断和分组快照恢复。

| 行为对照 | HTTP 与业务结果 | 站点 SELECT |
| --- | --- | ---: |
| 列表缓存为空或已建立 | 200，返回空列表或按站点顺序返回分组资讯 | 0 |
| Logo 缓存命中 | 200，返回原图片字节 | 0 |
| Logo 缓存未命中、站点缺失 | 分别返回 200 或 404，按主键读取配置 | 1 |
| 手动刷新、重复刷新、部分或全部资讯源 503 | 200 返回 `true`，按本轮成功结果更新分组或保留旧快照 | 1 |
| 缺少刷新权限、未登录 | 分别返回 403、401 | 0 |

### 09 的行为基线与验收

- 将租户和工作空间的成员候选查询归入同一个 Store。租户候选按租户 ID 继续扫描，工作空间候选按创建时间降序及租户、空间 ID 升序继续扫描。读取绑定当前主体，两类查询均多取一条以判断是否还有候选。目录服务复用批量授权、默认空间投影和现有扫描预算，在每一页核对当前成员资格与策略。[目录候选 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcWorkspaceDirectoryCandidateStore.java)。
- 详情继续复用当前授权读取。租户详情按当前资格返回 `GOVERNANCE` 或 `BASIC`，工作空间按租户和空间的复合范围读取。MySQL 连接日志分别验证详情的当前读锁和目录的可重复读快照。旧分页沿用独立默认范围投影和按批复核，显式计数独立扫描当前可见候选。[授权事实 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcWorkspaceAccessStore.java)。
- 基线 `3e0e35528` 和候选包在隔离 MySQL、Redis 中通过 28 组真实 HTTP 对照。固定两个创建时间相同且租户不同的合成空间，验证稳定续页、无命中尾页、旧分页和计数。撤销成员资格后，详情返回 404，续页跳过对应候选，计数随授权变化。两版业务响应、目录 SQL、锁数和事务模式一致。游标内容按是否存在比较，两版分别使用自身返回的游标实际续页。
- 3 个游标单元测试和 4 个真实 MySQL 集成测试通过，其中目录与跨批计数测试使用 Redis 游标或多批成员夹具。脱敏证据见 `backend/arte-app/target/workspace-tenant-directory-09.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、04 待验。** 跨节点验证撤权后的详情和目录、Redis 游标消费及故障行为。

| 行为对照 | 单节点结果 | 目录与范围 SELECT |
| --- | --- | ---: |
| 可读工作空间、可读租户 | 200，返回当前详情 | 分别 6、3 |
| 范围不匹配或成员资格撤销 | 404，未返回详情 | 按实际拒绝路径 2–6 |
| 工作空间及租户游标目录 | 200，当前可见记录或空页 | 分别 3、2 |
| 旧分页及显式计数 | 200，分别返回分页和当前可见数量 | 分别 3、2 |
| 未登录 | 401 | 0 |

### 10 的行为基线与验收

- 偏好当前读、个人初始化时插入默认偏好和按版本更新归入专用 Store。服务继续负责偏好行和父范围锁顺序、当前可见性、受影响行数和回执。更新按主体与期望版本匹配，可选范围为空时两个分量均绑定 SQL NULL，收藏沿用现有 JSON 结构。[偏好 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcWorkspacePreferenceStore.java) · [事务编排](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcPersonalWorkspaceService.java)。
- 基线 `cf9a87ac7` 和候选包在隔离 MySQL、Redis 使用同一组会话与夹具完成 16 组真实 HTTP 对照。归一化业务响应、偏好及范围 SQL、提交或回滚和落库数据一致。实例内逐次核对可信主体、偏好 `FOR UPDATE`、父范围锁以及每次有效更新对应一条回执、一条审计和一条 Outbox 事件。重放验证原操作 ID、时间和版本，未重复写入。
- 当前空间引用失效时，读取将启动范围回退为默认范围，将不可读的最近范围和收藏从本次视图过滤。持久化偏好及版本仍按原值保存。失效的历史回执和同键重放返回当前权限错误。
- 2 个 HTTP 契约测试及 1 个真实 MySQL 集成测试通过。后者覆盖个人初始化与偏好的调用方回滚、同键并发、历史回执和撤权。脱敏证据见 `backend/arte-app/target/workspace-preference-10.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、02、03 待验。** 在另一节点复验撤权后回退和历史回执，分节点并发更新、提交后断连及同键恢复。

| 行为对照 | 单节点结果 |
| --- | --- |
| 初始化偏好读、设置启动位置和最近位置、添加收藏与清空 | 200，返回对应范围、集合和版本 |
| 相同幂等键和相同请求 | 重放原回执，版本及副作用保持一份 |
| 同键不同请求、过期版本 | 409，分别返回幂等冲突和版本冲突 |
| 请求引用不可见范围、读取他人回执 | 404 |
| 成员资格撤销后读取偏好或旧回执 | 偏好返回回退视图，访问旧回执及同键重放返回 404 |

### 11 的行为基线与验收

- 成员分组分页、邀请分页、本人待处理计数和邀请表启动检查归入专用 Store。页计数与投影使用原范围和事务，过期筛选和状态映射共用同一个业务时刻。服务层继续计算管理权限及补充可展示名称，邀请目标查询沿用先检查管理范围、再锁定目标账号的两个事务。默认空间的负责人保护复用已有默认范围 Store。[成员及邀请 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcMembershipDirectoryStore.java) · [成员治理服务](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcMembershipManagementService.java)。
- 基线 `fb9b4d051` 和候选包在隔离 MySQL、Redis 通过 30 组真实 HTTP 对照。覆盖租户和工作空间能力、邀请目标、成员与管理邀请分页、本人收件箱及计数。成员范围、邀请 SQL、事务结果及业务响应一致。测试包含待接受、已过期与已撤销记录，验证到期的待接受邀请按过期返回，列表查询不修改持久状态。
- 管理列表展示获准读取的被邀请人名称。本人收件箱保留当前邀请的范围、状态和共享边界，目标展示名称为空。停用或不存在的邀请目标返回 404。成员资格撤销后，空间能力查询拒绝，本人仍能查看以自己为目标的邀请。
- 2 个模块边界检查和 3 个真实 MySQL 集成用例通过，覆盖成员治理、邀请状态与默认空间保护。脱敏证据见 `backend/arte-app/target/membership-directory-11.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、04 待验。** 切换实例验证权限变更后的管理列表、会话状态以及本人邀请继续可见。

| 行为对照 | 单节点结果 | 范围与成员邀请 SELECT |
| --- | --- | ---: |
| 租户或空间能力、目标查找 | 按范围返回结果，普通成员管理请求为 403，停用或未知目标为 404 | 3–7 |
| 管理分页及空页 | 获授权时返回正确总数和记录 | 租户 5，工作空间 8 |
| 本人邀请及待处理计数 | 按目标账号、类型和有效状态返回 | 分别 2、1 |
| 范围参数不一致、未登录 | 分别 400、401 | 0 |

### 12 的行为基线与验收

- 将个人和组织租户的初始化写入、租户改名及创建空间时推进父租户版本归入租户 Store。租户类型沿用各自的策略模板，初始负责人写入共用。空间 Store 负责新空间、初始负责人、继承策略和空间改名。授权、父范围锁、版本判断、初始化参与者、审计、Outbox 和回执继续由原服务在同一事务编排。[租户写入 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcTenantCoreWriteStore.java) · [空间写入 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcWorkspaceCoreWriteStore.java)。
- 基线 `2b16194ee` 和候选包在隔离 MySQL、Redis 中使用独立合成账号与同一个组织模板，对照 21 组真实 HTTP。核对五个命令的实体、负责人、策略，以及每次有效提交的一条回执、审计和事件。两版实际响应、版本、SQL 顺序和事务结果一致。归一化生成 ID、业务时间、策略集合顺序和事件 JSON 对象键顺序，同键回执的操作 ID 与时间在各自运行内逐项比对。
- 2 个 HTTP 契约测试和 4 个真实 MySQL 用例通过，包含初始化与空间初始化失败回滚、组织治理及空间改名的同键重放、当前权限与失效版本。脱敏证据见 `backend/arte-app/target/workspace-core-commands-12.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-02、03、07 待验。** 补齐提交后断连重试、同一父范围的并发命令和混部回执互读。

| 行为对照 | 单节点结果 | 平台核心记录写语句 |
| --- | --- | ---: |
| 初始化个人租户与默认空间 | 200，初始负责人、策略、默认偏好与回执一致 | 10 |
| 组织创建及租户改名 | 200，检查组织创建授权与期望版本 | 分别 6、4 |
| 空间创建及改名 | 200，创建推进父租户版本与授权代次，改名推进空间版本 | 分别 7、4 |
| 原键重放与本人回执查询 | 200，原操作 ID、时间与结果版本保持一致 | 0 |
| 权限撤销、他人回执、同键不同请求与版本冲突 | 返回 403、404 或 409 | 0 |

### 13 的行为基线与验收

- 邀请的待处理条件、持久化、范围与详情锁、状态和版本更新归入邀请 Store。成员 Store 负责租户与空间成员的新增、再次加入，以及角色、负责人和移除命令使用的版本更新。邀请状态转换、授权重查、锁顺序、成员代次和事务编排沿用原服务。[邀请写入 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcInvitationWriteStore.java) · [成员写入 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcMemberWriteStore.java)。
- 基线 `db69cfc90` 与候选包使用隔离 MySQL、Redis 和各自的合成账号完成 24 组真实 HTTP 对照。逐项比对 HTTP 响应、平台 SQL 执行顺序和充分授权后的提交，归一化运行生成的标识与业务时间。每次成功命令的业务写入、回执、审计及 Outbox 共用一个连接和事务。同键重放保留原操作 ID、结果及时间，权限、重复邀请和参数拒绝路径无业务写入。
- 2 个包边界用例和 6 个真实 MySQL 用例通过，覆盖签发锁顺序、撤回的当前资格、拒绝与失败回滚、接受与成员代次、负责人及移除约束，以及原退出流程的邀请撤回与重放。证据见 `backend/arte-app/target/membership-write-13.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-02、03、05、07 待验。** 补齐提交后断连重放、同范围竞争、Outbox 接管和混部回执互读。

| 行为对照 | 单节点结果 | 平台写语句 |
| --- | --- | ---: |
| 两类邀请的签发、拒绝、撤回 | 200，正确的邀请状态及版本 | 每次 4 |
| 租户与空间邀请接受 | 200，成员生效，邀请状态进入已接受 | 每次 6 |
| 角色变更及负责人转移 | 200，正确的两个层级的成员角色 | 分别为 5、6 |
| 新负责人移除原负责人 | 200，成员状态及版本推进 | 空间 6，租户 7 |
| 同键重放、错误主体、重复待处理或过期参数 | 重放 200，其他为 404、409 或 400 | 0 |

### 14 的行为基线与验收

- 两类策略的版本更新归入策略 Store。规则校验、当前权限、父范围锁、父版本与授权代次、审计、Outbox 和回执继续由原服务编排。展示授权已使用独立的授权事实 Store，在同一只读事务快照批量读取并按请求顺序输出，验证后保留。[策略写入 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcWorkspacePolicyStore.java) · [展示授权](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcWorkspaceDisplayAccess.java)。
- 基线 `1d32581d6` 和候选包在隔离 MySQL、Redis 中完成 26 组真实 HTTP 对照。比对返回、平台 SQL 投影、语句顺序和事务副作用。对照只归一化生成 ID、时间和策略定义的无序集合，保留展示批次和限制字段的输出顺序。
- 9 个 HTTP 契约用例和 2 个真实 MySQL 用例通过。覆盖策略上限和废弃版本、更新及回执的原子性、展示授权的撤权与权威读取失败。脱敏证据见 `backend/arte-app/target/workspace-policy-14.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、02、03、04 待验。** 补齐跨实例撤权与读取、提交后重试、策略治理锁竞争和共享会话撤销。

| 行为对照 | 单节点结果 | 平台写语句 |
| --- | --- | ---: |
| 租户与空间策略更新 | 200，策略版本、父版本和授权代次各推进一，回执、审计和 Outbox 同事务 | 各 5 |
| 空间策略预览、超出上限与版本冲突 | 预览 200 并返回实际生效范围，违规写入 403，旧版本 409 | 0 |
| 同键重放及回执查询 | 保留原操作 ID、结果、版本和时间，其他主体和失去查看资格时返回 404 | 0 |
| 单项和五项混合授权检查 | 输入顺序、重复项和遮蔽行为一致，实测各两条授权事实查询 | 0 |

### 15 的行为基线与验收

- 归档、恢复、关闭和 Worker 完成共用空间 Store 的带版本状态更新，关闭时撤回待处理邀请归入邀请 Store。复用已有默认空间查询，缺失默认范围继续返回权威不可用。关闭记录、工作项及保留检查保留既有 Store 分工。[空间写入 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcWorkspaceCoreWriteStore.java) · [关闭 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcWorkspaceClosureStore.java)。
- 基线 `7534f2659` 与候选包在隔离 MySQL、Redis 中完成 19 组真实 HTTP 对照，覆盖默认范围、归档、恢复、关闭预览及提交、最终进度和分页。比对返回、写入连接与事务顺序，按真实身份锁区分前台命令和异步扫描。两版 Worker 均推进到已完成，关闭与完成各生成一次审计和 Outbox，共保留一条命令回执。
- 2 个包边界用例和 6 个真实 MySQL 用例通过，包含文章保留和取消清理、预算占用解除、旧令牌防护、归档与关闭竞争、回滚及当前可见性。证据见 `backend/arte-app/target/workspace-lifecycle-15.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-03、05、07、08 待验。** 补齐双实例竞争、Worker 接管、交叉读取关闭记录与外部对象恢复。

| 行为对照 | 单节点结果 | 平台写语句 |
| --- | --- | ---: |
| 归档、恢复 | 200，状态、版本和授权代次同事务变化 | 各 4 |
| 默认空间、过期版本和其他主体访问 | 分别返回 403、409 和 404 | 0 |
| 关闭受理 | 202，撤回待处理邀请，登记工作项并保存回执 | 本次 3 个领域，9 条 |
| 原键重放、进度及分页查询 | 重放保持原操作结果，实际进度可读，未授权范围不可见 | 0 |

### 16 的行为基线与验收

- ACL 投影、授权列表、成员代次锁、授权变更、权限代次与审计归入 ACL Store。标签树节点和路径所需的查询、写入、排序及绑定标签投影归入标签树 Store。文章标签绑定 Store 负责绑定增删、文章版本及候选反查。各服务沿用原授权、事务、回执、检索投影和事件编排。[ACL Store](../../backend/arte-app/src/main/java/com/arte/app/platform/persistence/R2dbcResourceAclStore.java) · [标签树 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/tag/R2dbcResourceTagTreeStore.java) · [文章绑定 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleTagBindingStore.java)。
- 基线 `3c27cdf30` 与候选包在隔离 MySQL、Redis 中完成 31 组真实 HTTP 对照。对照文章适配器的 ACL 管理、批次展示、标签树和反向绑定查询。比对 SQL 投影、次数及同连接提交；归一化运行生成的标识与时间，用完整授权列表对照授权项集合，保留批次及标签树顺序。
- 6 个资源 ACL 与文章契约用例和 6 个真实 MySQL 用例通过，覆盖当前成员代次、模型与助手适配、标签移动及回滚、文章绑定和搜索工作项投影。脱敏证据见 `backend/arte-app/target/resource-acl-tags-16.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、02、03、04、05 待验。** 补齐跨实例撤权、提交后断连重放、同资源版本与成员代次竞争、Redis 故障和投影工作项接管。

| 行为对照 | 单节点结果 | 平台写语句 |
| --- | --- | ---: |
| ACL 授予与撤销 | 权限版本推进，撤权后立即按当前授权判断 | 各 6 |
| 标签创建、移动、改名、归档与恢复 | 路径及同级顺序一致，原键重放保留原结果 | 本次各 4 |
| 更新文章标签绑定 | 重复标签 ID 去重，文章版本推进，归档标签返回 409 | 成功 4 |
| 绑定反查及 ACL 批次 | 撤权后绑定仍存在且当前主体不可见，分页计数随可见性变化 | 0 |

### 17 的行为基线与验收

- 账号展示、当前会话、直接和继承权限、条件改密及资料写入归入账号 Store。角色、菜单和菜单操作按数据归属分别集中查询与写入，关系 Store 负责绑定锁、分配和撤销。授权管理复用账号锁，服务保留原事务、缓存失效事件和提交后初始化。[账号 Store](../../backend/arte-app/src/main/java/com/arte/app/service/rbac/R2dbcRbacUserStore.java) · [关系 Store](../../backend/arte-app/src/main/java/com/arte/app/service/rbac/R2dbcRbacRelationStore.java) · [角色 Store](../../backend/arte-app/src/main/java/com/arte/app/service/rbac/R2dbcRbacRoleStore.java) · [菜单 Store](../../backend/arte-app/src/main/java/com/arte/app/service/rbac/R2dbcRbacMenuStore.java) · [菜单操作 Store](../../backend/arte-app/src/main/java/com/arte/app/service/rbac/R2dbcRbacMenuOperationStore.java)。
- 以 `b6e351522` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 19 个真实 HTTP 用例。登录和账号展示保护密码字段，角色、菜单和菜单操作支持原分页，资料更新后读到新值。使用同一会话验证赋权后可访问、撤权后返回 403，停用与退出后会话不可再用。
- 28 个认证和身份用例、13 个真实 MySQL 用例通过。覆盖原账号身份核验、同名重建、登录快照、当前权限、条件改密、管理权限复核、操作者字段、回滚、授权关系写入和缓存失效事件。证据见 `backend/arte-app/target/auth-rbac-17.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、03、04、05、09 待验。** 补齐跨实例撤权、关系竞争、共享会话和缓存失效接管。

### 18 的行为基线与验收

- 文章目录、最近阅读、收藏、组织视图和定位的候选查询归入目录 Store。当前正文、正式修订历史、命名检查点和列表元数据共用修订读取 Store。私有草稿详情查询归入草稿 Store，沿用原草稿列表与回执 Store。当前授权、续页边界、快照和回执可见性继续由原服务编排。[目录 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleCatalogReadStore.java) · [修订读取 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleRevisionReadStore.java) · [草稿 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleDraftStore.java)。
- 以 `e551e1c2b` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 27 个真实 HTTP 用例。覆盖定位和详情、游标续页、收藏与阅读记录、历史版本和命名检查点、文章可读与私有草稿可读的独立边界、写作回执及撤权后目录隐藏。
- 5 个文章与 ACL 用例、3 个真实 MySQL 用例通过，覆盖组织目录权限、标签目录和当前修订检索共用查询、草稿及回执。证据见 `backend/arte-app/target/article-catalog-read-18.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、02 待验。** 补齐跨实例撤权、续页和提交后回执查询。

### 19 的行为基线与验收

- 正式正文锁、初始文章和位置、版本更新、正式修订、检查点及文章回收状态归入正文写入 Store。草稿创建、带编辑器实例的保存及状态更新归入草稿 Store。原服务仍以同一响应式事务协调授权、版本、附件绑定、搜索工作项、审计、事件和回执。[正文写入 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleDocumentWriteStore.java) · [草稿 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleDraftStore.java)。
- 以 `a83bbee96` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 23 个真实 HTTP 用例。覆盖创建与同键重放、无变化保存、过期版本、元数据变更、检查点、草稿保存与冲突、提交或放弃、恢复固定正文和移出回收站。核对原键各保留一条回执，恢复后的正文、修订数量和数据库状态一致。
- 3 个文章契约用例和 5 个真实 MySQL 用例通过，覆盖并发保存、创建与初始 ACL、附件绑定、投影工作项、私有草稿隔离、回执与事务回滚。Elasticsearch 工作项以本地 MySQL 记录验收，索引端到端归任务 25。证据见 `backend/arte-app/target/article-document-write-19.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-02、03、05、06 待验。** 补齐跨实例重放、版本竞争、投影接管和索引恢复。

### 20 的行为基线与验收

- 文件夹列表、状态更新、祖先检查所需的子节点锁和排序读写归入组织 Store。位置读写共用映射并按调用者使用共享锁或排他锁。集合读写、成员代次、排序和成员分页也归入同一 Store，服务保留权限、共享影响、事务、审计与回执编排。[组织 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleOrganizationStore.java)。
- 以 `9a7c7ce4f` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 32 个真实 HTTP 用例。验证文件夹和文章排序、位置版本、移动和复制、批量移动回滚、集合成员增删与重排、越权隐藏及同键重放。核对移除后重新加入使关系代次递增，旧关系保留且失效。
- 5 个组织契约用例和 3 个真实 MySQL 用例通过，覆盖目录环路、目标范围、集合可见计数、文章初始化和 Markdown 归档导入关联事务。证据见 `backend/arte-app/target/article-organization-20.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、02、03、05 待验。** 补齐目录撤权、跨实例重放、同目录版本竞争和共享任务接管。

### 21 的行为基线与验收

- 个人阅读和收藏、批注线程与回复、评论版本更新和文章事件序号归入交互 Store。查询和写入复用投影映射及所需的行锁，原服务协调主体、权限、固定修订锚点、收件通知、事件和回执。[交互 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleInteractionStore.java)。
- 以 `f8a15801e` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 24 个真实 HTTP 用例。验证阅读与收藏独立、同键重放、Unicode 锚点、回复分页、版本冲突、线程删除后隐藏回复和事件越权拒绝。事件按序号续读，5 次有效评论动作各登记一个事件，失败及重放未增加事件。
- 5 个契约用例和 2 个真实 MySQL 用例通过，覆盖并发同键、回滚、提及及回复通知。为包含索引工作项断言的集成夹具启用了写入侧工作项登记，实际 Elasticsearch 服务另在任务 25 验证。证据见 `backend/arte-app/target/article-interactions-21.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、02、03、05、11 待验。** 补齐跨实例重放、并发回复、通知接管和事件续读。

### 22 的行为基线与验收

- 访问限制读取、成员锁、活跃交付检查、版本更新及文章授权写入归入限制 Store。自动规则的锁和批量撤销归入既有共享适配器。服务保留调用方权限、限制判定、来源代次、工作项、审计与回执。[限制 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleRestrictionStore.java) · [共享规则与工作项](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleContainerSharing.java)。
- 以 `5a06576be` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 27 个真实 HTTP 用例。显式授予后可读，文章限制可阻止该主体，解除限制后恢复，撤销显式记录或容器规则后立即按当前授权拒绝。核对授权与规则重放、旧版本冲突、规则列表、状态与跨范围隐藏。
- 6 个 ACL 契约用例和 2 个真实 MySQL 用例通过，覆盖主体代次、同事务审计失败回滚、限制列表，以及共享任务对当前规则与成员关系的复核。证据见 `backend/arte-app/target/article-sharing-22.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、02、03、05、06、09 待验。** 补齐跨实例授权生效、撤销、工作项接管及索引可见性。

### 23 的行为基线与验收

- 交付记录的创建、锁定读取、版本与代次更新、凭据摘要、撤销及跟随任务状态推进归入交付写 Store。服务继续协调当前权限、两级策略、固定修订、投影和回执。匿名会话与交付内容复用现有 R2DBC 适配器。[交付写 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleDeliveryWriteStore.java) · [匿名会话与读取](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleReadSessionExchange.java)。
- 以 `05418ee52` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 31 个真实 HTTP 用例。覆盖两级策略、预览、发布固定修订及其替换、版本冲突、同键重放、匿名 Cookie、密钥轮换和撤回。核对数据库仅保存凭据摘要，轮换推进凭据代次，旧密钥和会话随即失效。重放返回相同回执且不再次披露密钥。
- 4 个交付契约用例和 6 个真实 MySQL 用例通过，覆盖固定附件快照、复制权限、租户上限、审计和回执、会话有效期与代次、跟随任务及公开索引工作项。包含索引工作项断言的夹具已启用相应登记配置，公开检索在任务 25 验证。证据见 `backend/arte-app/target/article-public-delivery-23.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-03、05、06、09 待验。** 补齐跨实例轮换与撤销、跟随任务接管和索引可见性。

### 24 的行为基线与验收

- 上传票据、分片、附件状态更新与清理条件归入附件写 Store。导出登记、待处理作业与完成更新归入导出作业 Store。保留事务内条件更新、分片与回执的原子提交，以及 Worker 在写入导出结果前的当前授权复核。[附件写 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleAttachmentWriteStore.java) · [导出作业 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleExportJobStore.java)。
- 以 `4e70fcb80` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 20 个真实 HTTP 用例。验证上传失败后无分片、8 MiB 加 7 字节对象的全量与跨分片 Range 下载、片级摘要、越权隐藏、退役后的分片清理与重放。Markdown 导入与导出经真实 HTTP 和 Worker 验证，导出仍返回请求绑定的固定修订。
- 6 个文件与下载测试、7 个真实 MySQL 用例通过，覆盖上传大小上限、下载取消、包导入的附件重映射与回滚、批量导出顺序、外部对象校验、续传及删除重试。对象失败和重试通过本地测试适配器注入，七牛实际连通性留待目标环境验证。证据见 `backend/arte-app/target/article-files-24.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-02、05、08 待验。** 补齐上传与退役跨实例重放、清理任务接管、下载断开时资源释放及对象结果对账。白板对象随任务 27 做单节点业务入口验收。

### 25 的行为基线与验收

- 领取增量工作项和重建任务、版本与租约校验、进度和结束状态归入索引工作项 Store。Worker 保持按主键获取写锁、快照读取、事务外索引写入及代次切换前的水位复核。正式修订、当前 ACL 和已撤回发布的判定继续使用 MySQL。[工作项 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleProjectionWorkStore.java) · [投影 Worker](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleProjectionWorker.java)。
- 以 `c5852f110` 为代码基点构建的候选包，使用隔离 MySQL、Redis 和 Elasticsearch 9.4.9。通过 26 个真实 HTTP 用例，覆盖 SQL 及索引检索、作者选项、游标续页、知识接口固定修订、匿名索引命中、归档和撤回过滤、重建代次切换。本地入口向候选版注入 Elasticsearch 503，确认索引查询在拒绝回源配置下返回 503，显式 SQL 查询和文章写入继续工作；解除故障后确认补投影。
- 19 个自动化契约和 2 个真实 MySQL 集成用例通过。覆盖 MCP 知识调用、限流及 503、当前授权复核、正式与公开快照、租约围栏、失败重试及语义代次。词法投影连接真实 Elasticsearch，语义投影的向量及索引适配器用受控夹具验证。证据见 `backend/arte-app/target/article-search-25.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- 一次重建试跑在轮询时出现鉴权链路的 `PLATFORM_AUTHORITY_UNAVAILABLE`，随后状态和检索恢复，期间数据库代次已切换。独立的索引故障验收记录 `INDEX_NOT_READY`，本项按功能验收记录，容量预算沿用试点证据。
- **多实例-01、04、05、06、08、10 待验。** 补齐授权变动后的索引可见性、续页、接管、代次变化、取消释放与容量复核。

### 26 的行为基线与验收

- 个人写作偏好及空间术语的读取、加锁、版本更新和存量 JSON 解析归入写作偏好 Store。模板、引用、审阅、维护和收件箱继续使用已接入的 R2DBC 治理服务。服务协调固定修订、当前授权、动作规则和回执。[写作偏好 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleWritingProfileStore.java) · [治理服务](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleWritingSettingsCommands.java)。
- 以 `6b45c87ac` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 33 个真实 HTTP 用例。覆盖个人和空间设置的独立版本、同键重放、过期版本、成员无权修改空间术语、模板使用固定修订、引用增删、维护验证、重复访问申请去重、通知已读和旧修订审阅归属。
- 3 个治理契约用例和 1 个真实 MySQL 用例通过。覆盖维护提醒、逐修订审阅门禁、历史配置读取、并发同键、权限复核及同事务回滚。证据见 `backend/arte-app/target/article-governance-26.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、02、03、05 待验。** 补齐跨实例授权复核、治理写入重放、并发更新和提醒接管。

### 27 的行为基线与验收

- 画布的正式分支复用固定修订读取 Store 的正文投影，保留工作空间、文章及修订号的约束。草稿、版本、链接和预览继续走既有画布 Store，AI 候选、素材及采纳回执复用现行 R2DBC 适配器。[固定修订读取](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleRevisionReadStore.java) · [画布 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleCanvasWriteStore.java) · [画布 AI Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleCanvasAiHistory.java)。
- 以 `f146eb4c3` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 19 个真实 HTTP 用例。覆盖锚点、源校验、草稿重放、他人草稿隐藏、AI 任务列表、提交与固定版本下载、错误版本拒绝、PNG 预览登记和画布复制。
- 6 个契约用例和 12 个真实 MySQL 用例通过。覆盖白板素材绑定与回收、准备和租约检查、私有分支及正式分支、带引用与无引用、后台恢复和候选采纳。AI 输出和外部对象故障使用受控夹具。七牛实际连通性留待目标环境验证。证据见 `backend/arte-app/target/article-canvas-27.json`。[画布 AI 流程用例](../../backend/arte-app/src/test/java/com/arte/app/platform/article/R2dbcArticleAiFlowIT.java)。
- **多实例-02、03、05、08 待验。** 补齐跨实例草稿与采纳重放、竞争提交、任务接管、预览和外部对象清理。

### 28 的行为基线与验收

- 文章 AI 准备快照、模板试用来源及已固定提议的读写和过期清理归入专用 Store。文章服务保留当前主体、范围与会话关联校验、摘要确认、上下文版本锁定和回执。持久内容的编解码保持在原调度器上。[准备快照与提议 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleAiPreparationStore.java) · [文章 AI 适配器](../../backend/arte-app/src/main/java/com/arte/app/platform/article/R2dbcArticleAiOperations.java)。
- 以 `2a0bf2ebf` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 13 个真实 HTTP 用例。覆盖操作目录和自动化入口授权、固定正文预览、错误确认摘要拒绝、确认提议生成正式修订、同键重放及旧基准冲突。提交后仍可按原摘要读取旧修订。
- 13 个契约用例和 20 个真实 MySQL 用例通过。固定来源、会话归属、草稿与正式版本、受理回执、失联恢复、提议采纳、编辑准备和事务回滚均纳入验证。AI 调用结果由测试夹具提供，自动化运行状态按任务 40 验收。证据见 `backend/arte-app/target/article-ai-28.json`。[文章 AI 流程用例](../../backend/arte-app/src/test/java/com/arte/app/platform/article/R2dbcArticleAiFlowIT.java)。
- **多实例-02、05、08、11 待验。** 补齐跨实例重放、未完成任务接管、外部结果和事件续读。

### 29 的行为基线与验收

- 工作空间 AI 配置和预算规则的成对读取、首次写入及版本条件更新归入专用 Store。读取检查持久范围与版本一致，半套记录仍按权威数据不可用处理。空间版本、授权代次、预算账户、回执与审计继续由同一事务协调。[空间配置 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcWorkspaceAiConfigurationStore.java) · [空间治理服务](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcWorkspaceAiGovernance.java)。
- 以 `af9923bb6` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 21 个真实 HTTP 用例。覆盖全局目录初始化与权限、显式准备、空间启用、规则变更、旧版本冲突、跨范围隐藏和聊天选项发现。核对只读查询未落库，准备后两行同时存在，配置和规则版本可独立推进。
- 8 个真实 MySQL 用例通过。覆盖目录修订与凭据脱敏、连接和模型计划状态、当前预算规则与冻结上限、费率游标、同快照候选可见性、规则更新与账本回滚。证据见 `backend/arte-app/target/workspace-ai-29.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、03、04、09 待验。** 补齐目录与规则变更的跨实例可见性、并发更新、游标续读和缓存失效。

### 30 的行为基线与验收

- 草稿和凭据行的加锁读取、范围复核及条件更新归入专用 Store。现有服务继续校验计划、责任主体和版本，凭据通过 SM4 加密，响应只返回脱敏状态，验证领取与完成分开提交。[草稿和凭据 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcModelDraftStateStore.java) · [验证服务](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcModelValidationService.java)。
- 以 `709a99f16` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 23 个真实 HTTP 用例。覆盖审核计划下的草稿创建与改版、冲突及重放、凭据替换和撤销、越权拒绝。核对数据库存储密文且不含合成明文，撤销后清空密文，响应一直脱敏。保留验证受理回执的 `PENDING` 和当前失败状态的独立语义，重放沿用首次受理回执。
- 5 个 SM4 用例及 4 个真实 MySQL 用例通过，覆盖关联数据、当前版本、撤销责任、外部失败、许可和审计。真实 HTTP 使用保留域名 `.invalid` 验证失败路径，正向外部探测结果由集成夹具提供。证据见 `backend/arte-app/target/model-draft-30.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-02、03、08、09 待验。** 补齐验证唯一领取、跨实例版本竞争、外部探测失败及凭据撤销传播。

### 31 的行为基线与验收

- 不可变模型版本、定义来源与当前发布指针的写入归入专用 Store。服务继续核验审核目录、草稿、凭据、验证和资源 ACL。挂载版本、审计、Outbox 和回执保持同一事务。使用准备与共享沿用现有 R2DBC 适配器。[模型发布 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcModelPublicationWriteStore.java) · [使用准备](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcModelUsagePreparation.java)。
- 以 `afdc37074` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 12 个发布与共享 HTTP 用例。验证失败的探测不能发布，同一租户没有新增版本。覆盖固定版本准备门禁、个人与租户模型范围、租户共享范围更新、重放、旧版本和成员越权拒绝。
- 8 个装配及加密用例、6 个真实 MySQL 用例通过。正向发布使用受控探测证据，验证发布重放、审计失败整笔回滚、并发发布、授权与凭据代次、版本停用和预算隐私。装配夹具注册了生产已有的默认范围 Store。证据见 `backend/arte-app/target/model-publication-31.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- 全量试跑有 3 个 Mockito 错误，涉及工作空间事务效果、文章检索和 AI 会话索引测试。留到任务 43 统一复核。
- **多实例-01、02、03、05、09 待验。** 补齐并发发布、版本与共享范围的跨实例可见性、回执重放及凭据和 ACL 变更传播。

### 32 的行为基线与验收

- 助手资源、草稿和发布版本的读取、摘要校验及条件更新归入专用 Store。现有服务保留工作空间授权、资源 ACL、发布试用门禁、目录过滤和命令回执。试用快照继续由既有试用 Store 持久化。[助手定义 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/assistant/R2dbcAssistantDefinitionStore.java) · [试用 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/assistant/R2dbcAssistantTrialStore.java)。
- 以 `427acb7a2` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 20 个真实 HTTP 用例。覆盖管理目录和可用目录、草稿创建与改版、重放、旧修订冲突、固定草稿复制、成员越权隐藏、缺少试用证据的发布拒绝及停用后的草稿保留。
- 2 个真实 MySQL 用例通过，验证 ACL 登记与回滚、试用采用的修订和输入摘要、单一快照、幂等及当前权限。AI 试用执行结果使用受控集成夹具。证据见 `backend/arte-app/target/assistant-32.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、02、05、09 待验。** 补齐跨实例授权、试用及发布重放、执行接管和当前使用权限一致性。

### 33 的行为基线与验收

- 保留已接入的 Action 配置 Store 与试用票据 Store。配置 Store 已负责版本、历史、选择和按主体回执，票据 Store 已负责固定试用输入及条件领取。复用现有事务与宿主 Action 契约。[Action 配置 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcActionConfigurationStore.java) · [准备票据 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcPreparedActionTicketStore.java)。
- 以 `53f26230f` 构建的应用，在隔离 MySQL、Redis 中通过 12 个真实 HTTP 用例。验证系统默认、个人版本、字符串版本号、历史列表、配置启停、旧版本冲突和回执作用域。保存草稿版本后，生效选择按现行契约保持到显式切换。
- 11 个契约与配置用例、3 个真实 MySQL 用例通过。覆盖所有者范围、并发更新、失效票据、失败回滚、试用票据随受理原子领取及同键恢复。试用调度使用受控夹具。证据见 `backend/arte-app/target/action-config-33.json`。[配置集成用例](../../backend/arte-app/src/test/java/com/arte/app/platform/ai/ActionConfigurationIntegrationTest.java)。
- **多实例-01、02、03 待验。** 补齐跨实例当前配置和版本切换、试用提交重放与并发领取。

### 34 的行为基线与验收

- 保留已接入的会话受理、状态和元数据 Store。会话创建按主体、空间和操作键隔离，目录窗口、置顶及改名沿用元数据事务和独立回执。轮次读取按会话归属和请求版本校验。[会话受理](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcConversationAdmission.java) · [会话状态](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcConversationStateStore.java) · [元数据 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcConversationMetadataStore.java)。
- 以 `9f437f7bc` 构建的应用，在隔离 MySQL、Redis 中通过 20 个真实 HTTP 用例。覆盖未准备空间拒绝创建、同日期同键及改日期冲突、固定标题、重命名与回执、主体隔离、分区分页、锚点窗口、执行状态、固定版本轮次和错版本拒绝。
- 6 个会话策略用例和 5 个真实 MySQL 用例通过，覆盖并发创建、同键及版本原子性、置顶上限、标题保护、游标范围和归档可见性。发送入口的原子受理和外部执行分别使用任务 36、37 的夹具。证据见 `backend/arte-app/target/ai-conversation-34.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-01、02、03、04、11 待验。** 补齐跨实例当前可见性、会话重放及 metadata 并发、续页和执行状态更新传播。

### 35 的行为基线与验收

- 保留已接入的检索读取、投影来源、同步 Store 和索引锁。命中在当前 MySQL 权限快照中复核，锁和搜索会话各有独立释放路径，索引同步按有界批次和代次推进。[检索读取](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcConversationSearchReads.java) · [投影来源](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcConversationSearchSource.java) · [同步 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcConversationSearchSyncStore.java)。
- 以 `42fa76b04` 构建的应用，在隔离 MySQL、Redis 和 Elasticsearch 中通过 13 个真实 HTTP 用例。覆盖标题投影、主体隔离、搜索会话游标续页、显式关闭、改名后再次投影、缺失轮次的定位拒绝。
- 57 个检索及 Worker 用例、2 个真实 MySQL 用例通过。真实 Elasticsearch 覆盖当前可见性复核和投影写入。同步代次、失败重试、裁剪与取消释放由选定用例覆盖。证据见 `backend/arte-app/target/ai-conversation-search-35.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-04、05、06、10 待验。** 补齐跨实例续页、锁和任务接管、可见性更新，以及代次切换期间的性能与容量。

### 36 的行为基线与验收

- 发送确认票据、单次领取、作用域版本和过期清理归入确认 Store。会话服务保留授权复核、会话门禁、受理和操作键判断。生成受理继续使用既有 R2DBC Store 原子登记上下文、预算、回执、事件及待派发记录。[确认 Store](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcChatConfirmationStore.java) · [生成受理](../../backend/arte-app/src/main/java/com/arte/app/platform/ai/R2dbcGenerationAdmissionStore.java)。
- 以 `592110761` 为代码基点构建的候选包，在隔离 MySQL、Redis 中通过 12 个真实 HTTP 用例。覆盖默认项查询与更新、同键、版本冲突、主体边界、确认范围读取和撤销、旧版本预检、缺失确认票据及拒绝后的状态和目录读取。
- 11 个受理契约用例和 6 个真实 MySQL 用例通过。覆盖数据库时间与票据到期、固定确认摘要、同键恢复、上下文摘要、预算边界、事务回滚、原子受理和待派发记录。模型调用使用受控夹具。证据见 `backend/arte-app/target/ai-admission-36.json`。[真实 MySQL 用例](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **多实例-02、03、05、09 待验。** 补齐确认和受理的跨实例重放、并发领取、待派发接管及撤权后的受理拒绝。

### 37 的行为基线与验收

- 行为基线。执行状态、结果、思考与事件复用当前作用域和执行归属；批量查询保留请求顺序和缺失占位。SSE 进入流前校验可见性，事件续读使用序号，取消与恢复按状态、版本及租约令牌判定。聊天命令状态和近期回执也按现行契约读取。
- 持久层边界。保留现有 `R2dbcExecutionReadStore`、`R2dbcExecutionEventStore`、`R2dbcInvocationControlStore` 和 `R2dbcExecutionRecoveryStore`。取消、完成、事件追加及恢复分别沿已定义的响应式事务执行，由 MySQL 保证条件更新和事件序号。
- 单节点证据。候选包、独立 MySQL 和 Redis 完成 10 个真实 HTTP 用例，覆盖缺失对象统一拒绝、批量读顺序、事件游标、SSE 预检、取消缺失及聊天回执空态。12 个单元测试及 20 个真实 MySQL 用例通过，覆盖原子完成及重放、取消、所有权、响应证据、过期排队、Outbox 领取与恢复旧令牌栅栏。执行器和外部结果由可控测试数据提供。
- 证据文件 `backend/arte-app/target/ai-execution-37.json`。多实例-02、05、08、11 待复验。

### 38 的行为基线与验收

- 行为基线。本人预算读取与受管账户核对分别校验当前身份、工作空间、权限和实际账本归属。未分配的本人预算返回 404，受管账户无许可统一返回 403。对账提交要求执行已结束、币种、金额、证据及两个版本。
- 持久层边界。保留现有 `R2dbcBudgetReviewAuthorization`、`R2dbcBudgetSettlementService` 和 `R2dbcReconciliationStore`。同一事务内按当前账本查授信和保留状态，执行预占、释放、费用、回执、审计与 Outbox 的条件更新。
- 单节点证据。候选包、独立 MySQL 和 Redis 通过 8 个真实 HTTP 用例，验证本人和受管账户未分配时的当前错误、越权拒绝、证据不全及查询无隐式初始化。20 个单元测试和 7 个真实 MySQL 用例通过，覆盖预占重放、版本、实扣与释放、结果未知时保留预占、恢复结算、余额和联合回滚。
- 证据 `backend/arte-app/target/ai-budget-38.json`。多实例-02、03、05、09 待复验。

### 39 的行为基线与验收

- 行为基线。目录、发布、绑定及审批各查当前资格和固定定义。审批只接受单一定位键、处理时复核审批对象、版本和有效期。执行观测绑定本人和当前空间，按毫秒精度窗口有界扫描。统计传分页参数由现行全局错误处理返回 HTTP 200 和业务失败码 `301001`。
- 持久层边界。保留 `R2dbcToolCatalogStore`、`R2dbcToolReleaseStore`、`R2dbcToolBindingStore`、审批读写和结果 Store，以及 `arte-ai` 的 `R2dbcToolObservationStore`。工具受理、运行列表和预算继续使用各自的响应式事务、查询和归属契约。
- 单节点证据。12 个真实 HTTP 用例通过，覆盖工具/提供方/绑定列表、缺失资源、审批、执行列表和统计的空态及无权限拒绝。52 个 HTTP 装配与单元测试、14 个真实 MySQL 用例通过，覆盖目录和发布原子性、固定版本、审批到期、受理和预算、可执行写入及提交回退。工具调用使用本地测试夹具。
- 证据 `backend/arte-app/target/ai-tools-39.json`。多实例-02、03、04、05、08、09、11 待复验。

### 40 的行为基线与验收

- 行为基线。文章入口先复核当前文章和操作权限。Skill 仅接收无脚本声明式字段、以数字版本固定。运行按文章、归属、稳定任务 ID 定位，以比较交换更新检查点，旧版本和无资格请求失败。
- 持久层边界。保留 `R2dbcAutomationStateStore`，通过 `PublicTransactionRunner` 处理版本写入和运行快照。真实 MySQL 验证保存及重放、相同意图不重复登记、事务回滚、撤权拒绝、运行 CAS 和验证发布流转。运行时测试补验人工确认、取消和恢复。
- 单节点证据。启用自动化的候选包与独立 MySQL、Redis 上，7 个真实 HTTP 用例通过，覆盖入口读写边界、缺失任务、私有文章屏蔽、非法字段拒绝以及已有 Skill 定义读回。6 个运行时用例和 1 个真实 MySQL 用例通过。预算、绑定、模型调用及执行结果由集成夹具提供。
- 证据 `backend/arte-app/target/automation-state-40.json`。多实例-02、05、08、11 待复验。

### 41 的行为基线与验收

- 行为基线。业务事务通过 `R2dbcTransactionConfiguration` 与 `R2dbcPublicTransactionRunner` 持有连接和资源，经当前身份与权限检查后写入。回执按操作标识、原主体和当前可读范围定位，同键同内容重放、异内容冲突。
- 保留边界。沿用已经投入使用的公共事务、`R2dbcRbacIdentityService` 与 `R2dbcCommandReceiptStore`。10 个真实 MySQL 用例覆盖跨线程传播与同连接、只读快照、挂起恢复、拒绝外来事务、回滚、撤权、取消释放锁、断连以及旧快照内识别已提交回执。
- 单节点证据。8 个真实 HTTP 用例通过，实际创建工作空间并比较同键重放和回执读回，其他主体和缺失回执返回 404，同键异内容返回 409。另有 9 个单元及装配用例通过。
- 证据 `backend/arte-app/target/public-transaction-41.json`。多实例-01、02、03、10 待复验。

### 42 的行为基线与验收

- 行为基线。Redis 在线会话保存当前身份事实和 TTL。目录游标绑定持有人、查询条件和续读边界，到期返回 410，续读重核权限。公开事件与缓存失效先提交 MySQL，独立领取并以租约令牌确认，Redis 一侧收到重复事件时按领域契约处理。
- 持久层边界。保留响应式在线会话和展示缓存、`RedisWorkspaceCursorStore`、`RedisOutboxPublisher` 及 MySQL Outbox。现行会话退出使用单键撤销，旧会话统一撤销由认证专项交付。
- 单节点证据。启用发布器的候选包完成 10 个真实 HTTP 用例，验证会话 TTL、单键退出、另一主体独立会话、跨主体游标拒绝及过期。确认 Redis Stream 有真实事件且 MySQL 发布记录已确认并清除租约。2 个单元、8 个真实 Redis 和 7 个真实 MySQL 用例通过，覆盖展示缓存、冷读、续页、发布失败重试、积压领取和旧租约拒绝。
- 证据 `backend/arte-app/target/redis-outbox-42.json`。多实例-04、05、09、11 待复验。

### 43 的行为基线与验收

- 安装与持久格式。Docker 初始化与 `deploy/mysql/init-external.sh` 在独立 MySQL 8.4 中生成的 174 张表、1,344 个列定义和 863 条索引列定义一致。候选包的 6 个真实 HTTP 用例通过，现场核对正文规范 JSON 的 SHA-256、持久格式版本、同键回执和原主体隔离。另记录文章导出待处理、集合续页、会话索引待处理与回执查找的 4 条 MySQL 执行计划。集合续页在此夹具上选择主键并执行文件排序，优化器估算为 1 行。
- 回归结果。四模块 Surefire、定向 MySQL／Redis Failsafe 及启用真实依赖后的文章 Elasticsearch、成员邀请约束和 TOOL Schema 专项，合计 1,189 项通过、42 项按条件跳过，零失败与错误。针对工作空间写入、文章回源和会话索引装配，三个 Mockito 测试显式指定接口代理并通过原断言。文章大正文专项在 256 MiB 堆下被 Elasticsearch 写压拒绝，恢复仓库基准的 512 MiB 堆后通过原用例。
- 搜索超时复验。早期在 Docker 网络内直连 MySQL 时也发生连接获取和夹具写入超时。Docker Desktop 重启并释放闲置资源后，沿用原断言与超时阈值。默认扫描配置和已记录的候选扫描配置均通过固定语料用例，分别在 179.13 秒和 56.94 秒内回填 1,132 个索引文档。74 个排序样本全部进入前五，93 次消息定位通过。用户消息、助手回复、标题改名的可见性 p95 分别为默认配置 60.85、2.69、52.57 秒、候选配置 16.89、1.66、15.84 秒。默认配置仍有样本超过 30 秒可见性判据，候选配置 30 个样本均达到 30 秒可见性判据。
- 观测与放行。会话扫描问题从 `ConversationSearchScanLifecycle` 的代次、错误类型和退避时间日志定位。文章回源按试点验收第 11 步使用 `ARTICLE_SEARCH_FALLBACK_REJECTED` 和条件注册的限额指标。目标负载、告警送达与生产入口仍按试点验收第 10 步确认，本轮保留多实例-10 待复验。
- 本地证据 `backend/arte-app/target/schema-deployment-43.json`。同目录的 `schema-deployment-43-diagnostics.json` 保留本地环境故障和恢复结果。

## 改造与单节点验收清单

任务 01–43 均已勾选。分项中的多实例待验描述是该项单节点收口时的记录，S14 集中复验见[多实例验收清单](#多实例验收清单)。路由按控制器路径记录，通过部署默认入口调用时，在前面加 `/arte`。

### 首批候选读取与基础业务

- [x] **01 文章草稿列表。** SQL 和映射已归入草稿列表 Store。改造前后 7 组真实 HTTP 对照通过。多实例-01 已验证主体隔离、保存和提交后的即时可见性及撤权。
- [x] **02 文章固定修订读取。** 固定修订查询和映射已归入专用 Store，改造前后 10 组真实 HTTP 对照通过，记录见上节。历史列表及检查点归任务 18。多实例-01、07 的固定修订互读及撤权通过本地验收。
- [x] **03 文章导出状态。** 状态投影和已就绪文件读取已归入导出 Store，状态及下载入口的 17 组真实 HTTP 对照通过。多实例-01、05、08 已完成本项的撤权恢复、作业接管和下载断连重读验收。
- [x] **04 摘要读取。** 全局摘要查询和映射已归入专用 Store，17 组真实 HTTP 对照通过，包含共用控制器的格式化回归。关联多实例-01，待多实例复验。
- [x] **05 个人便笺读取。** 详情、标签、计数和分页投影已归入专用 Store，29 组真实 HTTP 对照通过，并核对两条读取链各自使用同一事务快照。关联多实例-01，待多实例复验。
- [x] **06 摘要和便笺写入。** 摘要保存和七个便笺写入口已归入专用 Store，41 组真实 HTTP 对照与 2 项真实 MySQL 回滚回归通过。关联多实例-02、03，待多实例复验。
- [x] **07 私有传统标签与关联。** 标签树和关联读写已归入专用 Store，49 组真实 HTTP 对照通过，包含递归删除、重复绑定和便笺联动。平台资源标签归任务 16。关联多实例-01、03，待多实例复验。
- [x] **08 首页站点与资讯。** 站点查询与映射已归入专用 Store，19 组真实 HTTP 对照及真实 MySQL、Redis 回归通过。关联多实例-05、08，待多实例复验。

### 工作空间、资源与身份

- [x] **09 租户及工作空间详情和目录。** 成员候选查询已归入专用 Store，详情、当前授权、复合游标、旧分页及计数通过 28 组真实 HTTP 对照。关联多实例-01、04，待多实例复验。
- [x] **10 工作空间偏好读写。** 偏好锁定、初始化写入和版本更新已归入专用 Store，16 组真实 HTTP 对照及真实 MySQL 回滚、重放回归通过。关联多实例-01、02、03，已完成本地双实例断连重放、版本竞争和空间撤权补验。
- [x] **11 成员与邀请查询。** 分页投影、待处理计数与邀请表检查已归入专用 Store，能力和目标查询、权限、过期和字段可见性通过 30 组真实 HTTP 对照。关联多实例-01、04，待多实例复验。
- [x] **12 租户和工作空间核心命令。** 初始化、创建和改名写入已归入专用 Store，21 组真实 HTTP 对照及 MySQL 事务回归通过。关联多实例-02、03、07，待多实例复验。
- [x] **13 成员、邀请与负责人命令。** 邀请和成员写入已归入专用 Store，24 组真实 HTTP 对照及真实 MySQL 事务、成员代次和退出回归通过。关联多实例-02、03、05、07，待多实例复验。
- [x] **14 策略和展示授权。** 策略版本更新已归入专用 Store，沿用展示授权的批量快照。26 组真实 HTTP 对照及 MySQL 持久化回归通过。关联多实例-01、02、03、04，待多实例复验。
- [x] **15 空间生命周期和保留。** 状态更新和撤回邀请归入现有 Store，19 组真实 HTTP 对照和 MySQL 保留、关闭及 Worker 回归通过。关联多实例-03、05、07、08，待多实例复验。
- [x] **16 平台 ACL 与资源标签。** 数据访问已归入专用 Store，31 组真实 HTTP 对照和真实 MySQL 回归通过。关联多实例-01、02、03、04、05，待多实例复验。
  - [x] **16.1 ACL 查询。** 资源映射、授权列表、展示检查、授权代次及范围隐藏。
  - [x] **16.2 ACL 写入。** 授予、撤销、权限版本、领域适配器与提交后回执。
  - [x] **16.3 标签树。** 目录、路径、查询、移动、归档恢复及搜索投影通知。
  - [x] **16.4 资源绑定。** 绑定读取、覆盖版本与资源反查，按当前文章授权过滤。
- [x] **17 认证与 RBAC 管理。** 账号、会话事实和 RBAC 目录及关系已归入专用 Store，19 个真实 HTTP 用例和 41 个自动化用例通过。关联多实例-01、03、04、05、09，待多实例复验。

### 文章与知识

- [x] **18 文章目录、正文和历史读取。** 候选查询、正式修订和私有草稿详情已归入专用 Store，27 个真实 HTTP 用例和 8 个自动化用例通过。关联多实例-01、02，待多实例复验。
- [x] **19 正文、草稿和正式修订写入。** 正文、修订和草稿数据访问已归入专用 Store，23 个真实 HTTP 用例和 8 个自动化用例通过。关联多实例-02、03、05、06，待多实例复验。
- [x] **20 文件夹、位置和知识集合。** 目录和集合读写已归入组织 Store，32 个真实 HTTP 用例和 8 个自动化用例通过。关联多实例-01、02、03、05，待多实例复验。
- [x] **21 个人阅读状态、收藏与评论。** 持久化读写已归入交互 Store，24 个真实 HTTP 用例和 7 个自动化用例通过。关联多实例-01、02、03、05、11，待多实例复验。
- [x] **22 文章共享、ACL 与限制。** 限制与授权写入已归入专用 Store，27 个真实 HTTP 用例和 8 个自动化用例通过。关联多实例-01、02、03、05、06、09，待多实例复验。
- [x] **23 公开发布、链接与会话。** 交付状态写入已归入专用 Store，31 个真实 HTTP 用例和 10 个自动化用例通过。关联多实例-03、05、06、09，待多实例复验。
- [x] **24 附件、导入导出及对象清理。** 附件写入及导出作业已归入专用 Store，20 个真实 HTTP 用例和 13 个自动化用例通过。关联多实例-02、05、08，待多实例复验。
- [x] **25 文章检索、MCP 与索引工作项。** 工作项领取、围栏与代次推进已归入专用 Store，26 个真实 HTTP 用例和 21 个自动化用例通过。关联多实例-01、04、05、06、08、10，待多实例复验。
- [x] **26 文章治理与维护。** 写作偏好和空间术语已归入专用 Store，33 个真实 HTTP 用例和 4 个自动化用例通过。关联多实例-01、02、03、05，待多实例复验。
- [x] **27 画布与画布 AI。** 画布分支复用固定修订的正文投影，19 个真实 HTTP 用例和 18 个自动化用例通过。关联多实例-02、03、05、08，待多实例复验。
- [x] **28 文章 AI、编辑提议及自动化桥接。** 准备快照与文章提议已归入专用 Store，13 个真实 HTTP 用例和 33 个自动化用例通过。关联多实例-02、05、08、11，待多实例复验。

### AI、模型、助手与工具

- [x] **29 AI 空间治理与配置目录。** AI 配置和预算规则的成对读写已归入专用 Store，21 个真实 HTTP 用例和 8 个真实 MySQL 用例通过。关联多实例-01、03、04、09，待多实例复验。
- [x] **30 模型草稿、校验与凭据。** 草稿和凭据状态已归入专用 Store，23 个真实 HTTP 用例和 9 个自动化用例通过。关联多实例-02、03、08、09，待多实例复验。
- [x] **31 模型发布、使用准备和共享。** 模型版本及发布指针已归入专用 Store，12 个真实 HTTP 用例和 14 个自动化用例通过。关联多实例-01、02、03、05、09，待多实例复验。
- [x] **32 助手管理与试用。** 助手定义行及版本写入已归入专用 Store，20 个真实 HTTP 用例和 2 个真实 MySQL 用例通过。关联多实例-01、02、05、09，待多实例复验。
- [x] **33 AI Action 配置与模板试用。** 保留已符合边界的 R2DBC 配置与票据 Store，12 个真实 HTTP 用例和 14 个自动化用例通过。关联多实例-01、02、03，待多实例复验。
- [x] **34 AI 会话与目录读写。** 保留现有会话和元数据 Store，20 个真实 HTTP 用例和 11 个自动化用例通过。关联多实例-01、02、03、04、11，待多实例复验。
- [x] **35 AI 会话检索与索引。** 保留现有检索、索引同步和锁，13 个真实 HTTP 用例和 59 个自动化用例通过。关联多实例-04、05、06、10，待多实例复验。
- [x] **36 AI 请求准备和原子受理。** 确认票据和作用域已归入专用 Store，12 个真实 HTTP 用例和 17 个自动化用例通过。关联多实例-02、03、05、09，待多实例复验。
- [x] **37 AI 执行读、事件、回执与恢复。** 保留现有执行读取、事件、取消和恢复 Store，10 个真实 HTTP 用例和 32 个自动化用例通过。关联多实例-02、05、08、11，待多实例复验。
- [x] **38 AI 预算、账本和对账。** 保留现有账本、结算与对账 Store，8 个真实 HTTP 用例和 27 个自动化用例通过。关联多实例-02、03、05、09，待多实例复验。
- [x] **39 工具目录、绑定、审批和执行。** 保留现有工具目录、绑定、审批、结果和观测 Store，12 个真实 HTTP 用例和 66 个自动化用例通过。关联多实例-02、03、04、05、08、09、11，待多实例复验。
- [x] **40 自动化运行持久化。** 保留自动化状态 Store，7 个真实 HTTP 用例和 7 个自动化用例通过。关联多实例-02、05、08、11，待多实例复验。

### 公共装配、兼容与验收准备

- [x] **41 公共事务、身份解析和回执。** 保留公共事务、身份及回执 Store，8 个真实 HTTP 用例和 19 个自动化用例通过。关联多实例-01、02、03、10，待多实例复验。
- [x] **42 Redis 会话、展示缓存、目录游标与 Outbox。** 保留响应式 Redis、目录游标和 Outbox 适配器，10 个真实 HTTP 用例和 17 个自动化用例通过。关联多实例-04、05、09、11，待多实例复验。
- [x] **43 Schema、持久格式与部署回归。** 建库、持久格式、搜索超时复验及候选包启动已通过，6 个真实 HTTP 用例和 1,189 项 Maven 回归通过。关联多实例-10，待目标环境复验。

## 多实例验收清单

多实例-01 至 11 的 S14 集中验收均已勾选。云端入口、容量和回退证据见[两项复验记录](ARTE%20响应式持久层试点验收.md#s14-混部调度与发布回退组合复验)。后续发布批次按实际改动入口复核相关契约。[S14 多实例实测](ARTE%20响应式持久层试点验收.md#s14-本地多实例集中验收)

- [x] **多实例-01 当前读取和撤权。** S14 复验工作空间成员撤权、偏好过滤、摘要和便笺、草稿列表、固定修订、回收站及导出状态和下载。另一实例按当前资格读取或拒绝，并保留原会话及仍有权限的资源。
- [x] **多实例-02 提交后断连、原键重放。** S14 复验工作空间改名、偏好和文章正式修订的提交后断连，以及原键跨实例读回、同键冲突和回执／审计／Outbox 对账。
- [x] **多实例-03 锁、版本和成员代次。** S14 复验工作空间父行锁、偏好锁、文章版本竞争和成员撤权。对账成功写入的版本推进、失败写入的无回执结果及既有成员代次。
- [x] **多实例-04 Redis 的共享、撤销与故障。** S14 复验目录游标跨实例续读、撤权、过期，及 Redis 冷读、并发回填、事件重投、依赖超时、恢复和单会话退出。
- [x] **多实例-05 Outbox、调度和 Worker 接管。** S14 复验工作空间发布接管、迟到确认，AI 外发恢复及预算待对账，以及文章投影、导出、附件和关闭任务接管。空 Outbox 专项补验下游失败重试。
- [x] **多实例-06 搜索降级、代次切换和索引恢复。** S14 复验文章和会话索引故障、拒绝回源、后端进程退出及最新版本或标题恢复。独立代次、校准和归档过滤保留既有专项证据。
- [x] **多实例-07 新旧版本持久格式。** S14 候选和加固后的专用回退使用同一 Schema，验证双向回执与续页、事件、历史修订和故障中的索引接管。实际部署组合在目标环境复验。
- [x] **多实例-08 外部副作用和对象恢复。** S14 复验本地对象接管、分片和清理、导出断连重读、真实 ModelScope 领取后接管，以及回环 MCP 外发后丢失响应的 `UNKNOWN` 恢复。模型供应商和真实 CSDN 沿用既有验收。七牛共用处理链使用本地适配器，七牛实环境按约定跳过。
- [x] **多实例-09 权限变更、凭据撤销和发布。** S14 复验文章授权、匿名链接、固定发布及撤回，模型草稿凭据撤销，助手发布、固定版本与撤权，双实例账户停用，以及双应用上下文重查审批资格。
- [x] **多实例-10 隔离环境容量、观测与入口摘流。** S14 本地回环入口在两版热身后通过每秒 4 写 8 查的正常、降级、摘流和恢复窗口。实流量持续容量、实际入口和告警送达归试点验收第 10 步。
- [x] **多实例-11 SSE、续页和事件重连。** S14 复验从 A 断开后在 B 按原序号续读，分页与 SSE 积压序列一致。实时预览和耐久事件按契约交付，撤权后新请求被拒绝，现有连接关闭。

### 多实例-01 工作空间成员撤权验收

- 两个独立 JVM 使用同一候选包 `8fdc5c366`，共用隔离 MySQL、Redis 和认证配置。经真实 API 建立同租户下的目标空间与对照空间，合成成员加入两处。成员原会话在 B 上可读取两处详情和目录，负责人在 A 上执行移除。
- A 返回提交成功后，成员原会话向 B 发出的第一笔目标详情请求返回 `404 PLATFORM_NOT_FOUND`。B 的同租户目录只移除目标空间，成员原会话与对照空间读取保持有效。负责人在 B 仍能读取目标详情和目录，并取得同一移除回执。被移除成员查询该回执返回 404。
- MySQL 对账确认成员状态为已撤销，成员版本、工作空间版本及授权代次各增加一，成员关系代次和租户成员记录保持原值。两轮验收结果一致，另有 3 个目录单测和 2 个真实 MySQL 集成用例通过。
- 本地证据 `backend/arte-app/target/workspace-member-multi01.json`。复跑沿用 [双实例工作空间脚本](../../deploy/tests/reactive-baseline/workspace-rename-replay.py) 的端口、空间和负责人令牌参数，追加 `--scenario member-revocation --member-subject-id "$MEMBER_SUBJECT_ID" --control-workspace-id "$CONTROL_WORKSPACE_ID"`。将合成成员原会话令牌通过 `ARTE_WORKSPACE_MEMBER_BEARER` 传入，脚本会移除其目标空间成员资格。

### 多实例-01 文章草稿列表的即时可见性与撤权验收

- A、B 使用候选包 `bedce424f`，共享隔离 Docker MySQL、Redis。工作空间所有者为普通成员授予同一篇文章的读写权限。两人在 A 各创建一份私有草稿，B 用两人的会话分别只读到本人的编辑中草稿。用对方的草稿 ID 查询详情均返回 `404 NOT_FOUND`。
- 成员在 A 保存后，B 的首笔列表读取即返回同草稿的版本 1，详情返回保存后的正文。成员在 A 提交后，B 的首笔列表只有空结果，提交草稿详情为 `COMMITTED`，正式正文读到修订 2。所有者草稿始终独立可见。
- 成员在 A 另建一份编辑中草稿，B 确认可见。所有者在 A 撤销该成员资格后，B 用原会话发出的第一笔草稿列表请求返回 `404 NOT_FOUND`。原会话仍可查询登录身份，所有者依然能读取自己的草稿。MySQL 核对包括被撤权成员编辑中草稿在内的 3 条记录，状态、版本和归属与撤权前一致。
- 9 个文章契约及编解码单测和 1 个真实 MySQL 修订、草稿、ACL 联合用例通过。证据 `backend/arte-app/target/article-draft-visibility-multi01.json`。复跑使用 [双实例草稿脚本](../../deploy/tests/reactive-baseline/article-draft-visibility.py)，准备 `arte-s13-draft-visibility-YYYYMMDDHHmmss` 隔离 Compose、两个回环实例、允许创建文章的合成工作空间及普通成员。通过 `ARTE_DRAFT_LIST_OWNER_BEARER` 和 `ARTE_DRAFT_LIST_MEMBER_BEARER` 传入两人会话。脚本会新建文章及草稿，并撤销测试成员在该空间的资格。

### 多实例-01、07 文章固定修订读取与撤权验收

- 2026-12-02 用两个独立 JDK 21 进程共享隔离 Docker MySQL 和 Redis。完成两组演练。第一组使用候选 `109f38f3a` 的同包双实例。第二组保留 A 的候选进程，B 切换到 S12 专用回退包 `9c63a9257`，继续使用同一套含 AC3 附件租约表的 Schema。
- 两组均由 A 创建第 1 版并写入第 2 版元数据，B 准确读回两份历史快照。B 保存第 3 版新正文，A 立即读到新版本。B 回读前两版时，标题、元数据、正文 Schema、正文逐字段保持一致，三个正文 SHA-256 与 MySQL 固定修订行相符。不存在的修订返回 `404 NOT_FOUND`。
- A 撤销成员的文章正文授权后，B 使用原会话读取固定历史修订的第一笔请求返回 `404 NOT_FOUND`，随后第 1、3 版同样拒绝。成员仍可进入工作空间，所有者仍能读取历史修订。B 恢复文章授权后，成员原会话从 A 读回三份原快照，MySQL 正文和元数据摘要保持原值。
- 复跑使用 `deploy/tests/reactive-baseline/s13-cross-node-persistence.py --scenario fixed-revision`。准备 `arte-s13-remaining-YYYYMMDDhhmmss` 隔离 Compose、两个回环进程，一个有权建空间和邀约成员的合成所有者，以及已加入测试租户的普通成员。两份会话分别通过 `ARTE_S13_TEST_OWNER_BEARER` 和 `ARTE_S13_TEST_MEMBER_BEARER` 传入。证据为 `backend/arte-app/target/s13-fixed-revision-02-candidate.json` 和 `backend/arte-app/target/s13-fixed-revision-02-mixed.json`。

### 多实例-01 文章导出状态与下载撤权验收

- 两个独立 JDK 21 进程使用候选包 `6a4bcd932`，共用隔离 Docker MySQL 和 Redis。A 通过真实 HTTP 创建文章与修订 1 的 Markdown 导出作业。Worker 生成文件后，B 用同一会话查询得到 `READY`，下载 `article-r1.md`，响应为 `private, no-store`。A 随后保存修订 2。
- A 提交工作空间策略更新，仅移除文章导出能力。B 使用原会话发出的第一笔下载以及随后状态查询均返回 `403 ACCESS_DENIED`。拒绝响应没有附件响应头和导出内容。B 继续读到当前正文修订 2。
- A 恢复原导出策略后，B 用原作业 ID 查到修订 1 的 `READY` 状态。文件字节、SHA-256 和下载响应头与撤权前一致。MySQL 在三个阶段均只有一条导出作业记录，作业主体、创建时间、修订、状态及文件摘要一致。
- 1 个文件响应单测及 2 个真实 MySQL 导出集成用例通过。脱敏证据 `backend/arte-app/target/article-export-revocation-multi01.json`。复跑使用 [双实例导出撤权脚本](../../deploy/tests/reactive-baseline/article-export-revocation.py)。准备 `arte-s13-export-revoke-YYYYMMDDHHmmss` 隔离 Compose、两个回环实例，以及租户上限允许文章导出的合成工作空间。通过 `ARTE_EXPORT_TEST_BEARER` 提供所有者会话。脚本会在该空间新建文章、登记导出并切换工作空间导出策略。

### 多实例-01、09 摘要与便笺的当前读取和撤权补验

- 本地两个实例使用候选包 `109f38f3a`，共享隔离 MySQL 和 Redis。A 新建并更新摘要，B 在 A 保存返回后读取同一自然键和行 ID，立即得到新正文。成员在 A 创建、更新和关闭本人便笺，B 只读取本人的详情和列表，保存后读到更新值，关闭后列表为空而原详情仍可读。
- A 使用实际 RBAC 管理接口移除合成成员的 `summary:list` 与 `sticky:list`。B 以同一会话请求摘要、便笺详情和列表均返回 `403 PLATFORM_ACCESS_DENIED`，登录身份仍有效。A 恢复权限后原会话重读通过。
- 复跑用 [S13 双实例补验脚本](../../deploy/tests/reactive-baseline/s13-cross-node-persistence.py) 的 `access` 场景。两个回环应用共用 `arte-s13-remaining-YYYYMMDDHHmmss` 一次性 Compose；用 `ARTE_S13_TEST_OWNER_BEARER`、`ARTE_S13_TEST_MEMBER_BEARER` 传合成会话。所有者需 `rbac:grant`、`summary:add`、`sticky:list`。脚本在隔离环境修改合成账号的菜单操作授权并创建数据。证据 `backend/arte-app/target/s13-current-reads-multi01-09.json`。

### 多实例-02、03 工作空间偏好断连重放和并发补验

- 2026-12-02，两份候选进程共享隔离 Docker MySQL 和 Redis。合成成员完成个人空间初始化。A 提交偏好更新，代理收到完整上游应答后主动断开客户端。B 立即读取已提交偏好，原键重放及按操作 ID 查回执均返回原版本、时间和结果，原键异参返回 409。MySQL 中回执、审计和关联事件各一条。
- 人为锁定同一偏好行，MySQL 观测到真实锁等待。释放后，两节点同版本、不同键的写入分别返回 200 和 409。胜方只增加一个版本，对应回执、审计和事件各一条。败方没有命令行。A 移除共享空间成员后，B 用原会话读取到过滤后的偏好，持久化版本保持原值，旧回执与原键重放返回 404。
- 复跑使用 `deploy/tests/reactive-baseline/s13-cross-node-persistence.py --scenario commands`。本地证据为 `backend/arte-app/target/s13-preference-multi02-03.json`。

### 多实例-02 工作空间改名验收

- 两个独立 JVM 启动同一候选包 `e4ea29e0b`，各用一个回环端口，共用隔离 MySQL、Redis 和认证配置。使用合成工作空间与所有者会话。6 个回执单元测试和 2 个真实 MySQL 事务用例通过。
- 代理从实例 A 完整读到成功响应后关闭客户端连接。客户端没有收到响应，实例 B 重试前已在 MySQL 核对改名提交及对应回执、审计和 Outbox。实例 B 使用同一幂等键返回原操作 ID、版本、受理与完成时间和结果。按操作 ID 查询的回执一致，同键不同内容返回 HTTP 409，复查数据未发生二次变更。
- 两个客户端并发向 A 和 B 提交另一份同键同内容请求。一个返回首次应用，另一个返回重放。同一改名只增加一个业务版本，产生一条回执、一条审计和一条关联同一操作 ID 的 Outbox。Worker 接管及发布链路归多实例-05 验收。
- 本地证据 `backend/arte-app/target/workspace-rename-multi02.json`。复跑使用 [双实例改名脚本](../../deploy/tests/reactive-baseline/workspace-rename-replay.py)。准备两个共享隔离依赖和认证配置的候选实例及一个可销毁工作空间，并将所有者令牌通过 `ARTE_WORKSPACE_REPLAY_BEARER` 环境变量传入。脚本会在该空间执行两次改名。

```sh
python3 deploy/tests/reactive-baseline/workspace-rename-replay.py \
  --instance-a "$INSTANCE_A_PORT" --instance-b "$INSTANCE_B_PORT" \
  --compose-project "$COMPOSE_PROJECT" --tenant-id "$TENANT_ID" --workspace-id "$WORKSPACE_ID" \
  --evidence backend/arte-app/target/workspace-rename-multi02.json
```

### 多实例-03 工作空间改名版本竞争验收

- 两个独立 JVM 启动同一候选包 `4e31f0211`，各用一个回环端口，共用隔离 MySQL 和 Redis。使用合成空间的负责人和管理员，分别经两个实例提交不同名称、不同幂等键和同一预期版本。
- 测试事务先持有租户父记录的主键锁。MySQL `performance_schema.data_lock_waits` 确认两笔应用事务同时等待该主键锁，再释放测试事务。一个请求返回 HTTP 200，另一个返回 HTTP 409 及 `PLATFORM_VERSION_CONFLICT`。MySQL 对账确认空间版本只增加一次，回执、审计和 Outbox 各新增一条且归属于成功操作，失败方的幂等键未产生回执。
- 失败方以当前版本和原幂等键从另一实例重试，取得新操作 ID，并提交一次独立改名及其副作用。两轮双实例演练结果一致，既有多实例-02 重放用例也复验通过。3 个工作空间写入副作用用例和 3 个真实 MySQL 事务用例通过，覆盖回滚、归档与关闭的版本竞争，以及取消后释放行锁。
- 本地证据 `backend/arte-app/target/workspace-rename-multi03.json`。沿用 [双实例改名脚本](../../deploy/tests/reactive-baseline/workspace-rename-replay.py)，追加 `--scenario version-conflict`，将另一名合成管理员的令牌通过 `ARTE_WORKSPACE_COMPETING_BEARER` 环境变量传入。脚本使用隔离 MySQL 容器的管理账号读取锁等待证据。

### 多实例-04 工作空间目录游标跨实例续读验收

- 两个独立 JVM 使用同一候选包 `5d6ec5ac2`，共享隔离 MySQL、Redis 和认证配置。合成成员加入同一租户的三个空间，待撤权空间位于目录第二条。A 返回首条和不透明游标，B 用原会话及原筛选续页，完整顺序与同租户整页查询一致。
- A 移除该成员后，B 用原游标续读时跳过目标空间，并返回排在其后的可访问空间。负责人仍可见目标空间。换主体或修改搜索条件时，B 返回 `400 PLATFORM_INVALID_ARGUMENT`。
- 核对 Redis 的游标键具有正 TTL。对该独立测试键缩短 TTL 并等待 Redis 确认过期，B 使用原游标时返回 `410 PLATFORM_CURSOR_EXPIRED`，重新打开目录仍可读取两个有权限的空间。两轮演练一致，4 个目录或游标单测及 1 个真实 MySQL 集成用例通过。
- 本地证据 `backend/arte-app/target/workspace-directory-multi04.json`。复跑沿用 [双实例工作空间脚本](../../deploy/tests/reactive-baseline/workspace-rename-replay.py)，追加 `--scenario directory-cursor --member-subject-id "$MEMBER_SUBJECT_ID"`。把有权访问三个合成空间的成员令牌通过 `ARTE_WORKSPACE_MEMBER_BEARER` 传入，将 `--workspace-id` 指向目录排序第二的空间。脚本会撤销该成员在目标空间的资格，并仅缩短本轮首屏游标的 TTL。

### 多实例-04 Redis 冷读与故障恢复补验

- 两个独立 JVM 使用候选应用包 `49791e3cb`，共用一次性 MySQL 和 Redis。候选源码与本轮基线 `2637ed8c8` 的后端目录一致。启用 Outbox 后，A 冷读合成账号展示资料执行一次资料投影 SQL，B 随后命中同一 Redis 键，资料投影 SQL 为零。资料更新提交后，MySQL 的失效 Outbox 完成发布且 Redis 缓存键清除，B 再读得到新资料。以上计数指资料投影，权限检查及用户名查找各按现有契约执行。
- Redis 暂停命令处理 9.5 秒。两实例并发发出在线身份、目录续页、展示读取和原键写入重放，均约 4.01 秒返回 `503 PLATFORM_AUTHORITY_UNAVAILABLE`。请求在身份层终止，资料投影 SQL 为零。此窗口实测端到端身份拒绝，Redis 游标读取器自身的故障响应由组件用例覆盖。
- Redis 恢复后，成员在线会话可读，但已撤销的工作空间仍返回 `404 PLATFORM_NOT_FOUND`。原键跨实例重放取得同一回执，MySQL 对账一条原操作记录。仅移除本轮游标键后，原游标返回 `410 PLATFORM_CURSOR_EXPIRED`，重新打开目录可翻页。成员在 A 退出当前会话后 B 查询失败，独立所有者会话仍有效。
- 本地证据 `backend/arte-app/target/redis-recovery-multi04.json`。复跑使用 [Redis 故障验收脚本](../../deploy/tests/reactive-baseline/redis-recovery.py)，准备 `arte-s13-redis-fault-YYYYMMDDHHmmss` 一次性 Compose 项目、两个共享依赖的回环实例和合成所有者、成员。所有者需要 `user:list` 与 `rbac:grant`，拥有同租户至少两个工作空间。会话通过 `ARTE_REDIS_TEST_OWNER_BEARER` 与 `ARTE_REDIS_TEST_MEMBER_BEARER` 传入。脚本会暂停隔离 Redis、修改测试资料并撤销测试成员。

### 多实例-04、05 Redis 并发回填与关闭工作项接管补验

- 2026-12-02，两份候选进程共享隔离 Docker MySQL 和 Redis，并启用 Outbox。合成账号资料初次冷读、更新失效后和同一失效事件再次投递后三轮，每轮 A、B 合计 8 个并发请求均返回同一资料，各只触发一次 MySQL 资料投影 SQL。判定范围为资料投影，当前授权及账号名解析仍独立执行。
- 对一次性库的测试失效事件重置发布状态来重投原事件 ID。实际发布器再领取一次并确认，缓存再次清除，回填得到新资料，资料行版本及关联事件数保持不变。
- 真实 Redis 的受控交错覆盖 A 已发起旧值读取、B 清除命名空间、A 旧值迟到。展示缓存允许旧值在测试 TTL 1 秒内存在，期满后 B 回填新值。超过加载期限的读取未写入缓存。该窗口仅适用于展示资料，生产 TTL 和容量仍按目标环境配置验收。
- 工作空间关闭 Worker 使用两个不同时间的服务实例和真实 MySQL。未过期租约保持围栏 5，接管后推进至 6 并等待预算释放。预算释放后工作空间只推进一次至删除终态，围栏增至 7，保留已就绪附件，只退役未完成对象，最终审计主体为系统 Worker。
- 复跑使用 `deploy/tests/reactive-baseline/s13-cross-node-persistence.py --scenario cache`、`RedissonReactiveCacheIT` 及 `R2dbcMySqlIT#workspaceClosureWorkerRetainsObjectsWaitsForBudgetAndFencesPreviousLease`。本地资料回填证据为 `backend/arte-app/target/s13-redis-refill-multi04-05.json`。

### 多实例-05 工作空间改名 Outbox 接管验收

- 两个独立 JVM 启动同一候选包 `312adfb47`，共用隔离 MySQL、Redis 和认证配置。实际发布器、Redis Stream、MySQL 领取与确认均参与验收。测试专用启动类控制两个实例的领取和确认时点，本地租约 8 秒、轮询间隔 250 毫秒。
- 实例 A 写入 Redis 后，验收夹具暂挂 MySQL 确认。此时 Stream 已有一条目标事件，MySQL 仍记录首次领取及其租约。开启 B 领取后，实际发布器在租约到期后接管并确认。B 使用新令牌，MySQL 最终为已发布，累计领取两次，待处理时间和租约均已清空。
- 放行 A 的迟到确认，实际 Store 返回 `false`，B 已确认的记录保持一致。Redis 的两条记录使用不同 Stream 消息 ID，事件 ID 和 JSON 内容一致。改名只增加一个业务版本，回执、审计和 Outbox 各一条，原键重放返回同一回执。随后再提交一条改名事件，验收其完成一次领取、投递和确认。A 释放逾期 Redis 锁时曾记录 `Redis lease release failed`。本次覆盖发布端和事件去重键，关联下游的消费验收待补。
- 两轮双实例演练结果一致，1 个发布器单元用例和 2 个真实 MySQL／Redis 集成用例通过。本地证据 `backend/arte-app/target/workspace-outbox-multi05.json`。
- 复跑时编译 [验收启动类](../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/OutboxHandoffFixture.java)，将该类及内部类按包结构放入 `loader.path` 的外部目录，用 `PropertiesLauncher` 和 `-Dloader.main=com.arte.app.platform.persistence.OutboxHandoffFixture` 启动。两个实例开启 `arte.platform.outbox.enabled`，分别设置 `arte.outbox-drill.role=a` 和 `b`，并将 `arte.outbox-drill.directory` 指向同一空目录。沿用 [双实例改名脚本](../../deploy/tests/reactive-baseline/workspace-rename-replay.py) 的端口、空间及令牌参数，追加 `--scenario outbox-handoff --outbox-gate "$OUTBOX_GATE"`。

### 多实例-05 AI 执行 Worker 租约接管验收

- 两个 JVM 运行候选包 `d39016747`，共享隔离 MySQL、Redis 及审核目录。只在 A 外挂测试启动类，初始化合成 Invocation、Attempt 和 1 元预算预留。A 调用正式分类 Outbox 领取和带当前授权检查的派发标记事务，再用回环 HTTP 发送合成请求。B 通过正式分类 Worker、协调器、恢复 Store 和预算服务接管。初始派发和 Attempt 租约均为 12 秒。
- 模拟端点收到请求后暂挂响应，并暂停 A。此时数据库记录 `RUNNING / MAY_HAVE_EXECUTED`，两个初始令牌均为 1。租约到期后 B 以新令牌接管，原 Attempt 的令牌更新为 2。调用进入 `UNKNOWN`，原因 `WORKER_LEASE_EXPIRED`。数据库只有原 Attempt，模拟端点只收到一次请求。
- 预算预留进入 `PENDING_RECONCILIATION`，只新增一条证据为 `UNKNOWN_COST` 的待对账记录。1 元继续预留，已扣金额为 0，等待可信结果确定实际费用。派发 Outbox 由 B 确认、调度许可清空，`TERMINAL` 和 `BUDGET_CHANGED` 两条耐久事件均已确认，可在 B 按序重放。
- 恢复 A 后释放模拟端点响应。使用原 Guard 追加迟到输出返回 `VERSION_CONFLICT`。更新逻辑版本后继续使用原 Attempt 令牌返回 `LEASE_LOST`，原派发 Outbox 确认也返回 `LEASE_LOST`。MySQL 快照比对一致，结果、账本和事件均无额外写入。
- 两轮双实例演练结果一致。7 个执行装配用例及 14 个真实 MySQL 专项通过，含真实 Redis 订阅、租约回收、旧令牌拒绝、预算和终态事务。证据 `backend/arte-app/target/invocation-lease-multi05.json`。
- 复跑编译 [测试启动类](../../backend/arte-app/src/test/java/com/arte/app/platform/ai/InvocationLeaseHandoffFixture.java)，将类及内部类按包结构加入 `loader.path`。A 使用 `PropertiesLauncher`、`-Dloader.main=com.arte.app.platform.ai.InvocationLeaseHandoffFixture` 和 `arte.invocation-lease-drill.directory` 指向的空目录。B 使用正常入口。两实例启用 AI、分类型派发和 Redis 事件传输。
- [Worker 接管脚本](../../deploy/tests/reactive-baseline/invocation-lease-handoff.py) 使用 `ARTE_INVOCATION_LEASE_BEARER` 接收合成所有者令牌，参数包含 B 的回环端口、隔离 Compose 项目、启用 AI 的合成空间、所有者账号、审核费率和控制目录。控制进程收到 `pause-a` 或 `resume-a` 后，只暂停或恢复本轮的 A 进程，并依次写入 `paused-a`、`resumed-a`。

### 多实例-05 文章导出 Worker 接管验收

- A、B 使用同一候选包 `796a9ced3`，共享隔离 Docker MySQL 和 Redis。A 创建文章并保存修订 2，再通过真实入口提交修订 1 的 Markdown 导出。用隔离 MySQL 的临时触发器和测试行锁阻断该文章作业的 `PENDING → READY` 更新。观测到 A 在目标更新中等待后，控制器终止 A，释放测试锁并移除临时触发器。A 退出后的独立查询确认原作业仍为 `PENDING`，文件字段为空。
- B 启动后经现行 `PENDING` 轮询重新处理原作业，经条件更新提交 `READY` 和文件。B 查询到固定修订 1，同时能读到正文修订 2。下载的 `article-r1.md` 包含修订 1 内容，文件 SHA-256 与 MySQL 保存的字节一致。
- A 重启后，用同一会话查询原作业 ID，得到与 B 相同的 `READY` 状态、修订号、文件字节和响应头。原键重放导出请求取得原回执。MySQL 对账确认整个过程只有一条作业，其请求主体、固定修订和创建时间一致。
- 1 个文件响应单测与 2 个真实 MySQL 导出集成用例通过。证据 `backend/arte-app/target/article-export-handoff-multi05.json`。复跑使用 [导出 Worker 接管脚本](../../deploy/tests/reactive-baseline/article-export-handoff.py)。准备启用文章导出的合成工作空间、`arte-s13-export-handoff-YYYYMMDDHHmmss` 一次性 Compose 项目、空信号目录和实例 A 的回环端口。通过 `ARTE_EXPORT_TEST_BEARER` 注入合成所有者会话。控制器见 `stop-a` 后终止本轮 A，见 `start-b` 后启动 B 并在业务就绪后写入 `instance-b.port`，见 `restart-a` 后重启 A 并写入 `restarted-a.port`。脚本只在隔离数据库创建临时故障夹具。

### 多实例-06 文章与会话搜索故障恢复验收

- 两个独立 JVM 在各场景使用同一候选包 `b9c091bca`，共享隔离 MySQL、Redis 和 Elasticsearch。通过回环代理让 `_search` 和 `_bulk` 持续返回 HTTP 503。各场景均在故障期间停掉 A，并在 A 的监听端口关闭后由 B 检查错误行为和恢复结果。
- 文章使用 `REJECT` 回源模式。故障期间 B 返回 `503 INDEX_NOT_READY`，仍能读取 A 已提交的新修订及确认已移入回收站的文章返回 404。A 接受新代次重建请求，代理核对该代次的批量请求进入故障注入。解除故障后由 B 独立激活该代次，索引能搜到最新修订，旧修订和已移入回收站的文章均未重现。
- 首轮 90 秒等待结束时，MySQL 已记录 B 领取后完成 `PRIVATE` 分页，并进入 `PUBLIC`。现有重建租约为 90 秒，另有调度和校验等待。复验将脚本恢复等待上限设为 130 秒，两轮分别在解除故障后 99.5 秒和 99.4 秒激活原请求指定的新代次。
- 会话先从 A 获取检索游标并在 B 续页。故障期间 B 返回 `503 AI_SEARCH_UNAVAILABLE`，仍能读取 A 写入的新标题和元数据版本。解除故障后约 3 秒，B 在同一物理代次查到最新标题，旧词只命中对照会话。会话独立代次、校准后切换、旧租约隔离及归档过滤由既有真实依赖专项覆盖。
- 8 个文章单元测试、3 个真实 MySQL 集成用例及 4 个会话真实依赖专项通过。本地证据 `backend/arte-app/target/search-multi06.json`。本节给出本地功能结果，目标负载、告警和入口摘流见多实例-10。
- 使用 [双实例搜索验收脚本](../../deploy/tests/reactive-baseline/search-handoff.py) 的 `relay --upstream-port "$ES_PORT" --control "$CONTROL_DIR"` 启动代理，将两个实例的 Elasticsearch 地址指向控制目录 `es-relay.port` 记录的回环端口。每种场景使用新建的控制目录及可销毁的工作空间。注入故障后，脚本写入该目录的 `stop-a`，由本地演练进程仅停止本轮启动的实例 A。
- 将合成用户令牌通过 `ARTE_SEARCH_HANDOFF_BEARER` 传入。文章使用 `verify`，会话使用 `verify-conversation`。两种命令均提供 `--instance-a`、`--instance-b`、`--tenant-id`、`--workspace-id`、`--control` 和 `--evidence` 参数。会话需要两个实例共享索引代次、读写别名和 Redis 会话配置，并启用该代次的初始化与扫描。

### 多实例-07 新旧版本持久格式验收

- 2026-12-02 用两个独立 JDK 21 进程启动候选包 `49791e3cb` 与 S12 专用回退包 `9c63a9257`，共享隔离 MySQL、Redis、Elasticsearch、认证和游标签名配置。两次提交的后端 SQL 与 MySQL 初始化脚本一致，一次建库后两个包均通过实际受保护入口。本组合没有 Schema 改动，新增、回填、校验、切换和收缩留给实际变更对应格式的发布批次。
- 同一合成所有者会话双向续读三条工作空间目录记录，顺序与完整页一致。工作空间改名分别由两版提交，再由对端重放同一回执和读取新版本。同键不同请求返回 409。每次改名对账一条回执、审计和 Outbox，Redis Stream 观察到同事件 ID 和操作 ID。
- 回退包创建文章，候选包保存新修订，两端交叉重放并读取同一历史修订。两端通过 Elasticsearch 查询当前修订。会话元数据两次改名分别由两版提交，对端重放和按命令 ID 读取同回执，并读取最新元数据版本。
- Elasticsearch 搜索与批写持续返回 503 时，两版搜索返回 `503 INDEX_NOT_READY`。候选包提交文章并留下 `PENDING / INDEX_UNAVAILABLE` 投影。停掉候选包后，回退包搜索仍返回相同错误，并原键重放同篇文章。解除故障后由回退包完成投影，源版本和应用版本同为 1，错误和租约清除，文章可经索引查询。
- 8 个文章搜索单测和 4 个真实 MySQL 集成用例通过。制品 SHA-256 分别为 `ba50cc517ac9a967999732f44afc2b43f4556a49c83203badb4296ffb2bc94cf` 和 `4873d477bad8aae0175f61d2b6c2521c5e50a008a02ba249ddaa0c426fb64353`。本地证据 `backend/arte-app/target/persistence-mixed-multi07.json`。
- 复跑使用 [新旧版持久格式脚本](../../deploy/tests/reactive-baseline/mixed-version-persistence.py)。准备两个回环端口、独立 Compose 项目、含单一工作空间的合成租户，以及已启用 AI 会话的该空间。通过 `ARTE_MIXED_FORMAT_BEARER` 注入所有者会话。共用 [Elasticsearch 故障代理](../../deploy/tests/reactive-baseline/search-handoff.py) 的信号目录，外层进程管理器观察到 `stop-a` 后停止候选包，保持回退包运行。脚本会在合成租户新建工作空间、执行改名、保存修订并制造短时索引故障。

### 多实例-08 文章导出下载断连与跨实例重读验收

- A、B 使用同一候选包 `b409112ba`，共用隔离 Docker MySQL 和 Redis。A 创建文章及固定修订 1 的导出作业。Worker 完成后，在 A 记录 `READY` 状态和完整 Markdown 文件，为 99,380 字节。随后保存正文修订 2。
- 客户端通过回环 HTTP 代理访问 A。代理收到真实下载响应后，按完整长度发送响应头，转发 8,192 字节后关闭连接。客户端报告不完整的响应体，收到的所有字节与原文件前缀逐字节相同。
- 同一会话在 B 以原作业 ID 查询到 `READY` 和固定修订 1，重新下载后，文件字节、SHA-256 和响应头与基线相同。MySQL 在断连前、断连后和重读后均只有一条作业，修订号、创建时间、请求主体、状态和文件摘要一致。
- 1 个文件响应单测及 2 个真实 MySQL 导出集成用例通过。证据 `backend/arte-app/target/article-export-disconnect-multi08.json`。复跑使用 [双实例下载断连脚本](../../deploy/tests/reactive-baseline/article-export-disconnect.py)。准备 `arte-s13-export-disconnect-YYYYMMDDHHmmss` 隔离 Compose、两个回环实例和启用文章导出的合成空间。用 `ARTE_EXPORT_TEST_BEARER` 提供所有者会话。脚本会在该空间创建测试文章及导出作业，并启动一次性回环代理。

### 多实例-08 文章附件对象接管与清理验收

- A 和 B 使用同一候选包 `fac5e575d`，共享隔离 MySQL、Redis 和测试对象目录。实际上传、下载、停用 HTTP 入口及生产存储 Worker 参与验收。测试启动类仅替换对象存储适配器，编译产物在候选包外装载。
- A 完成上传后，对象已写入，MySQL 仍为 `READY / PENDING`，保留待确认字节。控制器此时仅终止本轮的 A。B 启动后用同一个对象键重新写入并核验，MySQL 变为 `READY / EXTERNAL`，清除数据库字节。共享对象目录仅有一个对象，B 下载与上传字节一致，使用原上传键重放返回同一回执。
- 通过 B 停用附件后，下载立即返回 404，MySQL 保留 `DELETE_PENDING`。首次外部删除失败时对象仍在，Worker 保存下次执行时间。B 重试后删除同一个对象，MySQL 最终为 `RETIRED / LOCAL`、业务版本为 2、待清理时间为空，下载仍返回 404。演练使用现有的首次删除等待和失败退避。
- 6 个附件单元测试和 2 个真实 MySQL 集成用例通过。本地证据 `backend/arte-app/target/attachment-object-multi08.json`。本次使用共享文件适配器验证外部副作用，本轮按本地存储模式验收，实际七牛留待有可控环境时单独复验。
- 复跑时编译 [测试启动类](../../backend/arte-app/src/test/java/com/arte/app/platform/article/ArticleObjectHandoffFixture.java)，将类及内部类按包结构加入 `loader.path`，以 `PropertiesLauncher` 和 `-Dloader.main=com.arte.app.platform.article.ArticleObjectHandoffFixture` 启动。将 `arte.article-object-drill.directory` 指向同一新建目录及其空 `objects` 子目录，`arte.article-object-drill.role` 分别设为 `a` 和 `b`。
- [对象接管脚本](../../deploy/tests/reactive-baseline/attachment-object-handoff.py) 以 `ARTE_ATTACHMENT_HANDOFF_BEARER` 接收合成所有者令牌，并接收 A 的回环端口、隔离 Compose 项目、工作空间、控制目录和证据文件。控制器收到控制目录中的 `stop-a` 后，只终止本轮 A，随后启动 B 并将其就绪端口写入 `instance-b.port`。

### 多实例-08 附件对象 Worker 事务边界补验

- 新增附件对象任务租约表，同一附件用短事务串行领取。上传、回读、删除在 MySQL 事务外执行。确认读取当前附件版本和存储状态，校验领取令牌和到期时间后才推进状态。外部失败保留待处理数据并记录下一次执行时间。分片按已确认进度继续，已清除数据库字节的分片不再上传。
- 退役后应用请求立即无法读取该附件。若旧上传迟于清理，重新登记删除并使早先的删除领取失效。本轮保留原对象键、分片格式和 HTTP 契约。升级已有数据库和七牛模式的切换顺序见 [AC3](../../backend/arte-article/AC3.md#私有附件上传和下载)。
- 7 个附件下载、粘贴与封面单测及 4 个真实 MySQL 用例通过。真实 MySQL 竞态用例暂停上传和删除，在两个对象操作窗口分别用独立事务取得同一附件的行锁。候选 Worker 在租约有效期间不重复执行，注入退役和过期后，旧上传不能确认已退役附件，已执行外部删除的旧领取也无法确认，后续清理再次删除迟到对象。异步回读验证未携带 MySQL 事务。
- 两个本地应用进程使用共享文件适配器，复跑普通附件断连、相同对象键接管和分片读回失败重试。复跑脚本在核对领取或重试时间已持久化后，仅推进该测试附件的到期时间。七牛共用这一 Worker，实环境验收按本轮范围跳过。证据 `backend/arte-app/target/attachment-object-transaction-multi08.json`。[验收脚本](../../deploy/tests/reactive-baseline/attachment-object-handoff.py)

### 多实例-08 本地附件、模型与资讯补验

- 两个独立 JVM 使用候选包 `49791e3cb`，共享隔离 MySQL、Redis。显式启用文章附件本地存储，A 上传后 B 下载内容与摘要一致，B 同键重放返回原回执。B 停用附件后，A 下载返回 404，数据库保留停用状态并清除附件字节。按本轮范围使用本地存储。
- 仅在合成租户允许本轮两家模型出口。DeepSeek `deepseek-flash` 和 Qwen `qwen-plus-2025-12-01` 都先以错误凭据探测，记录 `FAILED / AUTHENTICATION_FAILED`。替换为各自测试凭据后，实际模型列表校验返回 `SUCCEEDED / MODEL_FOUND`。B 查询和重放验证得到同一状态与回执。两家凭据均在 B 撤销，MySQL 核对密文已清除。[DeepSeek 接口文档](https://api-docs.deepseek.com/quick_start/agent_integrations/) · [阿里云百炼兼容接口文档](https://www.alibabacloud.com/help/en/model-studio/error-code)
- 真实流式生成追加通过 3 个用例，覆盖 DeepSeek Flash、DeepSeek V4 Pro 和固定版本 Qwen。各 R2DBC 夹具提交派发标记和预算预留，实际 Gateway 只解析一次远端凭据并取得供应商上报用量。结果与成功终态落库，测试账本使用该用量结算，预留归零，重复结算返回原回执。远端在接受请求后中断导致的供应商账单对账仍使用原有待对账流程。
- 使用本轮提供的 CSDN 源配置，A 刷新成功，B 从共享状态读取 20 条资讯。将同一条合成配置临时切到回环夹具，夹具返回 503，B 仍可读取上次成功数据。夹具恢复 200 后，B 读到新的测试资讯，随后恢复原 CSDN 配置。
- 4 个 MCP 本地宿主装配、权限和派发集成用例通过。资讯抓取、JSON 解析、模型验证与附件 MySQL 专项通过，其中 14 个预置外部资讯用例因各自环境开关保留跳过。
- 复跑使用 [外部依赖验收脚本](../../deploy/tests/reactive-baseline/external-provider-acceptance.py)。准备 `arte-s13-external-YYYYMMDDHHmmss` 隔离 Compose、两个共享依赖的回环实例和已启用 AI 的合成空间。合成所有者需要 `website:list`、`website:refresh`、`aiConfiguration:manage` 与 `aiSecurity:manageEgress`，租户允许脚本中的供应商、协议及域名。从进程环境设置 `ARTE_EXTERNAL_OWNER_BEARER` 及两个供应商测试密钥。脚本会写入该隔离库的测试附件、模型和资讯配置。脱敏证据 `backend/arte-app/target/persistence-external-multi08.json`。

### 多实例-08 ModelScope MCP 远程只读补验

- 2026-12-02，对用户指定的 ModelScope 地址执行 Streamable HTTP 握手并取得会话 ID，协商协议 `2025-03-26`。初始化通知返回 202，`tools/list` 返回 200，发现 `bing_search` 和 `crawl_webpage`。仅用一条公开文档的合成关键词调用 `bing_search`，得到 HTTP 200 和成功的文本结果。
- 两个独立 Spring 装配上下文共享隔离 R2DBC H2。A 使用正式工具入口准备并受理，B 用生产 MCP 适配器与 Worker 派发至真实远端。A 和 B 读到一致的成功终态结果，B 使用原键得到同一执行 ID。再次轮询派发后，持久化仍只有一条执行尝试、一条结果和零条预算预留。撤销调用资格后，B 用原键访问返回 403。
- 复跑在 `PlatformMcpToolIntegrationTest` 启用 `ARTE_S13_TEST_MODELSCOPE_MCP=true`。4 个本地用例和 1 个真实远程用例通过。远程断连、节点退出后的恢复，以及实际放行网络的出站策略仍待对应环境演练。七牛实环境验收按本轮范围跳过。

### 多实例-09 文章授权、发布与模型凭据撤销验收

- 两个实例使用同一候选包 `5c777f4cf`，共用隔离 MySQL、Redis 和认证配置。使用合成租户、成员及个人模型草稿。A 授权后，B 可用成员原会话读取文章。A 撤销授权后，B 的第一笔读取返回 404，负责人仍可读。
- A 发布固定修订后，B 可匿名读取。A 保存更新的正文时，B 的发布内容仍停在原修订。A 显式替换固定发布后，B 返回新修订。撤回后 B 返回 404，负责人仍可读取原文章。
- 匿名链接在 A 创建会话，其 Cookie 可在 B 使用。A 轮换后，B 立即拒绝旧 Cookie 和旧密钥。B 用原幂等键重放轮换时获得同一回执，响应里没有密钥。新密钥能换取会话，撤销后 B 立即拒绝该会话及密钥。
- 个人模型凭据在 A 配置、撤销，B 依次读到脱敏版本 1 和已撤销版本 2。B 使用撤销前版本发起验证时得到 `403 PLATFORM_ACCESS_DENIED`。撤销回执可在 B 用原键重放。HTTP 响应未出现凭据材料，MySQL 确认撤销后密文清空。
- 三轮文章双实例演练结果一致，模型凭据演练通过。5 个凭据加密单元测试及 6 个真实 MySQL 集成用例通过，覆盖匿名会话凭据摘要、发布权限和版本、凭据撤销责任及派发前复核。本地证据 `backend/arte-app/target/permission-publication-multi09.json`。
- 复跑使用 [文章交付脚本](../../deploy/tests/reactive-baseline/article-delivery-handoff.py) 和 [模型凭据脚本](../../deploy/tests/reactive-baseline/model-credential-handoff.py)。准备两个回环端口和可销毁的租户、工作空间、合成所有者及普通成员。文章脚本使用 `ARTE_ARTICLE_DELIVERY_OWNER_BEARER` 和 `ARTE_ARTICLE_DELIVERY_GUEST_BEARER`，并需要成员主体 ID。模型脚本使用 `ARTE_MODEL_HANDOFF_BEARER`，并需要符合审核计划、尚无凭据的个人模型草稿 ID。

### 多实例-09 助手发布、固定版本与撤权验收

- 两个 JVM 使用以 `57bf98a1b` 为基线加本轮修复构建的同一候选包，共用隔离 MySQL、Redis 和认证配置。通过正式 HTTP 接口验证并发布合成模型、在目标空间选用该版本并准备预算。模型端点仅绑定回环，应用走正式试用、派发、SSE 协议和结算链路。
- A 分别试用并发布 V1、V2，B 使用原键重放两个发布请求并取得各自的原回执。V1 试用用于发布 V2 草稿时返回 409。MySQL 对账各有两条发布版本、命令回执、审计和 Outbox，分别对应两次正式发布。
- B 在 V1 发布后创建固定 V1 的会话。V2 发布后，目录返回 V2，以 V1 新建会话被拒绝，V1 原创建键仍返回原会话。实际模型报文确认 V1 旧会话和 V2 新会话分别携带自己的唯一 SYSTEM 指令。两次试用和两次聊天均成功结算。
- 初次演练发现历史摘要查询误用了当前发布版本的过滤条件。修复后，历史摘要从会话持久化的固定版本读取，并独立检查当前使用资格。更新真实 MySQL 回归，使 V2 保持为当前版本时仍检查 V1 的摘要、撤权和停用状态。[历史摘要读取](../../backend/arte-app/src/main/java/com/arte/app/platform/assistant/R2dbcAssistantTrialStore.java)
- A 撤销 `assistant:use` 后，B 隐藏目录项并拒绝新建和新发送，旧会话和原助手摘要仍可读。A 停用后，B 的历史摘要标记为已停用，新发送继续被拒绝。回环模型端点每轮共收到四次生成请求，撤权和停用后的拒绝均发生在外发前。
- 修复后两轮双实例结果一致，16 个定向单元及 HTTP 契约用例、4 个真实 MySQL 集成用例通过。本地证据 `backend/arte-app/target/assistant-publication-multi09.json`。
- 复跑使用 [助手双实例验收脚本](../../deploy/tests/reactive-baseline/assistant-publication-handoff.py)。两个实例开启 AI，使用可销毁的 Compose 项目和允许 DeepSeek 流式协议及 `127.0.0.1` 目的地址的合成空间。令牌从 `ARTE_ASSISTANT_HANDOFF_BEARER` 读取。合成所有者需要管理本次审核目录、出口和空间预算。脚本会更新该隔离环境的出口允许列表，并撤销测试助手的使用授权及停用该助手。

### 多实例-01、02、03、05、09 关键路径补验

- 两个独立 JVM 使用候选包 `49791e3cb`，共用隔离 MySQL、Redis 和 Elasticsearch。A 移入回收站后，B 的下一笔正文读取返回 `404 NOT_FOUND`。A 停用合成成员账户后，B 用原会话访问受保护工作空间返回 `401 PLATFORM_UNAUTHENTICATED`，所有者会话仍有效。
- 入口代理读完 A 已提交的文章修订回执后断开客户端连接。B 读取到新修订，原键重放返回同一操作 ID、结果版本、时间与回执，同键不同内容返回 `409 IDEMPOTENCY_CONFLICT`。MySQL 核对一条回执、一条审计和对应版本的一条搜索工作项。
- A、B 同时基于同一文章版本写入两份不同修订，返回一次 200 和一次 `409 VERSION_CONFLICT`，只有一个新修订。随后对 Elasticsearch 批写和搜索返回 503，A 连续提交两版，B 重放最新命令，同一资源只保留一条最新源版本工作项。停止 A 后解除故障，B 完成索引版本 5，索引可查到新内容且不会返回被替代的中间版本。
- 用两个独立 Spring 应用上下文共用真实 MySQL。第一个上下文提交待确认写工具，撤除当前 `aiTool:invoke` 授权后，第二个上下文批准返回 403，审批版本与待审状态保持原值，无工作空间写入或领域回执。恢复授权后原决策键可受理。该用例以申请人确认模式验证当前资格。 两个审批集成用例、6 个降级控制单测和 4 个真实 MySQL 用例通过，后者涵盖文章原子提交、重复缓存失效、过期租约和投影围栏。
- 本地证据 `backend/arte-app/target/critical-write-multi.json`。[关键路径复跑脚本](../../deploy/tests/reactive-baseline/critical-write-recovery.py) 使用合成所有者和成员、已启用文章搜索的隔离空间及 Elasticsearch 故障信号目录。外层收到 `stop-a` 时停止实例 A。所有者需 `user:delete`，会话通过 `ARTE_CRITICAL_WRITE_OWNER_BEARER` 和 `ARTE_CRITICAL_WRITE_MEMBER_BEARER` 注入。

### 多实例-10 本地容量、观测与入口摘流验收

2026-12-02 沿用多实例-07 的两个应用包与隔离 Compose 依赖。Docker Desktop 分配 8 CPU、约 7.75 GiB 内存，两套宿主 JDK 21 进程各限制 768 MiB 堆、3 个活动处理器和 8 个 R2DBC 连接。以回环 HTTP 入口轮转新旧版，测试驱动固定每秒调度 4 次独立幂等文章创建、8 次索引搜索。每个窗口 20 秒，搜索故障窗口持续对 Elasticsearch 搜索和批写返回 503。

| 窗口 | 文章写入与搜索 | 写入 p95 / p99（ms） | 搜索 p95 / p99（ms） | 连接池峰值占用（候选 / 回退） | MySQL 行锁等待次数 / 毫秒 |
| --- | --- | --- | --- | --- | --- |
| 正常混部 | 80 次写入 200，160 次搜索 200 | 50.3 / 105.3 | 63.4 / 104.2 | 2 / 3 | 83 / 267 |
| 故障混部 | 80 次写入 200，160 次搜索 503 | 44.6 / 59.6 | 33.1 / 40.1 | 2 / 2 | 82 / 202 |
| 故障摘流后 | 80 次写入 200，160 次搜索 503 | 52.3 / 121.6 | 47.2 / 59.3 | · / 3 | 77 / 466 |
| 解除故障后 | 80 次写入 200，160 次搜索 200 | 43.5 / 105.3 | 59.6 / 94.9 | · / 4 | 79 / 612 |

- 连接池按约 100 毫秒采样，各进程观察到已分配连接峰值为 7，待获取峰值为 0。MySQL 行锁等待为隔离库全局计数差，包含应用和后台任务。在持续故障下单独持有合成租户父行锁，观察到改名等待 1 次、20 毫秒，释放锁后改名提交。
- 两版均记录 `ARTICLE_SEARCH_FALLBACK_REJECTED`。指标累计拒绝分别为候选包 80 次、回退包 240 次，合计等于故障窗口的 320 次 `503 INDEX_NOT_READY`。获准回源指标为 0。故障代理另从 Elasticsearch 批写路径注入 285 次 503。
- 本地入口切为仅回退包并停止候选进程。故障保持期间，候选包已提交的一笔写入由回退包原键重放，回执及文章 ID 一致。摘流后的两个负载窗口全部请求落在回退包。320 次负载写入在 MySQL 对账各有一份文章和回执。
- 解除故障前，本轮负载的文章有 168 条未完成投影。从解除故障到全部 320 篇文章的投影对账完成并验证抽样文章可检索，经过 34.225 秒，期间继续运行恢复负载。投影均达到 `DONE`，源版本与应用版本相同，租约与错误清空。
- 本地规则读取每版应用实际注册的拒绝计数。当故障窗口两版各累计至少 5 次拒绝且已收到至少 16 个失败响应时，经 HTTP 向回环接收器送达告警。恢复窗口搜索均成功且拒绝计数无新增后，同一接收器收到恢复消息。告警规则和接收器均为验收夹具。
- 数字来自单次本地固定负载，p99 样本量为写入 80、搜索 160。目标环境待测 Elasticsearch 与 Redis 故障容量、连接池总预算、实际入口摘流、值班告警和发布安全。证据 `backend/arte-app/target/persistence-capacity-multi10.json`。隔离进程、容器、网络和一次性数据卷已清理。

复跑使用 [本地容量验收脚本](../../deploy/tests/reactive-baseline/ingress-capacity.py) 和 [连接池与回源指标采样器](../../deploy/tests/reactive-baseline/CapacityTelemetryFixture.java)。沿用多实例-07 的两版、故障代理与进程摘流约定，在新信号目录下运行。准备有文章权限的合成空间，通过 `ARTE_CAPACITY_BEARER` 传递所有者会话。采样器仅加载到验收进程的外部类路径，其余启动时分别将池初始大小设为 2、上限设为 8。

```bash
unzip -q "$CANDIDATE_JAR" 'BOOT-INF/lib/*.jar' -d "$PROBE_LIB_DIR"
javac -proc:none -cp "$PROBE_LIB_DIR/BOOT-INF/lib/*" -d "$PROBE_CLASS_DIR" deploy/tests/reactive-baseline/CapacityTelemetryFixture.java
mkdir -p "$PROBE_CLASS_DIR/META-INF"
printf '%s\n' 'org.springframework.context.ApplicationContextInitializer=com.arte.test.persistence.CapacityTelemetryFixture' > "$PROBE_CLASS_DIR/META-INF/spring.factories"
```

通过 `PropertiesLauncher` 启动两个应用，`loader.path` 加入 `$PROBE_CLASS_DIR`。设置 JVM 属性 `arte.fixture.capacity.file`，使候选与回退进程分别写入信号目录的 `new.telemetry.jsonl` 和 `old.telemetry.jsonl`。在均通过业务就绪检查后，用脚本的 `--current`、`--rollback`、`--compose-project`、`--tenant-id`、`--workspace-id`、`--control` 和 `--evidence` 参数运行。

### 多实例-11 调用 SSE、续页与撤权验收

- 两个独立 JVM 使用同一候选包 `7ab990b5f`，共用隔离 MySQL、Redis 和认证配置，事件传输使用 `REDIS`。A 的测试启动类初始化合成调用和执行尝试。事件追加走正式 R2DBC Store，发布、订阅、分页及授权均使用生产组件。
- 成员从 A 读取耐久序号 1、2 并主动断开。断开期间提交 72 条记录，超过 SSE 单页上限 64。B 用原序号 2 建连，按顺序返回 3–74，无重复或缺号。HTTP 单页上限设为 13，6 页的顺序与 SSE 一致。
- A 断开前和 B 重连后均收到 `text-delta`，帧无 SSE `id`，HTTP 耐久页保持原游标。B 重连后收到 A 通过 Redis 广播的实时预览，随后收到已提交的耐久序号 75。
- 负责人在 A 移除成员后，成员原令牌首次向 B 发起 SSE 重连和 HTTP 重放均返回 403。已打开的 B 连接返回带 403 的 `error` 帧并关闭，未收到撤权后提交的事件 76，成员原登录会话仍有效。MySQL 对账共 76 条有序事件，对应 76 条已确认的 EVENT Outbox。
- 两轮双实例演练结果一致。7 个预览单元测试、7 个事件装配用例和 11 个真实 MySQL 集成用例通过，装配验收含真实 Redis 订阅。本地证据 `backend/arte-app/target/invocation-sse-multi11.json`。
- 复跑时编译 [测试启动类](../../backend/arte-app/src/test/java/com/arte/app/platform/ai/InvocationSseHandoffFixture.java)，将类按包结构加入 `loader.path`。A 使用 `PropertiesLauncher` 和 `-Dloader.main=com.arte.app.platform.ai.InvocationSseHandoffFixture`，并将 `arte.invocation-sse-drill.directory` 指向新的空目录。B 使用正常入口，两个实例均开启 AI 及 `arte.ai-events.transport=REDIS`。
- [SSE 接管脚本](../../deploy/tests/reactive-baseline/invocation-sse-handoff.py) 使用 `ARTE_SSE_HANDOFF_OWNER_BEARER` 和 `ARTE_SSE_HANDOFF_MEMBER_BEARER`。传入两个回环端口、可销毁的工作空间、合成普通成员的账号和主体 ID、共享控制目录及证据文件。脚本会移除该成员在目标工作空间的资格。

## 生产放行准备

当前生产接流待放行。下列记录按验收阶段保留制品、故障演练和当时的放行状态，当前技术验收结论见 [S14 收口结论](#s14-收口结论)。

- 本地制品预检复对候选包 `49791e3cb` 与专用回退包 `9c63a9257` 的既有 SHA-256、Spring Boot 启动入口及两版受版本管理的建库、迁移和初始化脚本。摘要一致、两版脚本无差异。人为传入错误摘要时预检拒绝。证据 `backend/arte-app/target/persistence-release-preflight.json`。
- 2026-12-02 复核本轮候选 `109f38f3a` 和 S12 专用回退包 `9c63a9257`。两个本地制品的摘要和启动入口已核对。预检返回 2，定位到 AC3 增加 `arte_article_attachment_storage_lease`，需对附件对象 Worker 的迁移顺序、混部和回退补验。证据 `backend/arte-app/target/s13-current-release-preflight.json`。
- 已在用户提供的云主机完成隔离双实例复验。回退版 Schema 安装候选 AC3 追加表后，两版均通过受保护入口。索引持续 HTTP 503 时，独立回环入口切到专用回退包，退出原键回执、改名写入与重放、恢复索引和 Outbox 确认均通过。生产入口、实际发布制品、写入及连接预算、值班告警通道仍待验。[云主机复验记录](ARTE%20响应式持久层试点验收.md#云主机隔离环境复验)
- 现有 Nginx 容器的回环预演完成每秒 4 写、8 查的分档容量、故障摘流和恢复。285 笔文章写入均已对账，240 次故障搜索按契约拒绝，告警触发和恢复已记录。[生产放行预演](ARTE%20响应式持久层试点验收.md#生产放行预演与暂行预算)
- 同一迁移后 Schema 上，使用本地对象适配器完成附件 Worker 升级与回退，验证待重试附件接续、原键重放及对象内容一致。Redis 故障恢复后 Outbox 确认耗时 32.030 秒，符合本轮暂行预算。
- 候选与回退的预演镜像均有 2 项严重、4 项高危 Java 依赖发现。保留 SBOM、按镜像和组件分类的扫描明细及制品复核记录，生产放行待安全处置和正式制品复扫。
- 原有 6 项严重和高危 Java 依赖发现已在修复后的候选 `0fef01d82` 与专用回退 `a4fc9ab20` 上复扫消除。已核对启动目录依赖、旧凭据、HTTPS 资讯解析及两版混部契约。目标架构镜像复扫和生产接流仍待验。[依赖整改复验](ARTE%20响应式持久层试点验收.md#高危-java-依赖整改复验)
- 已从上述源码原生构建两份正式 AMD64 镜像，核对实际制品摘要和启动目录，系统包及 Java 复扫均为 0 项严重、0 项高危。保留 OpenTelemetry 中危发现及正式环境的入站追踪配置核对项。[正式镜像复扫记录](ARTE%20响应式持久层试点验收.md#正式-amd64-镜像构建与复扫)
- 正式 AMD64 镜像隔离复验通过。两版使用镜像自带入口，AC3 迁移、共享会话、受保护热身、Nginx 摘流、索引 503、幂等重放、附件 Worker 双向接管和 Redis 恢复均已验证。短窗口暂行预算在两版完成热身后达标，冷启动搜索 503 和首档写入超预算的观测已记录。生产放行待验。[正式镜像运行复验](ARTE%20响应式持久层试点验收.md#正式-amd64-镜像运行复验)
- S14 云主机实际公网入口使用合成账号通过正式制品的分流及摘流复验。两轮正常窗口各持续五分钟，持续故障时关键写入、原键回执和连接池均达到本轮门槛。单回退实例的索引预算未达标，采用主回退 1.25 核、备用回退 0.85 核并在解除故障后启用备用实例时通过。云端测试接收器有触发和恢复记录，值班告警送达和七牛实环境标为待验收，本轮暂不处理。生产放行前核对正式部署编排和首批限流，登记试点账号、空间、入口及值守时段。[云服务器真实入口验收](ARTE%20响应式持久层试点验收.md#s14-云服务器真实入口验收)
- S14 最终轮在云端正式镜像隔离入口以每秒 2 写、4 查完成 30 分钟，3,960 笔文章写入跨四个窗口全部对账。实际停止候选后，公网回退版通过原键重放和 Redis 故障恢复。最终轮发现持续索引故障导致 28 条投影进入终态，备用 Worker 无法继续领取，60 秒自动恢复门槛未过。现有重建命令补救通过，生产放行暂缓，值班告警送达和七牛实环境仍待验收。[最终轮记录](ARTE%20响应式持久层试点验收.md#s14-最终云端试点验收)
- S14 终态恢复专项使用修复版备用 Worker，通过持续 102.947 秒的索引 503 和候选实际停止后的旧版接流。解除故障后 31.305 秒清空 200 条投影，31.653 秒完成旧版索引检索复核。正式回退组合应包含修复版备用 Worker，正式入口及真实接流仍待评审。[终态恢复专项](ARTE%20响应式持久层试点验收.md#s14-elasticsearch-终态投影恢复复验)
- S14 混部调度和发布回退组合复验通过。临时公网入口验证候选停止后的仅旧版路由和同键重放。候选和备用 Worker 的实际镜像 ID 一致，旧版接流时备用 Worker 不参与 Nginx 分流。两段混部调度在 100 ms 门槛内，第二段索引恢复在 60 秒门槛内，值班告警送达和七牛实环境仍待验收。[两项复验记录](ARTE%20响应式持久层试点验收.md#s14-混部调度与发布回退组合复验)

## 盘点范围与入口覆盖

对盘点基线静态扫描四个后端模块的 `src/main/java`。以文件中出现 `DatabaseClient`、`R2dbcEntityTemplate`、`ReactiveCrudRepository`、`R2dbcRepository`、`ConnectionFactory` 或 `R2dbcTransactionManager` 为口径，共命中 123 个文件，其中 `arte-app` 122 个、`arte-ai` 1 个。该口径包含装配和启动检查。结合 59 个类级 HTTP 控制器和源码中的 MCP、Worker 入口，按以下范围分配任务。

| 源码范围 | 覆盖任务或边界 |
| --- | --- |
| `arte-app/platform/workspace, identity, persistence, tag` 与 `config` | 09–17、41–43。覆盖工作空间、租户、身份、ACL、标签、事务、Outbox 和缓存。 |
| `arte-app/service/base, dw, home, rbac` 和对应控制器 | 04–08、17、42。启动诊断的缓存读写归 42。摘要纯格式转换、资讯源解析和 PDF 文件处理作为相关入口的回归检查。 |
| `arte-app/platform/article`、`arte-article/transport, infrastructure/search, spi` | 01–03、18–28。覆盖正式文章、草稿、知识 MCP、搜索、公开交付、对象、投影和定时任务。文章能力探针随装配验收。 |
| `arte-app/platform/ai, assistant`、`arte-ai/web, application, persistence/r2dbc, infrastructure` | 28–40、42–43。覆盖宿主治理、公共执行和工具生命周期，沿用模块契约和生产装配证据。 |
| `arte-core` 平台契约、应用服务与 SPI | 41–43 及相关领域任务。由实际宿主绑定确认 SQL 实现归属；核心契约中的公共授权、事务和回执语义结合调用方对照测试。 |

模块索引 [arte-app 公共平台及控制面](../../backend/arte-app/docs/README.md) · [arte-article 功能与契约](../../backend/arte-article/README.md) · [arte-ai HTTP、执行、搜索和工具](../../backend/arte-ai/README.md) · [arte-core 公共平台契约](../../backend/arte-core/PLATFORM_CONTRACTS.md)。
