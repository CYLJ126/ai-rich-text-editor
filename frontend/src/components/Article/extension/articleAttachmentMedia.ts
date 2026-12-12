import {createContext, useEffect, useState} from 'react';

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

export function createArticleImageSources(load: LoadAttachment, scope: string) {
  const sources = new Map<string, ReturnType<typeof loadAttachmentUrl> & { users: number }>();
  return {
    scope,
    acquire(id: string) {
      let source = sources.get(id);
      if (!source) {
        const added = {...loadAttachmentUrl(load, id), users: 0};
        sources.set(id, added);
        void added.ready.catch(() => {
          if (sources.get(id) === added) sources.delete(id);
        });
        source = added;
      }
      const acquired = source;
      acquired.users++;
      return {
        ready: acquired.ready,
        release() {
          acquired.users--;
          if (acquired.users !== 0) return;
          // A preview can hand an image off between consumers in the same commit.
          queueMicrotask(() => {
            if (acquired.users !== 0) return;
            if (sources.get(id) === acquired) sources.delete(id);
            acquired.release();
          });
        },
      };
    },
  };
}

type ArticleImageSources = ReturnType<typeof createArticleImageSources>;

export const ArticleAttachmentContext = createContext<{
  load?: LoadAttachment;
  imageSources?: ArticleImageSources;
  editable?: boolean;
  address?: (id: string) => string;
} | null>(null);

export function useAttachmentUrl(load: LoadAttachment | undefined, id: string | null | undefined,
                                 sources?: ArticleImageSources) {
  const [result, setResult] = useState<{
    id: string;
    load: LoadAttachment;
    sources?: ArticleImageSources;
    data?: AttachmentUrl
  }>();
  useEffect(() => {
    setResult(undefined);
    if (!load || !id) return;
    const source = sources?.acquire(id) ?? loadAttachmentUrl(load, id);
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
  }, [id, load, sources]);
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
