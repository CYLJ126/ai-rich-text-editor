# ARTE 前端工程

前端使用 Umi Max、React、TypeScript、Ant Design 和 Tiptap。页面由 Umi
约定式路由发现，应用登录后读取后端菜单构建导航。业务操作资格由对应接口核验。[Umi 配置](config/config.ts) · [应用入口](src/app.tsx)

## 开发入口

- [本地开发、测试与构建](README.zh-CN.md)
- [开发约定](CLAUDE.md) · `AGENTS.md` 指向同一文件
- [部署与运行架构](../docs/architecture/ARTE%20运行架构.md) · [文档总索引](../docs/README.md)

| 目录                                | 职责                                          |
|-------------------------------------|-----------------------------------------------|
| `src/pages/`                        | 登录、文章、环境配置、AI 聊天和工具等页面入口 |
| `src/features/`                     | 共享的会话执行、权限配置、工作空间及文章交互  |
| `src/services/`                     | 文章、AI、平台和公共请求客户端                |
| `src/components/` 与 `src/layouts/` | 编辑器、表单、列表及应用布局                  |
| `src/locales/`                      | 菜单、页面和错误提示的本地化文案              |

## 业务入口

| 功能     | 文档和源码入口                                                                                                                                               |
|----------|--------------------------------------------------------------------------------------------------------------------------------------------------------------|
| AI 聊天  | [聊天页实现与验收](src/pages/AI/Chat/README.md) · [AI API 客户端](src/services/arte-ai/README.md)                                                            |
| 工具配置 | [工具管理页验收](src/pages/AI/Tools/acceptance/README.md) · [工具部署与首次使用](../backend/arte-ai/docs/runbooks/tool-deployment.md)                        |
| 环境配置 | [租户、工作空间与模型配置](../docs/design/workspace/ARTE%20配置.md) · [环境配置部署与排障](../backend/arte-app/docs/operations/environment-configuration.md) |
| 文章创作 | [文章设计](../docs/design/article/ARTE%20文章.md) · [用户手册](../docs/guides/ARTE%20用户手册.md)                                                            |

## 复跑说明

- [M4 模型配置页面夹具](scripts/model-m4-browser/README.md)
- [M5 模型和聊天联验夹具](scripts/model-a2-browser/README.md)
- [ER-6 会话恢复浏览器验收](tests/er6/README.md)

历史资料见 [早期前端组件设计提示词](../docs/archive/frontend-generation/README.md)。许可见 [前端许可证](LICENSE)
及[第三方声明](../THIRD_PARTY_NOTICES.md)。
