import React from 'react';
import {cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import messages from '@/locales/zh-CN/aiChat';
import type {ChatModelOption} from '@/services/arte-ai';
import ChatConfigurationForm from './ChatConfigurationForm';
import {type ChatTestConfig, DEFAULT_CHAT_CONFIG} from './config';

const scope = {tenantId: 'tenant', workspaceId: 'workspace'};
const model: ChatModelOption = {
  displayName: 'Large', binding: {type: 'binding', id: 'large', version: 'v1'},
  capability: {type: 'capability', id: 'large', version: 'v1'}, contextWindowTokens: 65536,
  limits: {
    maxInputTokens: 60000,
    maxOutputTokens: 4096,
    maxInputBytes: 65536,
    maxOutputBytes: 65536,
    maxTimeoutSeconds: 120
  },
  defaults: {maxInputTokens: 32768, maxOutputTokens: 512, timeoutSeconds: 60}, budgetRefs: ['budget'],
};
const small: ChatModelOption = {
  ...model, displayName: 'Small', binding: {type: 'binding', id: 'small', version: 'v1'},
  capability: {type: 'capability', id: 'small', version: 'v1'}, contextWindowTokens: 1024,
  limits: {...model.limits, maxInputTokens: 1024, maxOutputTokens: 256, maxTimeoutSeconds: 30},
  defaults: {maxInputTokens: 768, maxOutputTokens: 256, timeoutSeconds: 30},
};
const wide: ChatModelOption = {
  ...model, displayName: 'Wide', binding: {type: 'binding', id: 'wide', version: 'v1'}, contextWindowTokens: 1048576,
  limits: {...model.limits, maxInputTokens: 1048575, maxOutputTokens: 393216},
};
const sharedWindow: ChatModelOption = {
  ...wide,
  displayName: 'Shared Window',
  binding: {type: 'binding', id: 'shared', version: 'v1'},
  contextWindowTokens: 131072,
  limits: {...wide.limits, maxInputTokens: 131071, maxOutputTokens: 131071},
};
const tiny: ChatModelOption = {
  ...wide, displayName: 'Tiny', binding: {type: 'binding', id: 'tiny', version: 'v1'},
  contextWindowTokens: 2, limits: {...wide.limits, maxInputTokens: 1, maxOutputTokens: 1, maxTimeoutSeconds: 10},
};
const original: ChatTestConfig = {
  ...DEFAULT_CHAT_CONFIG, ...scope, bindingId: 'large', bindingVersion: 'v1',
  capabilityId: 'large', capabilityVersion: 'v1', budgetRef: 'budget', temperature: null, topP: null,
  maxInputTokens: 900, maxOutputTokens: 200, timeoutSeconds: 90,
};
vi.mock('./useConfigurationSelection', () => ({
  useConfigurationDiscovery: () => ({
    scope, options: [model, small, wide, sharedWindow, tiny], loading: false, error: null,
    load: vi.fn(async () => [model, small, wide, sharedWindow, tiny]), clear: vi.fn()
  }),
  useSelectedBudget: () => ({loading: false, error: null, account: null, refresh: vi.fn()}),
}));
afterEach(cleanup);
const translate = (key: string) => messages[key as keyof typeof messages] ?? key;

function renderForm(config: ChatTestConfig | null = original, recent?: ChatTestConfig, onRestore = vi.fn()) {
  const onApply = vi.fn();
  render(<ChatConfigurationForm fixedScope={scope} restored={config} recent={recent} onApply={onApply}
                                onRestore={onRestore}
                                onDirty={vi.fn()} onReset={vi.fn()} t={key => translate(`app.aiChat.${key}`)}
                                translate={translate}/>);
  return onApply;
}

async function selectModel(name: string) {
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '模型'}));
  const popup = document.querySelector<HTMLElement>('.ant-select-dropdown:not(.ant-select-dropdown-hidden)');
  if (!popup) throw new Error('Model selector did not open');
  fireEvent.click(within(popup).getByText(name, {selector: '.ant-select-item-option-content'}));
}

it.each([
  ['Wide · wide@v1', '200000', '32000', '120'],
  ['Large · large@v1', '60000', '4096', '120'],
  ['Small · small@v1', '768', '256', '30'],
  ['Shared Window · shared@v1', '99072', '32000', '120'],
  ['Tiny · tiny@v1', '1', '1', '10'],
])('根据模型 %s 的上限和上下文预算填写默认参数', async (label, input, output, timeout) => {
  renderForm(null);
  await waitFor(() => expect(screen.getByRole('combobox', {name: '模型'})).toBeEnabled());
  await selectModel(label);
  fireEvent.click(screen.getByText('高级参数'));
  expect(screen.getByLabelText('最大输入 Token')).toHaveValue(input);
  expect(screen.getByLabelText('最大输出 Token')).toHaveValue(output);
  expect(screen.getByLabelText('超时（秒）')).toHaveValue(timeout);
});

it('针对未配置的会话继承兼容的最近配置，并优先恢复本会话自己的参数', async () => {
  const recent = {...original, maxInputTokens: 1200, maxOutputTokens: 380, timeoutSeconds: 65, temperature: 0.4};
  const restored = vi.fn();
  renderForm(null, recent, restored);
  await waitFor(() => expect(restored).toHaveBeenCalledWith(recent, model));
  cleanup();
  restored.mockClear();
  renderForm(original, recent, restored);
  await waitFor(() => expect(restored).toHaveBeenCalledWith(original, model));
});

it('最近配置的模型版本已变化时，选模型后使用推荐值', async () => {
  const restored = vi.fn();
  renderForm(null, {...original, bindingVersion: 'obsolete'}, restored);
  await waitFor(() => expect(screen.getByRole('combobox', {name: '模型'})).toBeEnabled());
  expect(restored).not.toHaveBeenCalled();
  await selectModel('Large · large@v1');
  fireEvent.click(screen.getByText('高级参数'));
  expect(screen.getByLabelText('最大输入 Token')).toHaveValue('60000');
  expect(screen.getByLabelText('最大输出 Token')).toHaveValue('4096');
  expect(screen.getByLabelText('超时（秒）')).toHaveValue('120');
});

it('重新读取同一模型时只补齐空额度，推荐额度按钮可重设两项', async () => {
  renderForm();
  await waitFor(() => expect(screen.getByRole('combobox', {name: '模型'})).toBeEnabled());
  fireEvent.click(screen.getByText('高级参数'));
  const input = screen.getByLabelText('最大输入 Token');
  const output = screen.getByLabelText('最大输出 Token');
  expect(input).toHaveValue('900');
  expect(output).toHaveValue('200');
  fireEvent.change(output, {target: {value: ''}});
  fireEvent.click(screen.getByRole('button', {name: '加载可用配置'}));
  await waitFor(() => expect(output).toHaveValue('4096'));
  expect(input).toHaveValue('900');
  fireEvent.click(screen.getByRole('button', {name: '使用模型推荐额度'}));
  expect(input).toHaveValue('60000');
  expect(output).toHaveValue('4096');
  expect(screen.getByLabelText('超时（秒）')).toHaveValue('120');
});

it('切换模型时保留参数并限制输出和超时，切回后保留调整值', async () => {
  renderForm();
  await waitFor(() => expect(screen.getByRole('combobox', {name: '模型'})).toBeEnabled());
  await selectModel('Small · small@v1');
  expect(await screen.findByText('已根据当前模型上限调整输入、输出或超时参数。')).toBeVisible();
  fireEvent.click(screen.getByText('高级参数'));
  expect(screen.getByLabelText('最大输入 Token')).toHaveValue('900');
  expect(screen.getByLabelText('最大输出 Token')).toHaveValue('124');
  expect(screen.getByLabelText('超时（秒）')).toHaveValue('30');
  await selectModel('Large · large@v1');
  expect(screen.getByLabelText('最大输入 Token')).toHaveValue('900');
  expect(screen.getByLabelText('最大输出 Token')).toHaveValue('124');
  expect(screen.getByLabelText('超时（秒）')).toHaveValue('30');
});
it('无法容纳正数输出时展开高级参数并阻止应用', async () => {
  const onApply = renderForm({...original, maxInputTokens: 1024, maxOutputTokens: 10});
  await waitFor(() => expect(screen.getByRole('combobox', {name: '模型'})).toBeEnabled());
  await selectModel('Small · small@v1');
  fireEvent.submit(screen.getByRole('form', {name: '测试配置'}));
  await screen.findByText('输入与输出 Token 额度之和超过模型上下文窗口。');
  expect(screen.getByLabelText('最大输入 Token')).toBeVisible();
  expect(onApply).not.toHaveBeenCalled();
});
it('输入超过模型上限时截限，并为输出保留正数空间', async () => {
  renderForm({...original, maxInputTokens: 4000, maxOutputTokens: 500});
  await waitFor(() => expect(screen.getByRole('combobox', {name: '模型'})).toBeEnabled());
  // The target's input limit is lower than its context window.
  small.limits.maxInputTokens = 1000;
  try {
    await selectModel('Small · small@v1');
    fireEvent.click(screen.getByText('高级参数'));
    expect(screen.getByLabelText('最大输入 Token')).toHaveValue('1000');
    expect(screen.getByLabelText('最大输出 Token')).toHaveValue('24');
  } finally {
    small.limits.maxInputTokens = 1024;
  }
});
