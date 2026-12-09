import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {renderHook, waitFor} from '@testing-library/react';
import {request} from '@umijs/max';
import type {PropsWithChildren} from 'react';
import {expect, it, vi} from 'vitest';
import {catalogPermission, rootChecks, useCatalogAccess, workspaceTarget} from './catalogAccess';

vi.mock('@umijs/max', () => ({request: vi.fn()}));

it('combines simultaneous directory permission checks and preserves each action result', async () => {
  const client = new QueryClient();
  const scope = {tenantId: 'tenant', workspaceId: 'space'};
  const shared = rootChecks(scope);
  const other = rootChecks({...scope, workspaceId: 'other'});
  vi.mocked(request).mockImplementation(async (_url: string, options?: {data?: unknown}) => {
    const payload = options?.data as {requests: typeof shared} | undefined;
    if (!payload) throw new Error('Missing catalog access requests');
    const {requests} = payload;
    return {status: 200, data: {success: true, code: '100000', desc: 'OK',
      data: requests.map(check => ({...check, allowed: check.action === catalogPermission.createFolder}))}};
  });
  const {result} = renderHook(() => [
    useCatalogAccess('user', true, [shared]),
    useCatalogAccess('user', true, [[shared[0], ...other]]),
  ], {wrapper: ({children}: PropsWithChildren) => <QueryClientProvider client={client}>{children}</QueryClientProvider>});

  await waitFor(() => expect(result.current[1].allows(other[0].target, catalogPermission.createArticle)).toBe(false));
  expect(result.current[0].allows(workspaceTarget(scope), catalogPermission.createFolder)).toBe(true);
  expect(result.current[1].allows(workspaceTarget(scope), catalogPermission.createFolder)).toBe(true);
  expect(request).toHaveBeenCalledExactlyOnceWith('/arte/resource/access/batchCheckResourceAccess', expect.objectContaining({
    data: {requests: [...shared, ...other]},
  }));
});
