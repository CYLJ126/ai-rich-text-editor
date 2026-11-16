import React from 'react';
import {cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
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
const display = () => render(<ActionConfigurationPanel userId="alice" scope={scope} onDirty={vi.fn()}/>);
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
  expect(screen.getByText('系统默认', {exact: true})).toBeInTheDocument();
  await waitFor(() => expect(enable).toBeEnabled());
  fireEvent.click(enable);
  expect(await screen.findByText('使用中', {exact: true})).toBeInTheDocument();
  expect(writeActionConfiguration).toHaveBeenNthCalledWith(1, 'saveRevision', expect.objectContaining({
    scope, entryId: 'continue', expectedVersion: '0', overrides: {instruction: '语言简练'},
  }), expect.any(String), expect.anything());
  expect(writeActionConfiguration).toHaveBeenNthCalledWith(2, 'setActiveRevision', expect.objectContaining({
    expectedVersion: '1', selection: 'PERSONAL', ...revision.ref,
  }), expect.any(String), expect.anything());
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
