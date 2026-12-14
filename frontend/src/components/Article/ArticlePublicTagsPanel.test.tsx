import {act, cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {createRef, useState} from 'react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {request} from '@umijs/max';
import {ArticlePublicTagsPanel, type ArticleTagWrites} from './ArticlePublicTagsPanel';
import type {ResourceTagNode} from '@/services/platform/resourceTags';

vi.mock('@umijs/max', () => ({request: vi.fn(), history: {listen: vi.fn()}}));
vi.mock('@/assets/icon/add-square.svg', () => ({ReactComponent: () => <svg/>}));
const http = vi.mocked(request as (path: string, options?: {
  data?: {
    tagId?: string;
    expectedVersion?: number;
    name?: string;
    targetParentId?: string | null;
    term?: string;
    parentId?: string | null;
    page?: { current: number; size: number };
    tagIds?: string[];
    expectedResourceVersion?: number
  };
  headers?: Record<string, string>;
}) => Promise<unknown>);
const scope = {tenantId: 'tenant', workspaceId: 'space'};
const target = {scope, articleId: 'article'};
const root: ResourceTagNode = {
  id: 'root', name: '技术', version: 0, rank: 0, hasChildren: true, state: 'ACTIVE',
  path: [], parentId: null, archivedAt: null
};
const child: ResourceTagNode = {
  ...root, id: 'java', name: 'Java', hasChildren: false, parentId: root.id,
  path: [{id: root.id, name: root.name, state: root.state}]
};
const extra: ResourceTagNode = {...root, id: 'extra', name: '服务端标签', hasChildren: false};
const success = (data: unknown) => ({status: 200, data: {success: true, code: '200', desc: 'OK', data}});
const error = (status: number, code: string) => ({status, data: {success: false, code, desc: '操作未完成'}});
let bound: ResourceTagNode[];
let available: ResourceTagNode[];
let version: number;
let mayManage: boolean;
let write: (ids: string[], expected: number) => Promise<unknown>;
const bindings = () => ({
  target: {scope, resource: {tenantId: scope.tenantId, type: 'article', resourceId: target.articleId}},
  tags: bound, resourceVersion: version
});
const receipt = () => success({
  value: bindings(), operationId: 'op', status: 1, delivery: 0, resultVersion: version,
  acceptedAt: 'now', completedAt: 'now'
});

beforeEach(() => {
  sessionStorage.clear();
  bound = [];
  available = [root, child, extra];
  version = 1;
  mayManage = false;
  write = async ids => {
    bound = available.filter(tag => ids.includes(tag.id));
    version++;
    return receipt();
  };
  http.mockImplementation(async (path, options) => {
    const body = options?.data;
    if (path.endsWith('checkWorkspaceAccess')) return success({
      allowed: mayManage,
      reason: mayManage ? 'ALLOWED' : 'ACTION_NOT_GRANTED',
      checkedAt: 'now'
    });
    if (path.endsWith('getMembershipCapabilities')) return error(403, 'PLATFORM_ACCESS_DENIED');
    if (path.endsWith('bindings/get')) return success(bindings());
    if (path.endsWith('bindings/set')) return write(body?.tagIds ?? [], body?.expectedResourceVersion ?? -1);
    if (path.endsWith('tree/get')) return success(available.find(tag => tag.id === body?.tagId));
    if (!body?.page) {
      const existing = available.find(tag => tag.id === body?.tagId);
      const archiving = path.endsWith('tree/archive');
      const restoring = path.endsWith('tree/restore');
      const value = existing ? {
          ...existing, state: archiving ? 'ARCHIVED' : 'ACTIVE',
          archivedAt: archiving ? '2026-11-14T00:00:00Z' : null, version: existing.version + 1
        }
        : {...child, id: 'new-child', name: body?.name};
      if (restoring || archiving) {
        available = available.map(tag => tag.id === existing?.id ? value as ResourceTagNode : tag);
        bound = bound.map(tag => tag.id === existing?.id ? value as ResourceTagNode : tag);
      } else available.push(value as ResourceTagNode);
      return success({
        value, operationId: 'tree-op', status: 1, delivery: 0, resultVersion: value.version,
        acceptedAt: 'now', completedAt: 'now'
      });
    }
    const rows = available.filter(tag => path.endsWith('listArchived') ? tag.state === 'ARCHIVED'
      : tag.state === 'ACTIVE' && (path.endsWith('tree/search') ? tag.name.includes(body.term ?? '') : tag.parentId === body.parentId));
    return success({...body.page, total: rows.length, records: rows});
  });
});
afterEach(() => {
  cleanup();
  vi.resetAllMocks();
});

function mount(editable = true) {
  const writeRef = createRef<ArticleTagWrites>();
  const onChanged = vi.fn();
  const onFilter = vi.fn();
  const props = {target, editable, writeRef, onChanged, onFilter, version: 1, accountId: 'owner'};
  const view = render(<ArticlePublicTagsPanel {...props} active/>);
  return {
    writeRef, onChanged, onFilter, activate: (active: boolean) =>
      view.rerender(<ArticlePublicTagsPanel {...props} active={active}/>)
  };
}

const writes = () => http.mock.calls.filter(([path]) => path.endsWith('bindings/set'));

it('centers the empty workspace tag tree and empty search below the sidebar controls', async () => {
  available = [];
  mayManage = true;
  mount();
  const rootEmpty = (await screen.findByText('工作空间暂无可用标签')).closest('.workspace-tag-empty');
  expect(rootEmpty).toHaveClass('flex-1', 'items-center', 'justify-center');
  await screen.findByText('拖到此处移至根层末尾');
  expect(rootEmpty).not.toContainElement(screen.getByText('拖到此处移至根层末尾'));
  expect(rootEmpty).not.toContainElement(screen.getByRole('button', {name: /展开顶层/}));

  const search = screen.getByRole('searchbox', {name: '搜索文章标签'});
  await waitFor(() => expect(search).toBeEnabled());
  fireEvent.change(search, {target: {value: '无匹配标签'}});
  fireEvent.keyDown(search, {key: 'Enter', code: 'Enter', keyCode: 13});
  const noMatches = await screen.findByText('没有匹配的标签');
  expect(noMatches.closest('.workspace-tag-empty')).toHaveClass('flex-1', 'items-center', 'justify-center');
  fireEvent.click(screen.getByRole('button', {name: '清除搜索'}));
  expect(await screen.findByText('工作空间暂无可用标签')).toBeVisible();
});

it('removes the last selected child without a progress message, reread, or branch collapse', async () => {
  bound = [child];
  let finishWrite = () => {
  };
  const persist = write;
  write = (ids, expected) => new Promise(resolve => {
    finishWrite = () => {
      void persist(ids, expected).then(resolve);
    };
  });

  function Editor() {
    const [editorVersion, setEditorVersion] = useState(1);
    return <ArticlePublicTagsPanel target={target} active editable version={editorVersion} accountId="owner"
                                   onChanged={(_, next) => setEditorVersion(next)}/>;
  }

  render(<Editor/>);
  const checkbox = await screen.findByRole('checkbox', {name: child.name});
  const bindingReads = http.mock.calls.filter(([path]) => path.endsWith('bindings/get')).length;
  fireEvent.click(checkbox);
  expect(checkbox).toBeChecked();
  expect(screen.queryByText(/正在更新标签/)).not.toBeInTheDocument();
  await act(async () => finishWrite());
  expect(screen.getByRole('checkbox', {name: child.name})).toBe(checkbox);
  expect(checkbox).not.toBeChecked();
  expect(within(screen.getByRole('region', {name: '已选标签'})).queryByText(child.name)).not.toBeInTheDocument();
  expect(http.mock.calls.filter(([path]) => path.endsWith('bindings/get'))).toHaveLength(bindingReads);
});

it('saves each checkbox change immediately and preserves independent selection across tabs', async () => {
  const view = mount();
  const selectedTags = within(await screen.findByRole('region', {name: '已选标签'}));
  expect(selectedTags.queryByRole('heading')).not.toBeInTheDocument();
  expect(selectedTags.queryByRole('button')).not.toBeInTheDocument();
  expect(screen.queryByRole('button', {name: /刷\s*新/})).not.toBeInTheDocument();
  fireEvent.click(await screen.findByRole('button', {name: '展开 技术'}));
  fireEvent.click(await screen.findByRole('checkbox', {name: 'Java'}));
  await waitFor(() => expect(view.onChanged).toHaveBeenCalledWith(1, 2));
  expect(selectedTags.getByRole('button', {name: 'Java'})).toBeVisible();
  expect(screen.getByRole('checkbox', {name: '技术'})).not.toBeChecked();
  expect(writes()[0]?.[1]?.data).toMatchObject({
    scope, resource: bindings().target.resource,
    tagIds: ['java'], expectedResourceVersion: 1
  });
  expect(screen.queryByRole('button', {name: '保存标签'})).not.toBeInTheDocument();
  expect(screen.queryByRole('button', {name: '放弃改动'})).not.toBeInTheDocument();
  expect(screen.queryByRole('button', {name: '归档 Java'})).not.toBeInTheDocument();
  view.activate(false);
  view.activate(true);
  const checkbox = await screen.findByRole('checkbox', {name: 'Java'});
  await waitFor(() => expect(checkbox).toBeEnabled());
  expect(checkbox).toBeChecked();
  fireEvent.click(checkbox);
  await waitFor(() => expect(view.onChanged).toHaveBeenCalledWith(2, 3));
  expect(selectedTags.queryByRole('button')).not.toBeInTheDocument();
  expect(writes()[1]?.[1]?.data).toMatchObject({tagIds: [], expectedResourceVersion: 2});
});

it('expands saved paths and uses the shared toolbar without changing bindings', async () => {
  bound = [child];
  mount();
  expect(await screen.findByRole('checkbox', {name: 'Java'})).toBeChecked();
  fireEvent.click(screen.getByRole('button', {name: /^收\s*起$/}));
  expect(screen.getByRole('button', {name: /^展\s*开$/})).toBeVisible();
  expect(screen.queryByRole('checkbox', {name: 'Java'})).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '展开顶层'}));
  expect(await screen.findByRole('checkbox', {name: 'Java'})).toBeChecked();
  expect(writes()).toHaveLength(0);
});

it('rereads archived tags when reopening the sidebar', async () => {
  mayManage = true;
  const view = mount();
  fireEvent.click(await screen.findByRole('button', {name: '显示归档'}));
  await waitFor(() => expect(http.mock.calls.some(([path]) => path.endsWith('listArchived'))).toBe(true));
  view.activate(false);
  available = available.map(tag => tag.id === extra.id ? {
    ...tag,
    state: 'ARCHIVED',
    archivedAt: '2026-11-14T00:00:00Z'
  } : tag);
  view.activate(true);
  expect(await screen.findByRole('button', {name: '恢复 服务端标签'})).toBeInTheDocument();
});

it('reads the latest bindings on conflict and applies a new click to that version', async () => {
  const normal = write;
  write = vi.fn().mockImplementationOnce(async () => {
    bound = [extra];
    version = 2;
    return error(409, 'PLATFORM_VERSION_CONFLICT');
  }).mockImplementation(normal);
  mount();
  fireEvent.click(await screen.findByRole('checkbox', {name: '技术'}));
  expect(await screen.findByText(/请核对后重新勾选/)).toBeInTheDocument();
  await waitFor(() => expect(screen.getByRole('checkbox', {name: '服务端标签'})).toBeChecked());
  expect(screen.getByRole('checkbox', {name: '技术'})).not.toBeChecked();
  expect(writes()).toHaveLength(1);
  await waitFor(() => expect(screen.getByRole('checkbox', {name: '技术'})).toBeEnabled());
  fireEvent.click(screen.getByRole('checkbox', {name: '技术'}));
  await waitFor(() => expect(writes()[1]?.[1]?.data).toMatchObject({
    expectedResourceVersion: 2, tagIds: ['extra', 'root'],
  }));
});

it('retains the same operation key and body across a transport retry', async () => {
  const normal = write;
  write = vi.fn().mockRejectedValueOnce(new Error('network')).mockImplementation(normal);
  const view = mount();
  fireEvent.click(await screen.findByRole('checkbox', {name: '技术'}));
  const retry = await screen.findByRole('button', {name: '重试原操作'});
  expect(view.writeRef.current?.locked()).toBe(true);
  expect(screen.getByRole('checkbox', {name: '技术'})).not.toBeChecked();
  fireEvent.click(retry);
  await waitFor(() => expect(view.onChanged).toHaveBeenCalledWith(1, 2));
  expect(writes()[1]?.[1]?.headers).toEqual(writes()[0]?.[1]?.headers);
  expect(writes()[1]?.[1]?.data).toEqual(writes()[0]?.[1]?.data);
});

it('keeps an archived addition unchecked when the server rejects it', async () => {
  write = vi.fn().mockImplementationOnce(async () => {
    available = [{...root, state: 'ARCHIVED', archivedAt: '2026-11-14T00:00:00Z'}, extra];
    return error(409, 'PLATFORM_TAG_ARCHIVED');
  });
  mount();
  fireEvent.click(await screen.findByRole('checkbox', {name: '技术'}));
  expect(await screen.findByText('标签已归档，无法添加。')).toBeInTheDocument();
  await waitFor(() => expect(screen.queryByRole('checkbox', {name: '技术'})).not.toBeInTheDocument());
});

it('provides authorized dictionary actions in the same tree without changing article bindings', async () => {
  mayManage = true;
  bound = [child];
  mount();
  const archive = await screen.findByRole('button', {name: '归档 Java'});
  expect(archive.closest('.workspace-tag-row')?.querySelector('[draggable="true"]')).toBeInTheDocument();
  fireEvent.click(archive);
  expect(await screen.findByText('· 已归档', {exact: false})).toBeInTheDocument();
  await waitFor(() => expect(screen.getByRole('button', {name: '显示归档'})).toBeEnabled());
  fireEvent.click(screen.getByRole('button', {name: '显示归档'}));
  expect(screen.getByRole('button', {name: '隐藏归档'})).toBeVisible();
  fireEvent.click(await screen.findByRole('button', {name: '恢复 Java'}));
  await waitFor(() => expect(screen.queryByText('· 已归档', {exact: false})).not.toBeInTheDocument());
  await waitFor(() => expect(screen.getByRole('button', {name: '添加 技术 的子标签'})).toBeEnabled());
  fireEvent.click(screen.getByRole('button', {name: '添加 技术 的子标签'}));
  const dialog = screen.getByRole('dialog');
  fireEvent.change(within(dialog).getByRole('textbox', {name: '标签名称'}), {target: {value: 'Kotlin'}});
  fireEvent.click(within(dialog).getByRole('button', {name: '创建标签'}));
  expect(await screen.findByRole('checkbox', {name: 'Kotlin'})).not.toBeChecked();
  expect(writes()).toHaveLength(0);
});

it('lets readers filter by the ID of a bound archived tag and shows the visible path', async () => {
  bound = [{...child, state: 'ARCHIVED', archivedAt: '2026-11-14T00:00:00Z'}];
  const view = mount(false);
  const selectedTags = within(await screen.findByRole('region', {name: '已选标签'}));
  expect(selectedTags.getByText('· 已归档', {exact: false})).toBeInTheDocument();
  expect(selectedTags.getByText('· 技术')).toBeInTheDocument();
  expect(screen.queryByRole('checkbox')).not.toBeInTheDocument();
  fireEvent.click(selectedTags.getByRole('button', {name: 'Java'}));
  expect(view.onFilter).toHaveBeenCalledWith({scope, tagId: child.id});
});

it('cycles seven Chinese colors in the solid selected tags', async () => {
  bound = Array.from({length: 8}, (_, index) => ({...extra, id: `tag-${index}`, name: `标签 ${index}`}));
  mount(false);
  const selectedTags = await screen.findByRole('region', {name: '已选标签'});
  const chips = selectedTags.querySelectorAll<HTMLElement>('.ant-tag-solid');
  const colors = ['red', 'orange', 'yellow', 'green', 'blue', 'indigo', 'purple', 'red'];
  expect(chips).toHaveLength(colors.length);
  for (const [index, color] of colors.entries()) {
    expect(chips[index].style.backgroundColor).toBe(`var(--color-chinese-${color})`);
  }
});
