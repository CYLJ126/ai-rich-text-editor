# AC5 AI 公共扩展

## 启用

1. 使用已安装平台资源 ACL 和 ainew 执行表的应用库。文章写作与 ainew 使用同一个物理数据源，默认均接入 `appDataSource`
   。带来源的受理和派发在原事务检查当前文章权限。
2. 设置 `arte.article.writing.enabled=true`、`arte.ai-new.enabled=true`、`arte.ai-new-execution.enabled=true` 和
   `arte.article.ai-context.enabled=true`，升级 API 和 Worker 后再启用资料适配。要自动派发，还需启用 ainew 执行 Worker。SQL
   检索候选要求已安装 AC4 DDL 并启用 `arte.article.search.enabled`。
3. 文章上下文按执行空间检查 `article:read`、`article:egress`
   、租户和空间的外发政策。新文章给创建者登记独立外发授权，外发仍取决于当前政策。对于已有文章，治理人员可在暂停该空间业务写入后，按空间选择是否运行 [已有文章外发授权升级](scripts/arte-article-ac5-existing-egress-grants-mysql.sql)
   。在同一 MySQL 会话设置 `@ac5_tenant_id` 和 `@ac5_workspace_id`。脚本沿用现有创建者成员代次，跳过已有或曾撤销的授权，增加
   ACL 版本并记录审计。

## 应用契约

- `ArticleAiExecutionContext` 使用入口捕获的认证身份、文章真实归属和操作所需权限准备执行。正式修订引用携带修订号与规范正文
  SHA-256。草稿引用携带草稿 ID 和已同步正文 SHA-256，可指定基准正式修订。范围采用 `节点ID:起始偏移:结束偏移`，偏移以节点文本的
  UTF-16 单元计，半开区间须落在 Unicode 字符边界。
- `ContextService` 将目标和参考资料各编入一次，放在当轮 USER 消息。整篇使用固定版本的完整规范正文
  JSON，范围使用精确文本。目标和整篇保留完整内容，容量不足时拒绝。可选范围使用剩余容量，实际前缀、摘录摘要和省略字符数记录在快照。会话轮次只保存用户原问题，历史回答携带其依赖的来源。
- `ChatService`、`AiActionService` 使用相同的模型绑定、快照、协调器、预算、重试和执行恢复。首批发布 `polish/1`、`rewrite/1`、
  `summarize/1`。润色、改写要求明确范围，摘要可使用整篇。动作使用普通文本结果，输出上限由动作定义和 ainew 当前模型政策共同约束。
- `ChatService.requestDigest` 和 `AiActionService.requestDigest` 供调用方在提交前保存原请求摘要。响应丢失时，
  `ExecutionReceiptService.find` 按当前主体、空间、固定能力、动作或会话、原操作键和摘要查询。回执查询不产生执行和费用。
- `ResourceRetrievalProvider` 的文章实现返回最多 20 条当前可读且可外发的同空间 SQL 候选。候选携带固定修订、正文摘要和次序。版本为
  `article-sql-v1`，水位来自本次命中可见文章的实际修订通知，达到扫描或数量上限时标明覆盖受限。资料进入上下文时再解析和授权。
- 当前读和外发资格在受理、派发及网络发送前重查。读取快照、结果、回执、流和重用历史均重查资料可见性。结果引用须完整匹配当轮快照片段中的
  ID、固定资源和摘录摘要。带资料依赖的回答通过会话和执行读取链路查看，搜索投影仅索引原始用户问题及普通回答。
- AC6 文章面板复用 ainew 会话、固定模型及助手、结果和事件订阅、原键恢复和预算状态。文章负责场景参数映射、私有提案与采纳。文章接入使用应用契约。已有
  Tool Chat 继续服务其现有场景，检测到文章资料或依赖文章资料的历史回答时拒绝受理。文章工具接入安排在 AC7。
