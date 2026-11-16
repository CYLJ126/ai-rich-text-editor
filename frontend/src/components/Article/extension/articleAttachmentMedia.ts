import {createContext, useEffect, useState} from 'react';

type LoadAttachment = (id: string, signal: AbortSignal) => Promise<Blob>;

export const ArticleAttachmentContext = createContext<{
  load?: LoadAttachment;
  editable?: boolean;
  address?: (id: string) => string;
} | null>(null);

export function useAttachmentUrl(load: LoadAttachment | undefined, id: string | null | undefined) {
  const [result, setResult] = useState<{ id: string; load: LoadAttachment; url?: string }>();
  useEffect(() => {
    setResult(undefined);
    if (!load || !id) return;
    const controller = new AbortController();
    let url: string | undefined;
    void load(id, controller.signal).then(blob => {
      if (controller.signal.aborted) return;
      url = URL.createObjectURL(blob);
      setResult({id, load, url});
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
    loading: !!(id && load && !current),
  };
}
