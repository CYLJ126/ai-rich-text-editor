import {z} from 'zod';
import {AiApiError, type AiRequestOptions, postResult, requireIdempotencyKey} from '@/services/arte-ai/request';
import {catalogApiBase, scopedVersion} from './connection';
import {refKey} from './ai';

const id = z.string().min(1).max(256);
const version = z.number().int().nonnegative().max(Number.MAX_SAFE_INTEGER);
const reference = (type: string) => z.object({type: z.literal(type), id, version: id}).strict();
const price = z.string().regex(/^[0-9]{1,18}(\.[0-9]{1,18})?$/);
// 历史 Money 支持更大的整数位；读取不能因新页面的输入限制而拒绝已有目录。
const publishedPrice = z.string().max(76).regex(/^[0-9]+(\.[0-9]+)?$/);
const money = z.object({currency: z.string().regex(/^[A-Z]{3}$/), amount: z.union([price, z.number().nonnegative()])});
const imageRate = z.object({
  perImage: money.nullish(), inputPerMillion: money.nullish(), outputPerMillion: money.nullish(),
  inputBound: z.number().int().positive().nullish(), outputBound: z.number().int().positive().nullish(), evidence: id
})
  .refine(value => value.perImage ? !value.inputPerMillion && !value.outputPerMillion && !value.inputBound && !value.outputBound
    : !!value.inputPerMillion && !!value.outputPerMillion && !!value.inputBound && !!value.outputBound);
export const modelPlanSettingsSchema = z.object({
  id: z.string().regex(/^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$/),
  connection: reference('connection').refine(ref => ref.version.toLowerCase() !== 'latest'),
  remoteModel: id.refine(value => value.trim() === value && Array.from(value).every(c => c.charCodeAt(0) >= 32 && c.charCodeAt(0) !== 127)),
  contextWindowTokens: z.number().int().nonnegative().max(10_000_000),
  currency: z.string().regex(/^[A-Z]{3}$/),
  inputPerMillion: price.optional(),
  outputPerMillion: price.optional(),
  usageReporting: z.boolean(),
  toolCalls: z.boolean(),
  thinking: z.boolean().optional(),
  imageRate: imageRate.optional(),
}).strict().refine(value => value.imageRate
  ? value.contextWindowTokens === 0 && !value.inputPerMillion && !value.outputPerMillion
  : value.contextWindowTokens >= 2 && !!value.inputPerMillion && !!value.outputPerMillion);
const audienceSchema = z.object({allWorkspaces: z.boolean(), workspaceIds: z.array(id).max(100)}).strict()
  .refine(audience => (!audience.allWorkspaces || !audience.workspaceIds.length)
    && new Set(audience.workspaceIds).size === audience.workspaceIds.length);
export const modelPlanCommandSchema = z.object({
  expectedVersion: version, settings: modelPlanSettingsSchema, retireOtherVersions: z.boolean().optional(), audience: audienceSchema.optional(),
}).strict();
export const modelPlanStateCommandSchema = z.object({
  expectedVersion: version, planRef: reference('model-plan'), enabled: z.boolean()
}).strict();
export const audienceCommandSchema = z.object({
  expectedVersion: version, planRef: reference('model-plan'), audience: audienceSchema,
}).strict();
const planSchema = z.object({
  planRef: reference('model-plan'),
  displayName: id,
  connection: reference('connection'),
  rate: reference('rate'),
  remoteModel: id,
  contextWindowTokens: z.number().int().nonnegative().max(10_000_000),
  currency: z.string().regex(/^[A-Z]{3}$/),
  inputPerMillion: publishedPrice.nullish(),
  outputPerMillion: publishedPrice.nullish(),
  imageRate: imageRate.optional(),
  usageReporting: z.boolean(), toolCalls: z.boolean(), thinking: z.boolean().optional(),
  enabled: z.boolean(), publishedAt: id, publishedBy: id, catalogRevision: version.refine(value => value > 0)
});
const viewSchema = z.object({
  version, initialized: z.boolean(), plans: z.array(planSchema).max(256), tenantId: id.optional(),
  adoptionEnabled: z.boolean().optional(),
  audiences: z.array(z.object({
    planRef: reference('model-plan'), audience: audienceSchema,
    legacySource: z.object({
      workspaceId: id, sourceBinding: reference('binding'), originalPlan: reference('model-plan'),
      originalConnection: reference('connection'), originalRate: reference('rate'), continuesRate: z.boolean(), approvalReference: id,
    }).optional(),
  })).max(256).optional(),
})
  .refine(view => view.initialized === (view.version > 0))
  .refine(view => new Set(view.plans.map(plan => JSON.stringify(plan.planRef))).size === view.plans.length)
  .refine(view => view.tenantId ? typeof view.adoptionEnabled === 'boolean' && view.audiences?.length === view.plans.length
    && new Set(view.audiences?.map(entry => refKey(entry.planRef))).size === view.plans.length
    && view.audiences?.every(entry => view.plans.some(plan => refKey(plan.planRef) === refKey(entry.planRef))) : !view.audiences)
  .refine(view => view.plans.every(plan => {
    const pattern = view.tenantId ? /^v([1-9][0-9]*)-t-([0-9a-f]{64})$/ : /^v([1-9][0-9]*)$/;
    const planVersion = pattern.exec(plan.planRef.version);
    const rateVersion = pattern.exec(plan.rate.version);
    const legacy = view.audiences?.find(entry => refKey(entry.planRef) === refKey(plan.planRef))?.legacySource;
    if (legacy?.continuesRate) return !!planVersion && refKey(legacy.originalRate) === refKey(plan.rate) && plan.catalogRevision <= view.version;
    return planVersion && rateVersion && planVersion[2] === rateVersion[2] && plan.rate.id === plan.planRef.id
      && Number(rateVersion[1]) <= Number(planVersion[1]) && plan.catalogRevision <= view.version;
  }));
export type ModelPlanSettings = z.infer<typeof modelPlanSettingsSchema>;
export type ModelPlanCommand = z.infer<typeof modelPlanCommandSchema>;
export type ModelPlanStateCommand = z.infer<typeof modelPlanStateCommandSchema>;
export type ModelPlanAudience = z.infer<typeof audienceSchema>;
export type ModelPlanAudienceCommand = z.infer<typeof audienceCommandSchema>;
export type ModelPlanView = z.infer<typeof viewSchema>;
export type ManagedModelPlan = z.infer<typeof planSchema>;
const invalid = (status: number) => new AiApiError(status, {code: 'INVALID_MODEL_PLAN_RESPONSE'});

export async function getModelPlans(options?: AiRequestOptions, tenantId?: string): Promise<ModelPlanView> {
  const response = await postResult<unknown>('getModelPlans', {}, options, undefined, catalogApiBase(tenantId));
  const result = viewSchema.safeParse(response.body.data);
  if (!result.success || result.data.tenantId !== tenantId) throw invalid(response.httpStatus);
  return result.data;
}

/** 发布回执必须包含本次请求的完整固定版本；错误成功响应保留为待确认操作。 */
export async function publishModelPlan(command: ModelPlanCommand, key: string, tenantId?: string): Promise<void> {
  const request = modelPlanCommandSchema.parse(command);
  const {view, httpStatus} = await changeCatalog('publishModelPlan', request, key, tenantId);
  const settings = request.settings;
  const family = view.plans.filter(p => p.planRef.id === `reviewed-${settings.id}`);
  const plan = family.find(p => p.catalogRevision === view.version);
  const expectedVersion = `v${family.length}`;
  if (!plan || !plan.enabled || !(tenantId ? scopedVersion(plan.planRef.version, expectedVersion) : plan.planRef.version === expectedVersion)
    || (request.audience && !matchesAudience(view, plan.planRef, request.audience))
    || plan.remoteModel !== settings.remoteModel
    || (request.retireOtherVersions && family.some(p => p !== plan && p.enabled))
    || plan.contextWindowTokens !== settings.contextWindowTokens || plan.rate.id !== `reviewed-${settings.id}`
    || plan.connection.id !== settings.connection.id || plan.connection.version !== settings.connection.version
    || plan.currency !== settings.currency || plan.usageReporting !== settings.usageReporting || plan.toolCalls !== settings.toolCalls
    || (plan.thinking ?? false) !== (settings.thinking ?? false)
    || (settings.imageRate ? !matchesImageRate(plan.imageRate, settings.imageRate) : !!plan.imageRate
      || decimal(plan.inputPerMillion ?? '') !== decimal(settings.inputPerMillion ?? '')
      || decimal(plan.outputPerMillion ?? '') !== decimal(settings.outputPerMillion ?? '')))
    throw invalid(httpStatus);
}

function matchesImageRate(a: z.infer<typeof imageRate> | undefined, b: z.infer<typeof imageRate>) {
  if (!a || a.evidence !== b.evidence || (a.inputBound ?? null) !== (b.inputBound ?? null)
    || (a.outputBound ?? null) !== (b.outputBound ?? null)) {
    return false;
  }
  return (['perImage', 'inputPerMillion', 'outputPerMillion'] as const).every(unit => {
    const left = a[unit], right = b[unit];
    return !left && !right || !!left && !!right && left.currency === right.currency
      && decimal(String(left.amount)) === decimal(String(right.amount));
  });
}

export async function setModelPlanEnabled(command: ModelPlanStateCommand, key: string, tenantId?: string): Promise<void> {
  const request = modelPlanStateCommandSchema.parse(command);
  const {view, httpStatus} = await changeCatalog('setModelPlanEnabled', request, key, tenantId);
  const plan = view.plans.find(item => item.planRef.id === request.planRef.id && item.planRef.version === request.planRef.version);
  if (!plan || plan.enabled !== request.enabled) throw invalid(httpStatus);
}

export async function setModelPlanAudience(command: ModelPlanAudienceCommand, key: string, tenantId: string): Promise<void> {
  const request = audienceCommandSchema.parse(command);
  const {view, httpStatus} = await changeCatalog('setModelPlanAudience', request, key, tenantId);
  if (!matchesAudience(view, request.planRef, request.audience)) throw invalid(httpStatus);
}

const workspacesSchema = z.array(z.object({id, name: id}));

export async function listCatalogWorkspaces(tenantId: string, options?: AiRequestOptions) {
  const response = await postResult<unknown>('listWorkspaces', {}, options, undefined, catalogApiBase(tenantId));
  const result = workspacesSchema.safeParse(response.body.data);
  if (!result.success) throw invalid(response.httpStatus);
  return result.data;
}

function matchesAudience(view: ModelPlanView, planRef: ManagedModelPlan['planRef'], requested: ModelPlanAudience) {
  const saved = view.audiences?.find(entry => refKey(entry.planRef) === refKey(planRef))?.audience;
  return saved?.allWorkspaces === requested.allWorkspaces && saved.workspaceIds.length === requested.workspaceIds.length
    && requested.workspaceIds.every(workspace => saved.workspaceIds.includes(workspace));
}

async function changeCatalog(action: 'publishModelPlan' | 'setModelPlanEnabled' | 'setModelPlanAudience',
                             request: ModelPlanCommand | ModelPlanStateCommand | ModelPlanAudienceCommand, key: string, tenantId?: string) {
  requireIdempotencyKey(key);
  const response = await postResult<unknown>(action, request, undefined, key, catalogApiBase(tenantId));
  const receipt = z.object({
    operationId: id, status: z.literal(1), delivery: z.union([z.literal(0), z.literal(1)]),
    resultVersion: version, value: viewSchema, acceptedAt: z.string(), completedAt: z.string().nullable()
  }).safeParse(response.body.data);
  if (!receipt.success || receipt.data.value.tenantId !== tenantId || receipt.data.resultVersion !== request.expectedVersion + 1
    || receipt.data.value.version !== receipt.data.resultVersion)
    throw invalid(response.httpStatus);
  return {view: receipt.data.value, httpStatus: response.httpStatus};
}

function decimal(value: string) {
  const [whole, fraction = ''] = value.split('.');
  return `${whole.replace(/^0+(?=\d)/, '')}.${fraction.replace(/0+$/, '')}`;
}
