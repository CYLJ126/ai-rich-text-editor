import {currentAiCredential} from '@/services/arte-ai/request';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import {ARTICLE_API, type ArticleScope} from './contract';
import type {Container} from './organization';
import {articlePost, type ArticleTarget} from './writing';

export interface Anchor {
  revisionNo: number;
  nodeId: string;
  start: number;
  end: number;
  selectedTextDigest: string;
}

export interface Comment {
  id: string;
  author: string;
  body: string;
  state: string;
  version: number;
  createdAt?: string;
}

export interface Discussion {
  thread: {
    id: string;
    anchor: Anchor;
    creator: string;
    state: string;
    version: number;
    anchorNeedsConfirmation: boolean
  };
  comments: Comment[];
  checkedRevisionNo: number;
}

export interface Attachment {
  id: string;
  name: string;
  mediaType: string;
  version: number;
}

export interface ImportPreview {
  digest: string;
  title: string;
  canonicalJson: string;
  warnings: string[];
  attachmentCount: number;
}

export type FileFormat = 'JSON' | 'TEXT' | 'MARKDOWN' | 'ZIP';
export type DeliveryMode = 'FIXED' | 'FOLLOW';
export type Channel = 'publication' | 'sharing/links';

export interface Delivery {
  id: string;
  source: Container;
  mode: DeliveryMode;
  state: string;
  version: number;
  expiresAt?: string;
  label: string;
  updatedAt: string;
  updateState: string;
  items: { articleId: string; revisionNo: number; title: string; deliverable: boolean }[];
  hasUnpublishedChanges: boolean;
}

export interface DeliveredArticle {
  articleId: string;
  revisionNo: number;
  title: string;
  author: string;
  canonicalJson: string;
  attachments: string[];
}

export interface ExportJob {
  id: string;
  state: string;
  format: FileFormat;
  revisionNo: number;
}

export const formats = [
  {label: '文章包（ZIP，含附件）', value: 'ZIP'},
  {label: 'JSON', value: 'JSON'},
  {label: 'Markdown', value: 'MARKDOWN'},
  {label: '纯文本', value: 'TEXT'},
];

export const collaborationWrite = <T, >(path: string, body: object, key: string = crypto.randomUUID()) =>
  articlePost<CommandReceipt<T>>(path, body, undefined, key);

export const channelFor = (channel: Channel) => channel === 'publication' ? 'publications' : 'links';
export const readAddress = (channel: Channel, id: string, secret?: string) =>
  new URL(`/article-read/index.html?${new URLSearchParams({
    channel: channelFor(channel),
    id
  })}${secret ? '#' + secret : ''}`, location.origin).href;

export const deliveryRequest = (channel: Channel, operation: string, body: object, key?: string) =>
  articlePost<{
    receipt: CommandReceipt<Delivery>;
    secret?: string
  }>(`${channel}/${operation}`, body, undefined, key ?? crypto.randomUUID());

export async function digest(bytes: ArrayBuffer): Promise<string> {
  return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256', bytes)),
    value => value.toString(16).padStart(2, '0')).join('');
}

async function authenticated(path: string, scope: ArticleScope, parameters: Record<string, string>, signal?: AbortSignal,
                             file?: File, key?: string, title?: string): Promise<Response> {
  const token = currentAiCredential();
  if (!token) throw new Error('登录已失效');
  const query = new URLSearchParams({...scope, ...parameters});
  const response = await fetch(`${ARTICLE_API}/${path}?${query}`, {
    method: file ? 'POST' : 'GET',
    headers: {
      Authorization: `Bearer ${token}`,
      ...(file ? {'Content-Type': 'application/octet-stream'} : {}),
      ...(key ? {'Idempotency-Key': key} : {}),
      ...(title === undefined ? {} : {'Article-Title': encodeURIComponent(title)}),
    },
    cache: 'no-store',
    body: file,
    signal,
  });
  if (currentAiCredential() !== token) throw new Error('登录账户已切换');
  if (!response.ok) {
    const body = await response.json().catch(() => null);
    throw new Error(body?.desc || body?.message || body?.msg || '文件操作未完成');
  }
  return response;
}

async function result<T>(response: Response): Promise<T> {
  const body = await response.json();
  if (!body.success) throw new Error(body.desc || body.message || body.msg || '文件操作未完成');
  return body.data;
}

export async function uploadAttachment(scope: ArticleScope, file: File): Promise<Attachment> {
  if (!file.size || file.size > 8 * 1024 * 1024) throw new Error('附件大小必须在 1 字节至 8 MiB 之间');
  const mediaType = file.type === 'audio/x-wav' || file.type === 'audio/wave' ? 'audio/wav' : file.type;
  const uploaded = await collaborationWrite<Attachment>('attachments/createUpload', {
    scope, name: file.name, mediaType, size: file.size, digest: await digest(await file.arrayBuffer()),
  });
  const ready = await authenticated('attachments/completeUpload', scope, {id: uploaded.value.id}, undefined,
    file, uploaded.operationId);
  return (await result<CommandReceipt<Attachment>>(ready)).value;
}

export async function readAttachment(target: ArticleTarget, id: string, revision: number, draftId?: string,
                                     signal?: AbortSignal): Promise<Blob> {
  const response = await authenticated('attachments/read', target.scope, {
    id, articleId: target.articleId, revision: String(revision), ...(draftId ? {draftId} : {}),
  }, signal);
  return response.blob();
}

export async function readIndependentAttachment(scope: ArticleScope, id: string): Promise<Blob> {
  const response = await authenticated('attachments/read', scope, {id});
  return response.blob();
}

export async function previewImport(scope: ArticleScope, file: File, format: FileFormat): Promise<ImportPreview> {
  if (!file.size || file.size > 24 * 1024 * 1024) throw new Error('导入文件大小必须在 1 字节至 24 MiB 之间');
  return result(await authenticated('imports/preview', scope, {format}, undefined, file));
}

export async function commitImport(scope: ArticleScope, file: File, format: FileFormat, digest: string, title: string, key: string) {
  return result<CommandReceipt<{ articleId: string }>>(await authenticated('imports/commit', scope, {
      format,
      digest
    }, undefined,
    file, key, title));
}

export async function downloadExport(scope: ArticleScope, job: ExportJob) {
  const response = await authenticated('exports/download', scope, {id: job.id});
  const extension = {JSON: 'json', MARKDOWN: 'md', TEXT: 'txt', ZIP: 'zip'}[job.format];
  const url = URL.createObjectURL(await response.blob());
  const link = document.createElement('a');
  link.href = url;
  link.download = `article-r${job.revisionNo}.${extension}`;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
