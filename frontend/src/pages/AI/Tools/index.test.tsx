import React from 'react';
import {cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import ToolsPage from './index';
import {getWorkspace, type WorkspaceView} from '@/services/platform/workspace';
import {getWorkspaceAi} from '@/services/platform/ai';

const state = vi.hoisted(() => ({
  search: '',
  workspace: {
    scope: {tenantId: 'tenant', workspaceId: 'space'}, name: '空间', state: 0, currentRole: 0, version: 0,
  } as WorkspaceView | null
}));
vi.mock('@umijs/max', () => ({
  history: {push: vi.fn()},
  useLocation: () => ({search: state.search}),
  useModel: () => ({initialState: {currentUser: {id: 'user'}}})
}));
vi.mock('@/features/workspace/useWorkspace', () => ({
  useCurrentWorkspace: () => state.workspace,
  protectWorkspaceChange: vi.fn(),
}));
vi.mock('@/features/workspace/WorkspaceQuickSelect', () => ({default: () => <p>空间切换</p>}));
vi.mock('@/features/aitool/ToolWorkspace', () => ({
  default: ({tabBarExtraContent, initialAction}: { tabBarExtraContent?: React.ReactNode; initialAction?: string }) =>
    <>{tabBarExtraContent}<p>工具消费者</p>{initialAction && <p>任务 {initialAction}</p>}</>
}));
vi.mock('@/services/platform/workspace', async original => ({
  ...await original<typeof import('@/services/platform/workspace')>(), getWorkspace: vi.fn(),
}));
vi.mock('@/services/platform/ai', () => ({getWorkspaceAi: vi.fn()}));

beforeEach(() => {
  vi.resetAllMocks();
  state.search = '';
  state.workspace = {
    scope: {tenantId: 'tenant', workspaceId: 'space'},
    name: '空间',
    state: 0,
    currentRole: 0,
    version: 0
  };
});
afterEach(cleanup);

it('prepares AI on direct entry to a new space before mounting tool consumers', async () => {
  let finish!: () => void;
  vi.mocked(getWorkspaceAi).mockImplementation(() => new Promise(resolve => {
    finish = () => resolve({body: {data: {needsImport: false}}} as never);
  }));
  render(<ToolsPage/>);
  expect(screen.getByText('空间切换')).toBeInTheDocument();
  expect(screen.queryByRole('heading', {name: 'AI 工具'})).not.toBeInTheDocument();
  expect(screen.queryByText('工具消费者')).not.toBeInTheDocument();
  expect(getWorkspaceAi).toHaveBeenCalledWith(state.workspace!.scope, expect.objectContaining({signal: expect.any(AbortSignal)}));
  finish();
  expect(await screen.findByText('工具消费者')).toBeInTheDocument();
});

it('keeps space navigation available and retries AI preparation after failure', async () => {
  vi.mocked(getWorkspaceAi).mockRejectedValueOnce(new TypeError('network'))
    .mockResolvedValueOnce({body: {data: {needsImport: false}}} as never);
  render(<ToolsPage/>);
  fireEvent.click(await screen.findByRole('button', {name: '重新检查'}));
  expect(await screen.findByText('工具消费者')).toBeInTheDocument();
  expect(screen.getByText('空间切换')).toBeInTheDocument();
  await waitFor(() => expect(getWorkspaceAi).toHaveBeenCalledTimes(2));
});

it('shows initial AI configuration when the space has no published template', async () => {
  vi.mocked(getWorkspaceAi).mockResolvedValue({body: {data: {needsImport: true}}} as never);
  render(<ToolsPage/>);
  expect(await screen.findByText('平台审核目录尚未准备，请联系平台配置管理员。')).toBeInTheDocument();
  expect(screen.queryByText('工具消费者')).not.toBeInTheDocument();
  expect(screen.getByText('空间切换')).toBeInTheDocument();
});

it('only offers space selection when no space is selected and never renders a management drawer', () => {
  state.workspace = null;
  render(<ToolsPage/>);
  expect(screen.getByText('空间切换')).toBeInTheDocument();
  expect(screen.getByText('请从上方选择工作空间。')).toBeInTheDocument();
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  expect(screen.queryByText('空间管理')).not.toBeInTheDocument();
  expect(screen.queryByText('新建工作空间')).not.toBeInTheDocument();
  expect(getWorkspaceAi).not.toHaveBeenCalled();
});

it.each(['continue', 'title', 'polish', 'section-summary'])('opens the %s settings in the article workspace without changing the current workspace', async task => {
  state.search = `?task=${task}&tenantId=tenant&workspaceId=article-space`;
  const articleScope = {tenantId: 'tenant', workspaceId: 'article-space'};
  vi.mocked(getWorkspace).mockResolvedValue({body: {data: {...state.workspace!, scope: articleScope}}} as never);
  vi.mocked(getWorkspaceAi).mockResolvedValue({body: {data: {needsImport: false}}} as never);
  render(<ToolsPage/>);
  expect(await screen.findByText(`任务 ${task}`)).toBeVisible();
  expect(getWorkspaceAi).toHaveBeenCalledWith(articleScope, expect.any(Object));
  expect(state.workspace?.scope.workspaceId).toBe('space');
});
