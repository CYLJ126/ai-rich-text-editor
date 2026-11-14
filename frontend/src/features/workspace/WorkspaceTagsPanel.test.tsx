import React from 'react';
import {cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {request} from '@umijs/max';
import WorkspaceTagsPanel from './WorkspaceTagsPanel';
import type {ResourceTagNode} from '@/services/platform/resourceTags';

vi.mock('@umijs/max', () => ({request: vi.fn(), history: {block: vi.fn()}}));
vi.mock('@/assets/icon/add-square.svg', () => ({ReactComponent: () => <svg/>}));

const scope = {tenantId: 'tenant', workspaceId: 'space'};
const root = (id: string, name: string, rank = 0): ResourceTagNode => ({
  id, name, rank, parentId: null, version: 0, path: [], hasChildren: false, archivedAt: null, state: 'ACTIVE',
});
const child = (id: string, name: string, parent: ResourceTagNode, rank = 0): ResourceTagNode => ({
  ...root(id, name, rank), parentId: parent.id, path: [{id: parent.id, name: parent.name, state: parent.state}],
});
const response = (data: unknown) => ({status: 200, data: {success: true, code: '200', desc: 'OK', data}});
const rejected = (status: number, code: string, desc: string) => ({status, data: {success: false, code, desc}});
type RequestBody = {
  scope: typeof scope;
  parentId?: string | null;
  tagId?: string;
  term?: string;
  page?: { current: number; size: number }
};
const http = vi.mocked(request as (path: string, options?: {
  data?: RequestBody;
  headers?: Record<string, string>
}) => Promise<unknown>);
let rows: ResourceTagNode[];
let manage: boolean;
let failRead: 404 | 503 | false;
let write: (path: string, data: RequestBody) => unknown;

function receipt(value: ResourceTagNode) {
  return response({
    value, status: 1, delivery: 0, operationId: 'operation', resultVersion: value.version,
    acceptedAt: '2026-01-01T00:00:00Z', completedAt: '2026-01-01T00:00:00Z'
  });
}

beforeEach(() => {
  manage = true;
  failRead = false;
  rows = [];
  write = () => {
    throw new Error('Unexpected write');
  };
  http.mockImplementation(async (path, options) => {
    const data = options?.data as RequestBody;
    if (path === '/arte/workspace/access/checkWorkspaceAccess')
      return response({allowed: manage, reason: manage ? 'ALLOWED' : 'ACTION_NOT_GRANTED', checkedAt: 'now'});
    if (path === '/arte/tags/tree/get') {
      const value = rows.find(row => row.id === data.tagId);
      return value ? response(value) : rejected(404, 'PLATFORM_NOT_FOUND', '不存在');
    }
    if (!data.page) return write(path, data);
    if (failRead) return rejected(failRead, failRead === 404 ? '404' : 'PLATFORM_AUTHORITY_UNAVAILABLE', '读取失败');
    const {current, size} = data.page;
    const active = rows.filter(tag => tag.state === 'ACTIVE');
    const list = path.endsWith('/list') ? active.filter(tag => tag.parentId === data.parentId).sort((a, b) => a.rank - b.rank)
      : (path.endsWith('/listArchived') ? rows.filter(tag => tag.state === 'ARCHIVED') : active)
        .filter(tag => tag.name.includes(data.term ?? ''));
    return response({current, size, total: list.length, records: list.slice((current - 1) * size, current * size)});
  });
});
afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

function open(onMembers?: () => void) {
  return render(<WorkspaceTagsPanel scope={scope} authorityRevision="initial" onMembers={onMembers}/>);
}

function selectAction(tag: string, action: string) {
  fireEvent.click(screen.getByRole('button', {name: `${tag} 的操作`}));
  return screen.findByRole('menuitem', {name: action});
}

function writeCalls(action: string) {
  return http.mock.calls.filter(([path]) => path === `/arte/tags/tree/${action}`);
}

it('distinguishes read failures from an empty tree and offers the member entry for read-only users', async () => {
  manage = false;
  failRead = 503;
  const members = vi.fn();
  open(members);
  expect(await screen.findByText('标签加载失败，请重试。')).toBeVisible();
  expect(screen.queryByText('工作空间暂无可用标签')).not.toBeInTheDocument();
  failRead = false;
  fireEvent.click(screen.getByRole('button', {name: /重\s*试/}));
  expect(await screen.findByText('工作空间暂无可用标签')).toBeVisible();
  expect(screen.queryByRole('button', {name: /添\s*加/})).not.toBeInTheDocument();
  expect(screen.queryByRole('button', {name: '显示归档'})).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '查看工作空间成员'}));
  expect(members).toHaveBeenCalledOnce();
});

it('hides management actions when the environment has the public tag API switched off', async () => {
  failRead = 404;
  open();
  expect(await screen.findByText('此环境尚未启用公共标签。')).toBeVisible();
  expect(screen.queryByRole('button', {name: /添\s*加/})).not.toBeInTheDocument();
  expect(screen.getByRole('searchbox', {name: '搜索标签'})).toBeDisabled();
});

it('creates a root and a child, then searches and reveals the selected child', async () => {
  const parent = {...root('technology', '技术'), hasChildren: true};
  const leaf = child('java', 'Java', parent);
  write = (_path, body) => {
    const value = body.parentId ? {
        ...leaf,
        branchChanges: [{id: parent.id, rank: parent.rank, version: parent.version, hasChildren: true}]
      }
      : {...parent, hasChildren: false};
    rows = body.parentId ? [parent, leaf] : [value];
    return receipt(value);
  };
  open();
  await screen.findByText('工作空间暂无可用标签');
  const add = await screen.findByRole('button', {name: /添\s*加/});
  expect(add.nextElementSibling).toBe(screen.getByRole('button', {name: '显示归档'}));
  expect(screen.queryByRole('button', {name: /刷\s*新/})).not.toBeInTheDocument();
  fireEvent.click(add);
  let dialog = screen.getByRole('dialog');
  fireEvent.change(within(dialog).getByRole('textbox', {name: '标签名称'}), {target: {value: '技术'}});
  fireEvent.click(within(dialog).getByRole('button', {name: '创建标签'}));
  await screen.findByRole('button', {name: '技术', pressed: true});
  fireEvent.click(screen.getByRole('button', {name: '添加 技术 的子标签'}));
  dialog = screen.getByRole('dialog');
  fireEvent.change(within(dialog).getByRole('textbox', {name: '标签名称'}), {target: {value: 'Java'}});
  fireEvent.click(within(dialog).getByRole('button', {name: '创建标签'}));
  await screen.findByRole('button', {name: 'Java', pressed: true});
  expect(screen.getByRole('button', {name: /^收\s*起$/})).toBeVisible();
  expect(writeCalls('create').map(([, options]) => options?.data)).toEqual([
    {scope, name: '技术', parentId: null}, {scope, name: 'Java', parentId: parent.id},
  ]);
  fireEvent.click(screen.getByRole('button', {name: '收起 技术'}));
  expect(screen.getByRole('button', {name: /^展\s*开$/})).toBeVisible();
  const search = screen.getByRole('searchbox', {name: '搜索标签'});
  fireEvent.change(search, {target: {value: 'Java'}});
  fireEvent.keyDown(search, {key: 'Enter', code: 'Enter'});
  fireEvent.click(await screen.findByRole('button', {name: '在树中定位 Java'}));
  expect(await screen.findByRole('button', {name: 'Java', pressed: true})).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: /^收\s*起$/}));
  expect(screen.queryByRole('button', {name: 'Java'})).not.toBeInTheDocument();
});

it('expands the top level or the full hierarchy and rereads the tree when returning to the tab', async () => {
  const firstPage = Array.from({length: 20}, (_, index) => root(`tag-${index}`, `标签 ${index}`, index));
  const parent = {...root('parent', '技术', 20), hasChildren: true};
  const branch = {...child('branch', '后端', parent), hasChildren: true};
  const leaf = {
    ...child('java', 'Java', branch),
    path: [...branch.path, {id: branch.id, name: branch.name, state: branch.state}]
  };
  rows = [...firstPage, parent, branch, leaf];
  const panel = (active: boolean) => <WorkspaceTagsPanel scope={scope} authorityRevision="initial" active={active}/>;
  const view = render(panel(true));
  const expandTop = screen.getByRole('button', {name: '展开顶层'});
  await waitFor(() => expect(expandTop).toBeEnabled());
  fireEvent.click(expandTop);
  expect(await screen.findByRole('button', {name: '后端'})).toBeVisible();
  expect(screen.queryByRole('button', {name: 'Java'})).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: /^收\s*起$/}));
  expect(screen.queryByRole('button', {name: '后端'})).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: /^展\s*开$/}));
  expect(await screen.findByRole('button', {name: 'Java'})).toBeVisible();
  view.rerender(panel(false));
  rows = [...firstPage, parent, branch, {...leaf, name: 'JVM'}];
  view.rerender(panel(true));
  expect(await screen.findByRole('button', {name: 'JVM'})).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: /^收\s*起$/}));
  expect(screen.queryByRole('button', {name: '后端'})).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '展开 技术'}));
  expect(screen.getByRole('button', {name: /^收\s*起$/})).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '收起 技术'}));
  expect(screen.getByRole('button', {name: /^展\s*开$/})).toBeVisible();
});

it('uses the genuine next sibling across a page and keeps selection after a version conflict', async () => {
  rows = Array.from({length: 21}, (_, index) => root(`tag-${index + 1}`, `标签 ${index + 1}`, index));
  write = () => rejected(409, 'PLATFORM_VERSION_CONFLICT', '版本冲突');
  open();
  await screen.findByRole('button', {name: '标签 20'});
  fireEvent.click(await selectAction('标签 20', '下移'));
  expect(await screen.findByText('标签或落点已变化。已重新读取，请核对后重试。')).toBeVisible();
  expect(writeCalls('move')[0]?.[1]).toMatchObject({
    data: {
      scope, tagId: 'tag-20', expectedVersion: 0, targetParentId: null, placement: 'AFTER',
      siblingId: 'tag-21', expectedSiblingVersion: 0,
    }
  });
  await screen.findByRole('button', {name: '标签 20', pressed: true});
  expect(request).toHaveBeenCalledWith('/arte/tags/tree/get', expect.objectContaining({
    data: {
      scope,
      tagId: 'tag-20'
    }
  }));
  expect(writeCalls('move')).toHaveLength(1);
});

it('uses a versioned drag anchor and retries uncertainty with the original key', async () => {
  const first = root('first', '标签 A');
  const second = {...root('second', '标签 B', 1), version: 3};
  rows = [first, second];
  const saved = {
    ...first,
    rank: 1,
    version: 1,
    branchChanges: [{id: second.id, rank: 0, version: 4, hasChildren: false}]
  };
  const command = vi.fn().mockRejectedValueOnce(new TypeError('Network')).mockImplementation(() => {
    rows = [{...second, rank: 0, version: 4}, saved];
    return receipt(saved);
  });
  write = command;
  const view = open();
  const a = await screen.findByRole('button', {name: '标签 A'});
  const b = screen.getByRole('button', {name: '标签 B'});
  await screen.findByRole('button', {name: '标签 A 的操作'});
  const target = b.closest<HTMLDivElement>('.workspace-tag-row');
  const grip = a.closest('.workspace-tag-row')?.querySelector('.workspace-tag-grip');
  if (!target || !grip) throw new Error('找不到拖拽手柄或落点');
  vi.spyOn(target, 'getBoundingClientRect').mockReturnValue({top: 0, height: 40} as DOMRect);
  const transfer = {setData: vi.fn()};
  const dragEvent = (type: string) => Object.assign(new MouseEvent(type, {
    bubbles: true,
    cancelable: true,
    clientY: 37
  }), {
    dataTransfer: transfer,
  });
  fireEvent.dragStart(grip, {dataTransfer: transfer});
  fireEvent(target, dragEvent('dragover'));
  expect(target).toHaveAttribute('data-drop', 'AFTER');
  fireEvent(target, dragEvent('drop'));
  expect(await screen.findByText('保存结果待确认，请使用原操作重试。')).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '重试原操作'}));
  await waitFor(() => expect(screen.queryByText('保存结果待确认，请使用原操作重试。')).not.toBeInTheDocument());
  const calls = writeCalls('move');
  expect(calls).toHaveLength(2);
  expect(calls[0]?.[1]?.data).toEqual({
    scope, tagId: 'first', expectedVersion: 0, targetParentId: null,
    placement: 'AFTER', siblingId: 'second', expectedSiblingVersion: 3
  });
  expect(calls[1]?.[1]?.headers).toEqual(calls[0]?.[1]?.headers);
  await waitFor(() => expect(view.container.querySelector('.workspace-tag-name')?.textContent).toBe('标签 B'));
  fireEvent.click(await selectAction('标签 A', '上移'));
  await waitFor(() => expect(writeCalls('move')[2]?.[1]?.data).toMatchObject({
    expectedVersion: 1,
    expectedSiblingVersion: 4
  }));
});

it('archives only after success and displays and restores the same node within its open branch', async () => {
  const parent = {...root('parent', '父标签'), hasChildren: true};
  const existing = child('existing', '旧名称', parent);
  rows = [parent, existing];
  let settleArchive = () => {
  };
  write = path => {
    const renamed = {...existing, name: '新名称', version: 1};
    if (path.endsWith('/rename')) {
      rows = [parent, renamed];
      return receipt(renamed);
    }
    const archiving = path.endsWith('/archive');
    const value = {
      ...renamed, state: archiving ? 'ARCHIVED' as const : 'ACTIVE' as const, version: archiving ? 2 : 3,
      archivedAt: archiving ? '2026-01-01T00:00:00Z' : null,
      branchChanges: [{id: parent.id, rank: parent.rank, version: parent.version, hasChildren: !archiving}]
    };
    rows = [{...parent, hasChildren: !archiving}, value];
    return archiving ? new Promise(resolve => {
      settleArchive = () => resolve(receipt(value));
    }) : receipt(value);
  };
  open();
  fireEvent.click(await screen.findByRole('button', {name: '展开 父标签'}));
  await screen.findByRole('button', {name: '旧名称 的操作'});
  const reads = http.mock.calls.filter(([path]) => path.endsWith('/list')).length;
  fireEvent.click(await selectAction('旧名称', '改名'));
  const rename = screen.getByRole('dialog');
  fireEvent.change(within(rename).getByRole('textbox', {name: '标签名称'}), {target: {value: '新名称'}});
  fireEvent.click(within(rename).getByRole('button', {name: /改\s*名/}));
  await screen.findByRole('button', {name: '新名称', pressed: true});
  expect(writeCalls('rename')[0]?.[1]?.data).toEqual({scope, tagId: existing.id, expectedVersion: 0, name: '新名称'});
  expect(screen.queryByRole('button', {name: /^删除/})).not.toBeInTheDocument();
  const archiveButton = screen.getByRole('button', {name: '归档 新名称'});
  fireEvent.click(archiveButton);
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  expect(screen.getByRole('button', {name: '新名称'})).toBeVisible();
  settleArchive();
  await waitFor(() => expect(screen.queryByRole('button', {name: '新名称'})).not.toBeInTheDocument());
  expect(writeCalls('archive')[0]?.[1]?.data).toEqual({scope, tagId: existing.id, expectedVersion: 1});
  expect(http.mock.calls.filter(([path]) => path.endsWith('/list'))).toHaveLength(reads);
  fireEvent.click(screen.getByRole('button', {name: '显示归档'}));
  const restore = await screen.findByRole('button', {name: '恢复 新名称'});
  const row = restore.closest('.workspace-tag-row');
  expect(row).toHaveAttribute('data-archived', 'true');
  expect(row?.closest('.workspace-tag-children')).toBeInTheDocument();
  expect(screen.getByRole('button', {name: '添加 新名称 的子标签'})).toBeDisabled();
  fireEvent.click(screen.getByRole('button', {name: '隐藏归档'}));
  expect(screen.queryByRole('button', {name: '新名称'})).not.toBeInTheDocument();
  expect(screen.getByRole('button', {name: /^展\s*开$/})).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '显示归档'}));
  fireEvent.click(await screen.findByRole('button', {name: '恢复 新名称'}));
  await screen.findByRole('button', {name: '归档 新名称'});
  expect(screen.getByRole('button', {name: '收起 父标签'})).toBeVisible();
  expect(screen.queryByText('标签已保存。')).not.toBeInTheDocument();
  expect(screen.getByRole('button', {name: '隐藏归档'})).toBeVisible();
});

it('requires an explicit destination when restoring an archived tag whose parent is archived', async () => {
  const elapsed = '2026-01-01T00:00:00Z';
  const parent = {...root('archived-parent', '原父级'), state: 'ARCHIVED', archivedAt: elapsed} as const;
  const leaf = {...child('archived-leaf', '旧标签', parent), state: 'ARCHIVED', archivedAt: elapsed} as const;
  rows = [parent, leaf];
  write = () => {
    const restored = {...root(leaf.id, leaf.name), version: 1};
    rows = [parent, restored];
    return receipt(restored);
  };
  open();
  fireEvent.click(await screen.findByRole('button', {name: '显示归档'}));
  fireEvent.click(await screen.findByRole('button', {name: '展开 原父级'}));
  fireEvent.click(await screen.findByRole('button', {name: '恢复 旧标签'}));
  const dialog = screen.getByRole('dialog');
  expect(within(dialog).getByText('原父级不可用，请选择活跃父级或根层。')).toBeInTheDocument();
  expect(within(dialog).getByRole('button', {name: '恢复标签'})).toBeDisabled();
  fireEvent.click(within(dialog).getByRole('radio', {name: '根层'}));
  fireEvent.click(within(dialog).getByRole('button', {name: '恢复标签'}));
  const restored = await screen.findByRole('button', {name: '归档 旧标签'});
  expect(restored.closest('.workspace-tag-row')).toHaveAttribute('data-archived', 'false');
  expect(restored.closest('.workspace-tag-children')).toBeNull();
  expect(writeCalls('restore')[0]?.[1]?.data).toEqual({
    scope,
    tagId: leaf.id,
    expectedVersion: 0,
    targetParentId: null
  });
});
