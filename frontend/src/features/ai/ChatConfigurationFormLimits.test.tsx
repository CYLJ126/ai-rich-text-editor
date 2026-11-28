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
const original: ChatTestConfig = {
  ...DEFAULT_CHAT_CONFIG, ...scope, bindingId: 'large', bindingVersion: 'v1',
  capabilityId: 'large', capabilityVersion: 'v1', budgetRef: 'budget', temperature: null, topP: null,
  maxInputTokens: 900, maxOutputTokens: 200, timeoutSeconds: 90,
};
vi.mock('./useConfigurationSelection', () => ({
  useConfigurationDiscovery: () => ({
    scope, options: [model, small], loading: false, error: null,
    load: vi.fn(async () => [model, small]), clear: vi.fn()
  }),
  useSelectedBudget: () => ({loading: false, error: null, account: null, refresh: vi.fn()}),
}));
afterEach(cleanup);
const translate = (key: string) => messages[key as keyof typeof messages] ?? key;

function renderForm(config: ChatTestConfig = original) {
  const onApply = vi.fn();
  render(<ChatConfigurationForm fixedScope={scope} restored={config} onApply={onApply} onRestore={vi.fn()}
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
