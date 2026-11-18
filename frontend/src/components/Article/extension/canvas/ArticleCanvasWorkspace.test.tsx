import {act, cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {useArticleCanvasWorkspace} from './ArticleCanvasWorkspace';
import type {CanvasWork} from './articleCanvasRecovery';
import {canvasWorkKey, persistCanvasWork, removeCanvasWork} from './articleCanvasRecovery';
import {commitCanvas, getCanvas, syncCanvasDraft} from '@/services/arte-article/canvas';
import type {CanvasAiAdoption} from '@/services/arte-article/canvasAi';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/arte-ai/request', () => ({
  currentAiCredential: () => 'account', AiApiError: class extends Error {
    httpStatus = 0;
  }
}));
const store = vi.hoisted(() => new Map<string, CanvasWork>());
const snapshots = vi.hoisted(() => vi.fn());
const adoptedSource = vi.hoisted(() => '<mxfile><diagram id="new" name="新图"><mxGraphModel><root><mxCell id="0"/><mxCell id="1" parent="0"/></root></mxGraphModel></diagram></mxfile>');
vi.mock('./ArticleCanvasAiPanel', () => ({
  ArticleCanvasAiPanel: ({apply}: { apply: (value: CanvasAiAdoption) => Promise<void> }) => <button
    onClick={() => void apply({
      adoptionId: 'adoption', threadVersion: 3, canvasDraftId: 'draft', canvasDraftVersion: 2,
      sourceDigest: 'digest', source: adoptedSource, editorInstance: 'local', undoAvailable: true,
    })}>采纳测试图</button>,
}));
vi.mock('./articleCanvasRecovery', async original => ({
  ...await original<typeof import('./articleCanvasRecovery')>(),
  canvasEditorLease: vi.fn(async () => true),
  localCanvasWork: vi.fn(async () => [...store.values()]),
  persistCanvasWork: vi.fn(async (value: CanvasWork) => {
    store.set(value.key, JSON.parse(JSON.stringify(value)));
  }),
  removeCanvasWork: vi.fn(async (key: string) => {
    store.delete(key);
  }),
}));
vi.mock('@/services/arte-article/canvas', async original => ({
  ...await original<typeof import('@/services/arte-article/canvas')>(), getCanvas: vi.fn(),
  commitCanvas: vi.fn(),
  syncCanvasDraft: vi.fn(async () => ({
    value: {
      canvasDraftId: 'synced',
      canvasDraftVersion: 1,
      sourceDigest: 'digest',
      updatedAt: ''
    }
  })),
}));
vi.mock('./ArticleNativeCanvas', async original => {
  const {forwardRef, useImperativeHandle, useRef, useState} = await import('react');
  const actual = await original<typeof import('./ArticleNativeCanvas')>();
  return {
    emptyMindMap: '{}', emptyDiagram: '', drawioPages: actual.drawioPages, canvasPng: vi.fn(),
    ArticleNativeCanvas: forwardRef(({source, onChange, page, zoom}: {
      source: string;
      onChange: (source: string) => void;
      page?: number; zoom?: number;
    }, ref) => {
      const current = useRef(source);
      const edits = useRef(0);
      const [display, setDisplay] = useState(source);
      useImperativeHandle(ref, () => ({
        snapshot: async () => {
          snapshots();
          return current.current;
        }
      }));
      return <div><p data-testid="canvas-source" data-page={page} data-zoom={zoom}>{display}</p>
        <button onClick={() => {
          current.current = JSON.stringify({topic: `当前未提交修改 ${++edits.current}`});
          setDisplay(current.current);
          onChange(current.current);
        }}>修改画布
        </button>
      </div>;
    }),
  };
});
const target = {scope: {tenantId: 'tenant', workspaceId: 'workspace'}, articleId: 'article'};
const branch = {kind: 'FORMAL' as const, revisionNo: 1};
const position = {kind: 'REPLACE' as const, nodeId: 'canvas-node', nodeDigest: 'node-digest'};
const source = (value: string) => ({
  canvasType: 'mindmap' as const,
  title: value,
  source: JSON.stringify({topic: value}),
  sourceDigest: 'digest',
  coverPage: 1
});
const remote = {
  receipt: {canvasDraftId: 'remote', canvasDraftVersion: 3, sourceDigest: 'digest', updatedAt: '2026-11-18T06:00:00Z'},
  targetNode: position, baseRevision: 1, title: '远程草稿', canvasType: 'mindmap' as const
};
const local: CanvasWork = {
  ...target, branch, position, key: canvasWorkKey('owner', target, branch, 'local'), editorInstance: 'local',
  title: '本机草稿', source: source('本机草稿').source, canvasType: 'mindmap', coverPage: 1, updatedAt: Date.now()
};

function Harness({aiEnabled = false}: { aiEnabled?: boolean }) {
  const canvas = useArticleCanvasWorkspace({
    editor: null, enabled: true, aiEnabled, editable: true, subjectId: 'owner', target, branch, articleVersion: 1,
    reserve: () => () => {
    }, applied: async () => true
  });
  return <>
    <button onClick={() => canvas.context.open('canvas-node')}>编辑现有画布</button>
    {canvas.ui}</>;
}

beforeEach(() => {
  vi.clearAllMocks();
  store.clear();
  store.set(local.key, {...local});
  store.set('other-node', {
    ...local,
    key: 'other-node',
    position: {...position, nodeId: 'other'},
    title: '其他节点草稿'
  });
  store.set('other-space', {
    ...local,
    key: 'other-space',
    scope: {...target.scope, workspaceId: 'other'},
    title: '其他空间草稿'
  });
  vi.mocked(getCanvas).mockImplementation(async value => value.canvasDraftId
    ? {
      editable: true,
      source: source('远程草稿'),
      draft: remote,
      targetNode: position,
      draftEditorInstance: 'remote-editor',
      drafts: []
    }
    : {editable: true, source: source('文章版本'), targetNode: position, drafts: [remote]});
});
afterEach(() => {
  cleanup();
  vi.mocked(persistCanvasWork).mockClear();
});

async function open() {
  render(<Harness/>);
  fireEvent.click(screen.getByText('编辑现有画布'));
  await screen.findByText(source('文章版本').source);
  await waitFor(() => expect(screen.getByRole('combobox', {name: '草稿版本'})).toBeEnabled());
}

async function choose(label: RegExp | string) {
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '草稿版本'}));
  const option = await screen.findByText(label, {selector: '.ant-select-item-option-content'});
  fireEvent.click(option);
}

it('编辑直接进入文章版本，选择器位于导入前，仅显示当前画布和空间的草稿', async () => {
  await open();
  expect(screen.queryByText('画布草稿', {selector: '.ant-modal-title'})).not.toBeInTheDocument();
  const picker = screen.getByRole('combobox', {name: '草稿版本'});
  expect(picker.compareDocumentPosition(screen.getByText('导入恢复副本')) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  fireEvent.mouseDown(picker);
  await screen.findByText(/本机草稿.*本机/, {selector: '.ant-select-item-option-content'});
  expect(screen.queryByText(/其他节点草稿|其他空间草稿/)).not.toBeInTheDocument();
});

it('Draw.io 复用全屏分栏工作区，去除标题和底部操作栏', async () => {
  vi.mocked(getCanvas).mockResolvedValueOnce({
    editable: true,
    source: {canvasType: 'drawio', title: '流程图', source: '<mxGraphModel/>', sourceDigest: 'digest', coverPage: 1},
    targetNode: position,
    drafts: [],
  });
  render(<Harness/>);
  fireEvent.click(screen.getByText('编辑现有画布'));
  await screen.findByText('<mxGraphModel/>');
  const workspace = document.querySelector('.article-canvas-workspace-fullscreen')!;
  expect(workspace.querySelector('.ant-modal-title')).toBeNull();
  expect(workspace.querySelector('.ant-modal-footer')).toBeNull();
  expect(workspace.querySelector('.ant-splitter')).not.toBeNull();
  const toolbar = workspace.querySelector('.article-canvas-workspace-toolbar')!;
  expect([...toolbar.querySelectorAll('button')].map(button => button.textContent)).toEqual(expect.arrayContaining([
    '下载当前源文件', '下载恢复副本', '保存并返回文章',
  ]));
});

it('采纳 Draw.io 新图清除旧缩放和页码，刷新页列表并保存可读视图', async () => {
  const oldSource = adoptedSource.replace('</mxfile>', '<diagram id="second" name="第二页"><mxGraphModel><root/></mxGraphModel></diagram></mxfile>');
  store.set(local.key, {...local, canvasType: 'drawio', source: oldSource, viewZoom: 0.25, viewPage: 2, coverPage: 2});
  vi.mocked(getCanvas).mockResolvedValue({
    editable: true, source: {
      canvasType: 'drawio', title: '流程图', source: oldSource,
      sourceDigest: 'digest', coverPage: 2
    }, targetNode: position, drafts: []
  });
  render(<Harness aiEnabled/>);
  fireEvent.click(screen.getByText('编辑现有画布'));
  await screen.findByText(oldSource);
  await waitFor(() => expect(screen.getByRole('combobox', {name: '草稿版本'})).toBeEnabled());
  await choose(/本机草稿.*本机/);
  await waitFor(() => expect(screen.getByTestId('canvas-source')).toHaveAttribute('data-zoom', '0.25'));
  await waitFor(() => expect(screen.getByRole('combobox', {name: '草稿版本'})).toBeEnabled());
  fireEvent.click(screen.getByText('采纳测试图'));
  await waitFor(() => expect(screen.getByTestId('canvas-source')).toHaveTextContent(adoptedSource));
  expect(screen.getByTestId('canvas-source')).toHaveAttribute('data-zoom', '1');
  expect(screen.getByTestId('canvas-source')).toHaveAttribute('data-page', '1');
  expect(screen.queryByRole('combobox', {name: '正文封面页'})).toBeNull();
  expect(store.get(local.key)).toMatchObject({source: adoptedSource, viewZoom: 1, viewPage: 1, coverPage: 1});
});
it('切换本机草稿前保留当前修改，切回文章版本时不覆盖草稿', async () => {
  await open();
  fireEvent.click(screen.getByText('修改画布'));
  await choose(/本机草稿.*本机/);
  await waitFor(() => expect(screen.getByTestId('canvas-source')).toHaveTextContent('本机草稿'));
  expect([...store.values()].some(value => value.source.includes('当前未提交修改'))).toBe(true);
  fireEvent.click(screen.getByText('修改画布'));
  await choose('文章中的版本');
  await waitFor(() => expect(screen.getByTestId('canvas-source')).toHaveTextContent('文章版本'));
  expect(store.get(local.key)?.source).toContain('当前未提交修改');
});
it('选择已同步草稿时按原草稿 ID 读取，不改变文章版本', async () => {
  await open();
  await choose(/远程草稿.*已同步 v3/);
  await waitFor(() => expect(screen.getByTestId('canvas-source')).toHaveTextContent('远程草稿'));
  expect(getCanvas).toHaveBeenCalledWith(expect.objectContaining({canvasDraftId: 'remote'}));
});
it('目标草稿读取失败时保留原编辑现场及本机副本', async () => {
  await open();
  fireEvent.click(screen.getByText('修改画布'));
  const original = vi.mocked(getCanvas).getMockImplementation()!;
  vi.mocked(getCanvas).mockImplementation(async value => {
    if (value.canvasDraftId) throw new Error('目标草稿不可用');
    return original(value);
  });
  await choose(/远程草稿.*已同步 v3/);
  await screen.findByText(/未切换草稿.*目标草稿不可用/);
  expect(screen.getByTestId('canvas-source')).toHaveTextContent('当前未提交修改');
  expect([...store.values()].some(value => value.source.includes('当前未提交修改'))).toBe(true);
  fireEvent.click(screen.getByText('修改画布'));
  await waitFor(() => expect([...store.values()].some(value => value.source.includes('当前未提交修改 2'))).toBe(true));
});
it('本机保留失败时禁止切换，不读取目标草稿', async () => {
  await open();
  vi.mocked(persistCanvasWork).mockRejectedValueOnce(new Error('存储空间不足'));
  await choose(/远程草稿.*已同步 v3/);
  await screen.findByText(/未切换草稿.*存储空间不足/);
  expect(screen.getByTestId('canvas-source')).toHaveTextContent('文章版本');
  expect(vi.mocked(getCanvas).mock.calls.some(([value]) => value.canvasDraftId)).toBe(false);
});

async function openLocal() {
  await open();
  await choose(/本机草稿.*本机/);
  await waitFor(() => expect(screen.getByTestId('canvas-source')).toHaveTextContent('本机草稿'));
  await waitFor(() => expect(screen.getByRole('combobox', {name: '草稿版本'})).toBeEnabled());
}

async function requestExit() {
  fireEvent.click(document.querySelector('.article-canvas-workspace-fullscreen .ant-modal-close')!);
  await screen.findByText('保留当前画布修改？');
  fireEvent.click(screen.getByRole('button', {name: '不保存并退出'}));
}

it('不保存退出只清理当前本机草稿，不采集、同步或提交正文', async () => {
  await openLocal();
  fireEvent.click(screen.getByText('修改画布'));
  snapshots.mockClear();
  await requestExit();
  await waitFor(() => expect(document.querySelector('.article-canvas-workspace-fullscreen')).toBeNull());
  expect(removeCanvasWork).toHaveBeenCalledWith(local.key);
  expect(store.has(local.key)).toBe(false);
  expect(store.has('other-node')).toBe(true);
  expect(store.has('other-space')).toBe(true);
  expect(snapshots).not.toHaveBeenCalled();
  await new Promise(resolve => setTimeout(resolve, 300));
  expect(store.has(local.key)).toBe(false);
  expect(syncCanvasDraft).not.toHaveBeenCalled();
  expect(commitCanvas).not.toHaveBeenCalled();
});

it('退出等待已开始的本机写入完成后清理，延迟写入不会恢复已丢弃草稿', async () => {
  await openLocal();
  let finish!: () => void;
  const pending = new Promise<void>(resolve => {
    finish = resolve;
  });
  vi.mocked(persistCanvasWork).mockImplementationOnce(async value => {
    await pending;
    store.set(value.key, {...value});
    return value.key;
  });
  vi.mocked(persistCanvasWork).mockClear();
  fireEvent.click(screen.getByText('修改画布'));
  await waitFor(() => expect(persistCanvasWork).toHaveBeenCalled());
  await requestExit();
  expect(removeCanvasWork).not.toHaveBeenCalled();
  await act(async () => {
    finish();
    await pending;
  });
  await waitFor(() => expect(document.querySelector('.article-canvas-workspace-fullscreen')).toBeNull());
  expect(store.has(local.key)).toBe(false);
  expect(commitCanvas).not.toHaveBeenCalled();
});

it('不等待已发出的远程同步，远程回执返回后不重建本机暂存', async () => {
  await openLocal();
  let finish!: (value: Awaited<ReturnType<typeof syncCanvasDraft>>) => void;
  const pending = new Promise<Awaited<ReturnType<typeof syncCanvasDraft>>>(resolve => {
    finish = resolve;
  });
  vi.mocked(syncCanvasDraft).mockReturnValueOnce(pending);
  fireEvent.click(screen.getByText('修改画布'));
  await waitFor(() => expect(syncCanvasDraft).toHaveBeenCalledTimes(1), {timeout: 4000});
  await requestExit();
  await waitFor(() => expect(document.querySelector('.article-canvas-workspace-fullscreen')).toBeNull());
  expect(store.has(local.key)).toBe(false);
  await act(async () => {
    finish({value: remote.receipt} as Awaited<ReturnType<typeof syncCanvasDraft>>);
    await pending;
  });
  expect(store.has(local.key)).toBe(false);
  expect(syncCanvasDraft).toHaveBeenCalledTimes(1);
  expect(commitCanvas).not.toHaveBeenCalled();
}, 10000);

it('本机清理失败时保留编辑器，提示原因并支持再次退出', async () => {
  await openLocal();
  fireEvent.click(screen.getByText('修改画布'));
  vi.mocked(removeCanvasWork).mockRejectedValueOnce(new Error('本机存储不可用'));
  await requestExit();
  await screen.findByText(/未能清理本机草稿.*本机存储不可用/);
  expect(document.querySelector('.article-canvas-workspace-fullscreen')).not.toBeNull();
  expect(store.has(local.key)).toBe(true);
  fireEvent.click(await screen.findByRole('button', {name: /不保存并退出/}));
  await waitFor(() => expect(document.querySelector('.article-canvas-workspace-fullscreen')).toBeNull());
  expect(store.has(local.key)).toBe(false);
});
