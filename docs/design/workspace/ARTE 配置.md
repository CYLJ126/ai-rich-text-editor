# ARTE 配置

> 状态：现行 · 适用范围：环境配置中的租户、工作空间、模型与工具 · 最后核对：2026-11-29

环境配置以租户和工作空间管理组织与协作。租户政策限定允许范围，工作空间保存本地规则及可用的 AI
配置。模型目录和供应商出口由平台治理。用户进入工作空间后，按当前账号、空间、精确模型版本及本人预算执行聊天或文章 AI 操作。

本文维护现行设计和边界。操作步骤见 [ARTE 用户手册](../../guides/ARTE%20用户手册.md)
，模块职责见 [ARTE 架构总览](../../architecture/ARTE%20架构总览.md)。

## 页面与配置目标

| 入口                      | 职责                                                                                                          |
|---------------------------|---------------------------------------------------------------------------------------------------------------|
| `/Environment`            | 依据当前账号获分配的子菜单展示配置入口。                                                                      |
| `/Environment/Tenants`    | 提供独立租户目录与租户详情，包含概览、可访问工作空间、租户政策和有资格的成员操作。                            |
| `/Environment/Workspaces` | 提供空间目录、概览、个人偏好及有资格的政策、成员和标签操作。「AI 配置」页签维护目标空间启用的模型与预算规则。 |
| `/Environment/Models`     | 在所选管理空间维护个人或租户模型。按平台权限显示供应商连接、模型方案与费率、平台出口策略。                    |
| `/Environment/Tools`      | 提供工具目录及当前空间的个人工具配置。工具发布、审批和执行见 [ARTE AI 工具](../ai/ARTE%20AI%20工具.md)。      |

**配置目标和使用空间分开保存。**
在目录里查看、选择或编辑空间时，只改变该页面的配置目标。点击「进入此空间」才会切换聊天使用空间。个人偏好作为独立操作保存。模型页的「管理空间」决定模型列表的查询范围，「选择执行空间」定位要配置的空间。

带租户、空间、模型绑定或返回目标的链接用于定位。接收页面按当前账号读取目标及其权限。模型版本跳转可携带精确绑定，完成空间配置后可回到原模型管理目标或聊天范围。[环境配置入口](../../../frontend/src/features/environment/navigation.ts) · [工作空间页面](../../../frontend/src/pages/Environment/Workspaces/index.tsx) · [模型页面](../../../frontend/src/pages/AI/Models/index.tsx) · [C06 跨页任务交付记录](../../archive/config-management/ARTE%20配置管理%20C06%20交付说明.md)

## 租户、空间与成员治理

- **租户。** 个人空间初始化维护个人租户及其默认工作空间。组织租户可先创建，再按租户政策创建工作空间。具备租户资格的用户即使暂时没有可访问的空间，也可读取受权租户概览。组织创建要求开启对应部署开关、提供版本化初始政策模板并授予
  `EnvironmentTenants:create`。租户名称修改按当前治理资格及 `EnvironmentTenants:update` 检查。
- **工作空间。** 空间归属固定租户。创建受租户政策和创建资格约束，详情、编辑、归档和关闭按当前空间授权及生命周期核验。配置页展示当前作用域可执行的动作。
- **成员。** 租户角色和空间角色分别保存，治理资格分别计算。租户邀请和空间邀请由受邀账号显式处理。空间邀请在需要时建立受限的租户访问关系，范围限定在该空间。成员变更、移除、撤销邀请及交接按当前角色和目标版本校验。

菜单用于展示入口。业务端点分别核验当前账号、成员资格、策略、生命周期及资源授权。租户政策由当前租户负责人或管理员管理，空间政策由该空间负责人管理。模型动作、凭据用途和账本读取使用各自的权限检查。[租户目录与创建接口](../../../backend/arte-app/src/main/java/com/arte/app/web/controller/platform/TenantDirectoryController.java) · [角色权限判定](../../../backend/arte-core/src/main/java/com/arte/core/application/access/DefaultRolePermissions.java) · [成员治理接口](../../../backend/arte-app/src/main/java/com/arte/app/web/controller/platform/MembershipGovernanceController.java) · [C11 成员治理交付记录](../../archive/config-management/ARTE%20配置管理%20C11%20交付说明.md)

## 租户上限、空间政策与预览

政策界面分别展示「租户上限」「本空间设置」「政策效果」。空间规则可以收紧租户上限。连接协议、供应商和目的地等集合按两级范围共同约束，个人凭据、访客
AI、资料外发及分享等能力也按两级政策检查。租户收紧规则后，执行时使用当前两级约束，各空间已保存的本地配置继续保留。下一次保存空间政策须满足当时的租户上限。

草稿预览对照当前空间版本、空间政策版本和租户政策版本，返回按草稿计算的效果。保存提交完整规则与预期版本，服务端在治理事务内再次校验资格和限制。成功后更新政策及授权代次，并记录审计、Outbox
与命令回执。[政策治理接口](../../../backend/arte-app/src/main/java/com/arte/app/web/controller/platform/WorkspaceController.java) · [响应式政策服务](../../../backend/arte-app/src/main/java/com/arte/app/platform/workspace/R2dbcWorkspacePolicyService.java) · [C09 政策界面与预览](../../archive/config-management/ARTE%20配置管理%20C09%20交付说明.md)

## 从平台模型到本人预算

| 层级               | 当前职责                                                                                                                                                                       |
|--------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| 平台出口策略       | 使用 `aiSecurity:manageEgress` 维护全局允许的模型供应商 origin，连接配置和模型发送按该策略核验。                                                                               |
| 平台模型目录       | 维护供应商连接版本、审核方案与精确费率，后端核验目录管理资格，例如 `aiConfiguration:manage`。连接整体、连接版本及审核方案的状态影响新执行资格。                                |
| 模型资源与发布     | 模型维护者按实际模型资源保存草稿、凭据和验证结果，发布固定版本。租户模型可分别维护允许空间、模型动作和凭据用途。                                                               |
| 空间 AI 配置       | 目标空间首次使用时显式准备，分别保存 AI 开关、精确模型版本以及精确费率对应的预算规则。启用模型后，执行前仍校验当前模型、凭据、策略和预算。                                     |
| 本人账户及聊天选择 | 使用者检查空间条件和本人条件，按实际费率准备本人账户，再在聊天中应用模型、预算和参数。预算账户按主体、执行空间及精确费率区分。同一空间采用同一精确费率的模型共用一条预算规则。 |

模型发布、空间启用、预算规则和本人使用准备是独立命令。治理操作集中在配置页面，聊天页用于检查及应用选定配置，并提供本人预算的准备入口。[ARTE AI 模型配置](../ai/ARTE%20AI%20模型配置.md) · [数据库控制面](../../../backend/arte-app/docs/ai/ai-database-only.md) · [空间 AI 配置与出口策略](../../../backend/arte-app/docs/platform/platform-ai-control.md) · [使用准备接口](../../../backend/arte-app/src/main/java/com/arte/app/web/controller/platform/ModelUsagePreparationController.java) · [ARTE AI 聊天界面](../ai/ARTE%20AI%20聊天界面.md)

## 命令、版本和页面恢复

- **写命令保护。** 租户和空间治理修改携带 `Idempotency-Key`
  和各自的预期版本。服务端根据当前可信账号及作用域复核请求。相同键和相同意图可确认原回执。版本冲突时读取新版本再编辑。相同键配合另一份意图时返回幂等冲突。
- **页面离开保护。** 页面区分未保存草稿、正在提交和结果待确认的操作。切换对象、页签或离开时，用户按提示保存、放弃或继续编辑。结果待确认时用原操作键查询，已确认但读回失败时重新读取。
- **读写权限。** 目录和概览返回当前账号可读的必要信息，完整政策、资源授权和敏感材料按所属接口独立保护。原键恢复继续接受当前账号、租户、空间及资源资格校验。

入口与字段见 [空间 HTTP 契约](../../../backend/arte-app/docs/platform/platform-workspace-http.md)
和[模型资源 ACL](../../../backend/arte-app/docs/ai/model-resource-acl-http.md)
。页面状态见 [配置离开保护](../../../frontend/src/features/configuration/ConfigurationBoundary.tsx)
和 [C02 交付记录](../../archive/config-management/ARTE%20配置管理%20C02%20交付说明.md)。

## 部署与验证

- **部署。** 全新数据库按 [当前初始化清单](../../../deploy/mysql/sql/arte-current-schema.sql)
  初始化。环境菜单和租户治理操作随清单登记。部署时按职责分配账号权限，并核对登录后的菜单与访问资格。步骤见 [ARTE 运行架构](../../architecture/ARTE%20运行架构.md)。
- **回归。** 验收覆盖租户发现、配置目标与实际空间分离、邀请和撤权、政策预览和保存、模型版本跨页定位、空间启用及本人预算准备、原键重放和版本冲突。事务及权限复验使用隔离
  MySQL／Redis，入口见 [R2DBC MySQL 用例](../../../backend/arte-app/src/test/java/com/arte/app/platform/persistence/R2dbcMySqlIT.java)。
- **资料。** [C01–C12 实施计划](../../archive/config-management/ARTE%20配置管理实施计划.md)
  保存交付顺序，[C12 验收矩阵](../../archive/config-management/ARTE%20配置管理%20C12%20交付说明.md)
  记录各场景的验证范围。安装和菜单排查见 [环境配置说明](../../../backend/arte-app/docs/operations/environment-configuration.md)
  ，模型联调结论见 [ARTE AI 部署验收](../../verification/ARTE%20AI%20部署验收.md)。
