import {z} from 'zod';
import {AiApiError, type AiRequestOptions, postResult, requireIdempotencyKey} from '@/services/arte-ai/request';

const id = z.string().min(1).max(256);
const revision = z.number().int().nonnegative().max(Number.MAX_SAFE_INTEGER);
const reference = (type: string) => z.object({type: z.literal(type), id, version: id});
const protocolRef = reference('protocol').refine(value => value.version.toLowerCase() !== 'latest');
const routeSchema = z.object({providerId: id, protocol: protocolRef, kind: z.enum(['GENERATION', 'MEDIA'])});

export function connectionRouteKey(route: { providerId: string; protocol: { id: string; version: string } }): string {
  return JSON.stringify([route.providerId, route.protocol.id, route.protocol.version]);
}

export const connectionSettingsSchema = z.object({
  id: id.trim().min(1).refine(value => !/[\x00-\x1f\x7f]/.test(value)),
  providerId: id,
  protocol: protocolRef,
  endpoint: z.string().trim().max(2048).refine(value => {
    try {
      const url = new URL(value);
      return ['https:', 'http:'].includes(url.protocol) && !!url.hostname && !url.username && !url.password && !url.search && !url.hash;
    } catch {
      return false;
    }
  }, '请填写不含凭据、查询参数和片段的 HTTP(S) 基础地址'),
  connectTimeoutSeconds: z.number().int().min(1).max(60),
  responseTimeoutSeconds: z.number().int().min(1).max(900),
  maxResponseBytes: z.number().int().min(1).max(32 * 1024 * 1024),
}).strict();
const connectionSchema = z.object({
  reference: reference('connection'), providerId: id, protocol: protocolRef, endpoint: z.string(),
  state: z.enum(['ENABLED', 'DISABLED']), connectTimeoutSeconds: z.number().positive(),
  connectionEnabled: z.boolean().optional(), versionEnabled: z.boolean().optional(),
  responseTimeoutSeconds: z.number().positive(), maxResponseBytes: z.number().int().positive(),
}).refine(value => value.connectionEnabled === undefined && value.versionEnabled === undefined ||
  typeof value.connectionEnabled === 'boolean' && typeof value.versionEnabled === 'boolean' &&
  (value.state === 'ENABLED') === (value.connectionEnabled && value.versionEnabled));
const viewSchema = z.object({
  version: revision,
  initialized: z.boolean(),
  connections: z.array(connectionSchema).max(256),
  allowedOrigins: z.array(z.string()),
  routes: z.array(routeSchema),
  tenantId: id.optional(),
}).refine(value => value.initialized === (value.version > 0))
  .refine(value => new Set(value.connections.map(c => JSON.stringify(c.reference))).size === value.connections.length)
  .refine(value => new Set(value.routes.map(connectionRouteKey)).size === value.routes.length);

export const connectionCommandSchema = z.discriminatedUnion('kind', [
  z.object({
    kind: z.literal('publish'),
    request: z.object({expectedVersion: revision, settings: connectionSettingsSchema}).strict()
  }).strict(),
  z.object({
    kind: z.literal('state'),
    request: z.object({expectedVersion: revision, id, enabled: z.boolean()}).strict()
  }).strict(),
  z.object({
    kind: z.literal('versionState'),
    request: z.object({expectedVersion: revision, reference: reference('connection'), enabled: z.boolean()}).strict()
  }).strict(),
]);
export type ConnectionCommand = z.infer<typeof connectionCommandSchema>;
export type ConnectionSettings = z.infer<typeof connectionSettingsSchema>;
export type ConnectionView = z.infer<typeof viewSchema>;
export type ManagedConnection = z.infer<typeof connectionSchema>;
export function catalogApiBase(tenantId?: string): string {
  return tenantId ? `/arte/tenant/${encodeURIComponent(tenantId)}/ai` : '/arte/workspace/ai';
}

export async function getConnections(options?: AiRequestOptions, tenantId?: string): Promise<ConnectionView> {
  const result = await postResult<unknown>('getConnections', {}, options, undefined, catalogApiBase(tenantId));
  const parsed = viewSchema.safeParse(result.body.data);
  if (!parsed.success || parsed.data.tenantId !== tenantId)
    throw new AiApiError(result.httpStatus, {code: 'INVALID_CONNECTION_RESPONSE'});
  return parsed.data;
}

export async function executeConnectionCommand(command: ConnectionCommand, key: string, tenantId?: string): Promise<ConnectionView> {
  requireIdempotencyKey(key);
  const validated = connectionCommandSchema.parse(command);
  const endpoint = validated.kind === 'publish' ? 'publishConnection' : validated.kind === 'state' ? 'setConnectionEnabled' : 'setConnectionVersionEnabled';
  const result = await postResult<unknown>(endpoint,
    validated.request, undefined, key, catalogApiBase(tenantId));
  const parsed = z.object({
    operationId: id, status: z.literal(1), delivery: z.union([z.literal(0), z.literal(1)]), value: viewSchema,
    resultVersion: revision, acceptedAt: z.string(), completedAt: z.string().nullable(),
  }).safeParse(result.body.data);
  if (!parsed.success || parsed.data.value.tenantId !== tenantId || parsed.data.value.version !== validated.request.expectedVersion + 1
    || parsed.data.value.version !== parsed.data.resultVersion)
    throw new AiApiError(result.httpStatus, {code: 'INVALID_CONNECTION_RESPONSE'});
  if (validated.kind === 'publish') {
    const settings = validated.request.settings;
    const version = `db-v${parsed.data.value.version}`;
    const published = parsed.data.value.connections.find(connection => connection.reference.id === settings.id
      && (tenantId ? scopedVersion(connection.reference.version, version) : connection.reference.version === version));
    if (!published || connectionRouteKey(published) !== connectionRouteKey(settings))
      throw new AiApiError(result.httpStatus, {code: 'INVALID_CONNECTION_RESPONSE'});
  }
  return parsed.data.value;
}

export function scopedVersion(value: string, prefix: string) {
  return value.startsWith(`${prefix}-t-`) && /^[0-9a-f]{64}$/.test(value.slice(prefix.length + 3));
}

export function catalogVersionLabel(version: string) {
  return version.replace(/^(v[1-9][0-9]*|db-v[1-9][0-9]*)-t-[0-9a-f]{64}$/, '$1');
}
