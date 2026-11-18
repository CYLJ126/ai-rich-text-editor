# AC7 知识增强与工具

## 集合问答和来源

在启用 AC2 集合和 AC6 文章 AI 的环境中，打开文章侧栏的会话并选择知识集合。选项来自文章实际工作空间。发送时校验集合成员版本、集合读取和
AI 使用权，再逐篇校验读取与外发。首版在前 100 个可读成员中按集合顺序选入最多 8
个可外发的正式修订。模型容量还会影响实际选入，结果提案展示本次集合覆盖及裁剪。会话历史中的来源会同时显示在引用列表。

原操作回执和重新生成沿用固定资料。读取引用、派发和历史回放按各自用途重查当前权限。固定原文预览有长度上限。索引检索使用现有受权关键词链路，直接集合问答沿用本次模型和预算。

## 编辑与工具

- POST `/arte/article/knowledge/edit/preview` 接收 `ArticleEditPlan`，返回候选 Tiptap 正文、影响节点和确认摘要。基准摘要为
  canonical JSON 的 SHA-256。块操作校验固定节点的 JSON 摘要，选区操作校验 UTF-16 半开区间内文本摘要。
- POST `/arte/article/knowledge/edit/apply` 提交原计划与 `confirmationDigest`，并携带 `Idempotency-Key`。服务端重算预览、复核当前编辑权和
  CAS，然后调用正式保存或私有草稿同步。可用原键查询 `article:edit-plan:apply` 的文章命令回执。
- 计划支持顶级节点前后插入、章节追加、节点替换或删除、标题级别调整，以及稳定文本节点内的选区替换。新增块支持纯文本、受限
  Markdown 及白名单 Tiptap 节点数组。已有 AI 完整结果的带来源采纳沿用 AC6，手工编辑计划接受明确提交的文字或节点。
- 可选开启 `arte.article.local-edit-tool.enabled`，按 TOOL 静态清单流程重新计算 manifest、发现并发布
  `article.v1.prepare_edit@v1`。它只执行确定性预检，返回确认摘要及影响节点。写入走用户确认入口。
- 可选开启 `arte.article.mcp.enabled`，以当前 ARTE 登录凭据调用 `article.v1.search`、`article.v1.read_version`、
  `article.v1.list_collections` 或 `article.v1.prepare_edit`。新工具经过文章服务授权和分页，正式写入使用单独的确认接口。

## 交付边界

公式和图表动作提供文本说明和建议。付费语义查询、图片生成和图片理解需要 ainew 的 EMBEDDING／MEDIA
受理与派发实现。引用目前覆盖 AI 结果的受权固定来源，正文内引用关系与反链尚未落地。

## 站内文章全文与语义检索

1. 在文章数据库执行 `scripts/arte-article-semantic-search-ddl-mysql.sql`。
2. 在 Elasticsearch 安装与集群版本匹配的 IK 插件。启用 `arte.article.search.enabled` 和
   `arte.article.search.elasticsearch.enabled`。需要语义检索时再启用 `arte.article.search.semantic.enabled`。 本地推理启用
   `arte.ai-new-local-embedding.enabled`，嵌入模型通过
   `arte.ai-new-local-embedding.provider`，使用本地 BGE。BGE Large 的模型及 tokenizer 分别由
   `arte.ai-new-local-embedding.model-uri` 和 `arte.ai-new-local-embedding.tokenizer-uri` 指定。
3. 存量文章通过现有索引重建接口 `POST /article/search/rebuild` 按空间发起回填。重建的私有文章阶段登记向量任务，
   后台逐篇发布。后续正式保存和回收会自动登记任务。
4. 文章主页普通搜索使用 `INDEXED` 做 IK 全文召回，勾选「相关性搜索」使用 `HYBRID` 合并全文与向量排名。 API 仍可通过
   `SEMANTIC` 使用纯向量检索。三种 ES 模式均在返回前检查当前权限和修订。

嵌入向量随正文分块写入 ES 的 `dense_vector` 字段。MySQL 只记录向量投影任务及已发布版本，并提供文章状态、
筛选条件和权限校验所需的权威数据。

站内文章索引 v2 存标题、摘要及版本。分块索引 v3 在同一条 ES 文档中保存 `content`、`vector`、章节路径和 UTF-16
原文定位。正文批量写入完成后即可全文检索，向量随后更新到同一条分块文档。 升级后按工作空间重新发起索引重建，存量文章分批写入新索引。

文章索引 v2 同时投影作者显示名、目录 ID、字数、标签 ID／名称和创建／更新时间。
`POST /article/search/query` 的可选 `filters` 支持 `author`、`catalogId`、`minCharacterCount`、`maxCharacterCount`、
`tagIds`、`tagNames`、`updatedFrom`、`updatedTo`、`createdFrom`、`createdTo`。作者和标签名称按显示值精确匹配，
标签数组中的条件都须满足。目录精确匹配单个目录，时间传 ISO 8601，区间两端包含。 标题和摘要召回在 ES
预筛，正文和向量命中按当前文章数据核对筛选条件。已有 v2 映射会在下一次写入时增补字段， 整空间重建可为尚未更新的文章回填。

切换权重或 tokenizer 会使用新的向量索引，重新发起空间回填后逐篇生效。目标环境需联验真实模型输入、已发布工具绑定、
MCP 认证和浏览器交互。
