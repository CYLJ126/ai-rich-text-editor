import {useQueries} from '@tanstack/react-query';
import {z} from 'zod';
import {sameScope} from '@/features/ai/storage';
import {postResult} from '@/services/arte-ai/request';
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

async function checkActions(checks: Check[], signal: AbortSignal) {
  const allowed = new Map<string, boolean>();
  for (let start = 0; start < checks.length; start += 100) {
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

export function useCatalogAccess(userId: string, active: boolean, batches: Check[][]) {
  const queries = useQueries({queries: batches.filter(batch => batch.length).map(checks => ({
    queryKey: ['article-catalog-access', userId, checks],
    queryFn: ({signal}: {signal: AbortSignal}) => checkActions(checks, signal),
    enabled: active, retry: false, staleTime: 30_000,
  }))});
  const decisions = new Map<string, boolean>();
  for (const query of queries) {
    if (!query.isError) query.data?.forEach((allowed, key) => decisions.set(key, allowed));
  }
  return {
    allows: (target: Target, action: Permission) => decisions.get(checkKey({target, action})),
    failed: queries.some(query => query.isError),
    retry: () => queries.filter(query => query.isError).forEach(query => void query.refetch()),
  };
}
