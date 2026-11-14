import {z} from 'zod';
import {AiApiError, type AiRequestOptions, postResult, requireIdempotencyKey} from '@/services/arte-ai/request';
import type {WorkspaceScope} from './workspaceTypes';

const base = '/arte/tags';
const id = z.string().regex(/^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/);
const version = z.number().int().nonnegative();
const state = z.enum(['ACTIVE', 'ARCHIVED']);
const branchChange = z.object({id, rank: version, version, hasChildren: z.boolean()});
const node = z.object({
  id, name: z.string().min(1), state, parentId: id.nullable(), rank: version, version,
  archivedAt: z.string().nullable(), hasChildren: z.boolean(),
  path: z.array(z.object({id, name: z.string().min(1), state})),
  branchChanges: z.array(branchChange).optional(),
});
const page = z.object({records: z.array(node), current: version.min(1), size: version.min(1).max(100), total: version});
const receiptFields = z.object({
  operationId: z.string().min(1), status: z.literal(1), delivery: z.union([z.literal(0), z.literal(1)]),
  value: node, resultVersion: version, acceptedAt: z.string(), completedAt: z.string(),
});
const receipt = receiptFields.refine(result => result.resultVersion === result.value.version);

export type ResourceTagNode = z.infer<typeof node>;
export type ResourceTagPage = z.infer<typeof page>;
export type TagPageReader = (current: number, signal: AbortSignal) => Promise<ResourceTagPage>;
export const TAG_PAGE_SIZE = 20;

type ExistingTag = { tagId: string; expectedVersion: number };
type Last = { placement: 'LAST'; targetParentId: string | null };
type NextTo = {
  placement: 'BEFORE' | 'AFTER'; targetParentId: string | null; siblingId: string; expectedSiblingVersion: number;
};
export type TagPlacement = Last | NextTo;
export type ResourceTagCommand =
  | { action: 'create'; name: string; parentId: string | null }
  | ({ action: 'rename'; name: string } & ExistingTag)
  | ({ action: 'move' } & ExistingTag & TagPlacement)
  | ({ action: 'archive' } & ExistingTag)
  | ({ action: 'restore'; targetParentId: string | null } & ExistingTag);

async function result<T>(path: string, data: unknown, schema: z.ZodType<T>, options?: AiRequestOptions, key?: string) {
  const response = await postResult<T>(path, data, options, key, base);
  const parsed = schema.safeParse(response.body.data);
  if (!parsed.success) throw new AiApiError(response.httpStatus, response.body, '公共标签接口响应无效');
  return parsed.data;
}

function readPage(path: string, data: object, current: number, options?: AiRequestOptions) {
  return result(path, {...data, page: {current, size: TAG_PAGE_SIZE}}, page.refine(value =>
    value.current === current && value.size === TAG_PAGE_SIZE && value.records.length <= value.size
    && new Set(value.records.map(item => item.id)).size === value.records.length), options);
}

export const listTagChildren = (scope: WorkspaceScope, parentId: string | null, current: number, options?: AiRequestOptions) =>
  readPage('tree/list', {scope, parentId}, current, options);

export const searchTagTree = (scope: WorkspaceScope, term: string, current: number, options?: AiRequestOptions, includeArchived = false) =>
  readPage('tree/search', {scope, term, includeArchived}, current, options);

export const listArchivedTags = (scope: WorkspaceScope, term: string, current: number, options?: AiRequestOptions) =>
  readPage('tree/listArchived', {scope, term}, current, options);

export const getTagNode = (scope: WorkspaceScope, tagId: string, options?: AiRequestOptions) =>
  result('tree/get', {scope, tagId}, node.refine(value => value.id === tagId), options);

export function writeResourceTag(scope: WorkspaceScope, command: ResourceTagCommand, key: string) {
  const {action, ...data} = command;
  return result(`tree/${action}`, {scope, ...data}, 'tagId' in data
    ? receipt.refine(value => value.value.id === data.tagId) : receipt, undefined, requireIdempotencyKey(key));
}

export interface TagSelection {
  scope: WorkspaceScope;
  tagId: string;
}

const bindingTarget = z.object({
  scope: z.object({tenantId: z.string().min(1), workspaceId: z.string().min(1)}),
  resource: z.object({tenantId: z.string().min(1), type: z.literal('article'), resourceId: z.string().min(1)}),
});
const bindings = z.object({target: bindingTarget, resourceVersion: version, tags: z.array(node)});
export type ArticleTagBindings = z.infer<typeof bindings>;

function articleBindings(scope: WorkspaceScope, articleId: string) {
  const target = {scope, resource: {tenantId: scope.tenantId, type: 'article' as const, resourceId: articleId}};
  const schema = bindings.refine(value => value.target.scope.tenantId === scope.tenantId
    && value.target.scope.workspaceId === scope.workspaceId && value.target.resource.tenantId === scope.tenantId
    && value.target.resource.resourceId === articleId);
  return {target, schema};
}

export function getArticleTagBindings(scope: WorkspaceScope, articleId: string, signal?: AbortSignal) {
  const {target, schema} = articleBindings(scope, articleId);
  return result('bindings/get', target, schema, {signal});
}

export function setArticleTagBindings(scope: WorkspaceScope, articleId: string, tagIds: string[],
                                      expectedResourceVersion: number, key: string) {
  const {target, schema} = articleBindings(scope, articleId);
  const bindingReceipt = receiptFields.omit({value: true}).extend({value: schema})
    .refine(value => value.resultVersion === value.value.resourceVersion);
  return result('bindings/set', {
    ...target,
    tagIds,
    expectedResourceVersion
  }, bindingReceipt, undefined, requireIdempotencyKey(key));
}
