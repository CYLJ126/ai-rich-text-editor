# AC4 检索与生命周期

## 启用

1. 在已安装 AC0、AC2 和 AC3 的应用库执行 [AC4 MySQL DDL](scripts/arte-article-ac4-ddl-mysql.sql)。
2. 将 `arte.article.search.enabled` 设为 `true`，重建并重启应用。`GET /arte/article/capabilities` 应返回
   `implementationStage=AC4` 和 `keywordSearch=true`。
3. SQL 检索默认可用。使用 ES 时，将 `arte.article.search.elasticsearch.enabled` 设为 `true`，通过现有应用 ES 客户端连接，并按环境设置
   `arte.article.search.elasticsearch.namespace`。已有文章需要按工作空间重建一次索引，可在文章主页的索引管理中发起。
4. 多实例部署使用同一个 `arte.article.search.cursor-key` 环境配置值。它是 URL-safe Base64 编码的 32
   字节密钥。省略该值时，检索游标在当前应用进程内有效。

## 检索和通知

- `POST /arte/article/search/query` 默认跨全部授权空间，支持空间、标签、主页视图和关键词过滤。结果返回命中片段及可定位的稳定节点
  ID。游标绑定登录主体和查询条件，达到扫描上限时返回可继续读取的游标。
- 私有 ES 命中须匹配当前正式修订，并重新经过数据库关键词和资源授权校验。ES 连接失败时回退 SQL。公开搜索独立走
  `GET /arte/article-public/search` 和 `/article-read/search.html`，每个发布入口返回一条匹配记录，并重查当前发布快照与条目资格。免登录链接不进入公开搜索。
- `GET /arte/article/events` 按单篇文章返回正式修订、批注与生命周期变更的最小通知。省略 `after`
  获取起始游标，每次轮询均重查文章读取权限。编辑器收到新修订时提示比较，保留当前编辑内容。

## 投影和关闭

- 正式修订、文章回收或恢复、公开发布状态变化与投影任务同事务记录。工作者按资源合并任务，经租约和领取代次确认进度。ES
  使用外部版本和墓碑拒绝晚到的旧写入。
- 具备当前空间治理权限的操作者可查看队列、失败数与重建进度，发起、暂停、继续或取消重建。重建分批写入独立私有／公开索引，刷新并复核待处理任务水位后切换在线代次。旧代次保留在
  ES，按环境的索引保留策略管理。
- 文章写作启用时，平台要求 `article`
  关闭检查器。检查器只读所选空间的权威数据，遇到缺失表或不明状态会阻止关闭。已进入关闭的空间在后台取消可确定结束的任务，并等待尚未确认的附件存储操作。正文、版本、草稿及历史授权记录继续保留。

AC4 使用现有同步事务。语义检索、固定版本审阅和个人通知中心由后续批次实现。
