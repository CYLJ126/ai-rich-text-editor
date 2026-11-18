import {act, cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import type {NodeViewProps, ReactNodeViewProps} from '@tiptap/react';
import type {PropsWithChildren} from 'react';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {ArticleCanvasContext} from './LazyCanvasBlockView';
import {CanvasBlockView} from './canvas-block-view';
import {ArticleFixedCanvasView} from './ArticleFixedCanvasView';
import {ArticleCanvasWorkspaceContext} from './ArticleCanvasWorkspace';

const mind = vi.hoisted(() => ({
  init: vi.fn(), destroy: vi.fn(), exportSvg: vi.fn(),
}));

vi.mock('mind-elixir', () => ({
  default: class {
    init = mind.init;
    destroy = mind.destroy;
    exportSvg = mind.exportSvg;
  },
  THEME: {}, SIDE: 2,
}));
vi.mock('@tiptap/react', () => ({
  NodeViewWrapper: ({children}: PropsWithChildren) => <div>{children}</div>,
}));
vi.mock('@/utils/i18n', () => ({i18nText: (key: string) => key}));
vi.mock('@/contexts/ThemeContext', () => ({useThemeContext: () => ({isDark: false})}));
vi.mock('@/components/Article/stores/editorStore', () => ({
  useEditorStore: (selector: (state: { operationMode: string }) => unknown) => selector({operationMode: 'edit'}),
}));
vi.mock('@/components/Article/stores/articleInfoStore', () => ({
  useArticleInfoStore: (selector: (state: object) => unknown) => selector({saveArticle: vi.fn()}),
}));
vi.mock('@/services/upload', () => ({
  deleteUploadedFile: vi.fn(), readUploadedText: vi.fn(), uploadFile: vi.fn(), uploadImage: vi.fn(),
}));
vi.mock('./canvas-ai-dialog', () => ({CanvasAiDialog: () => null}));
vi.mock('./mindmap-editor', () => ({MindMapEditor: () => null}));
vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('./articleCanvasRecovery', () => ({saveCanvasFile: vi.fn()}));
vi.mock('./ArticleCanvasWorkspace', async () => ({
  ArticleCanvasWorkspaceContext: (await import('react')).createContext(null),
}));

const data = (topic: string) => btoa(unescape(encodeURIComponent(JSON.stringify({nodeData: {id: 'root', topic}}))));
const update = vi.fn();

function props(source: string, canvasType: 'mindmap' | 'drawio' = 'mindmap'): ReactNodeViewProps {
  return {
    node: {
      attrs: {
        canvasType,
        title: canvasType === 'drawio' ? '已保存的流程图' : '已保存的导图',
        data: source,
        preview: '',
        schemaVersion: 4
      }
    },
    editor: {isEditable: true, isDestroyed: false, chain: update}, getPos: () => 0,
  } as unknown as ReactNodeViewProps;
}

function view(source: string, editable = true, canvasType: 'mindmap' | 'drawio' = 'mindmap') {
  return <ArticleCanvasContext.Provider value={{editable}}>
    <CanvasBlockView {...props(source, canvasType)}/>
  </ArticleCanvasContext.Provider>;
}

const svg = (topic: string) => new Blob([
  `<svg xmlns="http://www.w3.org/2000/svg" width="320" height="160"><text>${topic}</text></svg>`,
], {type: 'image/svg+xml'});

beforeEach(() => {
  vi.spyOn(HTMLIFrameElement.prototype, 'src', 'set').mockImplementation(function (this: HTMLIFrameElement) {
    this.setAttribute('src', 'about:blank');
  });
  vi.stubGlobal('IntersectionObserver', undefined);
  mind.init.mockReset();
  mind.exportSvg.mockReset().mockImplementation(() => svg('中心主题'));
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  vi.useRealTimers();
  Reflect.deleteProperty(document, 'fullscreenElement');
  Reflect.deleteProperty(document, 'exitFullscreen');
});

const drawio = '<mxGraphModel><root><mxCell id="0"/><mxCell id="1" parent="0"/></root></mxGraphModel>';

function drawioMessage(frame: HTMLIFrameElement, value: object, origin = window.location.origin, source = frame.contentWindow) {
  window.dispatchEvent(new MessageEvent('message', {origin, source, data: JSON.stringify(value)}));
}

describe('开启新版画布后的存量节点兼容', () => {
  function legacy(source: string, kind: 'mindmap' | 'drawio', editable = true, partial = false) {
    const open = vi.fn();
    const nodeProps = props(source, kind);
    const node = {
      ...nodeProps.node,
      attrs: {...nodeProps.node.attrs, nodeId: 'legacy-node', ...(partial ? {canvasId: 'fixed-canvas'} : {})}
    };
    const element = <ArticleCanvasWorkspaceContext.Provider value={{
      enabled: true, editable,
      location: {
        scope: {tenantId: 'tenant', workspaceId: 'workspace'},
        articleId: 'article',
        branch: {kind: 'FORMAL', revisionNo: 1}
      },
      open, retry: vi.fn(), copy: vi.fn()
    }}>
      <ArticleCanvasContext.Provider value={{editable}}>
        <ArticleFixedCanvasView {...({...nodeProps, node} as unknown as NodeViewProps)}/>
      </ArticleCanvasContext.Provider>
    </ArticleCanvasWorkspaceContext.Provider>;
    return {element, open};
  }

  it.each([true, false])('旧思维导图在新版开启后仍显示预览，刷新重开保留源，编辑权=%s', async editable => {
    for (let attempt = 0; attempt < 2; attempt++) {
      const fixture = legacy(data('已有导图'), 'mindmap', editable);
      const page = render(fixture.element);
      const image = await screen.findByRole('img', {name: '已保存的导图'});
      expect(image.getAttribute('src')).toContain('data:image/svg+xml');
      expect(screen.queryByText('编辑画布')).not.toBeInTheDocument();
      const edit = screen.queryByRole('button', {name: 'app.article.canvas.canvasblockview.0f778d3c'});
      if (editable) {
        fireEvent.click(edit!);
        expect(fixture.open).toHaveBeenCalledWith('legacy-node');
      } else {
        expect(edit).not.toBeInTheDocument();
        expect(fixture.open).not.toHaveBeenCalled();
      }
      expect(update).not.toHaveBeenCalled();
      page.unmount();
    }
  });

  it('旧 Draw.io 继续使用已保存 XML 生成预览，编辑进入新版工作区', async () => {
    const fixture = legacy(btoa(drawio), 'drawio');
    render(fixture.element);
    const frame = await screen.findByTitle('Draw.io 预览渲染') as HTMLIFrameElement;
    vi.spyOn(frame.contentWindow!, 'postMessage').mockImplementation(() => undefined);
    act(() => {
      drawioMessage(frame, {event: 'init'});
      drawioMessage(frame, {event: 'load'});
      drawioMessage(frame, {
        event: 'export',
        data: '<svg xmlns="http://www.w3.org/2000/svg" width="80" height="40"><text>已有流程图</text></svg>'
      });
    });
    expect(await screen.findByRole('img', {name: '已保存的流程图'})).toBeVisible();
    fireEvent.click(screen.getByRole('button', {name: 'app.article.canvas.canvasblockview.0f778d3c'}));
    expect(fixture.open).toHaveBeenCalledWith('legacy-node');
    expect(update).not.toHaveBeenCalled();
  });

  it('不把缺少版本标识的固定节点降级为旧内嵌源预览', () => {
    render(legacy(data('不能绕过固定版本读取'), 'mindmap', true, true).element);
    expect(screen.getByText('编辑画布')).toBeVisible();
    expect(mind.init).not.toHaveBeenCalled();
    expect(screen.queryByRole('img')).not.toBeInTheDocument();
  });
});

describe('已保存的内嵌文章 Draw.io 预览', () => {
  it('刷新重开及只读查看时从已保存 XML 生成预览，验证消息来源并释放 iframe', async () => {
    for (const editable of [true, false]) {
      const page = render(view(btoa(drawio), editable, 'drawio'));
      const frame = await screen.findByTitle('Draw.io 预览渲染') as HTMLIFrameElement;
      const post = vi.spyOn(frame.contentWindow!, 'postMessage').mockImplementation(() => undefined);
      act(() => drawioMessage(frame, {event: 'init'}, 'https://untrusted.example'));
      act(() => drawioMessage(frame, {event: 'init'}, window.location.origin, window));
      expect(post).not.toHaveBeenCalled();
      act(() => drawioMessage(frame, {event: 'init'}));
      expect(post).toHaveBeenCalledWith(JSON.stringify({
        action: 'load',
        xml: drawio,
        readOnly: true,
        autosave: 0
      }), window.location.origin);
      act(() => drawioMessage(frame, {event: 'load'}));
      expect(post).toHaveBeenLastCalledWith(expect.stringContaining('"format":"svg"'), window.location.origin);
      act(() => drawioMessage(frame, {
        event: 'export',
        data: '<svg xmlns="http://www.w3.org/2000/svg" width="320" height="160"><text>流程图</text></svg>'
      }));
      const image = await screen.findByRole('img', {name: '已保存的流程图'});
      expect(decodeURIComponent(image.getAttribute('src')!)).toContain('流程图');
      expect(frame.isConnected).toBe(false);
      page.unmount();
    }
    expect(update).not.toHaveBeenCalled();
  });

  it('源数据改变后忽略旧 iframe 的预览消息', async () => {
    const page = render(view(btoa(drawio), true, 'drawio'));
    const previous = await screen.findByTitle('Draw.io 预览渲染') as HTMLIFrameElement;
    const oldWindow = previous.contentWindow;
    page.rerender(view(btoa(drawio.replace('<root>', '<root>\n')), true, 'drawio'));
    const current = await screen.findByTitle('Draw.io 预览渲染') as HTMLIFrameElement;
    vi.spyOn(current.contentWindow!, 'postMessage').mockImplementation(() => undefined);
    expect(current).not.toBe(previous);
    expect(previous.isConnected).toBe(false);
    act(() => drawioMessage(current, {event: 'export', data: '<svg/>'}, window.location.origin, oldWindow));
    expect(screen.queryByRole('img')).not.toBeInTheDocument();
    act(() => {
      drawioMessage(current, {event: 'init'});
      drawioMessage(current, {event: 'load'});
      drawioMessage(current, {
        event: 'export',
        data: '<svg xmlns="http://www.w3.org/2000/svg" width="320" height="160"><text>新流程图</text></svg>'
      });
    });
    expect(await screen.findByRole('img', {name: '已保存的流程图'})).toBeVisible();
    expect(update).not.toHaveBeenCalled();
  });

  it('渲染器超时后释放资源并提供重试', () => {
    vi.useFakeTimers();
    render(view(btoa(drawio), true, 'drawio'));
    const frame = screen.getByTitle('Draw.io 预览渲染');
    act(() => vi.advanceTimersByTime(30000));
    expect(screen.getByRole('alert')).toHaveTextContent('Draw.io预览生成失败');
    expect(frame.isConnected).toBe(false);
    fireEvent.click(screen.getByRole('button', {name: '重试预览'}));
    expect(screen.getByTitle('Draw.io 预览渲染')).not.toBe(frame);
    expect(update).not.toHaveBeenCalled();
  });
});

describe('已保存的内嵌文章思维导图预览', () => {
  it('保留原图尺寸，支持缩小到 10%，恢复默认后完整显示', async () => {
    mind.exportSvg.mockImplementation(() => new Blob([
      '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 80 210" width="100%" height="100%"><text>小图</text></svg>',
    ], {type: 'image/svg+xml'}));
    render(view(data('小图')));
    const image = await screen.findByRole('img', {name: '已保存的导图'});
    expect(decodeURIComponent(image.getAttribute('src')!)).toContain('width="80"');
    Object.defineProperties(image, {naturalWidth: {value: 80}, naturalHeight: {value: 210}});
    fireEvent.load(image);
    expect(image).toHaveStyle({width: '80px', height: '210px'});
    const smaller = screen.getByRole('button', {name: 'app.article.canvas.canvasblockview.5d4207ed'});
    for (let i = 0; i < 6; i++) fireEvent.click(smaller);
    expect(screen.getByText('40%')).toBeVisible();
    expect(smaller).toBeEnabled();
    expect(image).toHaveStyle({width: '32px', height: '84px'});
    for (let i = 0; i < 3; i++) fireEvent.click(smaller);
    expect(screen.getByText('10%')).toBeVisible();
    expect(smaller).toBeDisabled();
    fireEvent.click(screen.getByRole('button', {name: 'app.article.canvas.canvasblockview.e13328ad'}));
    expect(screen.getByText('100%')).toBeVisible();
    expect(image).toHaveStyle({width: '80px', height: '210px'});
    expect(update).not.toHaveBeenCalled();
  });

  it.each([[2000, 200], [200, 2000]])('大图 %s × %s 默认适合预览宽高，容器改变后重新适配', async (width, height) => {
    let availableWidth = 1000;
    vi.spyOn(HTMLElement.prototype, 'clientWidth', 'get').mockImplementation(() => availableWidth);
    vi.spyOn(HTMLElement.prototype, 'clientHeight', 'get').mockReturnValue(600);
    let resize!: ResizeObserverCallback;
    vi.stubGlobal('ResizeObserver', class {
      constructor(callback: ResizeObserverCallback) {
        resize = callback;
      }

      observe() {
      }

      disconnect() {
      }
    });
    render(view(data('大图')));
    const image = await screen.findByRole('img', {name: '已保存的导图'});
    Object.defineProperties(image, {naturalWidth: {value: width}, naturalHeight: {value: height}});
    fireEvent.load(image);
    const firstScale = Math.min(1, 968 / width, 536 / height);
    expect(image).toHaveStyle({width: `${width * firstScale}px`, height: `${height * firstScale}px`});
    availableWidth = 400;
    act(() => resize([], {} as ResizeObserver));
    const nextScale = Math.min(1, 368 / width, 536 / height);
    expect(image).toHaveStyle({width: `${width * nextScale}px`, height: `${height * nextScale}px`});
  });

  it('首次打开和刷新重开时均从已保存源恢复预览，保持正文版本', async () => {
    const source = data('中心主题');
    const first = render(view(source));
    expect(await screen.findByRole('img', {name: '已保存的导图'})).toHaveAttribute('src', expect.stringContaining('data:image/svg+xml,'));
    first.unmount();
    render(view(source, false));
    expect(await screen.findByRole('img', {name: '已保存的导图'})).toBeVisible();
    expect(mind.init).toHaveBeenCalledWith(expect.objectContaining({nodeData: {id: 'root', topic: '中心主题'}}));
    expect(mind.destroy).toHaveBeenCalledTimes(2);
    expect(update).not.toHaveBeenCalled();
  });

  it('旧源的异步预览完成时不会覆盖当前源，离开后清理渲染器', async () => {
    let complete!: (text: string) => void;
    mind.exportSvg.mockReturnValueOnce({
      text: () => new Promise<string>(resolve => {
        complete = resolve;
      })
    });
    const page = render(view(data('旧图')));
    await waitFor(() => expect(mind.exportSvg).toHaveBeenCalledTimes(1));
    mind.exportSvg.mockImplementation(() => svg('新图'));
    page.rerender(view(data('新图')));
    const image = await screen.findByRole('img', {name: '已保存的导图'});
    const source = image.getAttribute('src');
    expect(decodeURIComponent(source!)).toContain('新图');
    await act(async () => complete(await svg('旧图').text()));
    expect(image).toHaveAttribute('src', source);
    page.unmount();
    expect(mind.destroy).toHaveBeenCalledTimes(2);
    expect(document.querySelector('[aria-hidden="true"][inert]')).toBeNull();
  });

  it('生成失败时可以重试，导图正文继续保留', async () => {
    mind.exportSvg.mockImplementationOnce(() => {
      throw new Error('导出失败');
    });
    render(view(data('中心主题')));
    expect(await screen.findByRole('alert')).toHaveTextContent('思维导图预览生成失败');
    fireEvent.click(screen.getByRole('button', {name: '重试预览'}));
    expect(await screen.findByRole('img', {name: '已保存的导图'})).toBeVisible();
    expect(mind.destroy).toHaveBeenCalledTimes(2);
    expect(update).not.toHaveBeenCalled();
  });

  it('新建空画布不生成预览，损坏的已保存数据显示可重试错误', async () => {
    const page = render(view(''));
    expect(mind.init).not.toHaveBeenCalled();
    page.rerender(view(btoa('invalid json')));
    expect(await screen.findByRole('alert')).toHaveTextContent('思维导图预览生成失败');
    expect(update).not.toHaveBeenCalled();
  });

  it('进入可视区域后才生成预览，并清理视口监听', async () => {
    let intersect!: IntersectionObserverCallback;
    const disconnect = vi.fn();
    const observe = vi.fn();
    vi.stubGlobal('IntersectionObserver', class {
      constructor(callback: IntersectionObserverCallback) {
        intersect = callback;
      }

      observe = observe;
      disconnect = disconnect;
    });
    const page = render(view(data('中心主题')));
    expect(observe).toHaveBeenCalledTimes(1);
    expect(mind.init).not.toHaveBeenCalled();
    act(() => intersect([{isIntersecting: true}] as IntersectionObserverEntry[], {} as IntersectionObserver));
    expect(await screen.findByRole('img', {name: '已保存的导图'})).toBeVisible();
    expect(mind.init).toHaveBeenCalledTimes(1);
    expect(disconnect).toHaveBeenCalled();
    page.unmount();
    expect(mind.destroy).toHaveBeenCalledTimes(1);
  });

  it.each(['button', 'escape'])('通过 %s 退出全屏后恢复文章及外层容器位置', async exit => {
    const page = render(<div data-testid="outer">
      <div data-testid="article">{view(data('中心主题'))}</div>
    </div>);
    const image = await screen.findByRole('img', {name: '已保存的导图'});
    const preview = image.parentElement!.parentElement!;
    const article = screen.getByTestId('article');
    const outer = screen.getByTestId('outer');
    article.scrollTop = 760;
    article.scrollLeft = 35;
    outer.scrollTop = 120;
    let fullscreen: Element | null = null;
    Object.defineProperty(document, 'fullscreenElement', {configurable: true, get: () => fullscreen});
    preview.requestFullscreen = vi.fn(async () => {
      fullscreen = preview;
      document.dispatchEvent(new Event('fullscreenchange'));
      article.scrollTop = 0;
      article.scrollLeft = 0;
      outer.scrollTop = 0;
    });
    document.exitFullscreen = vi.fn(async () => {
      fullscreen = null;
      document.dispatchEvent(new Event('fullscreenchange'));
    });
    fireEvent.click(screen.getByRole('button', {name: 'app.article.canvas.canvasblockview.edf8deaf'}));
    const close = await screen.findByRole('button', {name: 'app.article.canvas.canvasblockview.23d28ca1'});
    if (exit === 'button') fireEvent.click(close);
    else await act(async () => document.exitFullscreen());
    await waitFor(() => {
      expect(article.scrollTop).toBe(760);
      expect(article.scrollLeft).toBe(35);
      expect(outer.scrollTop).toBe(120);
      expect(close).toHaveFocus();
    });
    page.unmount();
  });
});
