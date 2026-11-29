# ARTE 文章后端

此模块负责文章写作与版本、组织与分享、协作与附件、知识检索、画布及文章 AI
操作。跨模块需求见 [ARTE 文章设计](../../docs/design/article/ARTE%20文章.md)
，用户操作见 [ARTE 用户手册](../../docs/guides/ARTE%20用户手册.md)。

## 功能与契约

按 AC 编号查询相应能力的契约及实施记录。各阶段的验收环境和结果见对应文档的验收章节，联合放行结论见 [AC8](AC8.md)
，跨模块需求见 [ARTE 文章设计](../../docs/design/article/ARTE%20文章.md)。

| 阶段            | 内容                             |
|-----------------|----------------------------------|
| [AC0](AC0.md)   | 公共契约、装配、物理表和发布门槛 |
| [AC1](AC1.md)   | 写作与版本                       |
| [AC2](AC2.md)   | 组织与共享                       |
| [AC3](AC3.md)   | 协作与附件                       |
| [AC4](AC4.md)   | 检索与生命周期                   |
| [AC5](AC5.md)   | 文章接入 AI 的公共扩展           |
| [AC6](AC6.md)   | 文章 AI 写作与结果采纳           |
| [AC7](AC7.md)   | 知识增强与工具                   |
| [AC8](AC8.md)   | 联合验收与放行                   |
| [AC9](AC9.md)   | 知识与协作治理                   |
| [AC10](AC10.md) | 有界自动化                       |
| [AC11](AC11.md) | 文章画布实施与验收               |

## 验收证据

- [AC0 发布清单](acceptance/ac0/release-manifest.json)与[保存门控及容量协议](acceptance/ac0/SAVE_GATE.md)
- [AC8 联合验收证据](acceptance/ac8/)与[V2.14 文章 AI 联验记录](acceptance/ac8/v214-validation.md)
- [工作空间公共标签验收](acceptance/PUBLIC_TAGS.md)

跨模块的主体与授权规则见 [公共平台契约](../arte-core/PLATFORM_CONTRACTS.md)，AI
执行接口见 [ARTE AI 后端](../arte-ai/README.md)。
