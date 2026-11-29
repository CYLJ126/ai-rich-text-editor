# ARTE AI 实施与验收

AI 服务位于 `backend/arte-ai`，宿主使用 R2DBC 装配会话、预算、工具、模型与执行持久化。应用 API 使用 `/arte/ai/` 前缀，完整聊天页为 `/AI/Chat`。文章侧边栏通过文章入口提供同一套聊天能力，并可跳转到完整聊天页。

## 部署和配置

- 按 [Docker 部署](deploy/readme.md) 创建空数据库和数据卷。基础及 RBAC 种子完成后，按 [当前 SQL 清单](deploy/mysql/sql/arte-current-schema.sql) 安装平台、AI 与文章 Schema。
- 菜单编码为 `Chat`，初始化授予 `admin` 角色。模型目录、模型出口策略和工具管理按职责分别授予所需操作权限。
- 在模型管理发布并启用连接和模型，选择空间内可用的模型版本，并准备该账号的预算后发起聊天。使用 [AI 聊天说明](frontend/src/pages/AI/Chat/README.md) 核对入口及权限。

## 全新部署验收

隔离部署以空库、Redis 和 Elasticsearch 启动，验证了管理员登录、菜单、文章创建和聊天。搜索 126 项、MySQL／Redis 195 项、聊天页和文章侧边栏前端 55 项全部通过。S5 在 1,132 条投影记录上验证排名与定位，最慢新鲜度约 20.2 秒，目标为 30 秒。

DeepSeek 和 Qwen 完成模型发布、预算准备、聊天、重新生成及结算。应用重启后可重新读取原操作回执与结果。DeepSeek 的停止命令到达终止状态。

回归入口见 [会话搜索验收脚本](backend/arte-ai/scripts/verify-conversation-search-s5.sh) 和 [R2DBC MySQL 用例](backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
