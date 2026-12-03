import {useCallback, useEffect, useState} from 'react';

export const ACTION_SUCCESS_NOTICE_MS = 2_000;

export function useActionNotice() {
  const [notice, updateNotice] = useState<{message: string; durationMs?: number}>();

  useEffect(() => {
    if (!notice?.durationMs) {
      return;
    }
    const timer = window.setTimeout(() => {
      updateNotice(current => current === notice ? undefined : current);
    }, notice.durationMs);
    return () => window.clearTimeout(timer);
  }, [notice]);

  const setNotice = useCallback((message: string, durationMs?: number) => {
    updateNotice(message ? {message, durationMs} : undefined);
  }, []);

  return [notice?.message ?? '', setNotice] as const;
}
