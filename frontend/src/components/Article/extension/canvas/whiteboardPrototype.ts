import type {ExcalidrawElement} from '@excalidraw/excalidraw/element/types';
import type {AppState, BinaryFiles} from '@excalidraw/excalidraw/types';
import type {CanvasEditorView} from './canvasEditorAdapter';

export const WHITEBOARD_LIMITS = {bytes: 4 * 1024 * 1024, elements: 5000, points: 200000, strokePoints: 20000};
const types = new Set(['freedraw', 'line', 'arrow', 'rectangle', 'ellipse', 'diamond', 'text', 'frame']);

/** 第二步的可移植原型文件。图片素材和正式 article 源在第三步接入。 */
export interface WhiteboardNative {
  type: 'excalidraw';
  version: 2;
  source: string;
  elements: readonly ExcalidrawElement[];
  appState: Pick<AppState, 'viewBackgroundColor' | 'gridSize' | 'gridStep' | 'gridModeEnabled'>;
  files: BinaryFiles;
}

export function whiteboardNative(elements: readonly ExcalidrawElement[], state: Partial<AppState>, files: BinaryFiles = {}): WhiteboardNative {
  return {
    type: 'excalidraw',
    version: 2,
    source: 'arte-article-whiteboard-prototype',
    elements: elements.filter(element => !element.isDeleted),
    appState: {
      viewBackgroundColor: state.viewBackgroundColor ?? '#ffffff',
      gridSize: state.gridSize ?? 20, gridStep: state.gridStep ?? 5,
      gridModeEnabled: state.gridModeEnabled ?? false,
    },
    files: Object.fromEntries(elements.filter(element => !element.isDeleted && element.type === 'image' && element.fileId)
      .flatMap(element => element.type === 'image' && element.fileId && files[element.fileId] ? [[element.fileId, files[element.fileId]]] : [])),
  };
}

export const emptyWhiteboard = () => whiteboardNative([], {});

export function validateWhiteboard(value: unknown, allowAssets = false): WhiteboardNative {
  const doc = value as WhiteboardNative;
  if (!doc || doc.type !== 'excalidraw' || doc.version !== 2 || !Array.isArray(doc.elements)) {
    throw new Error('请选择有效的 .excalidraw 白板文件。');
  }
  const state = doc.appState;
  if (state?.viewBackgroundColor !== undefined && (typeof state.viewBackgroundColor !== 'string'
    || state.viewBackgroundColor.length > 128
    || (typeof globalThis.CSS?.supports === 'function' && !globalThis.CSS.supports('color', state.viewBackgroundColor)))) {
    throw new Error('白板 appState.viewBackgroundColor：背景颜色无效。');
  }
  for (const key of ['gridSize', 'gridStep'] as const) {
    if (state?.[key] !== undefined && state[key] !== null && (!Number.isFinite(state[key]) || state[key] <= 0 || state[key] > 1000)) {
      throw new Error(`白板 appState.${key}：网格参数无效。`);
    }
  }
  if (state?.gridModeEnabled !== undefined && typeof state.gridModeEnabled !== 'boolean') {
    throw new Error('白板 appState.gridModeEnabled：须为开关值。');
  }
  if (doc.elements.length > WHITEBOARD_LIMITS.elements) throw new Error('白板超过 5,000 个元素，请拆分后导入。');
  const ids = new Set<string>();
  let points = 0;
  for (const item of doc.elements) {
    if (!item || (!types.has(item.type) && !(allowAssets && item.type === 'image'))) {
      throw new Error(`元素 ${item?.id ?? '未知'}：原型支持笔迹、图形和文字，图片素材将在后续接入。`);
    }
    if (typeof item.id !== 'string' || !item.id || ids.has(item.id)) throw new Error('白板元素 ID 缺失或重复。');
    ids.add(item.id);
    for (const field of ['x', 'y', 'width', 'height', 'angle'] as const) {
      if (!Number.isFinite(item[field]) || Math.abs(item[field]) > 1000000
        || ((field === 'width' || field === 'height') && item[field] < 0)) {
        throw new Error(`元素 ${item.id}：${field} 不是有效的尺寸或坐标。`);
      }
    }
    if (item.type === 'text' && (typeof item.text !== 'string' || item.text.length > 4096)) {
      throw new Error(`元素 ${item.id}：文字不能超过 4,096 字。`);
    }
    if ('points' in item) {
      if (!Array.isArray(item.points) || item.points.length > WHITEBOARD_LIMITS.strokePoints) {
        throw new Error(`元素 ${item.id}：单笔超过 20,000 个点。`);
      }
      points += item.points.length;
      if (points > WHITEBOARD_LIMITS.points) throw new Error('白板累计超过 200,000 个笔迹点，请拆分白板。');
      if (item.points.some((point: readonly number[]) => !Array.isArray(point) || point.length !== 2
        || point.some(coordinate => !Number.isFinite(coordinate) || Math.abs(coordinate) > 1000000))) {
        throw new Error(`元素 ${item.id}：包含无效的笔迹坐标。`);
      }
    }
    if (item.type === 'freedraw' && (!Array.isArray(item.pressures)
      || item.pressures.some((pressure: number) => !Number.isFinite(pressure) || pressure < 0 || pressure > 1))) {
      throw new Error(`元素 ${item.id}：压力值须为 0～1。`);
    }
    if (item.link && !/^https?:\/\//i.test(item.link)) throw new Error(`元素 ${item.id}：仅支持 HTTP／HTTPS 链接。`);
  }
  if (doc.files && Object.keys(doc.files).length && !allowAssets) throw new Error('原型暂不导入图片素材，请移除图片后再导入。');
  if (allowAssets) {
    let assetBytes = 0;
    if (Object.keys(doc.files ?? {}).length > 32) throw new Error('白板图片素材不能超过 32 项。');
    for (const element of doc.elements) {
      if (element.type === 'image' && (!element.fileId || !doc.files?.[element.fileId])) throw new Error(`元素 ${element.id}：缺少图片素材，请补选或移除后再保存。`);
    }
    for (const [id, file] of Object.entries(doc.files ?? {})) {
      if (!/^[A-Za-z0-9_-]{1,64}$/.test(id) || !['image/png', 'image/jpeg'].includes(file.mimeType)
        || !new RegExp(`^data:${file.mimeType};base64,[A-Za-z0-9+/]+={0,2}$`).test(file.dataURL)) throw new Error(`素材 ${id}：仅支持 PNG／JPEG 图片。`);
      const encoded = file.dataURL.slice(file.dataURL.indexOf(',') + 1);
      assetBytes += Math.floor(encoded.length * 3 / 4) - (encoded.endsWith('==') ? 2 : encoded.endsWith('=') ? 1 : 0);
      if (assetBytes > 24 * 1024 * 1024) throw new Error('白板图片素材解码后累计超过 24 MiB。');
    }
  }
  return whiteboardNative(doc.elements, doc.appState ?? {}, doc.files);
}

export function parseWhiteboard(source: string, allowAssets = false): WhiteboardNative {
  if (new TextEncoder().encode(source).length > (allowAssets ? 40 * 1024 * 1024 : WHITEBOARD_LIMITS.bytes)) throw new Error(allowAssets ? '白板原生文件超过 40 MiB。' : '白板源文件超过 4 MiB。');
  let value: unknown;
  try {
    value = JSON.parse(source);
  } catch {
    throw new Error('白板文件不是有效的 JSON，请检查文件是否完整。');
  }
  return validateWhiteboard(value, allowAssets);
}

export interface WhiteboardLocalDraft {
  document: WhiteboardNative;
  view: CanvasEditorView;
  savedAt: number;
}

/** 与正式画布草稿分库，原型不会混入服务端提交队列。 */
export async function whiteboardDraft(key: string, value?: WhiteboardLocalDraft): Promise<WhiteboardLocalDraft | undefined> {
  const db = await new Promise<IDBDatabase>((resolve, reject) => {
    const request = indexedDB.open('arte-article-whiteboard-prototype', 1);
    request.onupgradeneeded = () => request.result.createObjectStore('work');
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
    request.onblocked = () => reject(new Error('本机草稿库正在更新，请关闭其他白板页面后重试。'));
  });
  try {
    return await new Promise((resolve, reject) => {
      const transaction = db.transaction('work', value ? 'readwrite' : 'readonly');
      const store = transaction.objectStore('work');
      const request = value ? store.put(value, key) : store.get(key);
      transaction.oncomplete = () => resolve(value ?? request.result);
      transaction.onabort = () => reject(transaction.error ?? new Error('本机草稿写入失败'));
      transaction.onerror = () => reject(transaction.error ?? request.error);
    });
  } finally {
    db.close();
  }
}

export function whiteboardPrototypeKey(subjectId: string, tenantId: string, workspaceId: string, articleId: string, draftId?: string) {
  return JSON.stringify([subjectId, tenantId, workspaceId, articleId, draftId ?? 'FORMAL']);
}
