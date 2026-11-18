# 旧AI功能清理记录

更新日期为 2026-11-18。目标是完成 `com.arte.ai` 及其专用入口、配置和装配的清理，使系统仅通过 `com.arte.ainew` 提供 AI 功能。

本文统一记录清理范围、调用方台账、实施变更、验证结果和未完成项。后续各阶段直接更新本文，不另建阶段验收文档。已有需求设计文档继续维护各自的产品契约，清理进展及验收结论以本文记录为准。

## 1. 已确认的范围

1. 聊天、模型配置、助手、工具和 AI 任务均以 `ainew` 的已实现能力及各专项明确规划为准。旧包存在某项能力，不构成补齐该能力的要求。
2. 新系统按全新业务数据初始化。旧会话、消息、附件关系、模型配置、助手、用量和其他历史业务数据均不迁移，不提供历史导入、兼容读取或旧记录修复任务。
3. 旧 AI 配置、数据库表及专用运行资源退出当前系统设计。实际删除范围先按依赖核查，清理执行结果在本文记录；本文的建立和范围确认不代表已经执行数据库或文件删除。
4. 旧聊天、模型配置和助手等同类实现废弃。前端直连结果回存、示例 MCP、个人默认设置及没有实际闭环的空接口随旧实现退出。
5. 新文章语义搜索和文章 MCP 等现行功能所需的基础能力应获得独立归属。保留的文章、编辑器和画布入口接入对应的 `ainew`
   公共聊天或任务契约。
6. 多厂商、视觉输入、推理模式、JSON 输出、查询重写、归档、消息反馈等能力是否建设，由现行需求和任务依赖决定，不以旧实现的覆盖情况作为下线门槛。
7. `ainew` 自身的配置版本、执行快照、审批、费用核对、原请求恢复及当前任务收尾遵循现行契约。新建系统中的运行恢复仍需验证。
8. 阶段 0 的范围和台账作为清理基线。当前实施状态见第 2.4 节，后续实施和验收持续在本文追加，并同步修改受影响的需求设计。

## 2. 阶段 0 的目标与状态

阶段 0 用于定位删除旧包会影响的现行功能和入口，确定每处引用的处理方向，以及验证清理结果所需的最小样本。

当前状态为范围已确认、首轮源码依赖核查已完成、首轮调用方台账已建立。前端入口全量可达性、运行时调用、全新环境初始化及功能回归尚待执行。本文中的验收标准均为待验证条件，不代表功能已通过验收或代码已完成清理。

优先级 P0 表示新版启动或现行功能的直接依赖，P1 表示保留入口的接入和专用资源清理。旧版独有功能不单独排补齐优先级。

### 2.1 调用方台账

台账从静态引用和实际入口两个方向核对。每项必须落到保留、接替或删除的具体位置；仅存在 import、文件或菜单名称时，继续核查其装配条件和调用路径。

| 编号与调用位置                                                                                                   | 是否保留                                                                           | 新归属                                                                                                                      | 处理动作                                                                                                                | 验收用例                                                                                             |
|------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------|
| 01 · P0 · `arte-article` 的 `ArticleSearchConfiguration`、`LocalArticleEmbedding` 及相应测试                     | 保留文章语义搜索                                                                   | `ainew` 内的向量能力端口及本地实现，文章模块维护搜索适配                                                                    | 移出旧 `EmbeddingService`、BGE Large/Small 实现及类名依赖；明确模型文件和参数的装配归属。具体接口在实施时按现有端口审定 | 全新文章建立语义索引、查询命中与维度校验通过；关闭可选语义功能时基础文章检索可用                     |
| 02 · P0 · `arte-app.mcp.ArticleKnowledgeMcpTools`                                                                | 保留文章 MCP                                                                       | app 负责公共 MCP 传输与可信认证装配，article 提供文章能力                                                                   | 解除 `McpConfig.AUTHENTICATED_REQUEST` 引用，迁出所需传输 Bean 和认证上下文装配                                         | 客户端连接、认证、搜索、读取版本、集合查询及编辑预检通过；无权请求拒绝                               |
| 03 · P1 · `arte-app` 的 `IndexManager`、`HybridSearchStrategy`、`TiptapJsonParser` 及相应测试                    | 当前文章已有独立的分块、向量投影和检索链路；这些类继续按旧调用方和宿主装配核查退出 | 当前文章使用 `arte-article` 的同名分块器、`ArticleSemanticProjection`／`ArticleSemanticSearchService` 与 app 的文章 ES 适配 | 清理旧文章服务与启动装配引用。当前分块和检索链路复用现行实现，基础 Embedding 解耦归台账 01                              | 当前文章分块与向量已在本机 ES 查得；保存、后台投影、检索及权限端到端回归仍待执行，退出路径无运行引用 |
| 04 · P1 · `FileController.uploadChatImage`、`RichTextFileStorageService`                                         | 旧聊天上传入口退出，通用文件能力按现行调用保留                                     | 文章附件归 article，通用字节存储归基础设施                                                                                  | 清理旧会话、消息附件 DTO 和 `ChatImageReader` 耦合；核查同一 Controller／存储类的其他保留用途                           | 新文章附件上传与受权读取正常；应用不依赖旧聊天附件 Bean 或表                                         |
| 05 · P1 · 旧 `ArticleController.generateArticleSummary` 及 `AbstractStreamController` 继承                       | 保留当前需求中的文章摘要任务                                                       | 文章 AI 任务与采纳服务                                                                                                      | 保留入口接当前任务契约，退出入口删除；解除 `BackEndChatService`、`ChatRequestParam` 及旧流控制器依赖                    | 全新文章摘要任务可提交、查看结果及采纳；普通正文保存通过                                             |
| 06 · P1 · `ArticleRetrievalAugmentationAdvisor`、旧 Advisor 工厂及其测试                                         | 旧 Advisor 退出，现行文章资料能力保留                                              | 文章资料查询／适配与 `ainew` 上下文、工具契约                                                                               | 核查现行 `ArticleAiRetrievalProvider` 等实现后清理旧 Advisor，不新增旧查询重写对齐任务                                  | 现行资料选择、检索、固定版本读取及权限验证通过                                                       |
| 07 · P1 · `MyTranslatorExtension`、`AiCompletionPlugin`、`AiWriterView`、旧 `ArticleSummary` 与 `WritingManager` | 入口按当前文章设计保留或退出                                                       | 文章任务预检、提交、结果与采纳服务                                                                                          | 检查 `AiExtensions`、`SimpleEditor`、工具栏及侧栏注册；保留入口接现行任务服务，退出注册与专用组件一并清理               | 实际可进入的翻译、续写、润色及摘要按当前任务执行；网络请求无旧生成接口                               |
| 08 · P1 · `canvas-block-view` → `CanvasAiDialog`、`canvas-ai-service`                                            | 保留当前画布功能，旧对话实现退出                                                   | `ArticleCanvasWorkspace`、`ArticleCanvasAiPanel` 和文章画布 AI 服务                                                         | 核查画布开关及正文节点进入路径，统一到当前工作区和任务契约；清理旧模型选择、聊天、会话更新及上传调用                    | 全新 Draw.io、思维导图可打开工作区并完成当前支持任务；提交、恢复、候选校验、采纳和冲突处理通过       |
| 09 · P1 · `/AI/ChatManagement`、`components/AI` 的旧聊天／模型／助手／会话组件、`modelsStore`                    | 同类旧实现退出                                                                     | 现行 ChatNew、模型和助手管理入口                                                                                            | 检查路由、菜单、动态注册和仍引用这些组件的业务页；保留入口接现行页面和服务，清理退出组件及状态                          | 现行 AI 菜单可用，业务页无旧 Provider／Store 耦合，无旧 AI HTTP 请求                                 |
| 10 · P1 · `services/ant-design-pro/ai.chat.ts`、`ai.rbac.ts`、旧 AI 类型和元信息请求                             | 专用客户端退出                                                                     | `services/arte-ai`、`services/arte-article` 及当前公开类型                                                                  | 清理业务引用与接口生成源，生成服务按仓库约定重新生成；核查 `frontend/save`、旧默认设置、反馈及空接口调用                | 生产构建通过，保留页面只消费当前契约，生成流程不会重新引入退出接口                                   |
| 11 · P0 · `AIRichTextEditorApplication`、`MybatisPlusConfig`、`AiAutoConfiguration`                              | 保留宿主和当前 AI 装配                                                             | `ainew` 自动配置及 app 装配                                                                                                 | 清理旧组件／Mapper 扫描、旧自动装配、Mapper XML 和专用 Bean；检查字符串包名及测试生成器                                 | 全新环境冷启动通过，构建产物和运行容器无旧包类或 Bean，启动无旧表访问                                |
| 12 · P1 · `application-ai.yml`、`modelDefaultConfig`、旧 Mapper 资源、POM 与打包资源规则                         | 旧专用资源退出，现行共享依赖按用途保留                                             | 当前配置、模型资源与模块依赖                                                                                                | 按实际依赖归属清理，向量及 MCP 所需配置随保留能力迁出；核查配置开关组合和资源打包                                       | 新系统初始化和生产构建通过，可选功能开关按当前规则装配，所需模型资源可读取                           |
| 13 · P1 · 旧示例 MCP、`McpClientManager`、空 Prompt／搜索／编辑重发／分叉入口、旧配置与数据初始化引用            | 退出                                                                               | 清理记录及当前新系统初始化清单                                                                                              | 清理注册、客户端初始化、路由、脚本调用和专用测试；实际旧资源处置逐项记录                                                | 无示例外部连接或退出任务启动，无旧 AI 初始化依赖                                                     |

台账保留阶段 0 首次核查时的类名与调用位置，已退出的路径用于追踪删除范围。当前保留实现的主要入口如下。

- [文章搜索装配](backend/arte-article/src/main/java/com/arte/article/configuration/ArticleSearchConfiguration.java)、[文章向量适配](backend/arte-article/src/main/java/com/arte/article/infrastructure/LocalArticleEmbedding.java)。
- [文章 MCP 工具](backend/arte-article/src/main/java/com/arte/article/transport/ArticleKnowledgeMcpTools.java)、[MCP 传输装配](backend/arte-app/src/main/java/com/arte/app/config/McpServerConfiguration.java)。
- [现行画布 AI 接口](backend/arte-article/src/main/java/com/arte/article/transport/ArticleCanvasAiController.java)、[画布工作区](frontend/src/components/Article/extension/canvas/ArticleCanvasWorkspace.tsx)。
- [应用扫描](backend/arte-app/src/main/java/com/arte/app/AIRichTextEditorApplication.java)、[Mapper 扫描](backend/arte-app/src/main/java/com/arte/app/config/MybatisPlusConfig.java)。

### 2.2 回归样本与验收标准

样本使用全新数据，以 `ainew` 当前契约和明确开放的功能为基准。复用已有相关测试，实际新增回归按实施变更的具体风险确定。可选能力须记录测试开关和前置条件，未启用不能当作验证通过。

| 编号  | 样本                     | 验收标准                                                                                                     | 当前结果 |
|-------|--------------------------|--------------------------------------------------------------------------------------------------------------|----------|
| G0-01 | 全新环境初始化与冷启动   | 依赖当前基线 Schema、配置及资源即可启动，应用扫描、Mapper 和后台任务无旧 AI 依赖                             | 待执行   |
| G0-02 | 模型、空间与本人预算准备 | 创建、验证、发布、空间启用和账户准备可用；模型发现与使用资格一致                                             | 待执行   |
| G0-03 | 聊天、助手与工具         | 全新会话发送、停止、重新生成、助手选用、工具审批和执行可用；重复提交、刷新及进程重启沿原请求恢复，费用可核对 | 待执行   |
| G0-04 | 文章保存、索引与检索     | 新文章保存、分块、索引、关键词检索和已启用的语义／混合检索正常，向量维度与模型一致                           | 待执行   |
| G0-05 | 文章写作任务             | 当前开放的续写、翻译、润色和摘要任务完成预检、提交、结果读取、采纳及版本冲突处理                             | 待执行   |
| G0-06 | 画布 AI                  | 当前开放的 Draw.io、思维导图任务提交、取消、恢复、候选验证及采纳通过；按实际能力测试材料输入                 | 待执行   |
| G0-07 | 附件与文章 MCP           | 新文章附件上传和受权读取可用；MCP 认证与文章工具可用；跨账号／空间及撤权场景正确拒绝                         | 待执行   |
| G0-08 | 前端入口与构建           | 菜单、路由、编辑器扩展、侧栏和画布保留入口均使用当前服务；无退出接口调用；相关类型检查与生产构建结果已记录   | 待执行   |

### 2.3 阶段 0 的完成判定

- 范围确认已完成，旧功能对齐和历史数据交接任务已退出本次计划。
- 首轮静态依赖已列入台账，直接影响新文章搜索和 MCP 的依赖已定位。
- 后续先逐项补充台账中的条件装配与入口可达性结论，再执行相应处理。移除旧包前，上表保留能力必须解除依赖并取得对应验收结果。
- 当前文档同步仅完成需求范围调整，不能作为运行时清理、数据库清理、功能验收或部署完成的证据。

### 2.4 当前实施状态

2026-11-18 已完成源码、配置、客户端和部署初始化的清理。下表记录代码处置结果，目标环境的真实账号、模型输出与费用闭环仍按第 2.2
节逐项验收。

| 台账   | 处置结果                                                                                                                                                                        |
|--------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 01     | 已完成。通用本地嵌入通过 ainew 的 `LocalEmbeddingModel` 与显式自动配置提供。article 使用模型 ID、文件摘要及现行分块版本计算向量空间标识                                         |
| 02     | 已完成。文章 MCP 工具归 article，认证解析经 `ArticleActorResolver`，app 仅负责身份桥接及 MCP 传输，可信属性名归 core                                                            |
| 03     | 已完成。退出 app 中重复的文章服务、分块、索引仓储及检索策略；文章 ES 全文与向量适配及其测试迁入 article                                                                         |
| 04～06 | 已完成。退出旧文章与聊天上传、摘要、Advisor 及专用文件存储；当前文章附件、任务、资料供给沿用 article／ainew 公开契约                                                            |
| 07～08 | 已完成。移除旧编辑器 AI 扩展、画布对话和远端上传回退。保留文章写作任务、现行画布工作区、行内预览与正文结构编辑，去除画布节点中的旧 AI 模型属性                                  |
| 09～10 | 已完成。删除 ChatManagement、旧 AI 组件、Store、DTO、客户端和浏览器直连 SDK。移除当前文章页的旧持久化回退、退役菜单及其未使用的翻译条目，保留版本比较组件并迁到当前文章组件目录 |
| 11～12 | 已完成。删除旧包、Mapper XML、模型默认 JSON、自动装配、包扫描及生成器。宿主显式导入 ainew 配置，向量配置改为 `arte.ai-new-local-embedding.*`                                    |
| 13     | 已完成。退出示例 MCP、旧初始化 DDL、默认文章导入和 ES 导入服务；全新数据库使用模块 Schema 清单，发布包携带其所需 SQL                                                            |

保留依赖层次为 `arte-app → arte-article → arte-ai → arte-core`。文章检索、七牛附件存储实现和 MCP 工具归 article。app
中保留的文章集成只处理宿主数据源／事务与可信身份。AI 本地推理位于 ainew，核心执行、预算和模型管理沿用当前链路。

## 3. 相关需求设计同步

2026-11-18 同步顶层、聊天界面、模型配置、助手、工具、会话列表、会话搜索、异常恢复和文章需求设计，统一 AI 范围为 `ainew`
，全新系统和全新业务数据为部署及验收基线。

聊天界面取消保留旧聊天入口与实体的要求。助手设计取消保留旧助手入口及数据行为的要求。模型和顶层设计采用新建资源、当前初始化契约。文章设计直接描述
`ainew` 侧栏、任务、资料和采纳边界，并明确向量与 MCP 的装配职责。列表与搜索直接引用当前组件及服务。

各文档中的既有交付事实和未验收项继续按原记录判断。`ainew` 内部同一系统的版本演进、快照读取、固定版本结果与恢复规则仍属于运行契约，不能据本次全新初始化范围删去正在使用的恢复要求。

## 4. 实施与验收记录

### 2026-11-18 · 阶段 0 文档建立

- 已确认清理范围并记录首轮静态依赖和待验证的回归样本。
- 已同步相关需求设计中的当前 AI 范围及冲突条款。
- 本次变更仅包含 Markdown 文档。未实施 Java、前端、配置、DDL 或初始化脚本改动，未连接业务数据库，未执行旧表或历史资源删除。
- 文档验证已完成。9 份需求设计与本文的差异及范围文字已核对，`git diff --check` 通过，28
  个新增／调整的本地链接均存在，本文表格列数检查通过。运行测试、真实供应商和目标环境验收均待执行。

后续每次实施在本节追加日期、台账编号、实际变更、测试环境与数据、执行命令及结果、未完成项和结论。失败、跳过、未执行与通过分别记录，原始证据可通过路径引用。

### 2026-11-18 · 台账 03 的文章分块与向量核查

- 当前文章正式修订由 `ArticleJdbcStore` 调用 `ArticleSearchStore.dirty` 在业务事务内登记投影任务。
  `ArticleSemanticProjection` 后台领取任务，使用 `com.arte.article.application.TiptapJsonParser` 解析当前正式修订，先写入分块文本，再调用
  `ArticleEmbeddingPort` 生成向量并更新同一条 ES 分块文档。
- ES 写入由 `ArticleElasticsearchSemanticIndex.put` 和 `putVectors` 承接，使用
  `arte-article-chunks-v3-<namespace>-<modelKey>` 索引。`LocalArticleEmbedding` 当前仍调用旧包的 `EmbeddingService` 和
  BGE 实现，基础能力解耦继续归台账 01。
- `arte-app` 的三个类与上述当前文章实现分别存在。当前文章分块、向量生成和 ES 写入已有实现，台账 03
  的处理重点为核查并清理旧文章服务、索引和启动装配的残留引用。
- 只读核查配置指向的本机 ES `127.0.0.1:9200`。索引
  `arte-article-chunks-v3-local-26a7c269575ece34bb5c7204d61f4662cca11d2b6354506eca27f6d105c320b2` 当前有 7 条分块，涉及 2
  篇文章，7 条均存在 `vector` 字段。字段类型为 `dense_vector`，维度为 1024，使用 cosine 相似度；抽样读取向量字段确认返回 1024
  维。
- 索引内文章版本／正文修订分布为 version 116／revision 98 共 6 条，version 34／revision 34 共 1
  条。本次未逐篇与数据库最新修订核对，不能据此宣称所有文章的索引已追平。
- 只读请求包含文章索引清单、分块聚合统计、mapping 和单条向量字段维度检查。未修改索引、触发重建或生成新的嵌入，未输出正文或向量值。G0-04
  的完整端到端验收仍待执行。

### 2026-11-18 · 源码及部署清理实施

- 已按第 2.4 节完成台账 01～13 的代码与配置处置。相关需求设计和现行部署说明同步更新。
- 本地嵌入改为显式装配，默认关闭；BGE Small 可使用打包资源，BGE Large 只接受显式本地模型及 tokenizer 文件。文章分块、token
  上限和版本化向量索引职责保留在 article。
- 退役前端服务在 OpenAPI 输入中没有对应操作，已删除其专用生成产物和业务调用。当前仓库实际跟踪 `frontend/yarn.lock`
  ，本次沿用该锁文件格式并移除退出 SDK 的锁项，没有引入第二套锁文件。
- 数据库部署使用 `deploy/mysql/sql/arte-current-schema.sql` 引用模块权威脚本。发布工作流将引用的模块 SQL 一并打包，保留相邻目录结构。当前
  Compose 的 MySQL 初始化方式及实测结果见本节后续记录。
- 实际验证只创建随机测试数据库和随机 ES 测试命名空间。应用数据库和文章索引未清空，运行服务未升级。本次记录不表示正式环境部署或产品全量验收完成。

验证结果持续补充于下表。

| 项目 | 执行与结果 |
|---|---|
| 干净编译和测试编译 | JDK 21，`mvn -o -f backend/pom.xml -pl arte-app -am clean test-compile -DskipTests` 通过 |
| 后端定向回归 | 本地嵌入装配 3 项、配置导入 1 项、公共契约 1 项、文章分块／语义／真实 BGE Small 13 项，以及 app 文章装配／MCP／上下文／Web 日志 36 项，共 54 项通过。Mockito 测试显式使用本机 Mockito agent |
| 配置与安全回归 | 平台配置导入及认证异步响应 13 项通过。身份配置测试改为独立的已审核主体夹具，移除对 FIXED 示例 grant 的依赖 |
| 真实 ES 回归 | 迁入 article 的全文、标签重命名版本和分块向量适配 3 项通过，使用隔离测试命名空间并清理 |
| 全新 MySQL Schema | 现有测试 MySQL 容器中执行 43 份脚本，创建 175 张表，顺序与外键验证通过；随机测试库已删除 |
| 后端打包 | `mvn -o -f backend/pom.xml -pl arte-app -am package -DskipTests` 通过。检查 AI、article 和 app JAR，退役 Java 包和专用资源条目为 0 |
| 前端定向回归 | 18 个文件 232 项通过；最终分组复核为其余 17 个文件 142 项、文章内容页 90 项通过。图片导入断言等待异步禁用状态；缺少模型的断言明确检查无任务手动保存、无预算准备、无 AI 准备／提交，允许正常自动保存与任务列表查询。斜杠和视频补充筛选回归 21 项通过，71 项未匹配而跳过 |
| 前端生产构建 | `cd frontend && npm run build` 通过；产物中的旧 AI 包名、聊天／模型配置／文件接口和 ChatManagement 菜单引用均为 0。退役组件的专用且未引用翻译条目移除 1449 条，现行文章画布翻译保留 |
| 前端类型检查 | 基线 107 条 TS 诊断，清理后 98 条，新增诊断 0。全量类型检查仍未通过，保留无关既有问题 |
| Compose 与脚本 | 内置、源码构建及外部依赖 Compose 配置检查通过，初始化 Bash 语法检查通过；临时 ZIP 核对 38 份模块 SQL、清单及入口脚本均包含；正式容器首次启动尚未执行 |
| 已知既有测试问题 | 额外执行的 `PlatformPackageBoundaryTest` 在未修改的 `TenantDirectoryViews.java` 上失败。`ProfileConfigurationTest` 的两个完整装配用例因现行聊天命令存储访问其禁止访问数据库的测试夹具而失败；已单独验证本次修改的宿主导入用例。未据此宣称全仓测试通过 |

本次验证证据位于执行机临时目录（不纳入仓库），供本轮核对：

- 后端：`/private/tmp/ai-cleanup-backend-tests-verified.log`、`ai-cleanup-bootstrap-security-verified.log`、
  `ai-cleanup-es-tests-verified.log`、`ai-cleanup-backend-package-final.log`。
- 前端：`/private/tmp/ai-cleanup-frontend-focused-final.log`（142 项）、`ai-cleanup-frontend-layout-final.log`（90 项）、
  `ai-cleanup-slash-final.log`（21 项）、`ai-cleanup-frontend-production-complete.log`、`ai-cleanup-tsc-complete.log`。
- MySQL：`/private/tmp/verify_ai_cleanup_schema.py` 在测试容器中创建随机测试库，执行初始化后核对表数并在 finally 中删除该测试库。

当前结论：源码与部署文件清理已完成，定向技术验证如上。第 2.2 节的真实账号、真实模型、预算费用及完整浏览器验收尚未签收，不能标为正式上线通过。仓库外现存历史数据库和
ES 数据没有删除或迁移；当前实现与全新初始化不再依赖退役表。

### 2026-11-18 · 恢复文章快捷翻译

- 按用户确认恢复 `RichTextContext` 中的 `text-translate` 图标及六项悬浮下拉操作，当前文章工具栏与选区工具栏均可使用。没有恢复退役翻译扩展、旧
  AI 接口或浏览器直连供应商。
- 目标语言沿用右侧 AI 任务「翻译」的当前值，缺省英文；模型和兼容预算沿用侧栏已选配置。点击后直接执行，查看类展示译文，替换／追加／引用类在完整结果通过校验后自动应用，不增加中间确认。
- 追加保留原文和原有格式，在选区末尾添加 `（译文）`；引用在原段落后插入新的引用块。文章应用位置由 article 处理；ainew
  继续负责模型执行与任务准备。`translationPlacement` 为现有采纳契约的可选字段，无数据库变更。
- 保留版本、草稿、权限、固定范围和幂等校验。生成期间正文变化则停止自动应用并保留译文；不确定的应用结果通过原采纳键核对。
- 已同步《ARTE ARTICLE 需求及设计》第 10.10.10 节，快捷翻译的显式写入操作是无需第二次确认的独立交互；普通任务预览采纳保持原契约。

本轮验证：

- 后端 `ArticleAiDocumentTest` 11 项、`ArticleAiContextIntegrationTest` 30 项，共 41 项通过。验证保留原文／标记、UTF-16
  边界、引用块结构、准备后采纳、相同键重放、不同位置冲突与过期基准拦截。后端 Maven 打包通过，article JAR 包含新的翻译位置契约。
- 快捷执行、结果卡片及 AI 面板 27 项通过；六项工具栏操作独立回归通过，验证直接发起任务准备和沿用语言、模型、预算及精确选区。
- 首轮完整相关前端回归为 118 项通过、5 项失败，发现上次清理误删版本对比和封面组件动态前缀复用的翻译。已恢复三个语言文件的
  69 项条目，失败的 5 项独立复核通过；前次移除 1449 项条目，恢复后净清理 1380 项。修复后最终 4 个文件、123 项完整相关回归全部通过（
  `quick-translation-frontend-verified.log`）。
- 前端生产构建通过。全量 TypeScript 仍为 98 条既有诊断，相对本轮开始新增 0 条。`git diff --check` 通过。
- 仅使用前端接口夹具和后端 H2／模拟模型执行，未调用真实供应商、部署服务或修改实际文章数据。此功能包含后端采纳契约扩展，需同步更新前后端并重启后端后使用。

证据：`/private/tmp/quick-translation-backend-tests.log`、`quick-translation-backend-package.log`、
`quick-translation-ai-tests.log`、`quick-translation-toolbar-tests.log`、`quick-translation-retained-ui.log`、
`quick-translation-frontend-verified.log`、`quick-translation-production-verified.log`、
`quick-translation-tsc-verified.log`。

### 2026-11-18 · 台账 13 退役表核对

以下为会话表改名前的历史记录。当前 `arte_ai_conversation` 是由 `arte_ai_conversation_new` 重命名后继续使用的会话表，须保留。

对照退役前的 `arte-rt-ddl-mysql.sql`、`arte-ai-ddl-mysql.sql`
和[当前初始化清单](deploy/mysql/sql/arte-current-schema.sql)，并只读查询本机 `arte` 库的表名和外键元数据。下列 18
张表均存在于本机库，当前初始化均不创建，生产源码及部署脚本无对应表名引用。

| 来源 | 表名 |
|---|---|
| 旧文章，共 7 张 | `arte_rt_article`、`arte_rt_article_history`、`arte_rt_catalog`、`arte_rt_section_summary`、`arte_rt_share`、`arte_rt_article_comment_thread`、`arte_rt_article_comment` |
| 旧 AI，共 11 张 | `arte_ai_assistant`、`arte_ai_conversation`、`arte_ai_conversation_memory`、`arte_ai_conversation_summary`、`arte_ai_message`、`arte_ai_message_attachment`、`arte_ai_message_raw_log`、`arte_ai_model_config`、`arte_ai_model_access`、`arte_ai_prompt_template`、`arte_ai_token_usage` |

本机查到 `arte_ai_model_access` 引用 `arte_ai_model_config`，实际清理时先处理 `arte_ai_model_access`。现行
`arte_ai_conversation_new`、`arte_ai_conversation_metadata`、`arte_ai_conversation_metadata_command`、
`arte_ai_conversation_message_fact`、`arte_ai_model_resource` 等继续保留。

`arte_ai_conversation_projection_job` 属于已退出的早期 ainew 历史回填，本机库没有该表。另查到 28 张不在当前初始化清单中的
`arte_ai_` 表，包括 13 张 `arte_ai_new_*` 早期表、3 张工具 `_old` 表及 12 张早期助手、工具和工作流表。这批与本次 18
张退役表分开核查，实际处理前核对各环境的实例与用途。本次只读核对未删除数据或表。

### 2026-11-18 · 修复快捷翻译写回时的画布校验

正文快照中仍可能存在 `aiConversationId`、`aiModelId`、`aiModelName`
的旧默认值。快捷翻译写回时会重新校验全文，其他位置的画布也可能因此阻止保存。正文校验现在只清除画布上这三个字段的历史默认值，继续校验其他属性，并保留画布数据和固定版本引用。旧快照通过原有保存流程生成新修订，无需数据库迁移。

只读检查在本机正式文章中确认存在这三个历史默认值。回归夹具先复现「画布带有不支持的属性」，修复后翻译追加、正文校验、画布及文章
AI 集成共 46 项通过。真实文章的数据库检查仅查询了字段类型与默认值匹配情况，修复尚未部署。

### 2026-11-18 · 后端退役代码第二轮清理

- 删除 `arte-app` 的 9 个空 RAG 接口、旧文章索引常量及 Redis 脚本、分块工具、空 Redisson 配置与首页 Controller，以及未注册的
  JWT Provider。删除 `arte-core` 的退役异常、文本枚举、旧 ES 封装和 AI 异步配置，以及 3 份旧测试资源，共 31 个文件。保留
  `ThreadPoolUtil`、`DynamicThreadPool*` 和对应配置。
- 移除旧 ES 异步客户端 Bean、`elasticsearch.bulk.*` 和两项专用错误文案。现行文章全文及语义索引继续使用 `Rest5Client`
  ，会话搜索继续使用同步 `ElasticsearchClient`。
- 干净 Maven 打包通过，启动 JAR 中查不到 28 个退役 Java 类，确认指定保留的线程池与 ES 装配类仍在产物中。后端定向回归 137
  项通过，本机真实 ES 4 项通过，覆盖文章全文索引、标签重命名、语义向量和超过一万条记录的会话搜索分页。
- 用本轮打包结果启动隔离后端，临时 MySQL、Redis 和独立会话搜索索引用于验证启动、SM2 登录、鉴权、Redis
  会话、首页资讯空列表、公开文章列表及关键词搜索和登出。检查结束后清理测试资源。
- Compose 首次启动实测发现，原 Shell 包装入口使用了 MySQL 8.4 不支持的 `--abort-source-on-error`
  ，同时在本机出现挂载脚本解释器权限错误。Compose 改为让 MySQL 官方入口直接加载 `60-current-schema.sql`。实测 `SOURCE`
  内故意触发 SQL 错误时批处理退出码为 1，修复后在全新数据卷创建 175 张表，内置、源码构建及外部依赖 Compose 配置检查均通过。

未升级现有服务或调用真实模型。本轮证据为 `/private/tmp/arte-unused-clean-package.log`、`arte-unused-regression.log`、
`arte-unused-es-regression.log`、`arte-unused-runtime-smoke.log`、`arte-unused-compose-mysql.log`。

### 2026-11-18 · 删除手工 Bing 客户端和旧上下文桥接

删除仅供各自测试使用的 `ModelScopeBingManualClient`、`BlockingExecutionBridge`、`LegacyUserContextScope`
及两个专用测试类，同步移除执行上下文文档中的桥接示例和测试选择器。正式 `ModelScopeBingToolAdapter` 继续由现行 MCP 装配提供。

干净 Maven 打包和 42 项定向回归通过，覆盖执行上下文、模拟 MCP 服务、宿主装配和正式工具清单。启动 JAR 中已无三个退役类，正式
Bing 适配器仍包含在产物中。本轮未请求真实 Bing 服务。测试日志见 `/private/tmp/arte-removed-manual-bridge-tests.log`。

### 2026-11-18 · 前端在用文件的旧实现剥离

- 删除未注册的 `FloatingResult` 扩展、插件和视图，以及 `editorStore` 中对应的状态、更新方法和统一导出；保留当前行内 AI 预览。
- 移除旧默认 `ArticleCard` 和 `ArticlePopover`，卡片接口直接定义为 `ArticleCardPreviewProps`；保留当前首页卡片预览、封面和高亮渲染。
- 登录标签初始化不再查询或缓存旧文章标签，删除其专用映射函数；日课、便笺和资讯标签初始化保留。
- 退出旧文章、目录、检索、分享与历史 DTO，保留现行消费者仍使用的保存状态、章节结构、面板和编辑器类型。
- 删除文章入口的 `legacy` 回退和数字 ID 新旧判断。写作能力关闭时统一显示“文章工作台未启用”，返回主页时清除文章目标并保留其他筛选参数；读取失败仍可重试。
- 删除 `PersonalModelManager` 转导出，原模型管理测试改名为 `ModelManager.test.tsx`
  ；测试、浏览器验收脚本和文档中的测试路径使用当前管理器。同步移除上述退出实现专用的三语言翻译共 54 条。

验证结果：生产构建通过；定向回归分组复核共 7 个文件、187 项通过，其中其余 6 个文件 181 项、文章入口独立复核 6 项。 TypeScript
清理前后均为 94 条诊断，新增 0 条，全量检查仍未通过。源码、测试、脚本及构建产物中的本轮退役实现引用检查和
`git diff --check` 通过。“下一批清理候选”及既有代理配置改动保持原样；未部署或调用真实模型。

日志：`/private/tmp/arte-frontend-strip-tests.log`、`arte-frontend-strip-entry-final.log`、`arte-frontend-strip-build.log`、
`arte-frontend-strip-before-tsc.log`、`arte-frontend-strip-final-tsc.log`。
