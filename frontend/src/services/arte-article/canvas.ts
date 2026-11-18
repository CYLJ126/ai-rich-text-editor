import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import {ARTICLE_API, type ArticleScope} from './contract';
import {articlePost, type ArticleTarget} from './writing';

export type CanvasKind = 'drawio' | 'mindmap' | 'whiteboard';
export type CanvasBranch = { kind: 'FORMAL' | 'DRAFT'; revisionNo: number; draftId?: string };
export type CanvasPosition =
  | { kind: 'REPLACE'; nodeId: string; canvasId?: string; previousCanvasVersionId?: string; nodeDigest: string }
  | { kind: 'INSERT_AFTER'; anchorNodeId: string; anchorDigest: string }
  | { kind: 'INSERT_EMPTY' };
export type CanvasLocation = ArticleTarget & {
  branch: CanvasBranch;
  nodeId?: string;
  canvasDraftId?: string;
};

export interface CanvasSource {
  canvasType: CanvasKind;
  title: string;
  source: string;
  sourceDigest: string;
  coverPage: number;
}

export interface CanvasVersion {
  canvasId: string;
  canvasVersionId: string;
  canvasType: CanvasKind;
  title: string;
  sourceDigest: string;
  pages: string[];
  coverPage: number;
}

export interface CanvasDraftReceipt {
  canvasDraftId: string;
  canvasDraftVersion: number;
  sourceDigest: string;
  updatedAt: string;
  canonicalSource?: string;
}

export interface CanvasDraftSummary {
  receipt: CanvasDraftReceipt;
  targetNode: CanvasPosition;
  baseRevision: number;
  title: string;
  canvasType: CanvasKind;
}

export interface CanvasDetail {
  version?: CanvasVersion;
  targetNode?: CanvasPosition;
  source?: CanvasSource;
  draft?: CanvasDraftSummary;
  draftEditorInstance?: string;
  drafts: CanvasDraftSummary[];
  editable: boolean;
}

export interface CanvasCommit {
  articleId: string;
  articleVersion: number;
  revisionNo: number;
  draftId?: string;
  draftRevision?: number;
  nodeId: string;
  version: CanvasVersion;
  unchanged: boolean;
}

export type CanvasDraftRequest = ArticleTarget & {
  branch: CanvasBranch;
  targetNode: CanvasPosition;
  editorInstance: string;
  canvasDraftId?: string;
  canvasDraftVersion: number;
  data: CanvasSource;
};
export type CanvasCommitRequest = ArticleTarget & {
  branch: CanvasBranch;
  targetNode: CanvasPosition;
  canvasDraftId: string;
  canvasDraftVersion: number;
  expectedArticleVersion?: number;
  expectedDraftRevision?: number;
};
export type FixedCanvas = CanvasLocation & Pick<CanvasVersion, 'canvasId' | 'canvasVersionId'>;
export type PreviewSize = 'thumbnail' | 'large';

export const getCanvas = ({scope, articleId, branch, nodeId, canvasDraftId}: CanvasLocation, signal?: AbortSignal) =>
  articlePost<CanvasDetail>('canvases/get', {scope, articleId, branch, nodeId, canvasDraftId}, signal);

export const syncCanvasDraft = (input: CanvasDraftRequest, key: string) =>
  articlePost<CommandReceipt<CanvasDraftReceipt>>('canvases/drafts/save', input, undefined, key);

export const validateCanvasSource = (input: ArticleTarget & { branch: CanvasBranch; data: CanvasSource }) =>
  articlePost<void>('canvases/source/validate', input);

export const commitCanvas = (input: CanvasCommitRequest, key: string) =>
  articlePost<CommandReceipt<CanvasCommit>>('canvases/commit', input, undefined, key);

export const copyCanvas = (source: CanvasLocation, target: ArticleTarget & {
  branch: CanvasBranch;
  targetNode: CanvasPosition
}, key: string) =>
  articlePost<CommandReceipt<CanvasCommit>>('canvases/copy', {...target, source}, undefined, key);

export const getCanvasReceipt = (scope: ArticleScope, key: string) =>
  articlePost<CommandReceipt<CanvasCommit>>('canvases/receipts/get', {scope, type: 'article:canvas:commit', key});

async function fixedRequest(path: string, fixed: FixedCanvas, query: Record<string, string>, signal?: AbortSignal, png?: Blob) {
  const credential = currentAiCredential();
  if (!credential) throw new Error('登录已失效');
  if (!fixed.nodeId) throw new Error('缺少画布位置。');
  const params = new URLSearchParams({
    tenantId: fixed.scope.tenantId, workspaceId: fixed.scope.workspaceId, articleId: fixed.articleId,
    revisionNo: String(fixed.branch.revisionNo), nodeId: fixed.nodeId,
    canvasId: fixed.canvasId, canvasVersionId: fixed.canvasVersionId,
    ...(fixed.branch.draftId ? {draftId: fixed.branch.draftId} : {}),
    ...query,
  });
  const result = await fetch(`${ARTICLE_API}/canvases/${path}?${params}`, {
    method: png ? 'POST' : 'GET', cache: 'no-store', signal, body: png,
    headers: {Authorization: `Bearer ${credential}`, ...(png ? {'Content-Type': 'application/octet-stream'} : {})},
  });
  if (currentAiCredential() !== credential) throw new DOMException('登录账户已切换', 'AbortError');
  if (!result.ok) throw new AiApiError(result.status, await result.json().catch(() => null));
  return result;
}

export const readCanvasSource = async (fixed: FixedCanvas, signal?: AbortSignal, format: 'canonical' | 'native' = 'canonical') =>
  (await fixedRequest('source', fixed, {format}, signal)).text();

export const readCanvasAsset = async (fixed: FixedCanvas, fileId: string, signal?: AbortSignal) =>
  (await fixedRequest('asset', fixed, {fileId}, signal)).blob();

export async function readCanvasDraftAsset(location: CanvasLocation, fileId: string) {
  const credential = currentAiCredential();
  const params = new URLSearchParams({
    tenantId: location.scope.tenantId,
    workspaceId: location.scope.workspaceId,
    articleId: location.articleId,
    revisionNo: String(location.branch.revisionNo),
    canvasDraftId: location.canvasDraftId!,
    fileId,
    ...(location.branch.draftId ? {draftId: location.branch.draftId} : {})
  });
  const response = await fetch(`${ARTICLE_API}/canvases/asset?${params}`, {
    cache: 'no-store',
    headers: {Authorization: `Bearer ${credential}`}
  });
  if (credential !== currentAiCredential()) throw new Error('登录账号已变化。');
  if (!response.ok) throw new AiApiError(response.status, await response.json().catch(() => null));
  return response.blob();
}

export async function readCanvasPreview(fixed: FixedCanvas, page: number, size: PreviewSize, signal: AbortSignal) {
  const response = await fixedRequest('preview', fixed, {page: String(page), size}, signal);
  return response.status === 202 ? undefined : response.blob();
}

export const saveCanvasPreview = (fixed: FixedCanvas, page: number, size: PreviewSize, png: Blob, signal?: AbortSignal) =>
  fixedRequest('previews/retry', fixed, {page: String(page), size}, signal, png);
