# ARTE Article AC0：契约与模块基线

版本 ARTICLE-V2.11-AC0 · 2026-11-11。依据[总设计](../../docs/design/article/ARTE%20文章.md)第 4、6～11、13、14、16、17、20、25～27
节。此基线供 AC1～AC10 实施和 AC8 放行使用。

## 工程与装配

- 依赖方向：`arte-app → arte-article → arte-ai → arte-core`。文章可直接使用 core 公共契约。值对象放在 `pojo`，资源状态授权规则放在
  `application/access`，两处均不导入 AI／Spring／数据库。普通 library JAR 由 app 显式导入 `ArticleModuleConfiguration`
  ；不扩大旧组件或 Mapper 扫描。
- app 在现有身份开关下提供 `ArticleActorResolver`。同步 HTTP 入口解析当前会话和稳定主体，写入事务复用 RBAC 的当前会话核验。请求体不得携带
  actor、owner、角色、授权版本或执行 scopes。
- app 在现有空间开关下把 `appDataSource` 与 `platformTransactionRunner` 注入 `ArticlePersistenceContext`。Store
  使用其物理数据源并加入同一事务。未来如引入 Mapper，仅装配文章自己的 Mapper 包与同一数据源，不使用旧业务拦截器改写领域
  SQL。
- AC0 实际 HTTP 只有登录后可读的 `GET /arte/article/capabilities`（app context-path 为 `/arte`，MVC 映射
  `/article/capabilities`），使用 `ResultContext`，仅 foundation 为 true。写入、搜索、公开发布、ES、向量与 AI
  均未注册，后续分别验证后开放。无新菜单、无客户端自动切换；旧文章 API 和运行代码原样使用。
- 文章接口使用 `/arte/article/**`，文章通知使用 `/arte/article/events`。公开发布与免登录链接各自校验交付资格，链接匿名入口使用
  `/arte/article-public/links/{linkId}` 下的会话、内容和附件路径。只登记各自的匿名方法和路径。工具与任务使用 `article.v1.*`
  ，表使用 `arte_article_*`，本地恢复使用 `arte-article:v1:`。文章数据库 Schema 仅显式安装。
- 私有与公开索引分别命名为 `arte-article-private-{schema}-{generation}`、`arte-article-public-{schema}-{generation}`
  。字段、分词器或投影结构变更时提升 `schema`。每次创建物理索引都分配新 `generation`，同 Schema
  重建也一样，验证后切换查询。分块索引另外标识分块及向量空间版本。免登录链接及其受限交付内容不参与投影。实现和回归归 AC4。

## 正文、版本与接口

共享清单 [article-schema-v1.json](src/main/resources/com/arte/article/contract/article-schema-v1.json) 从 BasicWriting
使用的真实 Tiptap 扩展提取。它登记节点／标记、属性类型和默认值、父子表达式、标记约束、可定位块、附件属性和内容上限。前端
`articleV1Extensions()` 复用现有扩展并注册 `nodeId` 和 `attachmentId`；AC1 在原 RichTextArea 接入，配合原
ArticleHome、RichTextEditor、侧栏布局。旧 AI Writer、旧批注 mark、旧上传／远程导入行为不接入新正文；批注以独立锚点呈现，附件／画布操作在相应批次接到新受权服务。

- HTTP 信封为 `{ "schemaVersion": "article-tiptap-v1", "json": { "type": "doc", "content": [...] } }`；服务端内部
  `DocumentInput.canonicalJson` 承载待校验的树字节，命名不表示客户端已验证。空白正文是一棵包含空 paragraph 的合法树。正文限
  2 MiB UTF-8、50,000 节点、深度 64；部署可以收紧。
- 严格接受 type／attrs／content／text／marks，按能力清单校验层级、属性类型、缺省和约束。拒绝重复键、重复稳定节点 ID、未配准字段、未知版本、非法
  Unicode、非有限数字及任意可执行属性。块身份由实际支持该属性的扩展赋值并跨修订保留；复制文章时生成新标识。UTF-16
  锚点不得拆代理对，实际选区摘要及来源版本必须匹配。
- `article-json-sha256-v1`：按 Schema 验证并物化注册默认值（未定义默认值保留缺省）；对象键按 UTF-16 代码单元升序；数组顺序与文本字符保持原样，不做
  Unicode 或行尾归一；JSON 无多余空白，字符串按 JSON 规则最小转义，禁止孤立代理项，数字按有限十进制去掉无意义尾零、无指数，负零写
  0；取规范 UTF-8 字节的 SHA-256 小写十六进制。编辑器不自报可信摘要。Markdown、纯文本由固定版本转换器 `article-text-v1`
  派生；不读取当前转换器覆盖旧快照。
- URL 与安全属性在 AC1 Codec／AC3 交付端落实：链接仅允许明确协议与安全本地路径；媒体和附件分开验证，私有附件持久化稳定
  ID，下载时以实际引用关系核验，不存临时签名 URL。拒绝脚本、事件、任意 CSS/HTML、活动 SVG／iframe
  和危险链接；表格尺寸与跨行列为有界整数，公式、Mermaid、画布是数据，经对应受控渲染器处理。画布的旧 AI 配置属性只能取缺省，任意
  CSS class 不可作为正文输入。Tiptap 通过解析不代表通过后端校验。遇到未来 Schema 保留原信封并只读／提示升级。
- `articleVersion` 管资源 CAS，`revisionNo` 管不可变内容，`draftRevision` 管本人草稿。版本取 0～9,007,199,254,740,991，正式修订从
  1 开始。草稿和正式正文是两种通道；私有草稿不触发正式投影。
- AC1 每次写入新正式修订时，在同一事务登记 `ArticleRevisionCommitted`。事件类型 `article:revision:committed`，载荷版本
  1，信封记录完整 scope 和 articleVersion，属性仅包含 articleId 和
  revisionNo。无变化保存、命令重放、草稿同步、未应用提案和只修改访问限制的命令不产生该事件。发布与外链分别消费正式修订，独立检查当前资格。
- 正式修订的 `created_by` 记录服务端确认的实际提交主体，`origin_kind` 和 `origin_ref` 记录提交途径及固定来源。人工确认的
  AI
  采纳保留原调用关联和实际片段摘要。自动任务记录其执行主体和来源，不能冒用启用者的身份。后台从已交付快照的修订到候选修订检查完整区间，合并时保留无资格编辑者或自主任务留下的待确认修改。缺失修订或来源时等待核实。切回固定模式、轮换、撤回或撤销使旧任务的版本检查失败。
- 单资源操作给出完整 `scope`；聚合查询 `workspaceFilters=[]` 表示全部有权空间，可与作者／标签／时间等合并。游标绑定主体、完整筛选、排序与授权上下文，只用于继续扫描。写命令
  `Idempotency-Key` 由传输层映射到 core CommandMeta，与可信主体、scope、命令及请求摘要绑定。重试冻结原键、基准、原因和载荷，回执只返回
  ID、版本、摘要及操作事实。
- 冻结 AC1 关键路径：`POST /arte/article/articles/create|get|save`、`drafts/create|get|save|commit|discard`、
  `revisions/list|get|restore`、`operations/receipt`。列表与后续接口族沿用设计第 14 节；未实现路径不上注册。错误见
  `ArticleErrorCode`：冲突 409、不可见 404、当前资格拒绝 403、非法结构 422、权威不可用 503；原操作待确认和异步已受理分开表达。任何错误不附带无权资源内容。

## 资源与政策

| 场景                         | 权限及附加条件                                                                                                                                                                                                              |
|------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 创建文章／集合／目录／附件   | 工作空间 create 动作；租户和空间白名单均允许；OWNER／ADMIN／MEMBER 创建预设或两级显式附加角色。目录写入另外检查目标目录。                                                                                                   |
| 内容读／编／批注／分享／删除 | 各自资源动作与当前成员资格；core ACL 绑定主体代次，创建原事务以 EXPLICIT 记录初始授权。目录、集合及治理角色均不赋予原文权限。                                                                                               |
| 目录和附件                   | 目录 read/edit/share/delete/restore；附件 read/attach/delete。附件初始授权只给上传者；非 READY 不可下载或引用；附着后的交付还须核对实际正文引用与当前读权。                                                                 |
| 恢复与历史                   | 文章、目录、集合的 restore 针对 TRASHED 当前描述，必须有当前授权与基准版本；历史恢复由正式写命令生成新修订，不回滚 ACL。                                                                                                    |
| 公开发布／撤回               | 显式 article:publish／withdraw，不能通过普通分享委派。发布还须类型化两级交付政策与固定快照，缺项默认拒绝。归档允许获权撤回。治理者可以沿现有 revoke 入口减少授权。                                                          |
| 免登录链接                   | 创建、轮换及确认更新要求当前 read、link:create 和相应导出资格。撤销整个链接或其中条目要求相应 link:revoke。两项链接动作作为创建者的初始管理授权，普通分享不委派。归档允许获权撤销。目录／集合的容器分享及条目权限分别校验。 |
| 导出／模型外发               | 文章 read + export／egress、两级政策和当前资格。外发另核对执行空间、模型／助手、账户与目标；不因读或编辑获得外发权。                                                                                                        |
| 关闭与后台                   | 关闭中拒绝普通文章操作。领域关闭检查与最小治理收尾在 AC4 接入；任务、索引重建、工具、读取分别授权。                                                                                                                         |

旧政策和默认模板不自动添加 `article-folder`、`article-attachment`。应由授权治理者通过现有版本化政策管理先发布租户上限，再发布不超限的空间政策；不写绕过版本／审计的默认
DML。新领域描述通过当前事务返回实际范围、状态、版本和创建主体；`ArticleResourceStates` 仅在 core
允许后追加限制。ArticleDeliveryPolicy 规定租户与空间取交集；持久化、审计、真实下载及外发在其功能批次接入。

- AC2 的来源复核在 core 匹配 grant 的动作、目标及期限后逐条调用。服务端以 grantId 绑定规则、完整
  scope、文章、关系代次及接收目标。授权记录须能区分直接授权和需要复核的来源授权，即使来源关系已缺失。客户端不能声明来源。规则停用、过期、例外命中、关系移出或来源权威缺失时，仅排除该
  grant，再查找其他授权。来源检查支持授权批次和事务内当前读。固定分享保留各自来源，冻结自动规则只固化当时仍生效的条目。
- 文章级条件在至少一条公共授权通过后执行。`UNRESTRICTED` 默认不收紧，`DENY_LIST` 排除指定稳定主体，`ALLOW_LIST`
  仅保留名单内且已有权限的主体。名单变更与文章资源版本、授权失效信息同事务提交。设置保留名单须保留至少一名当前可读且能管理访问的成员。启用限制前处理该篇现有的匿名交付，限制写入与公开切换、链接创建按同一文章门控裁决。限制生效后所有匿名入口均拒绝该篇。
- 发布、免登录链接和远程导入的政策独立配置，缺级即关闭。发布跟随另需两级明确允许。链接使用两级期限上限中较短者，无到期和跟随均需两级允许。固定模式和跟随模式的交付与凭据轮换分别管理。内容更新推进内容代次，保留链接
  ID 与有效期。撤销或轮换凭据推进授权代次。完整链接仅首次成功交付，持久回执和重放仅提供管理信息。AC3 实现链接、会话、附件及快照管理。

## 物理表与安装

[首批 DDL](scripts/arte-article-ac0-ddl-mysql.sql) 定义
document、revision、draft、folder、location、revision_checkpoint。MySQL 8.0.16+ InnoDB（目标基线 16 KiB 页、DYNAMIC 行格式），UTC
`datetime(6)`，scope／subject 采用 core 的 256 字符 `utf8mb4_bin`，文章域新 ID 采用 64 字符 `ascii_bin`
。跨表外键引用完整范围并限制删除；可检索候选包含范围内与全局排序索引。正文只有修订和显式私有草稿存完整快照，文章头、回执、事件和命名版本只保留引用／摘要。初始文章头和修订必须同事务提交；不以循环外键代替该事务规则。

其余表保持设计第 13 节的领域归属并随功能分批出独立 SQL：AC2（集合、关系、标签、最近、收藏），AC3（评论、附件、公开清单、交付政策、导入导出），AC4（任务、检索
manifest），AC6/7（AI 关联、提案、采纳、撤销、来源和引用），AC9（模板、反链、审阅、维护、通知、偏好、评测）。各表复用相同范围／版本约定；长标识在组合索引超过引擎字节限制时使用已有全局
ID 主键加完整范围外键，或采用摘要索引并复核原值，禁止截断稳定身份。

安装顺序为平台及已启用 AI 的必要表、本批文章表、对应功能批次表和政策。验证目标库的外键、CHECK、索引、事务和路由后再开放对应能力。已安装
V2.1 首批表且缺少访问限制字段时，执行[一次性升级脚本](scripts/arte-article-ac0-v2.11-upgrade-mysql.sql)
。已有文章默认不限制访问，文章版本保持原值。新安装直接用更新后的首批 DDL。应用回滚保留文章表和原始版本。

## 研发与发布门槛

[发布清单](acceptance/ac0/release-manifest.json) 记录 R1／R2／R3 的 AT、AV、JT、前置批次及复合需求差异，并以 `scopeRevision`
登记已批准的范围修订。R1 必须完成 JT01/02/04
及受权单篇 JT03；集合问答、公开发布等扩展留到 R2；R3 的自动化运行时及实时协作等各有独立验收。AC8
是每个发布包的关卡。人数、质量、时延和灾备阈值是放行目标，未测不算通过；单位有效任务成本阈值由模型、费率、任务分布在试用前冻结。

- R1 的基础共享覆盖直接授权和撤销。R2 开放文章级限制、自动共享、跟随发布、免登录链接及集合成员能力。AV59～70、72 归入 R2，AT12
  分批验收。
- AC2 复用 core 的 `ResourceCollectionService`、`ResourceCollection`、`CollectionMemberChange`。单命令至多 99
  个成员，另留一项门控给集合。授权过滤后分页用同一读取快照，增删和局部排序按成员版本 CAS，移除再加入产生新关系代次。AV72
  验收文章适配。
- R1 的 AV71、73～75 由 AC5／AC6 补齐。文章侧栏与 Chat
  使用本人同空间的同一会话。目标片段和参考片段各自记录范围与摘要，确认的整篇超容量则停止发送并重新确认范围。直接采纳和人工编辑后采纳共用权限、锚点、版本和幂等校验。保留原结果引用及最终片段摘要，继续使用现有
  Tiptap Schema。
- V2.14 评审修订 2 将共享聊天、公共发送门控与后台收尾、确认范围、显式历史选择、公共结果采纳及真实用户任务纳入 R1。AV83～91 与助手
  AA10／AA11、工具 AC-41 同批通过。审批证据使用隔离的只读用例。实施与目标环境证据见 [AC8](AC8.md#新版文章-ai-侧栏联合放行)。

[保存门控与容量协议](acceptance/ac0/SAVE_GATE.md) 包含 AC0 的 S/X 竞争原型、目标负载、待测 InnoDB 路径和验收证据。AC0
原型不替换生产门控，不开放保存。真实保存、Schema Codec、故障恢复、检索、模型／费用、试用、真实容量均按发布范围继续验收。

## V2.1 AC0 验收记录（2026-11-11）

| 验收项                 | 本轮证据                                                                                                                                                                                                                                                            |
|------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 模块、依赖、装配与路由 | Java 21 Maven reactor 打包通过；`arte-article` 为普通 JAR，app Boot JAR 携带该模块。依赖测试检查 POM 和生产源码边界。隔离 Spring/MVC 用例验证 `/arte` context path、拒绝匿名访问、无写入 Bean，以及文章与平台使用同一物理连接回滚。                                 |
| SQL 与权限             | H2 MySQL 模式执行适配后的 6 表 DDL；检查旧表保持、跨 scope 外键、版本上限、非法正文 JSON 与保留外键。core/app ACL 集成覆盖两级显式政策、私有初始授权、回收状态、附件 READY、归档撤回与缩减授权。未将脚本执行到业务库。                                              |
| Schema 与页面复用      | 新增 3 个前端用例通过：真实扩展清单一致、中文／标记／表格／附件引用 JSON 往返、恢复键隔离与未知 Schema。文章相关回归 61 通过、1 失败；未改动的 `video.test.ts` 断言英文 Video，测试默认得到中文“视频”。项目 `tsc` 仍报 107 条非本批文件诊断，本批新前端文件无诊断。 |
| 门控与容量             | JVM 原型 3 项通过；共享／排他候选路径及目标负载已登记。尚未执行目标 MySQL DDL 验证、并发压测或真实容量放行。                                                                                                                                                        |
| 发布范围               | R1～R3 清单覆盖 56 个 AT 和 58 个 AV，注明重叠、分批范围及未开放项；三个发布包均待验收。                                                                                                                                                                            |

后端合计 79 项通过（core 45、article 4、app 30）。仓库根目录复现：

```sh
mvn -o -f backend/pom.xml -pl arte-app -am -Pworkspace-baseline \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=ContentWriteGatePrototypeTest,ArticleDependencyTest,ArticleContractTest,ArticleDdlTest,ArticleAssemblyTest,ResourceAclIntegrationTest,TransactionGovernanceLocksTest,DefaultWorkspacePolicyServiceTest,WorkspaceBatchAuthorizationTest \
  package
npm --prefix frontend test -- src/components/Article/extension/articleV1Extensions.test.ts
```

AC0 工程出口已达到。AC1 在此基础上实现正文 Codec、可信领域描述与权限注册、创建／保存／草稿／历史事务，并接入现有编辑页面。

## V2.11 增补验收记录（2026-11-11）

- Java 21 Maven reactor 打包通过。84 项相关测试通过，包含 core 48 项、article 6 项、app 30 项。
- 在 H2 MySQL 模式核验新装与 V2.1 升级。已有文章模式默认不限制，版本保持原值，数据库拒绝未知模式。目标 MySQL 仍需验证原生
  DDL 和行锁。
- ACL 集成核验链接动作、普通分享的委派边界和归档撤销。契约测试核验两级链接政策、期限收紧、发布跟随开关与正式修订事件的最小载荷。AC2
  的来源授权与限制执行、AC3 的匿名交付和跟随任务、AC4 的索引重建、AC5／AC6 的 AI 变更分别按清单验收。
- 发布清单与当前设计比对，覆盖 AT01～57 和 AV01～75。三批发布状态均为待验收。
