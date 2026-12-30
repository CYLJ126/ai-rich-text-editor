import {act, cleanup, render, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {ArticleAttachmentContext, createArticleImageSources, useArticleImageSources} from '../articleAttachmentMedia';
import {imagePlaceholder, useArticleImage} from './useArticleImage';

const load = vi.fn(async (id: string, _signal: AbortSignal) => new Blob([id]));
const revoke = vi.fn();
const flush = () => new Promise<void>(resolve => queueMicrotask(resolve));

beforeEach(() => {
  let sequence = 0;
  vi.stubGlobal('URL', class extends URL {
    static createObjectURL() {
      return `blob:${++sequence}`;
    }
    static revokeObjectURL = revoke;
  });
});

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  vi.clearAllMocks();
  vi.useRealTimers();
});

function Image({id}: {id: string}) {
  const {ref, url} = useArticleImage(id);
  return <div ref={ref} data-id={id}>{url}</div>;
}

const ids = Array.from({length: 220}, (_, i) => String(i));

function Body({scope}: {scope: string}) {
  const imageSources = useArticleImageSources(load, scope);
  return <ArticleAttachmentContext.Provider value={{load, imageSources}}>
    <div className="tiptap-editor-content">{ids.map(id => <Image key={id} id={id}/>)}</div>
  </ArticleAttachmentContext.Provider>;
}

it('220 张图片共用两层观察器，离屏不下载，回滚复用，固定版本切换和注销释放', async () => {
  const observers = new Map<string, {root: Element | Document | null | undefined; show: (el: Element, visible: boolean) => void}>();
  const disconnect = vi.fn();
  vi.stubGlobal('IntersectionObserver', class {
    constructor(cb: IntersectionObserverCallback, options: IntersectionObserverInit) {
      observers.set(options.rootMargin ?? '', {
        root: options.root,
        show: (target, isIntersecting) => cb([{target, isIntersecting} as IntersectionObserverEntry], this as unknown as IntersectionObserver),
      });
    }
    observe() {}
    unobserve() {}
    disconnect = disconnect;
  });
  const {container, rerender, unmount} = render(<Body scope="r1"/>);
  const first = container.querySelector('[data-id="0"]');
  const nearby = observers.get('800px 0px');
  if (!nearby || !first) throw new Error('缺少图片或预加载观察器');
  expect(nearby.root).toBe(first.parentElement);
  expect(observers.size).toBe(2);
  expect(load).not.toHaveBeenCalled();
  act(() => nearby.show(first, true));
  await waitFor(() => expect(first).toHaveTextContent('blob:1'));
  await act(async () => nearby.show(first, false));
  expect(first).toBeEmptyDOMElement();
  act(() => nearby.show(first, true));
  await waitFor(() => expect(first).toHaveTextContent('blob:1'));
  expect(load).toHaveBeenCalledOnce();
  rerender(<Body scope="r2"/>);
  await waitFor(() => expect(first).toHaveTextContent('blob:2'));
  expect(revoke).toHaveBeenCalledWith('blob:1');
  act(() => window.dispatchEvent(new Event('arte-account-session-cleared')));
  expect(revoke).toHaveBeenCalledWith('blob:2');
  expect(first).toBeEmptyDOMElement();
  act(() => nearby.show(first, false));
  await act(async () => nearby.show(first, true));
  expect(load).toHaveBeenCalledTimes(2);
  unmount();
  expect(disconnect).toHaveBeenCalledTimes(2);
});

it('最多四路读取，优先处理全屏、可见图片，取消排队及运行中的离屏请求', async () => {
  const pending = Array.from({length: 7}, () => Promise.withResolvers<Blob>());
  const read = vi.fn((id: string, _signal: AbortSignal) => pending[Number(id)].promise);
  const cache = createArticleImageSources(read, 'r1');
  const items = pending.map((_, i) => cache.acquire(String(i), 'preload'));
  items[4].release();
  await flush();
  expect(read).toHaveBeenCalledTimes(4);
  const visible = cache.acquire('5', 'visible');
  const preview = cache.acquire('6', 'preview');
  items[0].release();
  await flush();
  expect(read.mock.calls[0][1].aborted).toBe(true);
  pending[0].resolve(new Blob());
  await expect(items[0].ready).rejects.toBeDefined();
  await expect(items[4].ready).rejects.toBeDefined();
  await flush();
  expect(read.mock.calls[4][0]).toBe('6');
  pending[1].resolve(new Blob());
  await items[1].ready;
  await flush();
  expect(read.mock.calls[5][0]).toBe('5');
  for (const task of pending) task.resolve(new Blob());
  await Promise.all([visible.ready, preview.ready, items[2].ready, items[3].ready]);
  expect(read).toHaveBeenCalledTimes(6);
  cache.clear();
});

it('合并同图请求，最后一个消费者释放后按空闲时间、数量和字节淘汰', async () => {
  vi.useFakeTimers();
  const cache = createArticleImageSources(load, 'r1');
  const active = cache.acquire('active');
  const duplicate = cache.acquire('active');
  expect(duplicate.ready).toBe(active.ready);
  duplicate.release();
  const entries = Array.from({length: 50}, (_, i) => cache.acquire(String(i)));
  await Promise.all(entries.map(entry => entry.ready));
  for (const entry of entries) entry.release();
  await flush();
  const touch = cache.acquire('0');
  await touch.ready;
  touch.release();
  const extra = cache.acquire('extra');
  await extra.ready;
  extra.release();
  await flush();
  expect(revoke).toHaveBeenCalledExactlyOnceWith((await entries[1].ready).url);
  load.mockResolvedValueOnce({size: 64 * 1024 * 1024} as Blob);
  const big = cache.acquire('big');
  await big.ready;
  big.release();
  await flush();
  expect(revoke).toHaveBeenCalledTimes(51);
  await vi.advanceTimersByTimeAsync(300_000);
  expect(revoke).toHaveBeenCalledWith((await big.ready).url);
  expect(revoke).not.toHaveBeenCalledWith((await active.ready).url);
  cache.clear();
  expect(revoke).toHaveBeenCalledTimes(53);
});

it('读取失败可重试，删除引用和旧请求迟到不会污染新资源', async () => {
  const cache = createArticleImageSources(load, 'r1');
  load.mockRejectedValueOnce(new Error('denied'));
  await expect(cache.acquire('a').ready).rejects.toThrow('denied');
  const stale = Promise.withResolvers<Blob>();
  load.mockReturnValueOnce(stale.promise);
  const old = cache.acquire('a');
  await flush();
  cache.retain(new Set());
  const next = cache.acquire('a');
  await next.ready;
  stale.resolve(new Blob());
  await expect(old.ready).rejects.toBeDefined();
  old.release();
  await flush();
  expect(cache.acquire('a').ready).toBe(next.ready);
  cache.clear();
  expect(revoke).toHaveBeenCalledOnce();
});

it('四个挂起的下载超时后立即释放跨文章的预览额度，忽略迟到结果', async () => {
  vi.useFakeTimers();
  const stalled = Promise.withResolvers<Blob>();
  const signals: AbortSignal[] = [];
  const first = createArticleImageSources((_, signal) => {
    signals.push(signal);
    return stalled.promise;
  }, 'first');
  const second = createArticleImageSources(load, 'second');
  const reads = Array.from({length: 4}, (_, i) => first.acquire(String(i)).ready);
  const failures = Promise.allSettled(reads);
  await flush();
  const preview = second.acquire('next', 'preview');
  await vi.advanceTimersByTimeAsync(119_999);
  expect(load).not.toHaveBeenCalled();
  await vi.advanceTimersByTimeAsync(1);
  expect(signals).toHaveLength(4);
  expect(signals.every(signal => signal.aborted && signal.reason.name === 'TimeoutError')).toBe(true);
  expect((await failures).every(item => item.status === 'rejected')).toBe(true);
  expect((await preview.ready).url).toBe('blob:1');
  stalled.resolve(new Blob());
  await flush();
  expect((await first.acquire('0').ready).url).toBe('blob:2');
  first.clear();
  second.clear();
});

it('全屏和可见引用取消后按剩余消费者降级排队', async () => {
  const gate = Promise.withResolvers<Blob>();
  const started: string[] = [];
  const cache = createArticleImageSources(id => {
    started.push(id);
    return gate.promise;
  }, 'priority');
  const busy = Array.from({length: 4}, (_, i) => cache.acquire(String(i)).ready);
  await flush();
  const old = cache.acquire('old', 'preload');
  const visible = cache.acquire('old');
  const fullscreen = cache.acquire('old', 'preview');
  fullscreen.release();
  visible.release();
  const next = cache.acquire('visible');
  const preview = cache.acquire('preview', 'preview');
  gate.resolve(new Blob());
  await Promise.all([...busy, old.ready, next.ready, preview.ready]);
  expect(started.slice(4)).toEqual(['preview', 'visible', 'old']);
  cache.clear();
});

it('图片解码失败同步通知消费者，迟到的失败不会删除新图片', async () => {
  const cache = createArticleImageSources(load, 'retry');
  const failed = vi.fn();
  const original = cache.acquire('id', 'visible', failed);
  const previous = await original.ready;
  cache.invalidate('id', previous.url);
  expect(failed).toHaveBeenCalledOnce();
  expect(revoke).toHaveBeenCalledWith(previous.url);
  const next = cache.acquire('id');
  await next.ready;
  cache.invalidate('id', previous.url);
  original.release();
  expect(cache.acquire('id').ready).toBe(next.ready);
  expect(load).toHaveBeenCalledTimes(2);
  cache.clear();
});

it('两个版本共享空闲字节额度，同 ID 不共享图片，超大图片离屏立即释放', async () => {
  const read = async (id: string) => ({size: (id === 'big' ? 65 : 40) * 1024 * 1024}) as Blob;
  const left = createArticleImageSources(read, 'v1');
  const right = createArticleImageSources(read, 'v2');
  const a = left.acquire('same');
  const b = right.acquire('same');
  expect((await a.ready).url).not.toEqual((await b.ready).url);
  a.release();
  b.release();
  await flush();
  expect(revoke).toHaveBeenCalledExactlyOnceWith((await a.ready).url);
  const large = right.acquire('big');
  await large.ready;
  large.release();
  await flush();
  expect(revoke).toHaveBeenCalledWith((await large.ready).url);
  expect(revoke).not.toHaveBeenCalledWith((await b.ready).url);
  left.clear();
  right.clear();
});

it('占位宽高按原始比例缩放，显式指定两个尺寸时尊重用户设置', () => {
  const size = {width: 1920, height: 1080};
  expect(imagePlaceholder(480, undefined, size)).toEqual({width: 480, aspectRatio: 16 / 9});
  expect(imagePlaceholder(undefined, 270, size)).toEqual({width: 480, aspectRatio: 16 / 9});
  expect(imagePlaceholder(480, 480, size)).toEqual({width: 480, aspectRatio: 1});
  expect(imagePlaceholder()).toEqual({width: 640, aspectRatio: 16 / 9});
});

it('小体积高分辨率图片仅在所有消费者离开后淘汰', async () => {
  const cache = createArticleImageSources(load, 'pixels');
  const body = cache.acquire('large');
  const preview = cache.acquire('large', 'preview');
  const {url} = await body.ready;
  cache.measured('large', url, 6000, 4000);
  body.release();
  await flush();
  expect(revoke).not.toHaveBeenCalled();
  preview.release();
  await flush();
  expect(revoke).toHaveBeenCalledExactlyOnceWith(url);
  cache.clear();
});

it('不支持可见性观察时仍能读取正文图片', async () => {
  vi.stubGlobal('IntersectionObserver', undefined);
  const cache = createArticleImageSources(load, 'fallback');
  const {container, unmount} = render(<ArticleAttachmentContext.Provider value={{load, imageSources: cache}}>
    <Image id="only"/>
  </ArticleAttachmentContext.Provider>);
  await waitFor(() => expect(container).toHaveTextContent('blob:1'));
  unmount();
  cache.clear();
});
