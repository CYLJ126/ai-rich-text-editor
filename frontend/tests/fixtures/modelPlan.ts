import type {ConnectionView} from '@/services/platform/connection';
import type {ManagedModelPlan, ModelPlanCommand} from '@/services/platform/modelPlan';

export const planTenantId = 'arte-company';
export const planAudience = {allWorkspaces: true, workspaceIds: []};

export const planCommand: ModelPlanCommand = {
  expectedVersion: 1, audience: planAudience, settings: {
    id: 'new-model',
    connection: {type: 'connection', id: 'reviewed', version: 'db-v1'},
    remoteModel: 'new-remote-model',
    contextWindowTokens: 8192,
    currency: 'CNY',
    inputPerMillion: '0.000000000000000001',
    outputPerMillion: '2.123456789012345678',
    usageReporting: false, toolCalls: false,
  }
};
export const managedPlan: ManagedModelPlan = {
  planRef: {type: 'model-plan', id: 'reviewed-new-model', version: 'v1'},
  displayName: 'new-remote-model',
  publishedAt: '2026-11-03T00:00:00Z',
  publishedBy: 'admin',
  catalogRevision: 2,
  enabled: true,
  rate: {type: 'rate', id: 'reviewed-new-model', version: 'v1'}, ...planCommand.settings
};
export const planConnections: ConnectionView = {
  tenantId: planTenantId, version: 1, initialized: true, allowedOrigins: ['https://api.deepseek.com'],
  routes: [{
    providerId: 'deepseek',
    protocol: {type: 'protocol', id: 'chat-completions-sse', version: 'v1'},
    kind: 'GENERATION'
  }],
  connections: [{
    reference: planCommand.settings.connection,
    providerId: 'deepseek',
    protocol: {type: 'protocol', id: 'chat-completions-sse', version: 'v1'},
    endpoint: 'https://api.deepseek.com/v1',
    state: 'ENABLED',
    connectTimeoutSeconds: 5,
    responseTimeoutSeconds: 60,
    maxResponseBytes: 1048576,
  }]
};
