import {request} from '@umijs/max';
import {postResult} from '@/services/arte-ai/request';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import {ARTICLE_API, type ArticleDocumentEnvelope, type ArticleHomeQuery, type ArticleScope} from './contract';

export interface ArticleTarget {
  scope: ArticleScope;
  articleId: string;
}

export interface ArticleSummary extends ArticleTarget {
  title: string;
  author: string;
  updatedBy: string;
  articleVersion: number;
  revisionNo: number;
  updatedAt: string;
  cover: string | null;
  summary?: string | null;
}

export interface ArticleMetadata {
  summary: string;
  cover: string | null;
  articleType: 'generic' | 'note' | 'blog' | 'novel' | 'essay';
}

export interface DocumentResult {
  schemaVersion: string;
  canonicalJson: string;
}

export interface ArticleDetail {
  article: ArticleSummary;
  metadata: ArticleMetadata;
  document: DocumentResult;
  characterCount: number;
  editable: boolean;
  commentable?: boolean;
  shareable?: boolean;
  exportable?: boolean;
  createdAt?: string;
  fullControl?: boolean;
  authorLoginName?: string | null;
  updatedByLoginName?: string | null;
}

export interface RevisionSummary {
  revisionNo: number;
  title: string;
  origin: string;
  createdBy: string;
  createdByLoginName?: string | null;
  createdAt: string;
  checkpointNames: string[];
}

export interface ArticleRevision {
  summary: RevisionSummary;
  metadata: ArticleMetadata;
  document: DocumentResult;
}

export interface SaveReceipt {
  articleId: string;
  articleVersion: number;
  revisionNo: number;
  contentDigest: string;
  noChange: boolean;
}

export interface DraftReceipt {
  articleId: string;
  draftId: string;
  draftRevision: number;
  baseArticleVersion: number;
  baseRevision: number;
  state: 'EDITING' | 'COMMITTED' | 'DISCARDED';
}

export interface DraftSummary {
  draft: DraftReceipt;
  updatedAt: string;
}

export interface ArticleDraft {
  draft: DraftReceipt;
  editorInstance: string;
  document: DocumentResult;
}

export interface CheckpointReceipt {
  articleId: string;
  checkpointId: string;
  revisionNo: number;
  name: string;
}

export interface PendingArticleWrite {
  path: string;
  type: string;
  key: string;
  body: object;
}

export const getWritingCapabilities = (signal?: AbortSignal) =>
  request<{
    success: boolean;
    data: {
      capabilities: {
        writing: boolean;
        aiWriting?: boolean;
        aiSharedChat?: boolean;
        automation?: boolean;
        automationAgent?: boolean;
        organization?: boolean;
        publicTags?: boolean;
        governance?: boolean;
        collaboration?: boolean;
        keywordSearch?: boolean;
        esProjection?: boolean;
        semanticSearch?: boolean;
      }
    }
  }>(`${ARTICLE_API}/capabilities`,
    {method: 'GET', skipErrorHandler: true, signal});

export const getWritingSession = (signal?: AbortSignal) =>
  request<{ success: boolean; data: { subjectId: string; loginName?: string | null } }>(`${ARTICLE_API}/session`,
    {method: 'GET', skipErrorHandler: true, signal});

export async function articlePost<T>(path: string, body: object, signal?: AbortSignal, key?: string): Promise<T> {
  const result = await postResult<T>(path, body, {signal}, key, ARTICLE_API);
  return result.body.data as T;
}

export const listWritingArticles = (query: ArticleHomeQuery, signal?: AbortSignal) =>
  articlePost<{ items: ArticleSummary[]; nextCursor: string | null }>('articles/list', query, signal);
export const listArticleCreationFolders = (scope: ArticleScope, cursor?: string, signal?: AbortSignal) =>
  articlePost<{ items: { id: string; name: string }[]; nextCursor: string | null }>('folders/creationOptions', {
    scope,
    cursor
  }, signal);
export const locateWritingArticle = (articleId: string, signal?: AbortSignal) =>
  articlePost<ArticleDetail>('articles/locate', {articleId}, signal);
export const getWritingArticle = (target: ArticleTarget, signal?: AbortSignal) =>
  articlePost<ArticleDetail>('articles/get', target, signal);

export async function uploadWritingCover(target: ArticleTarget, file: File): Promise<string> {
  const body = new FormData();
  body.append('file', file);
  body.append('tenantId', target.scope.tenantId);
  body.append('workspaceId', target.scope.workspaceId);
  body.append('articleId', target.articleId);
  const result = await request<{ success: boolean; data: string; message?: string }>(
    '/arte/richText/file/uploadArticleCover', {method: 'POST', data: body, requestType: 'form'},
  );
  if (!result.success || !result.data) throw new Error(result.message || '上传封面失败');
  return result.data;
}
export const getWritingHistory = (target: ArticleTarget, before?: number, signal?: AbortSignal) =>
  articlePost<RevisionSummary[]>('revisions/list', {target, before}, signal);
export const getWritingRevision = (target: ArticleTarget, revisionNo: number, signal?: AbortSignal) =>
  articlePost<ArticleRevision>('revisions/get', {target, revisionNo}, signal);
export const getWritingDrafts = (target: ArticleTarget, signal?: AbortSignal) =>
  articlePost<DraftSummary[]>('drafts/list', target, signal);
export const getWritingDraft = (target: ArticleTarget, draftId: string, signal?: AbortSignal) =>
  articlePost<ArticleDraft>('drafts/get', {target, draftId}, signal);
export const createWritingArticle = (scope: ArticleScope, title: string, document: ArticleDocumentEnvelope,
                                     key: string, folderId?: string, sharingConfirmation?: string) =>
  articlePost<CommandReceipt<SaveReceipt>>('articles/create', {
    scope,
    title,
    document,
    folderId,
    sharingConfirmation
  }, undefined, key);
export const submitArticleWrite = <T>(pending: PendingArticleWrite) =>
  articlePost<CommandReceipt<T>>(pending.path, pending.body, undefined, pending.key);
export const getArticleWriteReceipt = <T>(scope: ArticleScope, pending: PendingArticleWrite) =>
  articlePost<CommandReceipt<T>>('operations/receipt', {scope, type: pending.type, operationKey: pending.key});
