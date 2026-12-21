import React, {useState} from 'react';
import {act, cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {history} from '@umijs/max';
import {useAliveController} from 'react-activation';
import TabsLayout from './index';
import ConfigurationBoundary, {useConfigurationDraft} from '@/features/configuration/ConfigurationBoundary';

vi.mock('@umijs/max', async () => {
  const {createMemoryHistory} = await import('history');
  const {useSyncExternalStore} = await import('react');
  const {createIntl} = await import('react-intl');
  const {default: messages} = await import('@/locales/zh-CN/menu');
  const intl = createIntl({locale: 'zh-CN', messages});
  const history = createMemoryHistory({initialEntries: ['/Environment/Models']});
  return {
    history,
    useLocation: () => useSyncExternalStore(listener => history.listen(listener), () => history.location),
    useIntl: () => intl
  };
});
vi.mock('react-activation', () => ({useAliveController: vi.fn()}));
vi.mock('@/features/workspace/useWorkspace', () => ({
  registerWorkspaceGuard: vi.fn(() => () => {
  })
}));
const drop = vi.fn(async () => true);
beforeEach(() => {
  vi.clearAllMocks();
  history.replace('/Environment/Models');
  vi.mocked(useAliveController).mockReturnValue({drop, getCachingNodes: () => []} as never);
});
afterEach(cleanup);

function Draft() {
  const [dirty, setDirty] = useState(true);
  useConfigurationDraft({
    group: 'models', label: '模型草稿', status: dirty ? 'dirty' : 'clean', discard: () => {
      setDirty(false);
      return true;
    }
  });
  return null;
}

it('retains the cached page and active route until closing is confirmed', async () => {
  render(<ConfigurationBoundary userId="alice"><TabsLayout/><Draft/></ConfigurationBoundary>);
  fireEvent.click(await screen.findByRole('button', {name: '关闭 模型配置'}));
  expect(drop).not.toHaveBeenCalled();
  expect(history.location.pathname).toBe('/Environment/Models');
  fireEvent.click(screen.getByRole('button', {name: '留在本页'}));
  expect(drop).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '关闭 模型配置'}));
  fireEvent.click(screen.getByRole('button', {name: '放弃修改并继续'}));
  await waitFor(() => expect(drop).toHaveBeenCalledWith('/Environment/Models'));
  expect(history.location.pathname).toBe('/HomePage');
});

it('does not mark another top tab active while routing is blocked', async () => {
  render(<ConfigurationBoundary userId="alice"><TabsLayout/><Draft/></ConfigurationBoundary>);
  await screen.findByRole('tab', {name: /模型配置/});
  fireEvent.click(screen.getByRole('tab', {name: '首页'}));
  expect(history.location.pathname).toBe('/Environment/Models');
  expect(screen.getByRole('tab', {name: /模型配置/})).toHaveAttribute('aria-selected', 'true');
  fireEvent.click(screen.getByRole('button', {name: '留在本页'}));
  act(() => history.replace('/Environment/Models'));
  expect(drop).not.toHaveBeenCalled();
});

it('reuses the model configuration tab when opening the egress tab directly', async () => {
  render(<TabsLayout/>);
  await screen.findByRole('tab', {name: /模型配置/});
  act(() => history.push('/Environment/Models?tab=egress'));
  expect(screen.getAllByRole('tab', {name: /模型配置/})).toHaveLength(1);
  expect(screen.getByRole('tab', {name: /模型配置/})).toHaveAttribute('aria-selected', 'true');
});

it('translates a refreshed path with a trailing slash and reuses the same model tab', async () => {
  history.replace('/Environment/Models/?tab=egress');
  render(<TabsLayout/>);
  expect(await screen.findByTitle('模型配置')).toBeVisible();
  expect(screen.getByRole('button', {name: '关闭 模型配置'})).toBeVisible();
  act(() => history.push('/AI/Chat/'));
  expect(screen.getByTitle('AI 聊天')).toBeVisible();
  fireEvent.click(screen.getByRole('tab', {name: /模型配置/}));
  expect(history.location.search).toBe('?tab=egress');
  act(() => history.push('/Environment/Models'));
  expect(screen.getAllByRole('tab', {name: /模型配置/})).toHaveLength(1);
});
