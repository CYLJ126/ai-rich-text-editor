import {describe, expect, it, vi} from 'vitest';
import {canonicalWhiteboard, hydrateWhiteboard, uploadWhiteboard, type WhiteboardAssetCache} from './whiteboardSource';
import type {WhiteboardNative} from './whiteboardPrototype';
import {emptyWhiteboard} from './whiteboardPrototype';
import {uploadAttachment} from '@/services/arte-article/collaboration';
import {type CanvasWork, createCanvasRecovery, readCanvasImport} from './articleCanvasRecovery';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/arte-article/collaboration', () => ({uploadAttachment: vi.fn(async () => ({id: 'private-image'}))}));
const scope = {tenantId: 't', workspaceId: 'w'};

function native(): WhiteboardNative {
  return {
    ...emptyWhiteboard(),
    elements: [{
      id: 'image-1',
      type: 'image',
      fileId: 'file-1',
      x: 1,
      y: 1,
      width: 1,
      height: 1,
      angle: 0,
      isDeleted: false
    }] as unknown as WhiteboardNative['elements'],
    files: {
      'file-1': {
        id: 'file-1',
        mimeType: 'image/png',
        dataURL: 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/l9sAAAAASUVORK5CYII=',
        created: 0
      }
    } as unknown as WhiteboardNative['files']
  };
}

describe('白板正式源和恢复包', () => {
  it('在上传和 SDK 渲染前拒绝解码后超限的图片，源文件传输限额不放宽素材预算', async () => {
    vi.mocked(uploadAttachment).mockClear();
    const document = native();
    document.files['file-1'] = {
      ...document.files['file-1'],
      dataURL: ('data:image/png;base64,' + 'A'.repeat(34 * 1024 * 1024)) as typeof document.files[string]['dataURL']
    };
    await expect(uploadWhiteboard(scope, document)).rejects.toThrow('解码后累计超过 24 MiB');
    expect(uploadAttachment).not.toHaveBeenCalled();
  });
  it('素材上传到 article 附件，规范源只保留引用，同一文件不重复上传', async () => {
    vi.mocked(uploadAttachment).mockClear();
    const cache: WhiteboardAssetCache = new Map();
    const first = await uploadWhiteboard(scope, native(), [], cache);
    const data = JSON.parse(first);
    expect(data.format).toBe('arte-whiteboard-v1');
    expect(data.assets[0]).toMatchObject({fileId: 'file-1', attachmentId: 'private-image', mediaType: 'image/png'});
    expect(first).not.toContain('dataURL');
    expect(await uploadWhiteboard(scope, native(), data.assets, cache)).toBe(first);
    expect(uploadAttachment).toHaveBeenCalledOnce();
    expect((await hydrateWhiteboard(first, native().files, async () => {
      throw new Error('不应重复读取');
    })).elements).toEqual(native().elements);
  });

  it('v2 包可取回图片、视口与笔迹，v1 包读取继续兼容', async () => {
    const source = await uploadWhiteboard(scope, native());
    const work: CanvasWork = {
      key: 'wb', scope, articleId: 'article', branch: {kind: 'FORMAL', revisionNo: 1},
      editorInstance: 'instance', position: {kind: 'INSERT_EMPTY'}, canvasType: 'whiteboard', title: '白板', source,
      coverPage: 1, whiteboardFiles: native().files, whiteboardView: {zoom: 0.5, panX: 13, panY: 24}, updatedAt: 0
    };
    const restored = await readCanvasImport(new File([await createCanvasRecovery(work)], 'whiteboard.zip'));
    expect(restored.canvasType).toBe('whiteboard');
    expect(restored.whiteboardFiles?.['file-1'].dataURL).toBe(native().files['file-1'].dataURL);
    expect(restored.whiteboardView).toEqual(work.whiteboardView);
    expect(restored.missing).toEqual([]);
    expect(canonicalWhiteboard(emptyWhiteboard())).not.toContain('panX');
  });
});
