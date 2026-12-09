import {type QueryClient, useQueries, useQueryClient} from '@tanstack/react-query';
import {z} from 'zod';
import {sameScope} from '@/features/ai/storage';
import {currentAiCredential, postResult} from '@/services/arte-ai/request';
import type {ArticleScope} from '@/services/arte-article/contract';
import type {Folder} from '@/services/arte-article/organization';
import type {ArticleSummary} from '@/services/arte-article/writing';
import {workspaceScopeSchema} from '@/services/platform/workspace';

export const catalogPermission = {
  createFolder: 'article-folder:create',
  createArticle: 'article:create',
  editFolder: 'article-folder:edit',
  deleteFolder: 'article-folder:delete',
  editArticle: 'article:edit',
  deleteArticle: 'article:delete',
  exportArticle: 'article:export',
} as const;

const resultSchema = z.array(z.object({
  target: z.object({scope: workspaceScopeSchema, resourceType: z.string(), resourceId: z.string()}),
  action: z.string(), allowed: z.boolean(),
}));

type Permission = typeof catalogPermission[keyof typeof catalogPermission];
type Target = z.infer<typeof resultSchema>[number]['target'];
type Check = {target: Target; action: Permission};

const checkKey = ({target, action}: Check) =>
  JSON.stringify([target.scope.tenantId, target.scope.workspaceId, target.resourceType, target.resourceId, action]);
export const workspaceTarget = (scope: ArticleScope): Target => ({scope, resourceType: 'workspace', resourceId: scope.workspaceId});
export const folderTarget = (folder: Folder): Target => ({scope: folder.scope, resourceType: 'article-folder', resourceId: folder.id});
export const articleTarget = (article: ArticleSummary): Target =>
  ({scope: article.scope, resourceType: 'article', resourceId: article.articleId});

export function rootChecks(scope: ArticleScope): Check[] {
  const target = workspaceTarget(scope);
  return [{target, action: catalogPermission.createFolder}, {target, action: catalogPermission.createArticle}];
}

export function entryChecks(page: {folders: Folder[]; articles: ArticleSummary[]}, collaboration: boolean, governance: boolean) {
  const checks: Check[] = page.folders.flatMap(folder => {
    const target = folderTarget(folder);
    return [{target, action: catalogPermission.editFolder}, {target, action: catalogPermission.deleteFolder}];
  });
  for (const article of page.articles) {
    const target = articleTarget(article);
    checks.push({target, action: catalogPermission.editArticle});
    if (collaboration) checks.push({target, action: catalogPermission.deleteArticle});
    if (governance) checks.push({target, action: catalogPermission.exportArticle});
  }
  return checks;
}

async function checkActions(checks: Check[], signal: AbortSignal, credential: string | null) {
  const allowed = new Map<string, boolean>();
  for (let start = 0; start < checks.length; start += 100) {
    signal.throwIfAborted();
    if (currentAiCredential() !== credential) throw new DOMException('Account changed', 'AbortError');
    const requests = checks.slice(start, start + 100);
    const {body} = await postResult('batchCheckResourceAccess', {requests}, {signal}, undefined, '/arte/resource/access');
    const results = resultSchema.parse(body.data);
    if (results.length !== requests.length) throw new Error('Incomplete catalog access response');
    results.forEach((result, index) => {
      const check = requests[index];
      if (result.action !== check.action || result.target.resourceId !== check.target.resourceId
        || result.target.resourceType !== check.target.resourceType || !sameScope(result.target.scope, check.target.scope)) {
        throw new Error('Catalog access response does not match the requested resource');
      }
      allowed.set(checkKey(check), result.allowed);
    });
  }
  return allowed;
}

type AccessJob = {
  checks: Check[];
  signal: AbortSignal;
  resolve: (value: Map<string, boolean>) => void;
  reject: (error: unknown) => void;
};

const queued = new WeakMap<QueryClient, Map<string, AccessJob[]>>();

async function flushChecks(jobs: AccessJob[], credential: string | null) {
  const active = jobs.filter(job => {
    if (!job.signal.aborted) return true;
    job.reject(job.signal.reason);
    return false;
  });
  if (!active.length) return;
  const controller = new AbortController();
  const cancel = () => {
    if (active.every(job => job.signal.aborted)) controller.abort();
  };
  for (const job of active) job.signal.addEventListener('abort', cancel, {once: true});
  try {
    const unique = [...new Map(active.flatMap(job => job.checks).map(check => [checkKey(check), check])).values()];
    const decisions = await checkActions(unique, controller.signal, credential);
    if (currentAiCredential() !== credential) throw new DOMException('Account changed', 'AbortError');
    for (const job of active) {
      if (job.signal.aborted) job.reject(job.signal.reason);
      else job.resolve(new Map(job.checks.map(check => [checkKey(check), decisions.get(checkKey(check)) === true])));
    }
  } catch (error) {
    for (const job of active) job.reject(error);
  } finally {
    for (const job of active) job.signal.removeEventListener('abort', cancel);
  }
}

function checkCatalogActions(client: QueryClient, userId: string, checks: Check[], signal: AbortSignal) {
  const credential = currentAiCredential();
  const key = JSON.stringify([userId, credential]);
  let byUser = queued.get(client);
  if (!byUser) {
    byUser = new Map();
    queued.set(client, byUser);
  }
  const queue = byUser;
  return new Promise<Map<string, boolean>>((resolve, reject) => {
    const job = {checks, signal, resolve, reject};
    const existing = queue.get(key);
    if (existing) {
      existing.push(job);
      return;
    }
    const jobs = [job];
    queue.set(key, jobs);
    // Newly opened branches mount together and keep their own query cache entries.
    queueMicrotask(() => {
      queue.delete(key);
      void flushChecks(jobs, credential);
    });
  });
}

export function useCatalogAccess(userId: string, active: boolean, batches: Check[][]) {
  const client = useQueryClient();
  const queries = useQueries({queries: batches.filter(batch => batch.length).map(checks => ({
    queryKey: ['article-catalog-access', userId, checks],
    queryFn: ({signal}: {signal: AbortSignal}) => checkCatalogActions(client, userId, checks, signal),
    enabled: active, retry: false, staleTime: 30_000,
  }))});
  const decisions = new Map<string, boolean>();
  for (const query of queries) {
    if (!query.isError) query.data?.forEach((allowed, key) => {
      decisions.set(key, allowed);
    });
  }
  return {
    allows: (target: Target, action: Permission) => decisions.get(checkKey({target, action})),
    failed: queries.some(query => query.isError),
    retry: () => queries.filter(query => query.isError).forEach(query => void query.refetch()),
  };
}
