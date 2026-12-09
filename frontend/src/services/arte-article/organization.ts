import {articleRandomId} from '@/services/arte-article/browserCrypto';
import {AiApiError, shareAiRead} from '@/services/arte-ai/request';
import type {TagSelection} from '@/services/platform/resourceTags';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import type {ArticleHomeQuery, ArticleScope} from './contract';
import {articlePost, type ArticleSummary, type ArticleTarget} from './writing';

export type ArticleResourceType = 'article' | 'article-folder' | 'collection';

export interface ArticleResource {
  tenantId: string;
  type: ArticleResourceType;
  resourceId: string;
}

export interface Container {
  scope: ArticleScope;
  resource: ArticleResource;
}

export const resource = (scope: ArticleScope, type: ArticleResourceType, resourceId: string): Container =>
  ({scope, resource: {tenantId: scope.tenantId, type, resourceId}});

export type FeedView = 'ALL' | 'CREATED' | 'SHARED' | 'RECENT' | 'FAVORITES';

export interface Page<T> {
  current: number;
  size: number;
  total: number;
  records: T[];
}

export interface Folder {
  scope: ArticleScope;
  id: string;
  parentId: string | null;
  name: string;
  rank: number;
  version: number;
}

export interface Position {
  articleId: string;
  folderId: string | null;
  rank: number;
  version: number;
}

export interface Collection {
  scope: ArticleScope;
  resource: ArticleResource;
  name: string;
  description: string;
  version: number;
  membershipVersion: number;
}

export interface CollectionView {
  collection: Collection;
  cover: string | null;
}

export interface MemberPage {
  membershipVersion: number;
  members: Page<ArticleResource>;
}

export interface Personal {
  articleId: string;
  readAt: string | null;
  favoriteAt: string | null;
}

export interface ArticleTags {
  articleId: string;
  names: string[];
  articleVersion: number;
}

export interface Recipient {
  kind: 'SUBJECT' | 'ROLE' | 'SPACE';
  value?: string;
}

export interface JoinPreview {
  recipients: Recipient[];
  confirmation: string;
}

export interface AccessView {
  aclVersion: number;
  visibility: number | string;
}

export interface GrantView {
  id: string;
  resource: ArticleResource;
  recipient: { kind?: string | number; subjectId?: string; role?: string | number; scope?: ArticleScope };
  action: string;
  state: string | number;
  source: string | number;
  expiresAt: string | null;
  version: number;
}

export type RestrictionMode = 'UNRESTRICTED' | 'DENY_LIST' | 'ALLOW_LIST';

export interface Restriction {
  articleId: string;
  mode: RestrictionMode;
  subjects: string[];
  articleVersion: number;
  aclVersion: number;
}

export type ShareMode = 'FIXED' | 'AUTOMATIC' | 'REVOKED';

export interface Exclusion {
  articleId?: string;
  subjectId?: string;
}

export interface ShareItem {
  articleId: string;
  generation: number;
  articleVersion: number;
  aclVersion: number;
  shareable: boolean;
  reason: string | null;
  title?: string | null;
  alreadyReadable?: boolean | null;
}

export interface ShareRule {
  id: string;
  container: Container;
  recipient: Recipient;
  mode: ShareMode;
  expiresAt: string | null;
  version: number;
  exclusions: Exclusion[];
}

export interface ShareResult {
  rule: ShareRule;
  results: ShareItem[];
}

export interface RuleStatus {
  rule: ShareRule;
  attempts: { articleId: string; state: string; reason: string | null; acceptedAt: string }[];
}

export const listOrganizedArticles = (query: ArticleHomeQuery, view: FeedView, tag?: string, signal?: AbortSignal, tagSelection?: TagSelection) =>
  articlePost<{ items: ArticleSummary[]; nextCursor: string | null }>('articles/organized', {
    ...query,
    view,
    tag,
    ...(tagSelection ? {tagSelection} : {}),
  }, signal);
export const articleFolderPageSize = 30;
export const listDetachedCatalog = (cursor?: string, signal?: AbortSignal) =>
  articlePost<{ folders: Folder[]; articles: ArticleSummary[]; nextCursor: string | null }>('folders/detached',
    {cursor, limit: articleFolderPageSize}, signal);
export const listFolders = (scope: ArticleScope, parentId: string | null, current: number, signal?: AbortSignal) =>
  articlePost<{ folders: Folder[]; articles: ArticleSummary[] }>('folders/list',
    {scope, parentId, page: {current, size: articleFolderPageSize}}, signal);
export const getFolder = (scope: ArticleScope, id: string, signal?: AbortSignal) =>
  articlePost<Folder>('folders/get', {scope, id}, signal);
export const getPosition = (target: ArticleTarget, signal?: AbortSignal) =>
  articlePost<Position>('articles/position', target, signal);
export const getFolderPath = (target: ArticleTarget, signal?: AbortSignal) =>
  shareAiRead(['article-folder-path', target.scope, target.articleId], signal, async current => {
    try {
      return await articlePost<Folder[]>('articles/folderPath', target, current);
    } catch (error) {
      // During independent frontend and backend restarts, older servers may lack this route.
      if (!(error instanceof AiApiError) || error.httpStatus !== 404 || error.code) throw error;
      const {folderId} = await getPosition(target, current);
      const path: Folder[] = [];
      const visited = new Set<string>();
      let id = folderId;
      while (id) {
        if (visited.has(id)) throw new Error('Invalid folder path');
        visited.add(id);
        const folder = await getFolder(target.scope, id, current);
        path.unshift(folder);
        id = folder.parentId;
      }
      return path;
    }
  });
export const listCollections = (scope: ArticleScope, current = 1, signal?: AbortSignal) =>
  articlePost<Page<CollectionView>>('collections/list', {scope, page: {current, size: 30}}, signal);
export const listCollectionItems = (target: Container, current: number, signal?: AbortSignal) =>
  articlePost<MemberPage>('collections/items', {target, page: {current, size: 30}}, signal);
export const getPersonal = (target: ArticleTarget, signal?: AbortSignal) =>
  articlePost<Personal>('reading/get', target, signal);
export const getTags = (target: ArticleTarget, signal?: AbortSignal) =>
  articlePost<ArticleTags>('tags/get', target, signal);
export const getJoinPreview = (target: Container) => articlePost<JoinPreview>('sharing/rules/joinPreview', target);
export const getAccess = (target: Container, signal?: AbortSignal) =>
  articlePost<AccessView>('sharing/access', target, signal);
export const listGrants = (target: Container, current: number, signal?: AbortSignal) =>
  articlePost<Page<GrantView>>('sharing/list', {target, page: {current, size: 30}}, signal);
export const listIssuedGrants = (target: Container, current: number, signal?: AbortSignal) =>
  articlePost<Page<GrantView>>('sharing/issued', {target, page: {current, size: 30}}, signal);
export const getOwnGrants = (target: Container, signal?: AbortSignal) =>
  articlePost<{ grants: GrantView[]; aclVersion: number }>('sharing/mine', target, signal);
export const getRestriction = (target: ArticleTarget, signal?: AbortSignal) =>
  articlePost<Restriction>('sharing/restrictions/preview', target, signal);
export const previewRule = (container: Container, page: number, recipient: Recipient, expiresAt: string | null) =>
  articlePost<{ containerVersion: number; items: ShareItem[] }>('sharing/rules/preview', {
    container,
    page,
    recipient,
    expiresAt
  });
export const listShareRules = (container: Container, signal?: AbortSignal) =>
  articlePost<ShareRule[]>('sharing/rules/list', container, signal);
export const getRuleStatus = (scope: ArticleScope, id: string, signal?: AbortSignal) =>
  articlePost<RuleStatus>('sharing/rules/status', {scope, id}, signal);
export const organizationWrite = <T>(path: string, body: object, key: string = articleRandomId()) =>
  articlePost<CommandReceipt<T>>(path, body, undefined, key);
