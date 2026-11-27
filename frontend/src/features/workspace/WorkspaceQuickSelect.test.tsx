import React from 'react';
import {act, cleanup, fireEvent, render, screen, within} from '@testing-library/react';
import {history} from '@umijs/max';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {WorkspaceDropdown} from '@/components/Workspace';
import WorkspaceQuickSelect from './WorkspaceQuickSelect';
import type {useWorkspaceDirectory} from './useWorkspace';
import {protectWorkspaceChange} from './useWorkspace';

vi.mock('@umijs/max', () => ({request: vi.fn(), history: {push: vi.fn()}}));
vi.mock('./useWorkspace', () => ({
  useWorkspaceDirectory: () => directory,
  protectWorkspaceChange: vi.fn((_user, _scope, proceed) => proceed())
}));
const a = {tenantId: 'tenant', workspaceId: 'A'}, b = {...a, workspaceId: 'B'};
let directory: ReturnType<typeof useWorkspaceDirectory>;
beforeEach(() => {
  vi.clearAllMocks();
  directory = {
    current: {scope: a, name: '空间A'}, records: [{scope: a, name: '空间A'}, {scope: b, name: '空间B'}],
    exhausted: true, select: vi.fn(async () => true), load: vi.fn(), loadMore: vi.fn()
  } as unknown as typeof directory;
});
afterEach(cleanup);
it('only selects accessible spaces through the shared guard and offers no management entry', async () => {
  render(<WorkspaceQuickSelect userId="alice"/>);
  expect(screen.getByRole('button', {name: '选择工作空间'}).closest('.workspace-dropdown')?.parentElement)
    .toContainElement(screen.getByRole('button', {name: '我的邀请'}));
  fireEvent.click(screen.getByRole('button', {name: '选择工作空间'}));
  expect(await screen.findByRole('menuitem', {name: '空间B'})).toBeInTheDocument();
  expect(screen.queryByRole('button', {name: '清空工作空间筛选'})).not.toBeInTheDocument();
  expect(screen.queryByRole('menuitem', {name: '管理工作空间'})).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('menuitem', {name: '空间B'}));
  expect(protectWorkspaceChange).toHaveBeenCalledWith('alice', b, expect.any(Function));
  expect(directory.select).toHaveBeenCalledWith(b);
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
});
it('preserves directory continuation and exposes refresh after a read failure', async () => {
  directory = {...directory, exhausted: false, nextCursor: 'next', error: new Error('目录读取失败')};
  render(<WorkspaceQuickSelect userId="alice"/>);
  expect(screen.getByText('目录读取失败')).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '选择工作空间'}));
  fireEvent.click(await screen.findByRole('menuitem', {name: '加载更多工作空间'}));
  expect(directory.loadMore).toHaveBeenCalledTimes(1);
  fireEvent.click(screen.getByRole('button', {name: '选择工作空间'}));
  fireEvent.click(await screen.findByRole('menuitem', {name: '重新读取工作空间'}));
  expect(directory.load).toHaveBeenCalledTimes(1);
});
it('does not select a space when the active page denies the switch', async () => {
  vi.mocked(protectWorkspaceChange).mockImplementationOnce(() => {
  });
  render(<WorkspaceQuickSelect userId="alice"/>);
  fireEvent.click(screen.getByRole('button', {name: '选择工作空间'}));
  fireEvent.click(await screen.findByRole('menuitem', {name: '空间B'}));
  expect(directory.select).not.toHaveBeenCalled();
});

it('allows clearing a local single selection independently of multiple mode', async () => {
  const onChange = vi.fn();
  render(<WorkspaceDropdown userId="alice" allowClear onChange={onChange}/>);
  const trigger = screen.getByRole('button', {name: '选择工作空间'});
  fireEvent.click(trigger);
  fireEvent.click(await screen.findByRole('menuitem', {name: '空间B'}));
  expect(trigger).toHaveTextContent('空间B');
  expect(onChange).toHaveBeenLastCalledWith([{scope: b, name: '空间B'}]);
  expect(trigger).toHaveAttribute('aria-expanded', 'false');
  fireEvent.click(screen.getByRole('button', {name: '清空工作空间筛选'}));
  expect(trigger).toHaveTextContent('全部空间');
  expect(trigger).toHaveFocus();
  expect(trigger).toHaveAttribute('aria-expanded', 'false');
  expect(screen.queryByRole('button', {name: '清空工作空间筛选'})).not.toBeInTheDocument();
  expect(onChange).toHaveBeenLastCalledWith([]);
  expect(directory.select).not.toHaveBeenCalled();
});

it('opens configuration for the displayed workspace and falls back to the directory', async () => {
  const view = render(<WorkspaceDropdown userId="alice" scope={b}/>);
  const trigger = screen.getByRole('button', {name: '选择工作空间'});
  expect(trigger).toHaveTextContent('空间B');
  fireEvent.click(trigger);
  const selected = await screen.findByRole('menuitem', {name: '空间B'});
  expect(selected).toHaveClass('ant-dropdown-menu-item-selected');
  fireEvent.click(screen.getByRole('menuitem', {name: '工作空间配置'}));
  expect(history.push).toHaveBeenCalledWith('/Environment/Workspaces?account=alice&tenantId=tenant&workspaceId=B&tab=overview');

  directory = {...directory, current: null};
  view.rerender(<WorkspaceDropdown userId="alice"/>);
  fireEvent.click(trigger);
  fireEvent.click(await screen.findByRole('menuitem', {name: '工作空间配置'}));
  expect(history.push).toHaveBeenLastCalledWith('/Environment/Workspaces');
});

it('passes a complete AI scope through the shared guard and drops a cancelled connection', async () => {
  const onConnect = vi.fn();
  let proceed: (() => void) | undefined;
  vi.mocked(protectWorkspaceChange).mockImplementationOnce((_user, _scope, next) => {
    proceed = next;
  });
  render(<WorkspaceDropdown userId="alice" onConnect={onConnect}/>);
  const openDialog = async () => {
    fireEvent.click(screen.getByRole('button', {name: '选择工作空间'}));
    fireEvent.click(await screen.findByRole('menuitem', {name: '连接已有 AI 工作空间'}));
    return within(await screen.findByRole('dialog', {name: '连接已有 AI 工作空间'}));
  };
  let dialog = await openDialog();
  expect(dialog.getByRole('button', {name: /连\s*接/})).toBeDisabled();
  fireEvent.change(dialog.getByLabelText('已有 AI 租户 ID'), {target: {value: ' tenant '}});
  fireEvent.change(dialog.getByLabelText('已有 AI 空间 ID'), {target: {value: ' B '}});
  fireEvent.click(dialog.getByRole('button', {name: /连\s*接/}));
  expect(protectWorkspaceChange).toHaveBeenCalledWith('alice', b, expect.any(Function));
  expect(onConnect).not.toHaveBeenCalled();
  fireEvent.click(dialog.getByRole('button', {name: 'Close'}));
  act(() => proceed?.());
  expect(onConnect).not.toHaveBeenCalled();

  dialog = await openDialog();
  fireEvent.change(dialog.getByLabelText('已有 AI 租户 ID'), {target: {value: 'tenant'}});
  fireEvent.change(dialog.getByLabelText('已有 AI 空间 ID'), {target: {value: 'B'}});
  fireEvent.click(dialog.getByRole('button', {name: /连\s*接/}));
  expect(onConnect).toHaveBeenCalledExactlyOnceWith(b);
  expect(directory.select).not.toHaveBeenCalled();
});
