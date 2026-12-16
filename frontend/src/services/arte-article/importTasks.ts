import {currentAiCredential} from '@/services/arte-ai/request';
import type {ImportedArticle, MarkdownFileReview} from './collaboration';
import {ARTICLE_API, type ArticleScope} from './contract';

export type ImportTaskMode = 'STANDARD' | 'COMPATIBLE';
export type ImportTaskState = 'WAITING_UPLOAD' | 'UPLOADING' | 'SCAN_PENDING' | 'SCANNING' | 'PREVIEW_READY'
  | 'IMPORT_PENDING' | 'IMPORTING' | 'COMMITTING' | 'SUCCEEDED' | 'FAILED' | 'CANCELLED' | 'EXPIRED';

export interface ImportTaskPreview {
  planVersion: number;
  planSha256: string;
  articleCount: number;
  attachmentCount: number;
  compatibleArticleCount: number;
  repairedIssueCount: number;
  blockingIssueCount: number;
  allowedModes: ImportTaskMode[];
}

export interface ImportTask {
  id: string;
  state: ImportTaskState;
  actions: ('UPLOAD' | 'CANCEL' | 'VIEW_REVIEW' | 'CONFIRM')[];
  fileName: string;
  size: number;
  createdAt: string;
  confirmDeadlineAt?: string;
  preview?: ImportTaskPreview;
  result?: {articles: ImportedArticle[]};
  errorMessage?: string;
}

export interface ImportTaskReview {
  reviews: MarkdownFileReview[];
  warnings: string[];
  next?: number | null;
}

const base = `${ARTICLE_API}/imports/markdown-archive/tasks`;

function credential() {
  const token = currentAiCredential();
  if (!token) throw new Error('登录已失效');
  return token;
}

function unwrap<T>(body: {success?: boolean; data?: T; desc?: string} | null, token: string): T {
  if (currentAiCredential() !== token) throw new Error('登录账户已切换');
  if (!body?.success || body.data == null) throw new Error(body?.desc || '导入任务请求未完成');
  return body.data;
}

async function taskRequest<T>(path: string, options: RequestInit = {}, key?: string) {
  const token = credential();
  const response = await fetch(base + path, {
    ...options,
    cache: 'no-store',
    headers: {
      Authorization: `Bearer ${token}`,
      ...(options.body ? {'Content-Type': 'application/json'} : {}),
      ...(key ? {'Idempotency-Key': key} : {}),
    },
  });
  return unwrap<T>(await response.json().catch(() => null), token);
}

export function listImportTasks(scope: ArticleScope, signal: AbortSignal, cursor?: string) {
  const parameters = new URLSearchParams({...scope, ...(cursor ? {cursor} : {})});
  return taskRequest<{items: ImportTask[]; next?: string; accepting: boolean}>(`?${parameters}`, {signal});
}

export function getImportTask(id: string, signal?: AbortSignal) {
  return taskRequest<ImportTask>(`/${id}`, {signal});
}

export function createImportTask(scope: ArticleScope, file: File, key: string, targetFolderId?: string) {
  if (!file.size || file.size > 256 * 1024 * 1024) throw new Error('导入文件大小必须在 1 字节至 256 MiB 之间');
  return taskRequest<ImportTask>('', {
    method: 'POST',
    body: JSON.stringify({scope, targetFolderId, fileName: file.name, size: file.size}),
  }, key);
}

export function uploadImportTask(id: string, file: File, signal: AbortSignal, progress: (percent: number) => void) {
  const token = credential();
  return new Promise<ImportTask>((resolve, reject) => {
    signal.throwIfAborted();
    const request = new XMLHttpRequest();
    const abort = () => request.abort();
    signal.addEventListener('abort', abort, {once: true});
    request.onloadend = () => signal.removeEventListener('abort', abort);
    request.open('PUT', `${base}/${id}/source`);
    request.responseType = 'json';
    request.timeout = 15 * 60 * 1000;
    request.setRequestHeader('Authorization', `Bearer ${token}`);
    request.setRequestHeader('Content-Type', 'application/octet-stream');
    request.upload.onprogress = event => progress(Math.min(100, Math.floor(event.loaded * 100 / file.size)));
    request.onload = () => {
      try {
        resolve(unwrap<ImportTask>(request.response, token));
      } catch (error) {
        reject(error);
      }
    };
    request.onerror = request.ontimeout = () => reject(new Error('上传连接已中断，请查看任务状态后重试。'));
    request.onabort = () => reject(new DOMException('上传已中断', 'AbortError'));
    request.send(file);
  });
}

export function reviewImportTask(id: string, offset: number, signal: AbortSignal) {
  return taskRequest<ImportTaskReview>(`/${id}/review?offset=${offset}`, {signal});
}

export function confirmImportTask(task: ImportTask, mode: ImportTaskMode) {
  return taskRequest<ImportTask>(`/${task.id}/confirm`, {
    method: 'POST',
    body: JSON.stringify({planVersion: task.preview?.planVersion, planSha256: task.preview?.planSha256, mode}),
  });
}

export function cancelImportTask(id: string) {
  return taskRequest<ImportTask>(`/${id}/cancel`, {method: 'POST'});
}
