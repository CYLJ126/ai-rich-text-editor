import {z} from 'zod';
import {AiApiError, type AiRequestOptions, postResult, requireIdempotencyKey} from '@/services/arte-ai/request';

const base = '/arte/workspace/ai';
const version = z.number().int().nonnegative();
const origins = z.array(z.string().min(1).max(2048)).max(64);
const view = z.object({version, origins});
export const egressPolicyUpdate = z.object({expectedVersion: version, origins}).strict();
export type EgressPolicyUpdate = z.infer<typeof egressPolicyUpdate>;
export type EgressPolicy = z.infer<typeof view>;

const waiting = z.array(z.object({origin: z.string(), tasks: z.number().int().positive(), earliestDeadline: version}));
const history = z.array(z.object({
  purpose: z.enum(['API', 'QWEN_DOWNLOAD']), actorId: z.string(), timestamp: version, policy: view,
}));
export type WaitingOrigin = z.infer<typeof waiting>[number];
export type EgressChange = z.infer<typeof history>[number];

async function read<T>(route: string, schema: z.ZodType<T>, options?: AiRequestOptions): Promise<T> {
  const response = await postResult<unknown>(route, {}, options, undefined, base);
  const parsed = schema.safeParse(response.body.data);
  if (!parsed.success) throw new AiApiError(response.httpStatus, {code: 'INVALID_EGRESS_POLICY_RESPONSE'});
  return parsed.data;
}

export const getEgressPolicy = (options?: AiRequestOptions) => read('getEgressPolicy', view, options);
export const getDownloadEgressPolicy = (options?: AiRequestOptions) => read('getDownloadEgressPolicy', view, options);
export const getWaitingDownloads = (options?: AiRequestOptions) => read('getWaitingDownloads', waiting, options);
export const getEgressHistory = (options?: AiRequestOptions) => read('getEgressHistory', history, options);

export const updateEgressPolicy = (request: EgressPolicyUpdate, key: string) => update('updateEgressPolicy', request, key);
export const updateDownloadEgressPolicy = (request: EgressPolicyUpdate, key: string) => update('updateDownloadEgressPolicy', request, key);

async function update(route: string, request: EgressPolicyUpdate, key: string): Promise<EgressPolicy> {
  requireIdempotencyKey(key);
  const response = await postResult<unknown>(route, egressPolicyUpdate.parse(request), undefined, key, base);
  const parsed = z.object({value: view, resultVersion: version, status: z.literal(1)}).safeParse(response.body.data);
  if (!parsed.success || parsed.data.resultVersion !== request.expectedVersion + 1
    || parsed.data.value.version !== parsed.data.resultVersion)
    throw new AiApiError(response.httpStatus, {code: 'INVALID_EGRESS_POLICY_RESPONSE'});
  return parsed.data.value;
}
