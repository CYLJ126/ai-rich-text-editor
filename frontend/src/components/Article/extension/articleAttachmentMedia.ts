import {createContext, useEffect, useState} from 'react';

type LoadAttachment = (id: string, signal: AbortSignal) => Promise<Blob>;

export const ArticleAttachmentContext = createContext<{
  load?: LoadAttachment;
  editable?: boolean;
  address?: (id: string) => string;
} | null>(null);

export function useAttachmentUrl(load: LoadAttachment | undefined, id: string | null | undefined) {
  const [result, setResult] = useState<{ id: string; load: LoadAttachment; url?: string; name?: string }>();
  useEffect(() => {
    setResult(undefined);
    if (!load || !id) return;
    const controller = new AbortController();
    let url: string | undefined;
    void load(id, controller.signal).then(blob => {
      if (controller.signal.aborted) return;
      url = URL.createObjectURL(blob);
      setResult({id, load, url, name: blob instanceof File ? blob.name : undefined});
    }).catch(() => {
      if (!controller.signal.aborted) setResult({id, load});
    });
    return () => {
      controller.abort();
      if (url) URL.revokeObjectURL(url);
    };
  }, [id, load]);
  const current = result && result.id === id && result.load === load ? result : undefined;
  return {
    url: current?.url,
    name: current?.name,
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
