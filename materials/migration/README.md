# ARTE 历史库迁移工具

工具从旧 `arte_rt_*` 等结构迁入当前 ARTE 数据库。Python 负责读取配置和 MySQL 事务，Java 直接调用目标版应用包里的正文校验器、BCrypt 和资源授权序列化。当前适配器支持用户及身份、可选角色和 RBAC 关系、个人空间及公共空间、目录、当前修订、单篇私有分享、可选资讯、个人标签及便笺。旧文章的历史、批注和文章标签开关保留在配置契约中，本适配器拒绝开启。附着在正文中的外部 URL 默认按原值保留。旧系统若有需要复制字节的托管附件或固定画布引用，需要另行适配。

## 新库发布与历史导入

本次 S1a 随新代码和新数据库发布。库结构由同版本 deploy 清单创建，历史资料由本工具从确定的源库快照导入。如果旧系统在快照后仍有写入，先确定这部分数据的处理范围。导入完成并通过应用验收后，对用户开放新应用。

1. 使用与目标应用包相同版本的 [deploy 初始化清单](../../deploy/mysql/sql/arte-current-schema.sql)
   初始化隔离的空目标库。优先使用部署文档提供的方式。没有 MySQL CLI 时，可运行
   `bootstrap.py --host HOST --port PORT --database DB --user USER`。它按同一清单加载模块 SQL，并检查目标库为空。MySQL DDL
   有隐式提交，初始化失败后先检查已创建的表，再决定如何处理该隔离库。
2. 安装 Python 3.11+ 和与应用包兼容的 JDK。执行 `python3 -m pip install -r migration/requirements.txt`。准备目标发布的 `arte-app-boot.jar`，可用 `--app-jar` 指定。默认读取本仓库后端构建产物。
3. 复制 [配置示例](配置示例.yaml) 修改环境参数。[本次试跑参数](arte-to-migration-test.example.yaml) 包含已确认的四个账号、工作空间和排除文章 ID。连接 URL 用 `mysql://HOST:PORT/DB`，可附加 `?ssl=verify` 或同时指定 `ssl_ca`。将 `target.accountIdentityTimeZone` 设为与应用 R2DBC 会话相同的时区，保证账号登录后能够通过身份校验。在环境变量中提供连接 URL、用户名和密码。密码也可用 `--prompt-passwords` 从终端隐式输入。执行写入时还需要按配置提供初始登录密码。
4. 先执行 `python3 migration/migrate.py dry-run --config CONFIG --app-jar JAR --report PLAN.json`。预检要求目标账号表的 `security_epoch` 为非空有符号 `BIGINT`，默认值为 `0`，并启用非负约束。审计表的 `details` 须为可空 `JSON`。再检查报告中的阻塞、排除、目标冲突和正文转换。报告文件权限为 0600，包含旧新 ID、分享账号及内容摘要。
5. 审阅无阻塞的计划后，执行 `python3 migration/migrate.py apply --config CONFIG --app-jar JAR --expect-plan SHA256 --report APPLY.json`，其中 `SHA256` 来自试跑报告的 `plan`。重新计算的计划必须一致。本次新建账号使用目标库默认代次 `0`，提交前逐一核对。初始代次校验失败、数据对账失败或 SQL 出错时，整次写入回滚。已存在的映射账号和重跑时已导入的账号继续使用当前代次。
6. 执行 `python3 migration/migrate.py verify --config CONFIG --app-jar JAR --report VERIFY.json`。给新应用配置独立的 Redis 会话命名空间，使用实际应用验证新凭据登录、身份与权限、改密后旧会话失效，以及导航、目录和正文编辑。新账号按已确认的范围授予菜单，搜索索引由目标应用按空间重建。

旧账户会话、Redis 会话键、旧密码哈希和历史安全审计归于源环境。新建账号用目标应用的 BCrypt 生成初始密码，用户在新应用重新登录。

## 正文异常和分享

旧节点 ID 会适配为当前稳定节点 ID。旧批注标记按配置去掉，正文文字保留。应用校验器会拒绝某些旧封面路径、非 HTTPS 媒体或旧超链接。工具会报告首个失败的节点位置。修复后再跑，可能发现同篇文章的下一处问题。可配置 `articles.overridesFile`，逐篇声明经核实的替代 URL。示例中的 `cover: null` 明确表示由操作者同意移去该篇封面。该文件的内容会计入计划摘要：

```yaml
articles:
  "123":
    cover: null
    urls:
      "/legacy/file.png": "https://assets.example.test/file.png"
```

经数据所有者确认后，可设 `articles.legacyUrlFallback: preserve_text`。只有目标校验器拒绝的旧封面、正文图片或超链接才使用回退。封面和图片改为保留原地址的说明，能通过链接校验的地址提供可点击链接，其余作为文字。无效超链接保留显示文字、原地址和其他样式。不请求外部地址，校验仍失败的正文继续阻塞写入。

默认 `sharing.missingMembership: auto_accept`。迁移工具按作者的个人空间和接收账号去重，在同一事务里写入已接受的访客邀请、两级成员资格和已批准的单篇文章权限。已有有效成员资格的接收者直接恢复单篇分享。旧 `FULL_CONTROL` 最高转换为阅读、批注、编辑。角色继承会展开到旧的具体账号。已撤销的成员资格和授权保持撤销，其他来源的待接受邀请交由操作者复核。配置 `wait_for_acceptance` 可保留人工接受流程，`report_only` 只报告缺少成员资格的分享。

首次完整迁移会直接执行上述步骤。已经导入正文的环境，可用原配置执行一次 `dry-run --shares-only`、`apply --shares-only` 和 `verify --shares-only`，补齐旧版本留下的分享。只有本工具导入的旧分享采用自动接受策略，日常空间邀请仍通过应用原有流程处理。

当前工具用于离线迁移。未从部署接口运行应用命令回执和业务事件，数据库对账完成后仍需进行真实应用验收。源库在工具中始终以只读事务连接。具体范围见[数据迁移方案](数据迁移方案.md)。

## 个人标签和便笺

使用 [个人数据补迁配置](arte-personal-to-migration-test.example.yaml) 可在账号已经迁入的目标库单独运行。仅迁移选定或显式映射账号的数据。标签保留父子关系，便笺保留正文、日期、折叠和原状态，包括已关闭的便笺。当前便笺列表会隐藏已关闭记录。两个模块都启用时，导入标签与便笺之间的 `sticky` 关联，并按新 ID 更新两端。旧文章标签关联继续排除。

标签、便笺及关系默认保留数字主键。目标主键已被不同数据占用时，试跑会报告冲突。设置 `personalData.idMappingsFile` 后，可以按表覆盖旧 ID。已存在且目标字段相同的行按已迁处理。没有标签记录的关系及跨账号关系会列入警告，迁移不补造这些关联。

```yaml
tables:
  arte_base_tag:
    "23": "901"
  arte_dw_sticky:
    "42": "902"
```
