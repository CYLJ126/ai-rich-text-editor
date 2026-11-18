import type {BinaryFiles} from '@excalidraw/excalidraw/types';
import type {ArticleScope} from '@/services/arte-article/contract';
import {uploadAttachment} from '@/services/arte-article/collaboration';
import {articleSha256} from '@/services/arte-article/browserCrypto';
import {validateWhiteboard, whiteboardNative, type WhiteboardNative} from './whiteboardPrototype';

export interface WhiteboardAsset {
  fileId: string;
  attachmentId: string;
  mediaType: string;
  size: number;
  sha256: string
}

export interface WhiteboardSource {
  format: 'arte-whiteboard-v1';
  scene: Pick<WhiteboardNative, 'type' | 'elements' | 'appState'>;
  assets: WhiteboardAsset[];
}

function ordered(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(ordered);
  if (value && typeof value === 'object') return Object.fromEntries(Object.entries(value).sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0).map(([key, child]) => [key, ordered(child)]));
  return value;
}

export function canonicalWhiteboard(document: WhiteboardNative, assets: WhiteboardAsset[] = []) {
  const {type, elements, appState} = document;
  const source = JSON.stringify(ordered({format: 'arte-whiteboard-v1', scene: {type, elements, appState}, assets}));
  if (new TextEncoder().encode(source).length > 4 * 1024 * 1024) throw new Error('白板结构超过 4 MiB，请拆分后保存。');
  return source;
}

export function parseWhiteboardSource(source: string): WhiteboardSource {
  const value = JSON.parse(source) as WhiteboardSource;
  if (value?.format !== 'arte-whiteboard-v1' || value.scene?.type !== 'excalidraw' || !Array.isArray(value.scene.elements)
    || !Array.isArray(value.assets) || value.assets.length > 32) throw new Error('白板源文件格式无效。');
  return value;
}

export function fileDataUrl(blob: Blob): Promise<string> {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result as string);
    reader.onerror = () => reject(new Error('无法读取白板图片。'));
    reader.readAsDataURL(blob);
  });
}

export async function hydrateWhiteboard(source: string, cached: BinaryFiles, read: (asset: WhiteboardAsset) => Promise<Blob>): Promise<WhiteboardNative> {
  const value = parseWhiteboardSource(source);
  const files: BinaryFiles = {};
  for (const asset of value.assets) {
    let file: BinaryFiles[string] | undefined = cached[asset.fileId];
    if (file) {
      const blob = await (await fetch(file.dataURL)).blob();
      if (blob.size !== asset.size || await articleSha256(await blob.arrayBuffer()) !== asset.sha256) file = undefined;
    }
    if (!file) {
      const blob = await read(asset);
      if (blob.size !== asset.size || await articleSha256(await blob.arrayBuffer()) !== asset.sha256) throw new Error(`图片 ${asset.fileId} 摘要不匹配。`);
      file = {
        id: asset.fileId,
        mimeType: asset.mediaType,
        dataURL: await fileDataUrl(blob),
        created: 0
      } as BinaryFiles[string];
    }
    files[asset.fileId] = file;
  }
  return validateWhiteboard({...value.scene, version: 2, source: 'arte-article', files}, true);
}

export type WhiteboardAssetCache = Map<string, { dataURL: string; asset: WhiteboardAsset }>;

export async function uploadWhiteboard(scope: ArticleScope, document: WhiteboardNative, prior: WhiteboardAsset[] = [], cache?: WhiteboardAssetCache): Promise<string> {
  const native = validateWhiteboard(document, true);
  if (cache) for (const id of cache.keys()) {
    if (!native.files[id]) cache.delete(id);
  }
  const assets: WhiteboardAsset[] = [];
  let size = 0;
  for (const [id, file] of Object.entries(native.files)) {
    const cached = cache?.get(id);
    if (cached?.dataURL === file.dataURL) {
      assets.push(cached.asset);
      size += cached.asset.size;
      continue;
    }
    const response = await fetch(file.dataURL);
    const blob = await response.blob();
    size += blob.size;
    if (size > 24 * 1024 * 1024) throw new Error('白板素材累计超过 24 MiB。');
    const sha256 = await articleSha256(await blob.arrayBuffer());
    const existing = prior.find(asset => asset.fileId === id && asset.sha256 === sha256);
    if (existing) {
      assets.push(existing);
      cache?.set(id, {dataURL: file.dataURL, asset: existing});
      continue;
    }
    const attachment = await uploadAttachment(scope, new File([blob], `whiteboard-${id}.${file.mimeType === 'image/png' ? 'png' : 'jpg'}`, {type: file.mimeType}));
    const asset = {fileId: id, attachmentId: attachment.id, mediaType: file.mimeType, size: blob.size, sha256};
    assets.push(asset);
    cache?.set(id, {dataURL: file.dataURL, asset});
  }
  if (size > 24 * 1024 * 1024) throw new Error('白板素材累计超过 24 MiB。');
  return canonicalWhiteboard(whiteboardNative(native.elements, native.appState, native.files), assets);
}
