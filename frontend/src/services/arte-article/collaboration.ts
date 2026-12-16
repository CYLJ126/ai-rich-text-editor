import {articleRandomId, articleSha256} from '@/services/arte-article/browserCrypto';
import {currentAiCredential} from '@/services/arte-ai/request';
import sha from 'sha.js';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import {ARTICLE_API, type ArticleScope} from './contract';
import type {Container} from './organization';
import {articlePost, type ArticleTarget} from './writing';

export interface AnchorSegment {
  nodeId: string;
  start: number;
  end: number;
  selectedTextDigest: string;
}

export interface Anchor extends AnchorSegment {
  revisionNo: number;
  additionalSegments?: AnchorSegment[];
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
  validSegments?: number[];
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

export interface MarkdownImportIssue {
  kind: 'REPAIRED' | 'COMPATIBLE' | 'BLOCKING';
  code: string;
  line?: number | null;
  endLine?: number | null;
  message: string;
  source?: string | null;
  resource?: string | null;
}

export interface MarkdownFileReview {
  path: string;
  attachmentReferences?: number | null;
  repairedCount: number;
  compatibilityCount: number;
  blockingCount: number;
  issues: MarkdownImportIssue[];
}

export interface BatchImportPreview {
  uploadId: string;
  digest: string;
  paths: string[];
  warnings: string[];
  attachmentCount: number;
  reviews: MarkdownFileReview[];
}

export interface ImportedArticle {
  path: string;
  articleId: string;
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
  allowCopy?: boolean;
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

export const collaborationWrite = <T, >(path: string, body: object, key: string = articleRandomId()) =>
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
  }>(`${channel}/${operation}`, body, undefined, key ?? articleRandomId());

export async function digest(bytes: ArrayBuffer): Promise<string> {
  return articleSha256(bytes);
}

function fileAddress(path: string, scope: ArticleScope, parameters: Record<string, string>): string {
  return `${ARTICLE_API}/${path}?${new URLSearchParams({...scope, ...parameters})}`;
}

export function independentAttachmentAddress(scope: ArticleScope, id: string): string {
  return fileAddress('attachments/read', scope, {id});
}

async function authenticated(path: string, scope: ArticleScope, parameters: Record<string, string>, signal?: AbortSignal,
                             file?: File, key?: string, title?: string): Promise<Response> {
  const token = currentAiCredential();
  if (!token) throw new Error('登录已失效');
  const response = await fetch(fileAddress(path, scope, parameters), {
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

const svgMediaType = 'image/svg+xml';
export const ARTICLE_IMAGE_ACCEPT = 'image/png,image/jpeg,image/gif,image/webp,image/svg+xml,.webp,.svg';
export const ARTICLE_MAX_SVG_BYTES = 1024 * 1024;

const attachmentMedia: Record<string, string> = {
  png: 'image/png', jpg: 'image/jpeg', jpeg: 'image/jpeg', gif: 'image/gif', webp: 'image/webp', svg: svgMediaType,
  wav: 'audio/wav', mp3: 'audio/mpeg',
  mp4: 'video/mp4', m4v: 'video/mp4', mov: 'video/quicktime', webm: 'video/webm',
};
const supportedMedia = new Set(Object.values(attachmentMedia));
const mediaAliases: Record<string, string> = {
  'audio/x-wav': 'audio/wav', 'audio/wave': 'audio/wav',
  'audio/mp3': 'audio/mpeg', 'audio/x-mpeg': 'audio/mpeg',
  'application/mp4': 'video/mp4', 'video/m4v': 'video/mp4', 'video/x-m4v': 'video/mp4',
};

export function articleAttachmentMediaType(file: File) {
  const extension = file.name.includes('.') ? file.name.split('.').at(-1)?.toLowerCase() ?? '' : '';
  const fromName = Object.hasOwn(attachmentMedia, extension) ? attachmentMedia[extension] : undefined;
  const type = Object.hasOwn(mediaAliases, file.type) ? mediaAliases[file.type] : file.type;
  return fromName ?? (supportedMedia.has(type) ? type : 'application/octet-stream');
}

export function isArticleImageFile(file: File) {
  return articleAttachmentMediaType(file).startsWith('image/');
}

export const ARTICLE_MAX_ATTACHMENT_BYTES = 512 * 1024 * 1024;

async function attachmentDigest(file: File): Promise<string> {
  if (file.size <= 8 * 1024 * 1024) return digest(await file.arrayBuffer());
  const checksum = sha('sha256');
  const step = 1024 * 1024;
  for (let offset = 0; offset < file.size; offset += step) {
    checksum.update(new Uint8Array(await file.slice(offset, offset + step).arrayBuffer()));
  }
  return checksum.digest('hex');
}

export async function uploadAttachment(scope: ArticleScope, file: File): Promise<Attachment> {
  if (!file.size || file.size > ARTICLE_MAX_ATTACHMENT_BYTES) throw new Error('附件大小必须在 1 字节至 512 MiB 之间');
  const mediaType = articleAttachmentMediaType(file);
  if (mediaType === svgMediaType && file.size > ARTICLE_MAX_SVG_BYTES) throw new Error('SVG 文件大小须在 1 MiB 以内');
  const uploaded = await collaborationWrite<Attachment>('attachments/createUpload', {
    scope, name: file.name, mediaType, size: file.size, digest: await attachmentDigest(file),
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
  return attachmentBlob(response);
}

export type PastedAttachments = Record<string, Pick<Attachment, 'id' | 'mediaType'>>;

export async function copyAttachmentsForPaste(source: ArticleScope, target: ArticleTarget, attachmentIds: string[]) {
  return (await articlePost<{ attachments: PastedAttachments }>('attachments/copyForPaste', {
    source, target, attachmentIds,
  }, undefined, articleRandomId())).attachments;
}

export async function readIndependentAttachment(scope: ArticleScope, id: string, signal?: AbortSignal): Promise<Blob> {
  const response = await authenticated('attachments/read', scope, {id}, signal);
  return attachmentBlob(response);
}

async function attachmentBlob(response: Response) {
  const blob = await response.blob();
  const encoded = /filename\*=UTF-8''([^;]+)/i.exec(response.headers.get('Content-Disposition') ?? '')?.[1];
  if (!encoded) return blob;
  try {
    return new File([blob], decodeURIComponent(encoded), {type: blob.type});
  } catch {
    return blob;
  }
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

export async function previewMarkdownArchive(scope: ArticleScope, file: File, signal?: AbortSignal): Promise<BatchImportPreview> {
  if (!file.size || file.size > 256 * 1024 * 1024) throw new Error('导入文件大小必须在 1 字节至 256 MiB 之间');
  return result(await authenticated('imports/markdown-archive/preview', scope, {}, signal, file));
}

export function importMarkdownArchive(scope: ArticleScope, uploadId: string, digest: string, key: string,
                                     compatible = false) {
  return articlePost<CommandReceipt<{ articles: ImportedArticle[] }>>(
    'imports/markdown-archive/commit', {scope, uploadId, digest, compatible}, undefined, key);
}

export function cancelMarkdownArchive(scope: ArticleScope, uploadId: string) {
  return articlePost<boolean>('imports/markdown-archive/cancel', {scope, uploadId});
}

export const copyPublicArticle = (scope: ArticleScope, publicationId: string, articleId: string, generation: number,
                                  key: string) =>
  collaborationWrite<{ articleId: string }>('publication/copy', {scope, publicationId, articleId, generation}, key);

export async function downloadMarkdownBatch(scope: ArticleScope, items: { articleId: string; revisionNo: number }[]) {
  const token = currentAiCredential();
  if (!token) throw new Error('登录已失效');
  const response = await fetch(`${ARTICLE_API}/exports/markdown-batch`, {
    method: 'POST',
    headers: {Authorization: `Bearer ${token}`, 'Content-Type': 'application/json'},
    body: JSON.stringify({scope, items}),
    cache: 'no-store',
  });
  if (currentAiCredential() !== token) throw new Error('登录账户已切换');
  if (!response.ok) {
    const body = await response.json().catch(() => null);
    throw new Error(body?.desc || body?.message || body?.msg || '批量导出未完成');
  }
  const file = await response.blob();
  if (currentAiCredential() !== token) throw new Error('登录账户已切换');
  downloadBlob(file, 'articles.md');
}

export async function downloadExport(scope: ArticleScope, job: ExportJob, fileName?: string) {
  const response = await authenticated('exports/download', scope, {id: job.id});
  const extension = {JSON: 'json', MARKDOWN: 'md', TEXT: 'txt', ZIP: 'zip'}[job.format];
  downloadBlob(await response.blob(), fileName ?? `article-r${job.revisionNo}.${extension}`);
}

function downloadBlob(blob: Blob, name: string) {
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = name;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
