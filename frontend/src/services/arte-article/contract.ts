import type {JSONContent} from '@tiptap/core';
import type {ArticleAiBase} from './ai';
import schema from './article-schema-v1.json';

export const ARTICLE_API = '/arte/article';
export const ARTICLE_PUBLIC_API = '/arte/article-public';
export const ARTICLE_EVENTS = `${ARTICLE_API}/events`;
export const ARTICLE_SCHEMA = schema;
export const ARTICLE_CANVAS_SCHEMA_VERSION = 'article-tiptap-v2';
export const ARTICLE_MAX_ATTACHMENT_REFERENCES = 256;

export interface ArticleScope {
  tenantId: string;
  workspaceId: string;
}

export interface ArticleDocumentEnvelope {
  schemaVersion: string;
  json: JSONContent;
}

/** 未知版本保留原信封，调用方必须只读或提示升级，不能交给旧编辑器后再保存。 */
export function supportsArticleSchema(schemaVersion: string): boolean {
  return schemaVersion === ARTICLE_SCHEMA.schemaVersion || schemaVersion === ARTICLE_CANVAS_SCHEMA_VERSION;
}

export function documentSchema(json: JSONContent): string {
  const hasCanvas = (node: JSONContent): boolean => node.type === 'canvasBlock' && !!node.attrs?.canvasVersionId
    || !!node.content?.some(hasCanvas);
  return hasCanvas(json) ? ARTICLE_CANVAS_SCHEMA_VERSION : ARTICLE_SCHEMA.schemaVersion;
}

export function sameArticleBase(left: ArticleAiBase | undefined, right: ArticleAiBase): boolean {
  return left?.articleVersion === right.articleVersion && left.revisionNo === right.revisionNo
    && (left.draftId ?? null) === (right.draftId ?? null)
    && (left.draftRevision ?? null) === (right.draftRevision ?? null);
}

export interface ArticleHomeQuery {
  workspaceFilters: ArticleScope[];
  cursor?: string;
  limit: number;
}

export function allAccessibleArticles(): ArticleHomeQuery {
  return {workspaceFilters: [], limit: 20};
}

export interface ArticleSaveRequest {
  scope: ArticleScope;
  articleId: string;
  expectedVersion: number;
  reason: 'AUTO_SAVE' | 'MANUAL_SAVE';
  title: string;
  document: ArticleDocumentEnvelope;
}

/** 旧页使用数字 ID 及旧键；新本地恢复只按可信主体、完整范围、文章和编辑实例分区。 */
export function articleRecoveryKey(
  subjectId: string,
  scope: ArticleScope,
  articleId: string,
  editorInstance: string,
  draftId?: string,
): string {
  return `arte-article:v1:${JSON.stringify([subjectId, scope.tenantId, scope.workspaceId, articleId, editorInstance, draftId ?? null])}`;
}
