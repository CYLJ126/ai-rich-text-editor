import {createContext, useCallback, useEffect, useMemo, useState} from 'react';

type LoadAttachment = (id: string, signal: AbortSignal) => Promise<Blob>;
type AttachmentUrl = { url: string; name?: string };

function loadAttachmentUrl(load: LoadAttachment, id: string) {
  const controller = new AbortController();
  let url: string | undefined;
  const ready = Promise.resolve().then(async () => {
    controller.signal.throwIfAborted();
    const blob = await load(id, controller.signal);
    controller.signal.throwIfAborted();
    url = URL.createObjectURL(blob);
    return {url, name: blob instanceof File ? blob.name : undefined};
  });
  return {
    ready,
    release() {
      controller.abort();
      if (url) URL.revokeObjectURL(url);
    },
  };
}

const MAX_REQUESTS = 4;
const IMAGE_TIMEOUT_MS = 120_000;
const MAX_IDLE_BYTES = 64 * 1024 * 1024;
const MAX_IDLE_IMAGES = 50;
const IDLE_MS = 5 * 60_000;
const priorities = {preload: 0, visible: 1, preview: 2};
type Priority = keyof typeof priorities;

// 左右版本对比和编辑器共用下载额度，图片内容只保存在各自的作用域中。
type Job = { priority: Priority; start: () => Promise<void> };
const queue = new Set<Job>();
let running = 0;

function pump() {
  while (running < MAX_REQUESTS && queue.size) {
    let next: Job | undefined;
    for (const job of queue) {
      if (!next || priorities[job.priority] > priorities[next.priority]) next = job;
    }
    if (!next) return;
    queue.delete(next);
    running++;
    void next.start().finally(() => {
      running--;
      pump();
    });
  }
}

function scheduleImage(load: LoadAttachment, id: string) {
  const controller = new AbortController();
  const {signal} = controller;
  let resolve!: (value: AttachmentUrl) => void;
  let reject!: (reason: unknown) => void;
  const ready = new Promise<AttachmentUrl>((accept, fail) => {
    resolve = accept;
    reject = fail;
  });
  const counts = {preload: 0, visible: 0, preview: 0};
  const job = {
    ready, counts, size: 0, url: '',
    errors: new Set<() => void>(),
    get priority(): Priority {
      return counts.preview ? 'preview' : counts.visible ? 'visible' : 'preload';
    },
    get active() {
      return counts.preview + counts.visible + counts.preload > 0;
    },
    async start() {
      // 包括读取响应体的时间。即使底层加载器忽略取消，也必须释放队列额度。
      let cancel!: () => void;
      const aborted = new Promise<never>((_, fail) => {
        cancel = () => fail(signal.reason);
        signal.addEventListener('abort', cancel, {once: true});
      });
      const timer = setTimeout(() => controller.abort(new DOMException('图片读取超时', 'TimeoutError')), IMAGE_TIMEOUT_MS);
      try {
        const blob = await Promise.race([load(id, signal), aborted]);
        signal.throwIfAborted();
        job.size = blob.size;
        job.url = URL.createObjectURL(blob);
        resolve({url: job.url, name: blob instanceof File ? blob.name : undefined});
      } catch (error) {
        reject(error);
      } finally {
        clearTimeout(timer);
        signal.removeEventListener('abort', cancel);
      }
    },
    release() {
      controller.abort();
      if (queue.delete(job)) reject(signal.reason);
      if (job.url) URL.revokeObjectURL(job.url);
    },
  };
  queue.add(job);
  queueMicrotask(pump);
  return job;
}

// 空闲额度由整个页面共享，命中查找仍限定在各自的文章、账号和版本中。
type ImageJob = ReturnType<typeof scheduleImage>;
const idle = new Map<ImageJob, {expires: number; evict: () => void}>();
let idleBytes = 0;
let timer: ReturnType<typeof setTimeout> | undefined;

function activate(job: ImageJob) {
  if (idle.delete(job)) idleBytes -= job.size;
  if (!idle.size) clearTimeout(timer);
}

function prune() {
  clearTimeout(timer);
  for (const entry of idle.values()) {
    const remaining = entry.expires - Date.now();
    if (remaining > 0 && idle.size <= MAX_IDLE_IMAGES && idleBytes <= MAX_IDLE_BYTES) {
      timer = setTimeout(prune, remaining);
      break;
    }
    entry.evict();
  }
}

export function createArticleImageSources(load: LoadAttachment, scope: string) {
  const sources = new Map<string, ImageJob>();

  function remove(id: string) {
    const source = sources.get(id);
    if (!source) return;
    activate(source);
    sources.delete(id);
    source.release();
  }

  return {
    scope,
    measured(id: string, url: string, width: number, height: number) {
      const source = sources.get(id);
      if (!source || source.url !== url || !source.active) return;
      // 解码后的像素占用可能远大于下载体积。仅在离屏后淘汰，避免中断在用图片。
      source.size = Math.max(source.size, width * height * 4);
    },
    invalidate(id: string, url: string) {
      const source = sources.get(id);
      if (!source || source.url !== url) return;
      remove(id);
      for (const fail of source.errors) fail();
    },
    acquire(id: string, priority: Priority = 'visible', onError?: () => void) {
      const previous = sources.get(id);
      const cached = previous && idle.get(previous);
      if (cached && Date.now() >= cached.expires) remove(id);
      const source = sources.get(id) ?? scheduleImage(load, id);
      activate(source);
      if (!sources.has(id)) {
        sources.set(id, source);
        void source.ready.catch(() => {
          if (sources.get(id) === source) remove(id);
        });
      }
      source.counts[priority]++;
      if (onError) source.errors.add(onError);
      let released = false;
      return {
        ready: source.ready,
        release() {
          if (released) return;
          released = true;
          if (onError) source.errors.delete(onError);
          source.counts[priority]--;
          if (source.active) return;
          // 允许正文与全屏预览在同次渲染中交接，未开始或未完成的请求不进缓存。
          queueMicrotask(() => {
            if (source.active || sources.get(id) !== source || idle.has(source)) return;
            if (!source.url || source.size > MAX_IDLE_BYTES) return remove(id);
            idle.set(source, {expires: Date.now() + IDLE_MS, evict: () => remove(id)});
            idleBytes += source.size;
            prune();
          });
        },
      };
    },
    retain(ids: ReadonlySet<string>) {
      for (const id of sources.keys()) if (!ids.has(id)) remove(id);
    },
    clear() {
      for (const id of sources.keys()) remove(id);
    },
  };
}

export function useArticleImageSources(load: LoadAttachment | undefined, scope: string) {
  const [signedOut, setSignedOut] = useState(false);
  const sources = useMemo(() => load && !signedOut ? createArticleImageSources(load, scope) : undefined,
    [load, scope, signedOut]);
  useEffect(() => {
    if (!sources) return;
    const signOut = () => {
      sources.clear();
      setSignedOut(true);
    };
    const onStorage = (event: StorageEvent) => {
      if (event.key === null || event.key === 'user_token') signOut();
    };
    window.addEventListener('arte-account-session-cleared', signOut);
    window.addEventListener('storage', onStorage);
    return () => {
      window.removeEventListener('arte-account-session-cleared', signOut);
      window.removeEventListener('storage', onStorage);
      sources.clear();
    };
  }, [sources]);
  return sources;
}

type ArticleImageSources = ReturnType<typeof createArticleImageSources>;

export const ArticleAttachmentContext = createContext<{
  load?: LoadAttachment;
  imageSources?: ArticleImageSources;
  editable?: boolean;
  address?: (id: string) => string;
} | null>(null);

export function useAttachmentUrl(load: LoadAttachment | undefined, id: string | null | undefined,
                                 sources?: ArticleImageSources, priority: Priority = 'visible') {
  const [attempt, setAttempt] = useState(0);
  const [result, setResult] = useState<{
    id: string;
    load: LoadAttachment;
    sources?: ArticleImageSources;
    data?: AttachmentUrl
  }>();
  useEffect(() => {
    if (!load || !id) {
      setResult(undefined);
      return;
    }
    let subscribed = true;
    const fail = () => {
      if (subscribed) setResult({id, load, sources});
      subscribed = false;
    };
    const source = sources?.acquire(id, priority, fail) ?? loadAttachmentUrl(load, id);
    void source.ready.then(data => {
      if (subscribed) setResult({id, load, sources, data});
    }, fail);
    return () => {
      subscribed = false;
      source.release();
    };
  }, [id, load, sources, priority, attempt]);
  const measured = useCallback((image: HTMLImageElement) => {
    if (id) sources?.measured(id, image.src, image.naturalWidth, image.naturalHeight);
  }, [id, sources]);
  const invalidate = useCallback((url: string) => {
    if (id) sources?.invalidate(id, url);
  }, [id, sources]);
  const current = result?.id === id && result?.load === load && result?.sources === sources ? result : undefined;
  return {
    invalidate, measured,
    retry: load && id ? () => {
      setResult(undefined);
      setAttempt(value => value + 1);
    } : undefined,
    url: current?.data?.url,
    name: current?.data?.name,
    loading: !!(id && load && !current),
  };
}

export function downloadAttachmentUrl(url: string, name = '', openInNewTab = false) {
  const link = document.createElement('a');
  link.href = url;
  link.download = name;
  if (openInNewTab) {
    link.target = '_blank';
    link.rel = 'noopener noreferrer';
  }
  document.body.appendChild(link);
  link.click();
  link.remove();
}

export function mediaSourceUrl(source: string | null | undefined) {
  if (!source?.trim()) return undefined;
  try {
    const url = new URL(source, window.location.href);
    const supported = url.protocol === 'http:' || url.protocol === 'https:' || url.protocol === 'blob:';
    return supported ? url : undefined;
  } catch {
    return undefined;
  }
}

export async function downloadRemoteMedia(url: URL, fallbackName: string, credentials: RequestCredentials = 'same-origin') {
  if (url.protocol === 'blob:') {
    downloadAttachmentUrl(url.href, fallbackName);
    return;
  }

  const segment = url.pathname.split('/').pop();
  let name = fallbackName;
  if (segment) {
    try {
      name = decodeURIComponent(segment);
    } catch {
      name = segment;
    }
  }

  try {
    const response = await fetch(url.href, {credentials});
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    const objectUrl = URL.createObjectURL(await response.blob());
    try {
      downloadAttachmentUrl(objectUrl, name);
    } finally {
      setTimeout(() => URL.revokeObjectURL(objectUrl), 1000);
    }
  } catch {
    // 源站限制跨域读取时，由浏览器处理原始地址的打开或下载。
    downloadAttachmentUrl(url.href, name, true);
  }
}
