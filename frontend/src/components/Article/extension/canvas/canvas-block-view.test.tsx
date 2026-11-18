import {act, cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import type {ReactNodeViewProps} from '@tiptap/react';
import type {PropsWithChildren} from 'react';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {ArticleCanvasContext} from './LazyCanvasBlockView';
import {CanvasBlockView} from './canvas-block-view';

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

const data = (topic: string) => btoa(unescape(encodeURIComponent(JSON.stringify({nodeData: {id: 'root', topic}}))));
const update = vi.fn();

function props(source: string): ReactNodeViewProps {
  return {
    node: {attrs: {canvasType: 'mindmap', title: '已保存的导图', data: source, preview: '', schemaVersion: 4}},
    editor: {isEditable: true, isDestroyed: false, chain: update}, getPos: () => 0,
  } as unknown as ReactNodeViewProps;
}

function view(source: string, editable = true) {
  return <ArticleCanvasContext.Provider value={{editable}}>
    <CanvasBlockView {...props(source)}/>
  </ArticleCanvasContext.Provider>;
}

const svg = (topic: string) => new Blob([
  `<svg xmlns="http://www.w3.org/2000/svg" width="320" height="160"><text>${topic}</text></svg>`,
], {type: 'image/svg+xml'});

beforeEach(() => {
  vi.stubGlobal('IntersectionObserver', undefined);
  mind.init.mockReset();
  mind.exportSvg.mockReset().mockImplementation(() => svg('中心主题'));
});

afterEach(() => {
  cleanup();
  vi.clearAllMocks();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
  Reflect.deleteProperty(document, 'fullscreenElement');
  Reflect.deleteProperty(document, 'exitFullscreen');
});

describe('已保存的内嵌文章思维导图预览', () => {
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
