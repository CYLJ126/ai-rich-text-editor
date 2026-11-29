# ARTE 前端本地开发

[前端工程索引](README.md)列出页面、API 客户端及专项复跑入口。

## 安装与启动

使用 Node.js 22 或更高版本以及 npm。在 `frontend/` 目录执行：

```sh
npm ci
npm run dev
```

`npm run dev` 关闭 Mock。开发环境的 `/arte/` 请求按 [代理配置](config/proxy.ts) 转发，启动前在该配置中核对目标后端和网络可达性。登录、菜单、空间选择与
AI 权限核对使用目标环境的实际账号。完整依赖和首次初始化见 [Docker 部署](../deploy/readme.md)。

本地开发使用 Draw.io 画布时，`/drawio/` 默认代理到 `http://127.0.0.1:8000/drawio/`。请启动提供该路径的 Compose
前端或等效上游。使用其他宿主端口时，在[代理配置](config/proxy.ts)中同步调整目标。

页面按 `src/pages/` 的约定式路由注册，路由排除规则在 [Umi 配置](config/config.ts) 中维护。导航由 [应用入口](src/app.tsx)
根据登录后的后端菜单组织。

## 构建与检查

| 命令                                            | 用途                           |
|-------------------------------------------------|--------------------------------|
| `npm run build`                                 | 构建生产前端                   |
| `npm run biome:lint`                            | 运行 Biome lint                |
| `npm run tsc`                                   | 执行 TypeScript 类型检查       |
| `npm run lint`                                  | 依次执行 Biome lint 和类型检查 |
| `npm test`                                      | 使用 Vitest 运行前端测试       |
| `npm test -- src/features/ai/recovery.test.tsx` | 运行给定测试文件               |

脚本定义见 [package.json](package.json)。提交和生成代码规则见 [开发约定](CLAUDE.md)
。浏览器隔离环境及验证数据见 [专项复跑说明](README.md#复跑说明)。
