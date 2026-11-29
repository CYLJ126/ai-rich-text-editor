# ARTE 历史归档

这里保存已经形成的改造过程、阶段交付及当时的验收结论。各记录沿用原阶段和验证环境。

## 现行说明

- [ARTE 架构总览](../architecture/ARTE%20架构总览.md) · [ARTE 运行架构](../architecture/ARTE%20运行架构.md) · [Docker 部署](../../deploy/readme.md)
- [ARTE 配置](../design/workspace/ARTE%20配置.md) · [ARTE 用户手册](../guides/ARTE%20用户手册.md) · [ARTE AI 部署验收](../verification/ARTE%20AI%20部署验收.md)

## 响应式改造

[ARTE 响应式改造记录](reactive-refactor/ARTE%20响应式改造记录.md)
汇集迁移基线、技术决策、各业务链路的实施步骤及验收记录。早期依赖与配置描述对应各批次当时的构建。原始基线和复跑说明见 [响应式改造 R0](../../deploy/tests/reactive-baseline/README.md)。

## 配置管理 C01–C12

[ARTE 配置管理实施计划](config-management/ARTE%20配置管理实施计划.md)记录目标、批次依赖、实施顺序和完成状态。C12
汇总本机交付证据和目标环境的签收条件。

| 批次                                                               | 记录                                             |
|--------------------------------------------------------------------|--------------------------------------------------|
| [C01](config-management/ARTE%20配置管理%20C01%20基线与实施契约.md) | 核对现有能力、模块边界、权限、接口差距和验收口径 |
| [C02](config-management/ARTE%20配置管理%20C02%20交付说明.md)       | 统一页面局部目标及配置离开保护                   |
| [C03](config-management/ARTE%20配置管理%20C03%20交付说明.md)       | 独立租户目录与详情读取                           |
| [C04](config-management/ARTE%20配置管理%20C04%20交付说明.md)       | 租户列表、概览和租户政策页签                     |
| [C05](config-management/ARTE%20配置管理%20C05%20交付说明.md)       | 工作空间详情重组和空间政策入口                   |
| [C06](config-management/ARTE%20配置管理%20C06%20交付说明.md)       | 模型管理空间筛选、执行空间定位与跨页返回         |
| [C07](config-management/ARTE%20配置管理%20C07%20交付说明.md)       | 模型维护进度与使用条件检查                       |
| [C08](config-management/ARTE%20配置管理%20C08%20交付说明.md)       | 模型、精确费率和预算规则的关联                   |
| [C09](config-management/ARTE%20配置管理%20C09%20交付说明.md)       | 政策分组、上限对照和草稿预览                     |
| [C10](config-management/ARTE%20配置管理%20C10%20交付说明.md)       | 租户信息维护及受控组织创建                       |
| [C11](config-management/ARTE%20配置管理%20C11%20交付说明.md)       | 租户与空间成员、邀请、交接和撤权                 |
| [C12](config-management/ARTE%20配置管理%20C12%20交付说明.md)       | 综合回归、安装检查、回退与目标环境验收边界       |

## 前端工程资料

[早期前端组件设计提示词](frontend-generation/README.md)记录动态表单、搜索表单、表格及文本格式化的早期讨论原件。

## 后续归档约定

阶段收尾时将实施顺序、当时版本、验证范围、结果和待确认项一起保留。有现行后继文档时登记入口。测试脚本、截图、日志及测量原件沿用各自的验收目录。
