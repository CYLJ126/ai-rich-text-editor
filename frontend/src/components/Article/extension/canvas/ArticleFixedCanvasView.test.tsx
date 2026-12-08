import {cleanup, render, screen, waitFor} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import {FixedCanvasCard} from './ArticleFixedCanvasView';
import {getCanvas, readCanvasPreview} from '@/services/arte-article/canvas';

vi.mock('@/services/arte-article/canvas', () => ({
  getCanvas: vi.fn(), readCanvasPreview: vi.fn(), readCanvasSource: vi.fn(),
}));
vi.mock('./ArticleCanvasWorkspace', async () => ({
  ArticleCanvasWorkspaceContext: (await import('react')).createContext(null),
}));

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  vi.clearAllMocks();
});

it('文章修订变化时保留画布预览，画布版本变化时重新加载', async () => {
  vi.stubGlobal('IntersectionObserver', undefined);
  vi.stubGlobal('URL', class extends URL {
    static createObjectURL() {
      return 'blob:canvas';
    }

    static revokeObjectURL() {
    }
  });
  vi.mocked(getCanvas).mockResolvedValue({drafts: [], editable: true});
  vi.mocked(readCanvasPreview).mockResolvedValue(new Blob(['preview']));
  const fixed = {
    articleId: 'article', scope: {tenantId: 'tenant', workspaceId: 'workspace'},
    nodeId: 'node', canvasId: 'canvas', canvasVersionId: 'version-1',
    branch: {kind: 'FORMAL' as const, revisionNo: 1},
  };
  const card = (value: typeof fixed) => <FixedCanvasCard fixed={value} title="流程图" type="drawio"/>;
  const view = render(card(fixed));
  const image = await screen.findByRole('img', {name: '流程图'});
  expect(readCanvasPreview).toHaveBeenCalledTimes(1);
  view.rerender(card({...fixed, branch: {...fixed.branch, revisionNo: 2}}));
  expect(screen.getByRole('img', {name: '流程图'})).toBe(image);
  expect(readCanvasPreview).toHaveBeenCalledTimes(1);
  view.rerender(card({...fixed, canvasVersionId: 'version-2', branch: {...fixed.branch, revisionNo: 2}}));
  await waitFor(() => expect(readCanvasPreview).toHaveBeenCalledTimes(2));
  expect(vi.mocked(readCanvasPreview).mock.lastCall?.[0]).toMatchObject({
    canvasVersionId: 'version-2', branch: {revisionNo: 2},
  });
});
