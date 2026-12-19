import {readValue, sameScope, workspaceStorageKey, writeValue} from '@/features/ai/storage';
import {workspaceScopeSchema, type WorkspacePreference, type WorkspaceScope} from '@/services/platform/workspace';

type Preferences = Pick<WorkspacePreference, 'startupScope' | 'defaultScope'>;
type Candidate = WorkspaceScope | null | undefined;

export function workspaceSelectionOrder(recent: readonly Candidate[], preference?: Preferences | null): WorkspaceScope[] {
  const ordered: WorkspaceScope[] = [];
  for (const candidate of [...recent, preference?.startupScope, preference?.defaultScope]) {
    if (candidate && !ordered.some(scope => sameScope(scope, candidate))) ordered.push(candidate);
  }
  return ordered;
}

export function readWorkspaceSelection(userId: string, purpose: string): WorkspaceScope | undefined {
  const key = workspaceStorageKey(userId, purpose);
  return workspaceScopeSchema.safeParse(readValue(key, true).value).data
    ?? workspaceScopeSchema.safeParse(readValue(key).value).data;
}

export function rememberWorkspaceSelection(userId: string, purpose: string, scope: WorkspaceScope) {
  const key = workspaceStorageKey(userId, purpose);
  if (!writeValue(key, scope, true)) writeValue(key, scope);
}

