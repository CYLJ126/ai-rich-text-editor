import type {TagSelection} from '@/services/platform/resourceTags';
import {request} from '@umijs/max';
import {AiApiError} from '@/services/arte-ai/request';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import {ARTICLE_EVENTS, ARTICLE_PUBLIC_API, type ArticleHomeQuery, type ArticleScope} from './contract';
import type {FeedView} from './organization';
import {articlePost, type ArticleSummary, type ArticleTarget} from './writing';

export type SearchMode = 'SQL' | 'INDEXED' | 'SEMANTIC' | 'HYBRID';

export interface ArticleSearchFilters {
  author?: string;
  catalogId?: string;
  minCharacterCount?: number;
  maxCharacterCount?: number;
}

export interface ArticleAuthorOption {
  value: string;
  label: string;
}

export interface ArticleMatch {
  article: ArticleSummary;
  excerpt?: string | null;
  nodeId?: string | null;
}

export interface ArticleSearchPage {
  items: ArticleMatch[];
  nextCursor: string | null;
  scanLimited: boolean;
  mode: SearchMode;
}

export interface PublicArticleSearchPage {
  items: { publicationId: string; articleId: string; title: string; excerpt: string | null }[];
  nextCursor: string | null;
  scanLimited: boolean;
}

export async function searchPublicArticles(keyword: string, cursor: string | undefined, signal: AbortSignal) {
  const params = new URLSearchParams(keyword ? {keyword} : undefined);
  if (cursor) params.set('cursor', cursor);
  const response = await fetch(`${ARTICLE_PUBLIC_API}/${keyword ? 'search' : 'recent'}?${params}`, {
    signal, cache: 'no-store', referrerPolicy: 'no-referrer', credentials: 'omit',
  });
  if (!response.ok) throw new Error(`Public article search failed (${response.status})`);
  return await response.json() as PublicArticleSearchPage;
}

export interface ArticleProjectionStatus {
  rebuild: {
    state: 'READY' | 'BUILDING' | 'PAUSED' | 'FAILED' | 'CANCELLED';
    version: number;
    activeGeneration: string;
    buildGeneration: string | null;
    phase: 'PRIVATE' | 'PUBLIC' | 'VERIFY';
    indexedCount: number;
    errorCode: string | null;
  };
  pending: number;
  failed: number;
  indexed: number;
  oldestPendingAt: string | null;
  indexAvailable: boolean;
}

export interface ArticleNoticePage {
  items: { sequence: number; kind: 'REVISION' | 'COMMENT' | 'LIFECYCLE'; createdAt: string }[];
  next: number;
}

export const searchArticles = (query: ArticleHomeQuery & {
  keyword: string;
  mode: SearchMode;
  view: FeedView;
  tag?: string;
  tagSelection?: TagSelection;
  titleOnly?: boolean;
  filters?: ArticleSearchFilters
}, signal: AbortSignal) => articlePost<ArticleSearchPage>('search/query', query, signal);

export const listArticleAuthors = (query: ArticleHomeQuery & {
  catalogId?: string;
  keyword?: string;
  author?: string
}, signal: AbortSignal) =>
  articlePost<{ items: ArticleAuthorOption[]; nextCursor: string | null }>('search/authors', query, signal);

export const articleProjectionStatus = (scope: ArticleScope, signal?: AbortSignal) =>
  articlePost<ArticleProjectionStatus>('search/status', scope, signal);

export const manageArticleProjection = (scope: ArticleScope, action: string, expectedVersion: number, key: string) =>
  articlePost<CommandReceipt<ArticleProjectionStatus['rebuild']>>('search/rebuild', {
    scope,
    action,
    expectedVersion
  }, undefined, key);

export async function readArticleNotices(target: ArticleTarget, after: number | undefined, signal: AbortSignal) {
  const response = await request<{ success: boolean; data: ArticleNoticePage }>(ARTICLE_EVENTS, {
    method: 'GET', params: {...target.scope, articleId: target.articleId, after}, skipErrorHandler: true, signal,
    getResponse: true, validateStatus: () => true,
  });
  const result = response.data;
  if (response.status < 200 || response.status >= 300 || !result?.success || !result.data) {
    throw new AiApiError(response.status, result, '无法读取文章通知');
  }
  return result.data;
}
