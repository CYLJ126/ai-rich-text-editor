import {createContext, useEffect, useMemo, useState} from 'react';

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

function scheduleImage(load: LoadAttachment, id: string, priority: Priority) {
  const controller = new AbortController();
  let resolve!: (value: AttachmentUrl) => void;
  let reject!: (reason: unknown) => void;
  const ready = new Promise<AttachmentUrl>((accept, fail) => {
    resolve = accept;
    reject = fail;
  });
  const job = {
    priority, ready, users: 0, size: 0, idleSince: 0, url: '',
    async start() {
      try {
        const blob = await load(id, controller.signal);
        controller.signal.throwIfAborted();
        job.size = blob.size;
        job.url = URL.createObjectURL(blob);
        resolve({url: job.url, name: blob instanceof File ? blob.name : undefined});
      } catch (error) {
        reject(error);
      }
    },
    release() {
      controller.abort();
      if (queue.delete(job)) reject(controller.signal.reason);
      if (job.url) URL.revokeObjectURL(job.url);
    },
  };
  queue.add(job);
  queueMicrotask(pump);
  return job;
}

export function createArticleImageSources(load: LoadAttachment, scope: string) {
  const sources = new Map<string, ReturnType<typeof scheduleImage>>();
  const idle = new Map<string, ReturnType<typeof scheduleImage>>();
  let idleBytes = 0;
  let timer: ReturnType<typeof setTimeout> | undefined;

  function activate(id: string) {
    const cached = idle.get(id);
    if (cached) {
      idle.delete(id);
      idleBytes -= cached.size;
    }
  }

  function remove(id: string) {
    activate(id);
    const source = sources.get(id);
    sources.delete(id);
    source?.release();
  }

  function prune() {
    clearTimeout(timer);
    const now = Date.now();
    for (const [id, source] of idle) {
      const remaining = source.idleSince + IDLE_MS - now;
      if (remaining > 0 && idle.size <= MAX_IDLE_IMAGES && idleBytes <= MAX_IDLE_BYTES) {
        timer = setTimeout(prune, remaining);
        break;
      }
      remove(id);
    }
  }

  return {
    scope,
    acquire(id: string, priority: Priority = 'visible') {
      const cached = idle.get(id);
      if (cached && Date.now() - cached.idleSince >= IDLE_MS) remove(id);
      activate(id);
      const source = sources.get(id) ?? scheduleImage(load, id, priority);
      if (!sources.has(id)) {
        sources.set(id, source);
        void source.ready.catch(() => {
          if (sources.get(id) === source) remove(id);
        });
      }
      if (priorities[priority] > priorities[source.priority]) source.priority = priority;
      source.users++;
      return {
        ready: source.ready,
        release() {
          source.users--;
          if (source.users) return;
          // 允许正文与全屏预览在同次渲染中交接，未开始或未完成的请求不进缓存。
          queueMicrotask(() => {
            if (source.users || sources.get(id) !== source || idle.has(id)) return;
            if (!source.url || source.size > MAX_IDLE_BYTES) return remove(id);
            source.idleSince = Date.now();
            idle.set(id, source);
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
      clearTimeout(timer);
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
    const source = sources?.acquire(id, priority) ?? loadAttachmentUrl(load, id);
    let subscribed = true;
    void source.ready.then(data => {
      if (subscribed) setResult({id, load, sources, data});
    }, () => {
      if (subscribed) setResult({id, load, sources});
    });
    return () => {
      subscribed = false;
      source.release();
    };
  }, [id, load, sources, priority]);
  const current = result?.id === id && result?.load === load && result?.sources === sources ? result : undefined;
  return {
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
