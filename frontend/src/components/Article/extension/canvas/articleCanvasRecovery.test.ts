import JSZip from 'jszip';
import {describe, expect, it} from 'vitest';
import {type CanvasWork, createCanvasRecovery, readCanvasImport} from './articleCanvasRecovery';
import {documentEnvelope, mergeCanvasCommit} from '../../useArticleWritingSession';

const work: CanvasWork = {
  key: 'one',
  editorInstance: 'browser',
  scope: {tenantId: 'team', workspaceId: 'work'},
  articleId: 'article',
  branch: {kind: 'FORMAL', revisionNo: 3},
  position: {
    kind: 'REPLACE',
    nodeId: 'node',
    canvasId: 'canvas',
    previousCanvasVersionId: 'v1',
    nodeDigest: 'a'.repeat(64)
  },
  canvasType: 'mindmap',
  title: '手头工作',
  source: '{"nodeData":{"id":"root","topic":"未同步的新节点"}}',
  coverPage: 1,
  viewPage: 1,
  viewZoom: 1.5,
  updatedAt: 10,
};

describe('文章固定画布', () => {
  it('从恢复包取回最新未同步的源、原块和版本', async () => {
    const blob = await createCanvasRecovery(work);
    const restored = await readCanvasImport(new File([blob], 'sample.arte-canvas.zip'));
    expect(restored).toMatchObject({
      title: work.title, source: work.source, viewPage: 1, viewZoom: 1.5, missing: [],
      origin: {scope: work.scope, articleId: work.articleId, branch: work.branch, targetNode: work.position},
    });
  });

  it('拒绝恢复包中的错误摘要', async () => {
    const blob = await createCanvasRecovery(work);
    const zip = await JSZip.loadAsync(await blob.arrayBuffer());
    zip.file('source/mindmap.json', '{"other":"text"}');
    const wrong = await zip.generateAsync({type: 'uint8array'});
    await expect(readCanvasImport(new File([Uint8Array.from(wrong)], 'sample.arte-canvas.zip'))).rejects.toThrow('源文件校验失败');
  });

  it('拒绝恢复包中契约之外的文件', async () => {
    const blob = await createCanvasRecovery(work);
    const zip = await JSZip.loadAsync(await blob.arrayBuffer());
    zip.file('notes.txt', '备注');
    const archive = await zip.generateAsync({type: 'uint8array'});
    await expect(readCanvasImport(new File([Uint8Array.from(archive)], 'sample.arte-canvas.zip'))).rejects.toThrow('恢复包目录无效');
  });

  it('只合并画布块并保留本地未保存的正文，冲突时保护旧稿', () => {
    const body = {
      type: 'doc', content: [
        {type: 'paragraph', attrs: {nodeId: 'text'}, content: [{type: 'text', text: '尚未保存的文字'}]},
        {type: 'canvasBlock', attrs: {nodeId: 'node', canvasVersionId: 'v1'}},
      ]
    };
    const saved = {
      articleId: 'article', articleVersion: 4, revisionNo: 4, nodeId: 'node', unchanged: false,
      version: {
        canvasId: 'canvas', canvasVersionId: 'v2', canvasType: 'mindmap' as const,
        title: work.title, sourceDigest: 'a'.repeat(64), coverPage: 1, pages: ['图']
      }
    };
    const updated = mergeCanvasCommit(body, saved, work.position)!;
    expect(updated.content?.[0]).toEqual(body.content[0]);
    expect(updated.content?.[1].attrs).toMatchObject({canvasVersionId: 'v2'});
    expect(documentEnvelope(updated).schemaVersion).toBe('article-tiptap-v2');
    expect(mergeCanvasCommit(updated, saved, work.position)).toBeUndefined();
  });
});
