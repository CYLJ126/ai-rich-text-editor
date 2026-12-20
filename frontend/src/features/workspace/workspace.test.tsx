import React from 'react';
import {act, cleanup, fireEvent, render, renderHook, screen, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {request} from '@umijs/max';
import * as api from '@/services/platform/workspace';
import {
  registerWorkspaceGuard,
  retainWorkspaceSelection,
  useCurrentWorkspace,
  useWorkspaceDirectory,
  useWorkspaceManagement,
  workspaceStorageKey
} from './useWorkspace';
import {AiApiError} from '@/services/arte-ai';
import WorkspaceDropdown from '@/components/Workspace/WorkspaceDropdown';
import {clearAccountSession, readValue, writeValue} from '@/features/ai/storage';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/platform/workspace', async original => ({
  ...(await original<typeof import('@/services/platform/workspace')>()),
  getWorkspace: vi.fn(),
  getWorkspacePreference: vi.fn(),
  browseAccessibleWorkspaces: vi.fn(),
  initializePersonalWorkspace: vi.fn(),
  checkWorkspaceAccess: vi.fn(),
  createWorkspace: vi.fn(),
  renameWorkspace: vi.fn(),
  getWorkspaceCommandReceipt: vi.fn(),
  updateWorkspacePreference: vi.fn(),
}));
const a = {tenantId: 'tenant', workspaceId: 'a'};
const b = {tenantId: 'tenant', workspaceId: 'b'};
const view = (scope = a): api.WorkspaceView => ({scope, name: scope.workspaceId, state: 0, currentRole: 0, version: 1});
const preference: api.WorkspacePreference = {
  defaultScope: a,
  startupScope: null,
  lastScope: null,
  favorites: [],
  version: 0
};
const reply = <T, >(data: T) => ({httpStatus: 200, body: {success: true as const, code: '200', desc: 'OK', data}});
const receipt = <T, >(value: T) => reply({
  operationId: 'operation', status: 1 as const, delivery: 0 as const, value,
  resultVersion: 1, acceptedAt: '2026-10-11T01:00:00Z', completedAt: '2026-10-11T01:00:00Z'
});
let counter = 0;
beforeEach(() => {
  vi.clearAllMocks();
  sessionStorage.clear();
  localStorage.clear();
  vi.mocked(api.getWorkspace).mockImplementation(async scope => reply(view(scope)));
  vi.mocked(api.getWorkspacePreference).mockResolvedValue(reply(preference));
  vi.mocked(api.browseAccessibleWorkspaces).mockResolvedValue({
    httpStatus: 200,
    body: {
      success: true,
      code: '200',
      desc: 'OK',
      data: {
        records: [{...view(), defaultWorkspace: true}],
        nextCursor: '00000000-0000-4000-8000-000000000001', exhausted: false
      }
    }
  });
  vi.mocked(api.checkWorkspaceAccess).mockResolvedValue(reply({allowed: true, reason: 'ALLOWED', checkedAt: 'now'}));
  vi.mocked(api.updateWorkspacePreference).mockImplementation(async request => receipt({
    ...preference,
    startupScope: request.startupScope,
    lastScope: request.lastScope,
    favorites: request.favorites,
    version: request.expectedPreferenceVersion + 1,
  }));
});
afterEach(cleanup);

it('keeps the loaded management page and cursor while saving preferences', async () => {
  const userId = `management-preference-${++counter}`;
  const hook = renderHook(() => useWorkspaceManagement(userId));
  await waitFor(() => expect(hook.result.current.loaded).toBe(true));
  const {records, nextCursor} = hook.result.current;
  const updated = receipt({...preference, favorites: [a], version: 1});
  let finish!: (value: typeof updated) => void;
  vi.mocked(api.updateWorkspacePreference).mockReturnValueOnce(new Promise(resolve => {
    finish = resolve;
  }));
  let saving!: Promise<boolean>;
  act(() => {
    saving = hook.result.current.updatePreference({favorites: [a]});
  });
  expect(hook.result.current.preferenceSaving).toBe(true);
  expect(hook.result.current.pending).toBeNull();
  expect(hook.result.current.saving).toBe(false);
  expect(hook.result.current.favorite(a)).toBe(false);
  await act(async () => {
    finish(updated);
    await expect(saving).resolves.toBe(true);
  });
  expect(hook.result.current.favorite(a)).toBe(true);
  expect(hook.result.current.preferenceSaving).toBe(false);
  expect(hook.result.current.preferenceFailure).toBeNull();
  expect(hook.result.current.records).toBe(records);
  expect(hook.result.current.nextCursor).toBe(nextCursor);
  expect(api.browseAccessibleWorkspaces).toHaveBeenCalledOnce();
  expect(api.getWorkspacePreference).toHaveBeenCalledOnce();
});

it('keeps an uncertain management preference available for retry with its original request and key', async () => {
  const userId = `management-preference-retry-${++counter}`;
  const hook = renderHook(() => useWorkspaceManagement(userId));
  await waitFor(() => expect(hook.result.current.loaded).toBe(true));
  vi.mocked(api.updateWorkspacePreference).mockRejectedValueOnce(new TypeError('network'));
  await act(async () => {
    await hook.result.current.updatePreference({startupScope: a});
  });
  expect(hook.result.current.pending).toBeNull();
  expect(hook.result.current.error).toBeNull();
  expect(hook.result.current.preferencePending?.kind).toBe('preference');
  expect(hook.result.current.preferenceFailure).toBeInstanceOf(Error);
  expect(hook.result.current.preference?.startupScope).toBeNull();
  await act(async () => {
    await expect(hook.result.current.retry()).resolves.toBe(true);
  });
  const requests = vi.mocked(api.updateWorkspacePreference).mock.calls;
  expect(requests[1].slice(0, 2)).toEqual(requests[0].slice(0, 2));
  expect(hook.result.current.preferencePending).toBeNull();
  expect(hook.result.current.preferenceFailure).toBeNull();
  expect(hook.result.current.preference?.startupScope).toEqual(a);
});

it('refreshes only preferences after a management preference version conflict', async () => {
  const userId = `management-preference-conflict-${++counter}`;
  const hook = renderHook(() => useWorkspaceManagement(userId));
  await waitFor(() => expect(hook.result.current.loaded).toBe(true));
  const {records, nextCursor} = hook.result.current;
  vi.mocked(api.updateWorkspacePreference).mockRejectedValueOnce(new AiApiError(409, {code: 'PLATFORM_VERSION_CONFLICT'}));
  vi.mocked(api.getWorkspacePreference).mockResolvedValueOnce(reply({...preference, version: 2}));
  await act(async () => {
    await expect(hook.result.current.updatePreference({startupScope: a})).resolves.toBe(false);
  });
  expect(hook.result.current.preference?.version).toBe(2);
  expect(hook.result.current.preferencePending).toBeNull();
  expect(hook.result.current.preferenceFailure?.message).toContain('偏好已在其他操作中更新');
  expect(hook.result.current.warning).toBeNull();
  expect(hook.result.current.records).toBe(records);
  expect(hook.result.current.nextCursor).toBe(nextCursor);
  expect(api.browseAccessibleWorkspaces).toHaveBeenCalledOnce();
});

it.each([false, true])('rereads only preferences after a recent workspace conflict (retry: %s)', async failsFirst => {
  const userId = `recent-workspace-conflict-${++counter}`;
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current?.scope).toEqual(a));
  const {records, nextCursor} = hook.result.current;
  render(<WorkspaceDropdown userId={userId}/>);
  const latest = {...preference, favorites: [b], version: 2};
  vi.mocked(api.getWorkspacePreference).mockResolvedValue(reply(latest));
  if (failsFirst) vi.mocked(api.getWorkspacePreference).mockRejectedValueOnce(new TypeError('network'));
  vi.mocked(api.updateWorkspacePreference).mockRejectedValueOnce(new AiApiError(409, {code: 'PLATFORM_VERSION_CONFLICT'}));

  await act(async () => {
    await expect(hook.result.current.select(b)).resolves.toBe(true);
  });
  if (failsFirst) {
    const retryRead = await screen.findByRole('button', {name: '重试读取偏好'});
    expect(hook.result.current.preference?.version).toBe(0);
    fireEvent.click(retryRead);
  }
  await waitFor(() => expect(hook.result.current.preference).toEqual(latest));
  expect(screen.queryByText('暂时无法读取最新的个人空间偏好。')).not.toBeInTheDocument();
  expect(hook.result.current.preferenceRefresh).toBeNull();
  expect(hook.result.current.versionConflict).toBeNull();
  expect(hook.result.current.pending).toBeNull();
  expect(hook.result.current.current?.scope).toEqual(b);
  expect(hook.result.current.records).toBe(records);
  expect(hook.result.current.nextCursor).toBe(nextCursor);
  expect(api.getWorkspacePreference).toHaveBeenCalledTimes(failsFirst ? 3 : 2);
  expect(api.updateWorkspacePreference).toHaveBeenCalledOnce();
  expect(api.browseAccessibleWorkspaces).toHaveBeenCalledOnce();
  expect(api.getWorkspace).toHaveBeenCalledTimes(2);
});

it('browses management candidates without a personal preference and never initializes or selects chat', async () => {
  const userId = `management-no-personal-${++counter}`;
  const selected = vi.fn();
  window.addEventListener('arte-workspace-selected', selected);
  vi.mocked(api.getWorkspacePreference).mockRejectedValueOnce(new AiApiError(404, {code: 'PLATFORM_NOT_FOUND'}));
  writeValue(workspaceStorageKey(userId, 'currentWorkspace'), a);
  const hook = renderHook(() => useWorkspaceManagement(userId));
  await waitFor(() => expect(hook.result.current.loaded).toBe(true));
  expect(hook.result.current.records).toHaveLength(1);
  expect(hook.result.current.preference).toBeNull();
  expect(api.initializePersonalWorkspace).not.toHaveBeenCalled();
  expect(api.getWorkspace).not.toHaveBeenCalled();
  expect(api.updateWorkspacePreference).not.toHaveBeenCalled();
  expect(selected).not.toHaveBeenCalled();
  expect(JSON.parse(sessionStorage.getItem(workspaceStorageKey(userId, 'currentWorkspace')) ?? 'null').value).toEqual(a);
  window.removeEventListener('arte-workspace-selected', selected);
});

it('revalidates explicit entry and retains it when opening chat without a personal preference', async () => {
  const userId = `explicit-entry-${++counter}`;
  const selected = vi.fn();
  window.addEventListener('arte-workspace-selected', selected);
  const entry = retainWorkspaceSelection(userId);
  try {
    expect(api.getWorkspacePreference).not.toHaveBeenCalled();
    vi.mocked(api.getWorkspacePreference).mockRejectedValue(new AiApiError(404, {code: 'PLATFORM_NOT_FOUND'}));
    const committed = vi.fn();
    await expect(entry.select(b, committed)).resolves.toBe(true);
    expect(committed).toHaveBeenCalledOnce();
    expect(api.getWorkspace).toHaveBeenCalledWith(b, {signal: expect.any(AbortSignal)});
    expect(selected).toHaveBeenCalledOnce();
    expect(api.initializePersonalWorkspace).not.toHaveBeenCalled();
  } finally {
    entry.release();
    window.removeEventListener('arte-workspace-selected', selected);
  }
  const chat = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(chat.result.current.loaded).toBe(true));
  expect(chat.result.current.current?.scope).toEqual(b);
  expect(api.initializePersonalWorkspace).not.toHaveBeenCalled();
  expect(api.updateWorkspacePreference).not.toHaveBeenCalled();
});

it('keeps even an explicit management directory selection local to that directory', async () => {
  const userId = `management-selection-${++counter}`;
  const selected = vi.fn();
  window.addEventListener('arte-workspace-selected', selected);
  writeValue(workspaceStorageKey(userId, 'currentWorkspace'), a);
  const hook = renderHook(() => useWorkspaceManagement(userId));
  await waitFor(() => expect(hook.result.current.loaded).toBe(true));
  await act(async () => expect(await hook.result.current.select(b)).toBe(true));
  expect(hook.result.current.current?.scope).toEqual(b);
  expect(api.updateWorkspacePreference).not.toHaveBeenCalled();
  expect(selected).not.toHaveBeenCalled();
  expect(JSON.parse(sessionStorage.getItem(workspaceStorageKey(userId, 'currentWorkspace')) ?? 'null').value).toEqual(a);
  window.removeEventListener('arte-workspace-selected', selected);
});

it('uses the public prefix and numeric view enums without fabricating AI permission', async () => {
  const actual = await vi.importActual<typeof import('@/services/platform/workspace')>('@/services/platform/workspace');
  vi.mocked(request).mockResolvedValue({status: 200, data: reply(view()).body});
  const response = await actual.getWorkspace(a);
  expect(response.body.data.currentRole).toBe(0);
  expect(request).toHaveBeenCalledWith('/arte/workspace/getWorkspace', expect.objectContaining({
    data: {scope: a},
    skipErrorHandler: true
  }));
  vi.mocked(request).mockResolvedValue({
    status: 200,
    data: reply({allowed: true, reason: 'ALLOWED', checkedAt: 'now'}).body
  });
  await actual.checkWorkspaceAccess({tenantId: 'tenant'}, 'tenant', 'tenant:workspace:create');
  expect(request).toHaveBeenLastCalledWith('/arte/workspace/access/checkWorkspaceAccess', expect.objectContaining({
    data: {
      scope: {tenantId: 'tenant'},
      resourceType: 'tenant',
      action: 'tenant:workspace:create'
    }
  }));
});
it('loads a real default workspace and preserves directory continuation', async () => {
  const userId = `account-${++counter}`;
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current?.scope).toEqual(a));
  expect(hook.result.current.nextCursor).toBe('00000000-0000-4000-8000-000000000001');
  expect(api.initializePersonalWorkspace).not.toHaveBeenCalled();
});
it('falls back from an inaccessible startup preference to the real default', async () => {
  vi.mocked(api.getWorkspacePreference).mockResolvedValue(reply({...preference, startupScope: b}));
  vi.mocked(api.getWorkspace).mockImplementation(async scope => {
    if (scope.workspaceId === 'b') throw new AiApiError(404, {desc: 'hidden'});
    return reply(view(scope));
  });
  const userId = `account-${++counter}`;
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current?.scope).toEqual(a));
  expect(hook.result.current.warning).toContain('已回到个人默认空间');
});
it('does not let a late directory response overwrite a deliberate selection', async () => {
  const userId = `account-${++counter}`;
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current?.scope).toEqual(a));
  let resolve!: (value: ReturnType<typeof reply<api.WorkspaceView>>) => void;
  vi.mocked(api.getWorkspace).mockImplementation(scope => scope.workspaceId === 'a' ? new Promise(done => {
    resolve = done;
  }) : Promise.resolve(reply(view(scope))));
  let loading!: Promise<void>;
  act(() => {
    loading = hook.result.current.load();
  });
  await waitFor(() => expect(resolve).toBeTypeOf('function'));
  await act(async () => {
    await hook.result.current.select(b);
  });
  await act(async () => {
    resolve(reply(view(a)));
    await loading;
  });
  expect(hook.result.current.current?.scope).toEqual(b);
});
it('restores an uncertain workspace command using the original request and key', async () => {
  const userId = `account-${++counter}`;
  const original = {
    kind: 'create',
    key: 'original-key',
    request: {tenantId: 'tenant', name: 'original', description: 'description'}
  };
  writeValue(`arte.ai.workspaceOperation.v1.${encodeURIComponent(JSON.stringify([userId]))}`, original);
  vi.mocked(api.createWorkspace).mockRejectedValue(new TypeError('network'));
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await act(async () => {
    await hook.result.current.retry();
  });
  expect(api.createWorkspace).toHaveBeenCalledWith(original.request, original.key, expect.anything());
  expect(hook.result.current.pending).toEqual(original);
});
it('shares selection within the same account and tab but never reads a different account cache', async () => {
  const userId = `account-${++counter}`;
  const first = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(first.result.current.current?.scope).toEqual(a));
  await act(async () => {
    await first.result.current.select(b);
  });
  const second = renderHook(() => useWorkspaceDirectory(userId));
  const otherUserId = `account-${++counter}`;
  const other = renderHook(() => useWorkspaceDirectory(otherUserId));
  await waitFor(() => expect(other.result.current.current?.scope).toEqual(a));
  expect(second.result.current.current?.scope).toEqual(b);
});

it('shares directory, preference and in-flight startup reads between header and module consumers', async () => {
  const userId = `account-${++counter}`;
  const first = renderHook(() => useWorkspaceDirectory(userId));
  const second = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(first.result.current.current?.scope).toEqual(a));
  expect(second.result.current.records).toEqual(first.result.current.records);
  expect(second.result.current.preference).toEqual(first.result.current.preference);
  expect(api.getWorkspacePreference).toHaveBeenCalledTimes(1);
  expect(api.browseAccessibleWorkspaces).toHaveBeenCalledTimes(1);
});
it('restores the last opened space before the startup preference', async () => {
  const userId = `account-${++counter}`;
  writeValue(workspaceStorageKey(userId, 'currentWorkspace'), b);
  const localKey = workspaceStorageKey(userId, 'recentWorkspace');
  writeValue(localKey, b, true);
  vi.mocked(api.getWorkspacePreference).mockResolvedValue(reply({...preference, startupScope: a, lastScope: b}));
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current?.scope).toEqual(b));
  expect(api.getWorkspace).toHaveBeenCalledExactlyOnceWith(b, expect.anything());
  expect(readValue(localKey, true).value).toEqual(b);
});

it('persists a confirmed selection across sessions for its account only', async () => {
  const userId = `account-${++counter}`;
  const first = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(first.result.current.current?.scope).toEqual(a));
  await act(async () => {
    await first.result.current.select(b);
  });
  first.unmount();
  clearAccountSession(userId);
  expect(sessionStorage.getItem(workspaceStorageKey(userId, 'currentWorkspace'))).toBeNull();

  const restored = renderHook(() => useWorkspaceDirectory(userId));
  const otherUserId = `account-${++counter}`;
  const other = renderHook(() => useWorkspaceDirectory(otherUserId));
  await waitFor(() => expect(restored.result.current.current?.scope).toEqual(b));
  await waitFor(() => expect(other.result.current.current?.scope).toEqual(a));
});

it('tries the startup space after the browser recent space is no longer accessible', async () => {
  const userId = `account-${++counter}`;
  const unavailable = {...a, workspaceId: 'deleted'};
  writeValue(workspaceStorageKey(userId, 'recentWorkspace'), unavailable, true);
  vi.mocked(api.getWorkspacePreference).mockResolvedValue(reply({...preference, startupScope: b}));
  vi.mocked(api.getWorkspace).mockRejectedValueOnce(new AiApiError(403, {desc: 'hidden'}));
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current?.scope).toEqual(b));
  expect(api.getWorkspace).toHaveBeenNthCalledWith(1, unavailable, expect.anything());
  expect(api.getWorkspace).toHaveBeenNthCalledWith(2, b, expect.anything());
});

it('retries the same recent space after a temporary failure without falling through', async () => {
  const userId = `account-${++counter}`;
  const localKey = workspaceStorageKey(userId, 'recentWorkspace');
  writeValue(localKey, b, true);
  vi.mocked(api.getWorkspace).mockRejectedValueOnce(new AiApiError(503, {desc: 'unavailable'}));
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.loaded).toBe(true));
  expect(hook.result.current.current).toBeNull();
  expect(api.getWorkspace).toHaveBeenCalledExactlyOnceWith(b, expect.anything());
  expect(readValue(localKey, true).value).toEqual(b);
  await act(() => hook.result.current.load());
  expect(hook.result.current.current?.scope).toEqual(b);
});
it('does not switch this tab when another tab changes navigation preferences', async () => {
  const userId = `account-${++counter}`;
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current?.scope).toEqual(a));
  act(() => window.dispatchEvent(new StorageEvent('storage', {
    key: workspaceStorageKey(userId, 'currentWorkspace'),
    newValue: JSON.stringify(b)
  })));
  expect(hook.result.current.current?.scope).toEqual(a);
  expect(api.getWorkspace).toHaveBeenCalledTimes(1);
});
it('initializes a first-time account only on the authoritative missing-preference response', async () => {
  const userId = `account-${++counter}`;
  vi.mocked(api.getWorkspacePreference).mockRejectedValueOnce(new AiApiError(404, {code: 'PLATFORM_NOT_FOUND'}));
  vi.mocked(api.initializePersonalWorkspace).mockResolvedValue(receipt({
    tenant: {id: 'tenant', name: '个人租户', type: 0, state: 0, currentRole: 0, version: 0},
    workspace: view(),
    preference,
  }));
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current?.scope).toEqual(a));
  expect(api.initializePersonalWorkspace).toHaveBeenCalledTimes(1);
  expect(api.initializePersonalWorkspace).toHaveBeenCalledWith(expect.any(String), expect.objectContaining({signal: expect.any(AbortSignal)}));
  expect(hook.result.current.personalTenant?.name).toBe('个人租户');
});
it.each([401, 403, 503])('does not initialize a new space on HTTP %s or retain an unauthorized selection', async status => {
  const userId = `account-${++counter}`;
  vi.mocked(api.getWorkspacePreference).mockRejectedValue(new AiApiError(status, {code: 'PLATFORM_AUTHORITY_UNAVAILABLE'}));
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.error).toBeInstanceOf(AiApiError));
  expect(api.initializePersonalWorkspace).not.toHaveBeenCalled();
  expect(hook.result.current.current).toBeNull();
});
it('never automatically retries a restored initialization with an uncertain result', async () => {
  const userId = `account-${++counter}`;
  const operation = {kind: 'initialize', key: 'first-key'};
  writeValue(workspaceStorageKey(userId, 'workspaceOperation'), operation);
  vi.mocked(api.getWorkspacePreference).mockRejectedValue(new AiApiError(404, {code: 'PLATFORM_NOT_FOUND'}));
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.loading).toBe(false));
  expect(api.initializePersonalWorkspace).not.toHaveBeenCalled();
  expect(hook.result.current.pending).toEqual(operation);
});
it('keeps rename target, version, contents and key across uncertain retries and refresh', async () => {
  const userId = `account-${++counter}`;
  vi.mocked(api.renameWorkspace).mockRejectedValue(new TypeError('network'));
  const first = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(first.result.current.current?.scope).toEqual(a));
  await act(async () => {
    await first.result.current.rename(view(), '新名称', '新描述');
  });
  const original = vi.mocked(api.renameWorkspace).mock.calls[0].slice(0, 2);
  first.unmount();
  const second = renderHook(() => useWorkspaceDirectory(userId));
  await act(async () => {
    await second.result.current.retry();
  });
  expect(vi.mocked(api.renameWorkspace).mock.calls[1].slice(0, 2)).toEqual(original);
  expect(original[0]).toEqual({scope: a, expectedVersion: 1, name: '新名称', description: '新描述'});
});
it('preserves idempotency conflicts rather than replacing the original operation key', async () => {
  const userId = `account-${++counter}`;
  vi.mocked(api.renameWorkspace).mockRejectedValue(new AiApiError(409, {code: 'PLATFORM_IDEMPOTENCY_CONFLICT'}));
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current).not.toBeNull());
  await act(async () => {
    await hook.result.current.rename(view(), '改名', '');
  });
  const pending = hook.result.current.pending;
  await act(async () => {
    await hook.result.current.retry();
  });
  expect(hook.result.current.pending).toEqual(pending);
  expect(api.renameWorkspace).toHaveBeenCalledTimes(2);
});
it('refreshes a version conflict without automatically resubmitting a renamed space', async () => {
  const userId = `account-${++counter}`;
  vi.mocked(api.renameWorkspace).mockRejectedValue(new AiApiError(409, {code: 'PLATFORM_VERSION_CONFLICT'}));
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current).not.toBeNull());
  await act(async () => {
    await hook.result.current.rename(view(), '改名', '');
  });
  expect(hook.result.current.pending).toBeNull();
  expect(hook.result.current.versionConflict?.kind).toBe('rename');
  expect(api.renameWorkspace).toHaveBeenCalledTimes(1);
});
it('queries a known server receipt ID instead of issuing another write', async () => {
  const userId = `account-${++counter}`;
  writeValue(workspaceStorageKey(userId, 'workspaceOperation'), {
    kind: 'rename', key: 'original-key', operationId: 'known-operation',
    request: {scope: a, expectedVersion: 1, name: '改名', description: ''}
  });
  vi.mocked(api.getWorkspaceCommandReceipt).mockResolvedValue(receipt(view()));
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await act(async () => {
    await hook.result.current.retry();
  });
  expect(api.getWorkspaceCommandReceipt).toHaveBeenCalledWith('known-operation', expect.anything());
  expect(api.renameWorkspace).not.toHaveBeenCalled();
  expect(hook.result.current.pending).toBeNull();
});
it('requires module protection before a delayed selection is committed', async () => {
  const userId = `account-${++counter}`;
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current?.scope).toEqual(a));
  let proceed: (() => void) | undefined;
  const unregister = registerWorkspaceGuard(userId, (_scope, next) => {
    proceed = next;
  });
  await act(async () => {
    await hook.result.current.select(b);
  });
  expect(hook.result.current.current?.scope).toEqual(a);
  await act(async () => {
    proceed?.();
  });
  expect(hook.result.current.current?.scope).toEqual(b);
  unregister();
});
it('cancels stale selection responses and aborts observers when the account is cleared', async () => {
  const userId = `account-${++counter}`;
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  const shared = renderHook(() => useCurrentWorkspace(userId));
  await waitFor(() => expect(hook.result.current.current).not.toBeNull());
  let finish!: (response: ReturnType<typeof reply<api.WorkspaceView>>) => void;
  vi.mocked(api.getWorkspace).mockImplementation(() => new Promise(resolve => {
    finish = resolve;
  }));
  let selecting!: Promise<boolean>;
  act(() => {
    selecting = hook.result.current.select(b);
  });
  act(() => window.dispatchEvent(new CustomEvent('arte-account-session-cleared', {detail: userId})));
  await act(async () => {
    finish(reply(view(b)));
    await selecting;
  });
  expect(shared.result.current).toBeNull();
  expect(hook.result.current.current).toBeNull();
});
it('blocks new commands and navigation on a damaged operation snapshot', async () => {
  const userId = `account-${++counter}`;
  writeValue(workspaceStorageKey(userId, 'workspaceOperation'), {kind: 'rename', key: 'bad', request: {scope: a}});
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current).not.toBeNull());
  await act(async () => {
    await hook.result.current.rename(view(), '改名', '');
    await hook.result.current.select(b);
  });
  expect(hook.result.current.recoveryBlocked).toBe(true);
  expect(api.renameWorkspace).not.toHaveBeenCalled();
  expect(hook.result.current.current?.scope).toEqual(a);
});
it.each(['resolved', 'rejected'])('ignores a stale %s refresh started while a selection request was in flight', async outcome => {
  const userId = `account-${++counter}`;
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current?.scope).toEqual(a));
  let finishSelection!: (response: ReturnType<typeof reply<api.WorkspaceView>>) => void;
  let finishRefresh!: () => void;
  vi.mocked(api.getWorkspace).mockImplementation(scope => new Promise((resolve, reject) => {
    if (scope.workspaceId === 'b') finishSelection = resolve;
    else finishRefresh = () => outcome === 'resolved' ? resolve(reply(view(a))) : reject(new AiApiError(401, {code: 'UNAUTHORIZED'}));
  }));
  // Keep the preference write uncertain, so its post-write refresh cannot mask the competing old response.
  vi.mocked(api.updateWorkspacePreference).mockRejectedValue(new TypeError('network'));
  let selecting!: Promise<boolean>;
  let refreshing!: Promise<void>;
  act(() => {
    selecting = hook.result.current.select(b);
    refreshing = hook.result.current.load();
  });
  await waitFor(() => expect(finishRefresh).toBeTypeOf('function'));
  await act(async () => {
    finishSelection(reply(view(b)));
    await selecting;
  });
  await act(async () => {
    finishRefresh();
    await refreshing;
  });
  expect(hook.result.current.current?.scope).toEqual(b);
  expect(hook.result.current.error).toBeInstanceOf(TypeError);
});

it('continues after an empty browse page without fetching an exact total or resetting selection', async () => {
  const cursor = '00000000-0000-4000-8000-000000000002';
  vi.mocked(api.browseAccessibleWorkspaces).mockResolvedValueOnce(reply({
    records: [],
    nextCursor: cursor,
    exhausted: false
  }));
  const userId = `account-${++counter}`;
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current?.scope).toEqual(a));
  expect(hook.result.current.records).toEqual([]);
  expect(hook.result.current.exhausted).toBe(false);
  vi.mocked(api.browseAccessibleWorkspaces).mockResolvedValueOnce(reply({
    records: [{...view(b), defaultWorkspace: false}], nextCursor: null, exhausted: true,
  }));
  const selections = vi.mocked(api.getWorkspace).mock.calls.length;
  await act(async () => {
    await hook.result.current.loadMore();
  });
  expect(hook.result.current.records.map(record => record.scope)).toEqual([b]);
  expect(hook.result.current.exhausted).toBe(true);
  expect(api.browseAccessibleWorkspaces).toHaveBeenLastCalledWith(cursor, '', expect.anything());
  expect(api.getWorkspace).toHaveBeenCalledTimes(selections);
});

it('preserves records and offers a restart when the continuation expires', async () => {
  const userId = `account-${++counter}`;
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.loaded).toBe(true));
  vi.mocked(api.browseAccessibleWorkspaces).mockRejectedValueOnce(new AiApiError(410, {
    code: 'PLATFORM_CURSOR_EXPIRED',
    desc: 'expired'
  }));
  await act(async () => {
    await hook.result.current.loadMore();
  });
  expect(hook.result.current.cursorExpired).toBe(true);
  expect(hook.result.current.records).toHaveLength(1);
  const calls = vi.mocked(api.browseAccessibleWorkspaces).mock.calls.length;
  await act(async () => {
    await hook.result.current.loadMore();
  });
  expect(api.browseAccessibleWorkspaces).toHaveBeenCalledTimes(calls);
  await act(async () => {
    await hook.result.current.load();
  });
  expect(api.browseAccessibleWorkspaces).toHaveBeenLastCalledWith(null, '', expect.anything());
  expect(hook.result.current.cursorExpired).toBe(false);
});

it('search starts at the beginning and late continuation responses cannot overwrite it', async () => {
  const userId = `account-${++counter}`;
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.loaded).toBe(true));
  let finish!: (response: ReturnType<typeof reply<api.WorkspaceBrowsePage>>) => void;
  vi.mocked(api.browseAccessibleWorkspaces).mockImplementationOnce(() => new Promise(resolve => {
    finish = resolve;
  }));
  let more!: Promise<void>;
  act(() => {
    more = hook.result.current.loadMore();
  });
  vi.mocked(api.browseAccessibleWorkspaces).mockResolvedValueOnce(reply({
    records: [],
    nextCursor: null,
    exhausted: true
  }));
  await act(async () => {
    await hook.result.current.setSearch('missing');
  });
  await act(async () => {
    finish(reply({records: [{...view(b), defaultWorkspace: false}], nextCursor: null, exhausted: true}));
    await more;
  });
  expect(hook.result.current.search).toBe('missing');
  expect(hook.result.current.records).toEqual([]);
  expect(api.browseAccessibleWorkspaces).toHaveBeenLastCalledWith(null, 'missing', expect.anything());
});

it('only invokes explicit chat navigation after the protected selection actually commits', async () => {
  const userId = `account-${++counter}`;
  const hook = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(hook.result.current.current?.scope).toEqual(a));
  let commit: (() => void) | undefined;
  const unregister = registerWorkspaceGuard(userId, (_scope, proceed) => {
    commit = proceed;
  });
  const navigate = vi.fn();
  await act(async () => {
    await hook.result.current.select(b, navigate);
  });
  expect(navigate).not.toHaveBeenCalled();
  expect(hook.result.current.current?.scope).toEqual(a);
  await act(async () => {
    commit?.();
  });
  expect(hook.result.current.current?.scope).toEqual(b);
  expect(navigate).toHaveBeenCalledTimes(1);
  unregister();
});

it('keeps management browsing, creation and preference changes independent of chat selection', async () => {
  const userId = `management-${++counter}`;
  const chat = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(chat.result.current.current?.scope).toEqual(a));
  const selected = vi.fn();
  window.addEventListener('arte-workspace-selected', selected);
  const stored = sessionStorage.getItem(workspaceStorageKey(userId, 'currentWorkspace'));
  const management = renderHook(() => useWorkspaceManagement(userId));
  await waitFor(() => expect(management.result.current.loaded).toBe(true));
  expect(management.result.current.current).toBeNull();
  vi.mocked(api.createWorkspace).mockResolvedValue(receipt(view(b)));
  await act(async () => {
    expect(await management.result.current.create('b', '', b.tenantId)).toBe(true);
  });
  expect(management.result.current.savedWorkspace()?.scope).toEqual(b);
  expect(chat.result.current.current?.scope).toEqual(a);
  expect(sessionStorage.getItem(workspaceStorageKey(userId, 'currentWorkspace'))).toBe(stored);
  expect(selected).not.toHaveBeenCalled();
  expect(api.updateWorkspacePreference).not.toHaveBeenCalled();
  window.removeEventListener('arte-workspace-selected', selected);
});

it('updates shared metadata for the same chat space without selecting a different space', async () => {
  const userId = `metadata-${++counter}`;
  const chat = renderHook(() => useWorkspaceDirectory(userId));
  const management = renderHook(() => useWorkspaceManagement(userId));
  await waitFor(() => expect(chat.result.current.current?.scope).toEqual(a));
  await waitFor(() => expect(management.result.current.loaded).toBe(true));
  vi.mocked(api.renameWorkspace).mockResolvedValue(receipt({...view(b), name: 'B changed', version: 2}));
  await act(async () => {
    await management.result.current.rename(view(b), 'B changed', '');
  });
  expect(chat.result.current.current?.name).toBe('a');
  vi.mocked(api.renameWorkspace).mockResolvedValue(receipt({...view(a), name: 'A changed', version: 2}));
  await act(async () => {
    await management.result.current.rename(view(a), 'A changed', '');
  });
  expect(chat.result.current.current?.name).toBe('A changed');
  expect(chat.result.current.current?.scope).toEqual(a);
  expect(api.updateWorkspacePreference).not.toHaveBeenCalled();
});

it('does not send a management mutation when its recovery record cannot be persisted', async () => {
  const userId = `blocked-management-${++counter}`;
  const management = renderHook(() => useWorkspaceManagement(userId));
  await waitFor(() => expect(management.result.current.loaded).toBe(true));
  const storage = vi.spyOn(sessionStorage, 'setItem').mockImplementation(() => {
    throw new Error('storage unavailable');
  });
  try {
    await act(async () => {
      expect(await management.result.current.create('new', '', a.tenantId)).toBe(false);
    });
    expect(api.createWorkspace).not.toHaveBeenCalled();
    expect(management.result.current.recoveryBlocked).toBe(true);
  } finally {
    storage.mockRestore();
  }
});

it('rereads shared metadata from another tab without committing a chat selection', async () => {
  const userId = `remote-metadata-${++counter}`;
  const chat = renderHook(() => useWorkspaceDirectory(userId));
  await waitFor(() => expect(chat.result.current.current?.scope).toEqual(a));
  vi.mocked(api.getWorkspace).mockResolvedValue(reply({...view(a), name: '远端新名称', version: 3}));
  act(() => window.dispatchEvent(new StorageEvent('storage', {
    key: 'arte.workspace.metadata.revision',
    newValue: JSON.stringify({userId, scope: a, revision: 'new'})
  })));
  await waitFor(() => expect(chat.result.current.current?.name).toBe('远端新名称'));
  expect(chat.result.current.current?.scope).toEqual(a);
  expect(api.updateWorkspacePreference).not.toHaveBeenCalled();
});
