import React from 'react';
import {act, cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {ConfigProvider} from 'antd';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import ActionConfigurationPanel from './ActionConfigurationPanel';
import {
  type ActionConfiguration,
  actionConfigurationReceipt,
  getActionConfiguration,
  listActionConfigurations,
  writeActionConfiguration,
} from '@/services/arte-ai/actionConfiguration';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/arte-ai/actionConfiguration', () => ({
  actionConfigurationReceipt: vi.fn(),
  getActionConfiguration: vi.fn(),
  listActionConfigurations: vi.fn(),
  writeActionConfiguration: vi.fn(),
}));

const scope = {tenantId: 'tenant', workspaceId: 'workspace'};
const definitionRef = {type: 'action', id: 'continue', version: '2'};
const system = {selection: 'SYSTEM_DEFAULT', definitionRef, ref: null, available: true} as const;
const response = (data: unknown) => ({body: {data}}) as never;
const display = () => render(<ConfigProvider theme={{token: {motion: false}}}>
  <ActionConfigurationPanel userId="alice" scope={scope} onDirty={vi.fn()}/>
</ConfigProvider>);
let configuration: ActionConfiguration;

beforeEach(() => {
  sessionStorage.clear();
  vi.resetAllMocks();
  configuration = {
    definition: {
      definitionRef, title: '续写', fields: {
        instruction: {title: '个人写作要求', kind: 'TEXT', defaultValue: '', min: 0, max: 4096},
      }, ranges: []
    },
    configurationVersion: '0', active: system, history: {records: [], nextCursor: null},
  };
  vi.mocked(listActionConfigurations).mockResolvedValue(response({
    records: [{entryId: 'continue', title: '续写', active: system}], nextCursor: null,
  }));
  vi.mocked(getActionConfiguration).mockImplementation(async () => response(configuration));
});
afterEach(cleanup);

it('保存与启用分开，启用后展示唯一使用版本', async () => {
  const revision = {
    ref: {presetId: 'preset', presetRevision: '1'},
    definitionRef,
    overrides: {instruction: '语言简练'}
  };
  vi.mocked(listActionConfigurations).mockImplementation(async () => response({
    records: [{entryId: 'continue', title: '续写', active: configuration.active}], nextCursor: null,
  }));
  vi.mocked(writeActionConfiguration).mockImplementation(async (path, _input, key) => {
    if (path === 'saveRevision') {
      configuration = {...configuration, configurationVersion: '1', history: {records: [revision], nextCursor: null}};
      return response({operationKey: key, configurationVersion: '1', active: system, savedRevision: revision});
    }
    configuration = {
      ...configuration,
      configurationVersion: '2',
      active: {...system, selection: 'PERSONAL', ref: revision.ref}
    };
    return response({operationKey: key, configurationVersion: '2', active: configuration.active});
  });
  display();
  fireEvent.change(await screen.findByLabelText('个人写作要求'), {target: {value: '语言简练'}});
  fireEvent.click(screen.getByRole('button', {name: '保存为新版本'}));
  const enable = await screen.findByRole('button', {name: '设为使用版本'});
  const directory = within(screen.getByRole('region', {name: 'AI 任务列表'}));
  const detail = within(screen.getByRole('region', {name: 'AI 任务详情'}));
  const history = within(detail.getByRole('region', {name: '个人版本历史'}));
  expect(directory.getByRole('button', {name: '选择 续写 的使用版本'})).toHaveTextContent('系统默认');
  expect(history.getByRole('button', {name: '基于此版本编辑'})).toBeInTheDocument();
  await waitFor(() => expect(enable).toBeEnabled());
  fireEvent.click(enable);
  await waitFor(() => {
    expect(history.getByText('个人 v1', {exact: true}).closest('[aria-current="true"]')).toBeInTheDocument();
  });
  expect(await directory.findByRole('button', {name: '选择 续写 的使用版本'})).toHaveTextContent('个人 v1');
  expect(writeActionConfiguration).toHaveBeenNthCalledWith(1, 'saveRevision', expect.objectContaining({
    scope, entryId: 'continue', expectedVersion: '0', overrides: {instruction: '语言简练'},
  }), expect.any(String), expect.anything());
  expect(writeActionConfiguration).toHaveBeenNthCalledWith(2, 'setActiveRevision', expect.objectContaining({
    expectedVersion: '1', selection: 'PERSONAL', ...revision.ref,
  }), expect.any(String), expect.anything());
});

it('搜索和版本筛选保留已选任务与草稿，切换任务前确认放弃修改', async () => {
  const titleRef = {...definitionRef, id: 'title'};
  const titleActive = {...system, definitionRef: titleRef, selection: 'PERSONAL',
    ref: {presetId: 'title-preset', presetRevision: '3'}, available: false};
  const titleTask = {entryId: 'title', title: '标题建议', active: titleActive};
  vi.mocked(listActionConfigurations).mockImplementation(async (_scope, cursor, _options, filters) => {
    if (!filters?.keyword) {
      return response({records: [{entryId: 'continue', title: '续写', active: system}], nextCursor: 'continue'});
    }
    return response(cursor || filters.versionFilter === 'UNAVAILABLE'
      ? {records: [titleTask], nextCursor: null}
      : {records: [], nextCursor: 'continue'});
  });
  vi.mocked(getActionConfiguration).mockImplementation(async (_scope, id) => response(id === 'title'
    ? {...configuration, definition: {...configuration.definition, definitionRef: titleRef, title: '标题建议'}, active: titleActive}
    : configuration));

  display();
  const draft = await screen.findByLabelText('个人写作要求');
  fireEvent.change(draft, {target: {value: '保留此草稿'}});
  fireEvent.change(screen.getByRole('searchbox', {name: '搜索 AI 任务'}), {target: {value: ' Title '}});
  fireEvent.click(screen.getByRole('button', {name: '搜索'}));
  await waitFor(() => expect(listActionConfigurations).toHaveBeenLastCalledWith(scope, null, expect.anything(),
    expect.objectContaining({keyword: 'Title'})));
  fireEvent.click(await screen.findByRole('button', {name: '继续加载'}));
  expect(await screen.findByRole('button', {name: '配置 标题建议'})).toBeInTheDocument();
  expect(listActionConfigurations).toHaveBeenLastCalledWith(scope, 'continue', expect.anything(),
    expect.objectContaining({keyword: 'Title'}));

  fireEvent.mouseDown(screen.getByRole('combobox', {name: '使用版本筛选'}));
  fireEvent.click(await screen.findByText('当前版本不可用', {exact: true}));
  await waitFor(() => expect(listActionConfigurations).toHaveBeenLastCalledWith(scope, null, expect.anything(),
    {keyword: 'Title', versionFilter: 'UNAVAILABLE'}));
  const task = await screen.findByRole('button', {name: '配置 标题建议'});
  expect(screen.getByRole('button', {name: '选择 标题建议 的使用版本'})).toHaveTextContent('个人 v3（已不可用）');
  expect(draft).toHaveValue('保留此草稿');
  expect(getActionConfiguration).toHaveBeenCalledTimes(1);

  fireEvent.click(task);
  fireEvent.click(await screen.findByRole('button', {name: '继续编辑'}));
  expect(draft).toHaveValue('保留此草稿');
  fireEvent.click(task);
  fireEvent.click(await screen.findByRole('button', {name: '放弃并切换'}));
  expect(await screen.findByLabelText('个人写作要求')).toHaveValue('');
  expect(task).toHaveAttribute('aria-pressed', 'true');
});

it('从未选中的任务卡片启用历史版本，更新展开的详情并保留当前任务草稿', async () => {
  const titleRef = {...definitionRef, id: 'title'};
  const revision = {ref: {presetId: 'title-preset', presetRevision: '2'}, definitionRef: titleRef,
    overrides: {instruction: '用于标题的个人要求'}};
  const previous = {...revision, ref: {...revision.ref, presetRevision: '3'}, definitionRef: {...titleRef, version: '1'},
    overrides: {instruction: '旧基准参数'}};
  let title: ActionConfiguration = {
    ...configuration, definition: {...configuration.definition, definitionRef: titleRef, title: '标题建议'},
    configurationVersion: '5', active: {...system, definitionRef: titleRef},
    history: {records: [previous], nextCursor: '3'},
  };
  vi.mocked(listActionConfigurations).mockImplementation(async () => response({
    records: [
      {entryId: 'continue', title: '续写', active: system},
      {entryId: 'title', title: '标题建议', active: title.active},
    ], nextCursor: null,
  }));
  vi.mocked(getActionConfiguration).mockImplementation(async (_scope, id, cursor) => response(id === 'continue'
    ? configuration
    : cursor ? {...title, history: {records: [revision], nextCursor: null}} : title));
  let completeWrite!: () => void;
  const pendingWrite = new Promise<void>(resolve => {completeWrite = resolve;});
  vi.mocked(writeActionConfiguration).mockImplementation(async (_path, _input, key) => {
    await pendingWrite;
    title = {...title, active: {...title.active, selection: 'PERSONAL', ref: revision.ref}, configurationVersion: '6',
      activeRevision: revision};
    return response({operationKey: key, configurationVersion: '6', active: title.active});
  });

  display();
  const draft = await screen.findByLabelText('个人写作要求');
  fireEvent.change(draft, {target: {value: '续写草稿'}});
  fireEvent.click(screen.getByRole('button', {name: '展开 标题建议 的版本详情'}));
  const detailsName = '标题建议 的版本详情';
  expect(await within(screen.getByRole('region', {name: detailsName})).findByText('未设置')).toBeInTheDocument();
  const trigger = screen.getByRole('button', {name: '选择 标题建议 的使用版本'});
  fireEvent.click(trigger);
  const popup = await screen.findByRole('group', {name: '标题建议 的版本列表'});
  fireEvent.keyDown(trigger, {key: 'Tab', keyCode: 9});
  expect(popup).toHaveFocus();
  const dropdown = within(popup);
  expect(await dropdown.findByRole('button', {name: '设为使用版本 系统默认'})).toBeDisabled();
  expect(dropdown.getByRole('button', {name: '设为使用版本 个人 v3'})).toBeDisabled();
  fireEvent.click(dropdown.getByRole('button', {name: '更多历史版本'}));
  fireEvent.click(await dropdown.findByRole('button', {name: '设为使用版本 个人 v2'}));

  expect(writeActionConfiguration).toHaveBeenCalledWith('setActiveRevision', {
    scope, entryId: 'title', expectedVersion: '5', selection: 'PERSONAL', ...revision.ref,
  }, expect.any(String), expect.anything());
  expect(trigger).toHaveAttribute('aria-expanded', 'false');
  await waitFor(() => expect(screen.queryByRole('group', {name: '标题建议 的版本列表'})).not.toBeInTheDocument());
  await act(async () => completeWrite());
  expect(await screen.findByRole('button', {name: '选择 标题建议 的使用版本'})).toHaveTextContent('个人 v2');
  expect(await within(screen.getByRole('region', {name: detailsName})).findByText('用于标题的个人要求')).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '收起 标题建议 的版本详情'}));
  expect(screen.queryByRole('region', {name: detailsName})).not.toBeInTheDocument();
  expect(screen.getByRole('button', {name: '配置 续写'})).toHaveAttribute('aria-pressed', 'true');
  expect(draft).toHaveValue('续写草稿');
});

it('刷新后按原键查询丢失的保存回执', async () => {
  vi.mocked(writeActionConfiguration).mockRejectedValueOnce(new TypeError('lost response'));
  const first = display();
  fireEvent.change(await screen.findByLabelText('个人写作要求'), {target: {value: '接续原意'}});
  fireEvent.click(screen.getByRole('button', {name: '保存为新版本'}));
  await screen.findByText('连接中断，请确认原操作或重新读取。');
  const key = vi.mocked(writeActionConfiguration).mock.calls[0][2];
  first.unmount();
  vi.mocked(actionConfigurationReceipt).mockResolvedValueOnce(response({
    operationKey: key,
    configurationVersion: '1',
    active: system
  }));

  display();
  fireEvent.click(await screen.findByRole('button', {name: '确认原操作'}));
  const feedback = await screen.findByText('个人版本已保存');
  expect(feedback.closest('.ant-message-notice')).toBeInTheDocument();
  expect(actionConfigurationReceipt).toHaveBeenCalledWith(scope, 'continue', key, expect.anything());
  expect(writeActionConfiguration).toHaveBeenCalledTimes(1);
});
