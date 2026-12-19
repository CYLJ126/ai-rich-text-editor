import {useEffect, useRef, useState} from 'react';
import {AiApiError} from '@/services/arte-ai/request';
import {getWorkspace, type WorkspacePreference, type WorkspaceScope, type WorkspaceView} from '@/services/platform/workspace';
import {sameScope} from '@/features/ai/storage';
import {workspaceSelectionOrder} from './workspaceSelection';

type WorkspaceOption = Pick<WorkspaceView, 'scope' | 'name' | 'state' | 'identity'>;

export function useDefaultWorkspace({userId, available, recent, preference, readOutsideDirectory, tenantId, writableOnly}: {
  userId: string;
  available: readonly WorkspaceOption[];
  recent: readonly (WorkspaceScope | null | undefined)[];
  preference?: WorkspacePreference | null;
  readOutsideDirectory?: boolean;
  tenantId?: string;
  writableOnly?: boolean;
}): WorkspaceOption | undefined {
  const candidates = workspaceSelectionOrder(recent, preference).filter(scope => !tenantId || scope.tenantId === tenantId);
  const key = JSON.stringify([userId, candidates]);
  const options = useRef(available);
  options.current = available;
  const listed = candidates.map(scope => available.find(item => sameScope(scope, item.scope)
    && (!writableOnly || item.state === 0))).find(Boolean);
  const needsRead = !!(readOutsideDirectory && candidates.length && !sameScope(listed?.scope, candidates[0]));
  const [resolved, setResolved] = useState<{key: string; workspace?: WorkspaceOption}>();

  useEffect(() => {
    if (!needsRead) return;
    const read = new AbortController();
    const logout = (event: Event) => {
      if ((event as CustomEvent<string>).detail === userId) {
        read.abort();
        setResolved(undefined);
      }
    };
    window.addEventListener('arte-account-session-cleared', logout);
    const [, ordered] = JSON.parse(key) as [string, WorkspaceScope[]];
    void (async () => {
      for (const scope of ordered) {
        if (read.signal.aborted) return;
        const known = options.current.find(item => sameScope(scope, item.scope));
        if (known) {
          if (writableOnly && known.state !== 0) continue;
          setResolved({key, workspace: known});
          return;
        }
        try {
          const {body} = await getWorkspace(scope, {signal: read.signal});
          if (read.signal.aborted) return;
          if (!sameScope(body.data.scope, scope)) return;
          if (writableOnly && body.data.state !== 0) continue;
          setResolved({key, workspace: body.data});
          return;
        } catch (error) {
          if (!(error instanceof AiApiError) || ![403, 404].includes(error.httpStatus)) return;
        }
      }
      if (!read.signal.aborted) setResolved({key});
    })();
    return () => {
      read.abort();
      window.removeEventListener('arte-account-session-cleared', logout);
    };
  }, [key, needsRead, writableOnly, userId]);

  return needsRead ? (resolved?.key === key ? resolved.workspace : undefined) : listed;
}
