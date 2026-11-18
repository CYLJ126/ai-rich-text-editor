import JSZip from 'jszip';
import {articleSha256} from '@/services/arte-article/browserCrypto';
import {
  type CanvasBranch,
  type CanvasCommitRequest,
  type CanvasDraftReceipt,
  type CanvasDraftRequest,
  type CanvasKind,
  type CanvasPosition,
  type CanvasSource,
} from '@/services/arte-article/canvas';
import type {ArticleTarget} from '@/services/arte-article/writing';
import type {BinaryFiles} from '@excalidraw/excalidraw/types';
import type {CanvasEditorView} from './canvasEditorAdapter';
import {canonicalWhiteboard, fileDataUrl, parseWhiteboardSource} from './whiteboardSource';
import type {WhiteboardNative} from './whiteboardPrototype';
import {parseWhiteboard} from './whiteboardPrototype';
import type {
  CanvasAiAdoption,
  CanvasAiDraft,
  CanvasAiInputs,
  CanvasAiOperation,
  CanvasAiPending
} from '@/services/arte-article/canvasAi';

const MAX_SOURCE = 4 * 1024 * 1024;
const MAX_PACKAGE = 24 * 1024 * 1024;

export interface CanvasWork extends ArticleTarget {
  key: string;
  editorInstance: string;
  branch: CanvasBranch;
  position: CanvasPosition;
  canvasType: CanvasKind;
  title: string;
  source: string;
  coverPage: number;
  viewPage?: number;
  viewZoom?: number;
  whiteboardFiles?: BinaryFiles;
  whiteboardView?: CanvasEditorView;
  whiteboardNative?: WhiteboardNative;
  prototypeMigrationKey?: string;
  openAi?: boolean;
  ai?: {
    operation?: CanvasAiOperation;
    targetDraft?: CanvasAiDraft;
    pending?: CanvasAiPending;
    adoption?: CanvasAiAdoption;
    inputs?: CanvasAiInputs
  };
  receipt?: CanvasDraftReceipt;
  pending?: { key: string; request: CanvasCommitRequest };
  pendingSync?: { key: string; request: CanvasDraftRequest };
  updatedAt: number;
}

function database(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open('arte-article-canvas', 2);
    request.onupgradeneeded = () => {
      if (!request.result.objectStoreNames.contains('drafts')) request.result.createObjectStore('drafts');
      if (!request.result.objectStoreNames.contains('leases')) request.result.createObjectStore('leases');
    };
    let blocked = false;
    request.onsuccess = () => {
      if (blocked) request.result.close(); else resolve(request.result);
    };
    request.onerror = () => reject(request.error);
    request.onblocked = () => {
      blocked = true;
      reject(new Error('本机草稿库正在升级，请关闭其他文章标签页后重试。'));
    };
  });
}

/** 跨标签页的单写租约；同一 IndexedDB 写事务内比较和续租，局域网 HTTP 同样可用。 */
export async function canvasEditorLease(key: string, owner: string, release = false): Promise<boolean> {
  const db = await database();
  try {
    return await new Promise((resolve, reject) => {
      const transaction = db.transaction('leases', 'readwrite');
      const store = transaction.objectStore('leases');
      const request = store.get(key);
      let acquired = false;
      request.onsuccess = () => {
        const previous = request.result as { owner: string; expires: number } | undefined;
        if (release) {
          if (previous?.owner === owner) store.delete(key);
          return;
        }
        if (!previous || previous.owner === owner || previous.expires <= Date.now()) {
          store.put({owner, expires: Date.now() + 30000}, key);
          acquired = true;
        }
      };
      transaction.oncomplete = () => resolve(acquired);
      transaction.onerror = () => reject(transaction.error ?? new Error('无法取得本机编辑资格。'));
      transaction.onabort = () => reject(transaction.error ?? new Error('本机编辑资格已失效。'));
    });
  } finally {
    db.close();
  }
}

async function withDrafts<T>(mode: IDBTransactionMode, work: (store: IDBObjectStore) => IDBRequest<T>): Promise<T> {
  const db = await database();
  try {
    return await new Promise((resolve, reject) => {
      const transaction = db.transaction('drafts', mode);
      const request = work(transaction.objectStore('drafts'));
      transaction.oncomplete = () => resolve(request.result);
      transaction.onabort = () => reject(transaction.error ?? new Error('无法保存画布草稿'));
      transaction.onerror = () => reject(transaction.error ?? request.error);
    });
  } finally {
    db.close();
  }
}

function partition(subject: string, target: ArticleTarget, branch: CanvasBranch) {
  return JSON.stringify([subject, target.scope.tenantId, target.scope.workspaceId, target.articleId, branch.draftId ?? '']);
}

export const canvasWorkKey = (subject: string, target: ArticleTarget, branch: CanvasBranch, instance: string) =>
  partition(subject, target, branch) + ':' + instance;

export const persistCanvasWork = (work: CanvasWork) => withDrafts('readwrite', store => store.put(work, work.key));
export const removeCanvasWork = (key: string) => withDrafts('readwrite', store => store.delete(key));

export async function localCanvasWork(subject: string, target: ArticleTarget, branch: CanvasBranch): Promise<CanvasWork[]> {
  const prefix = partition(subject, target, branch) + ':';
  const records = await withDrafts('readonly', store => store.getAll(IDBKeyRange.bound(prefix, prefix + '\uffff')));
  return (records as CanvasWork[]).sort((a, b) => b.updatedAt - a.updatedAt);
}

export async function canvasDigest(bytes: Uint8Array) {
  return articleSha256(bytes);
}

export async function canvasSource(work: CanvasWork): Promise<CanvasSource> {
  const bytes = new TextEncoder().encode(work.source);
  if (bytes.length > MAX_SOURCE) throw new Error('画布源文件超过 4 MiB，可以先下载原生源文件。');
  return {
    canvasType: work.canvasType, title: work.title, source: work.source,
    sourceDigest: await canvasDigest(bytes), coverPage: work.coverPage
  };
}

export function saveCanvasFile(blob: Blob, name: string) {
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement('a');
  anchor.href = url;
  anchor.download = name.replace(/[\\/\u0000-\u001f]/g, '_');
  anchor.click();
  window.setTimeout(() => URL.revokeObjectURL(url), 1000);
}

const sourcePath = (type: CanvasKind) => type === 'drawio' ? 'source/diagram.drawio' : type === 'whiteboard' ? 'source/whiteboard.json' : 'source/mindmap.json';

export async function createCanvasRecovery(work: CanvasWork): Promise<Blob> {
  if (work.canvasType === 'whiteboard' && work.whiteboardNative) {
    const assets = [];
    for (const [fileId, file] of Object.entries(work.whiteboardNative.files)) {
      const blob = await (await fetch(file.dataURL)).blob();
      assets.push({
        fileId, attachmentId: 'local-' + fileId.slice(0, 58), mediaType: file.mimeType, size: blob.size,
        sha256: await canvasDigest(new Uint8Array(await blob.arrayBuffer()))
      });
    }
    work = {
      ...work,
      source: canonicalWhiteboard(work.whiteboardNative, assets),
      whiteboardFiles: work.whiteboardNative.files
    };
  }
  const source = await canvasSource(work);
  const bytes = new TextEncoder().encode(source.source);
  const zip = new JSZip();
  const path = sourcePath(work.canvasType);
  zip.file(path, bytes, {createFolders: false});
  const assets: (CanvasRecoveryAsset & { present: boolean })[] = [];
  let expanded = bytes.length;
  if (work.canvasType === 'whiteboard') {
    for (const asset of parseWhiteboardSource(work.source).assets) {
      const file = work.whiteboardFiles?.[asset.fileId];
      if (file) {
        const blob = await (await fetch(file.dataURL)).blob();
        if (blob.size !== asset.size || await canvasDigest(new Uint8Array(await blob.arrayBuffer())) !== asset.sha256) throw new Error(`素材 ${asset.fileId} 校验失败。`);
        zip.file(`assets/${asset.sha256}`, await blob.arrayBuffer(), {createFolders: false});
        expanded += blob.size;
        if (expanded > MAX_PACKAGE) throw new Error('恢复包展开后超过 24 MiB，请先下载原生源文件。');
      }
      assets.push({
        ref: asset.fileId,
        name: asset.fileId,
        mediaType: asset.mediaType,
        sha256: asset.sha256,
        size: asset.size,
        present: !!file
      });
    }
  }
  const manifest = JSON.stringify({
    format: 'arte-canvas-recovery',
    version: work.canvasType === 'whiteboard' ? 2 : 1,
    canvasType: work.canvasType,
    title: work.title,
    exportedAt: new Date().toISOString(), coverPage: work.coverPage,
    source: {
      path, size: bytes.length, sha256: source.sourceDigest,
      mediaType: work.canvasType === 'drawio' ? 'application/xml' : 'application/json'
    },
    origin: {scope: work.scope, articleId: work.articleId, branch: work.branch, targetNode: work.position},
    view: work.canvasType === 'whiteboard' ? work.whiteboardView : {
      page: work.viewPage ?? work.coverPage,
      zoom: work.viewZoom
    },
    assets,
  });
  if (expanded + new TextEncoder().encode(manifest).length > MAX_PACKAGE) throw new Error('恢复包展开后超过 24 MiB，请下载原生源文件。');
  zip.file('manifest.json', manifest);
  const file = await zip.generateAsync({type: 'blob', compression: 'DEFLATE'});
  if (file.size > MAX_PACKAGE) throw new Error('恢复包超过 24 MiB。');
  return file;
}

export interface CanvasImport {
  canvasType: CanvasKind;
  title: string;
  source: string;
  coverPage: number;
  viewPage?: number;
  viewZoom?: number;
  whiteboardFiles?: BinaryFiles;
  whiteboardView?: CanvasEditorView;
  origin?: ArticleTarget & { branch: CanvasBranch; targetNode: CanvasPosition };
  missing: CanvasRecoveryAsset[];
}

export interface CanvasRecoveryAsset {
  ref: string;
  name: string;
  mediaType: string;
  sha256: string;
  size: number;
}

function embeddedAsset(source: string, asset: CanvasRecoveryAsset, bytes: Uint8Array) {
  let text = '';
  for (const byte of bytes) text += String.fromCharCode(byte);
  const data = `data:${asset.mediaType};base64,${btoa(text)}`;
  return source.replaceAll(asset.ref, data).replaceAll(asset.ref.replaceAll('&', '&amp;'), data);
}

export async function repairCanvasAsset(imported: CanvasImport, asset: CanvasRecoveryAsset, file: File) {
  if (file.size !== asset.size || file.size > MAX_PACKAGE) throw new Error('补选的素材大小不匹配。');
  const bytes = new Uint8Array(await file.arrayBuffer());
  if (await canvasDigest(bytes) !== asset.sha256) throw new Error('补选的素材与恢复包摘要不匹配。');
  if (imported.canvasType === 'whiteboard') return {
    ...imported, whiteboardFiles: {
      ...imported.whiteboardFiles,
      [asset.ref]: {
        id: asset.ref,
        mimeType: asset.mediaType,
        dataURL: await fileDataUrl(file),
        created: 0
      } as BinaryFiles[string]
    },
    missing: imported.missing.filter(item => item.ref !== asset.ref)
  };
  return {
    ...imported, source: embeddedAsset(imported.source, asset, bytes),
    missing: imported.missing.filter(item => item.ref !== asset.ref)
  };
}

function readEntry(entry: JSZip.JSZipObject, max: number): Promise<Uint8Array> {
  return new Promise((resolve, reject) => {
    // JSZip exposes the browser stream at runtime. Its declarations only include the Node stream.
    type BrowserStream = {
      pause(): void;
      resume(): void;
      on(event: 'data', handler: (data: Uint8Array) => void): BrowserStream;
      on(event: 'error', handler: (error: Error) => void): BrowserStream;
      on(event: 'end', handler: () => void): BrowserStream;
    };
    const stream = (entry as JSZip.JSZipObject & {
      internalStream(type: 'uint8array'): BrowserStream
    }).internalStream('uint8array');
    let received = 0;
    const chunks: Uint8Array[] = [];
    stream.on('data', chunk => {
      received += chunk.length;
      if (received > max) {
        stream.pause();
        reject(new Error('恢复包解压后的文件超过大小上限。'));
      } else {
        chunks.push(chunk);
      }
    }).on('error', reject).on('end', () => {
      const result = new Uint8Array(received);
      let offset = 0;
      for (const chunk of chunks) {
        result.set(chunk, offset);
        offset += chunk.length;
      }
      resolve(result);
    }).resume();
  });
}

function checkZipDirectory(bytes: ArrayBuffer) {
  // JSZip indexes files by name. Check original names before it merges duplicate entries.
  const view = new DataView(bytes);
  let end = view.byteLength - 22;
  const minimum = Math.max(0, end - 0xffff);
  for (; end >= minimum; --end) {
    if (view.getUint32(end, true) === 0x06054b50 && end + 22 + view.getUint16(end + 20, true) === view.byteLength) break;
  }
  const invalid = () => new Error('恢复包目录无效，或包含重复和不受支持的文件路径。');
  if (end < minimum || view.getUint32(end + 4, true) !== 0) throw invalid();
  const count = view.getUint16(end + 10, true);
  let offset = view.getUint32(end + 16, true);
  if (count === 0 || count > 36 || view.getUint16(end + 8, true) !== count
    || offset + view.getUint32(end + 12, true) !== end) throw invalid();
  const names = new Set<string>();
  const decoder = new TextDecoder('utf-8', {fatal: true});
  for (let i = 0; i < count; i++) {
    if (offset + 46 > end || view.getUint32(offset, true) !== 0x02014b50) throw invalid();
    const nameSize = view.getUint16(offset + 28, true);
    const next = offset + 46 + nameSize + view.getUint16(offset + 30, true) + view.getUint16(offset + 32, true);
    if (next > end) throw invalid();
    const name = decoder.decode(new Uint8Array(bytes, offset + 46, nameSize));
    if (!/^(?:manifest\.json|source\/(?:diagram\.drawio|mindmap\.json|whiteboard\.json)?|assets\/(?:[0-9a-f]{64})?)$/.test(name)
      || names.has(name)) throw invalid();
    names.add(name);
    offset = next;
  }
  if (offset !== end) throw invalid();
}

export async function readCanvasImport(file: File): Promise<CanvasImport> {
  if (/\.excalidraw$/i.test(file.name)) {
    if (file.size > 40 * 1024 * 1024) throw new Error('白板原生文件超过 40 MiB。');
    const native = parseWhiteboard(await file.text(), true);
    return {
      canvasType: 'whiteboard', title: file.name.replace(/\.excalidraw$/i, '').slice(0, 200),
      source: canonicalWhiteboard(native), whiteboardFiles: native.files, coverPage: 1, missing: []
    };
  }
  if (file.size > MAX_PACKAGE) throw new Error('恢复包超过 24 MiB。');
  if (!/\.zip$/i.test(file.name)) {
    if (file.size > MAX_SOURCE) throw new Error('画布源文件超过 4 MiB。');
    const canvasType = /\.drawio$/i.test(file.name) ? 'drawio' : /\.json$/i.test(file.name) ? 'mindmap' : undefined;
    if (!canvasType) throw new Error('请选择 .drawio、.json 或 .arte-canvas.zip。');
    return {
      canvasType, title: file.name.replace(/\.(drawio|json)$/i, '').slice(0, 200), source: await file.text(),
      coverPage: 1, missing: []
    };
  }
  const archive = await file.arrayBuffer();
  checkZipDirectory(archive);
  const zip = await JSZip.loadAsync(archive);
  const manifestFile = zip.file('manifest.json');
  if (!manifestFile || Object.keys(zip.files).length > 36) throw new Error('恢复包清单无效。');
  const decoder = new TextDecoder('utf-8', {fatal: true});
  const manifestBytes = await readEntry(manifestFile, 64 * 1024);
  const manifest = JSON.parse(decoder.decode(manifestBytes));
  const {canvasType, source, assets} = manifest;
  if (manifest.format !== 'arte-canvas-recovery' || manifest.version !== (canvasType === 'whiteboard' ? 2 : 1) ||
    !['drawio', 'mindmap', 'whiteboard'].includes(canvasType) || source?.path !== sourcePath(canvasType) ||
    !Array.isArray(assets) || assets.length > 32 || typeof manifest.title !== 'string') {
    throw new Error('恢复包清单无效。');
  }
  const sourceFile = zip.file(source.path);
  if (!sourceFile) throw new Error('恢复包缺少源文件。');
  const bytes = await readEntry(sourceFile, MAX_SOURCE);
  if (bytes.length !== source.size || await canvasDigest(bytes) !== source.sha256) throw new Error('画布源文件校验失败。');
  const allowed = new Set(['manifest.json', source.path, 'source/', 'assets/']);
  let remaining = MAX_PACKAGE - manifestBytes.length - bytes.length;
  let restored = decoder.decode(bytes);
  const files: BinaryFiles = {};
  const missing: CanvasRecoveryAsset[] = [];
  const refs = new Set<string>();
  for (const asset of assets) {
    if (typeof asset?.name !== 'string' || typeof asset.sha256 !== 'string' ||
      !/^[a-f0-9]{64}$/.test(asset.sha256) || typeof asset.present !== 'boolean'
      || typeof asset.ref !== 'string' || (canvasType === 'whiteboard' ? !/^[A-Za-z0-9_-]{1,64}$/.test(asset.ref) : asset.ref.length < 6 || asset.ref.length > 1024) || refs.has(asset.ref)
      || !(canvasType === 'whiteboard' ? ['image/png', 'image/jpeg'] : ['image/png', 'image/jpeg', 'image/gif']).includes(asset.mediaType)
      || !Number.isSafeInteger(asset.size) || asset.size <= 0 || asset.size > MAX_PACKAGE) {
      throw new Error('画布素材清单无效。');
    }
    refs.add(asset.ref);
    const path = `assets/${asset.sha256}`;
    allowed.add(path);
    const entry = zip.file(path);
    if (!asset.present || !entry) missing.push(asset);
    else {
      const data = await readEntry(entry, remaining);
      remaining -= data.length;
      if (data.length !== asset.size || await canvasDigest(data) !== asset.sha256) throw new Error('画布素材校验失败。');
      if (canvasType === 'whiteboard') files[asset.ref] = {
        id: asset.ref, mimeType: asset.mediaType,
        dataURL: await fileDataUrl(new Blob([Uint8Array.from(data)], {type: asset.mediaType})), created: 0
      } as BinaryFiles[string];
      else restored = embeddedAsset(restored, asset, data);
    }
  }
  if (canvasType === 'whiteboard') {
    const declared = parseWhiteboardSource(restored).assets;
    if (declared.length !== assets.length || declared.some(item => !assets.some(asset => asset.ref === item.fileId
      && asset.size === item.size && asset.sha256 === item.sha256 && asset.mediaType === item.mediaType))) throw new Error('白板源文件与素材清单不一致。');
  }
  if (Object.values(zip.files).some(entry => !allowed.has(entry.name) ||
    (!entry.dir && entry.unsafeOriginalName !== undefined && entry.unsafeOriginalName !== entry.name))) {
    throw new Error('恢复包包含不受支持的文件路径。');
  }
  return {
    canvasType,
    title: manifest.title.slice(0, 200),
    source: restored,
    origin: manifest.origin,
    coverPage: Number.isSafeInteger(manifest.coverPage) && manifest.coverPage > 0 ? manifest.coverPage : 1,
    viewPage: Number.isSafeInteger(manifest.view?.page) && manifest.view.page > 0 ? manifest.view.page : undefined,
    viewZoom: typeof manifest.view?.zoom === 'number' && manifest.view.zoom >= 0.05 && manifest.view.zoom <= 8
      ? manifest.view.zoom : undefined,
    missing,
    ...(canvasType === 'whiteboard' ? {whiteboardFiles: files, whiteboardView: manifest.view} : {}),
  };
}
