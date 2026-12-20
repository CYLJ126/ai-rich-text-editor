/** 环境配置入口只组织已有能力，业务操作继续使用原页面的授权检查。 */
export const environmentEntries = [
  {
    menuCode: 'EnvironmentTenants',
    path: '/Environment/Tenants',
    title: '租户配置',
    description: '查看所属租户的概览、可访问工作空间和租户政策。',
  },
  {
    menuCode: 'EnvironmentWorkspaces',
    path: '/Environment/Workspaces',
    title: '工作空间配置',
    description: '维护空间信息和个人偏好，独立配置目标空间 AI 模型与预算规则。',
  },
  {
    menuCode: 'EnvironmentModels',
    path: '/Environment/Models',
    title: '模型配置',
    description: '管理当前空间的模型与授权，并维护当前租户的连接、方案和费率。',
  },
  {
    menuCode: 'EnvironmentPlatformAi',
    path: '/Environment/PlatformAi',
    title: 'AI 出口与策略',
    description: '查看或维护平台统一的 AI 出口规则。',
  },
  {
    menuCode: 'EnvironmentTools',
    path: '/Environment/Tools',
    title: '工具配置',
    description: '查看工具目录，维护当前空间的个人工具配置。',
  },
] as const;
