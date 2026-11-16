# AC3 协作与文件

## 启用

1. 确认已安装 AC0 V2.11、AC2 和平台 ACL 表，执行 [AC3 MySQL DDL](scripts/arte-article-ac3-ddl-mysql.sql)
   。升级已有写作环境时，暂停业务写入后执行 [已有文章的导出授权迁移](scripts/arte-article-ac3-existing-export-grants-mysql.sql)
   。迁移只补既有创建者的初始导出授权，保留原成员代次，跳过已有或已撤销的导出授权。
2. 保持 AC1 写作和 AC2 组织已启用，将 `arte.article.collaboration.enabled` 设为 `true`，重建并启动后端。
   `GET /arte/article/capabilities` 应返回 `implementationStage=AC3`。
3. 在租户和工作空间的通用政策允许创建文章附件与导出文章。交付政策在文章主页配置，公开发布、免登录链接和远程图片主机分别设置，默认关闭。远程图片还需租户与空间的文章外发政策允许。
4. 部署前端静态产物，同源保留 `/article-read/` 静态目录及 `/arte/article-public/` API 路由。免登录会话使用 HTTPS 和路径限定的
   `Secure`、`HttpOnly`、`SameSite=Strict` Cookie。
5. 已安装旧版 AC3
   表的环境，在部署主页「公开文章」前执行一次 [公开列表升级](scripts/arte-article-ac3-public-feed-upgrade-mysql.sql)。
   新安装环境使用上面的 AC3 MySQL DDL。历史发布以现存更新时间初始化，新发布及公开快照更新记录实际发布时间。

## 存储与格式

- 私有附件默认保存在文章数据库，附件字节上限为 8 MiB。支持 PNG、JPEG、GIF、WAV、MP4。`arte.article.attachments.storage=qiniu`
  可启用独立七牛私有桶。配置 `arte.article.attachments.qiniu.*` 后，应用验证私有桶及绑定的 HTTPS
  域名，再由后台将新上传附件写入对象存储。回读匹配摘要后清除数据库暂存副本。已迁移的字节仍需要原存储配置才能读取。
- 远程导入支持经租户和空间共同批准的 HTTPS 主机，使用校验后的 IPv4 地址连接，逐跳检查重定向。上线时应由实际网络出口同时限制私有网络访问。
- 批注基于正式修订与节点内 UTF-16 选区。恢复文章保留修订和附件，已撤回的公开交付和免登录链接保持撤回。历史修订和已同步草稿引用继续参与保留。回收站文章的物理保留期限未配置时持续保留。
- ZIP 和 JSON 使用规范正文。含附件的文章用 ZIP 迁移，导入后生成新附件和节点 ID。Markdown
  导入支持标题、段落和围栏代码块，其他语法按原文保留并在预览提示降级。Markdown 和纯文本导出可用，完整往返使用 ZIP。
- 公开附件当前使用由服务器生成的 PNG 派生文件。包含音视频、外部图片、画布或外部嵌入的修订会提示交付能力不足。公开发现和搜索属于
  AC4。公开与免登录接口在每次正文、附件及分段请求时核对当前授权代次。

## 验证

`ResourceAclIntegrationTest` 中的 AC3 用例覆盖批注权限和 UTF-16 锚点、固定发布和单篇跟随、会话轮换和到期、恢复隔离、附件分段读取和旧交付代次、ZIP
导入导出、私有对象存储切换及已有文章授权迁移。MySQL 授权迁移用例需要专用隔离测试库。

目标环境仍需验收实际登录用户、HTTPS 反向代理、七牛私有桶和远程图片白名单。代码保持现有 Spring MVC 与同步事务。

已安装 AC3 的库需执行一次[公开快照另存升级脚本](scripts/arte-article-public-copy-upgrade-mysql.sql)。新安装由 AC3
建表脚本直接创建相关字段和表。既有公开发布可在发布管理中开启读者另存。副本创建到选定工作空间根目录，附件取自该次发布的快照。

「批量 Markdown（ZIP）」从工作空间的导入入口打开，按包内 Markdown 路径建目录。一次导入最多 50 篇文章和 50 个目录，包上传和解压后的总量分别上限
24 MiB。目标空间需允许创建文章、目录以及包内有资源时创建附件。普通文件作为私有下载附件，单文件上传上限 8 MiB。批量导入按
CommonMark 解析，HTML 和跨文档相对链接以文本保留。目录管理可选择同目录的正式修订合并下载 Markdown。
