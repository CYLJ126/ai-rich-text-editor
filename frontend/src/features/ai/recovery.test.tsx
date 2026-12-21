import React, {useState} from 'react';
import {ConfigProvider, Modal} from 'antd';
import {act, cleanup, fireEvent, render, renderHook, screen, waitFor, within} from '@testing-library/react';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import * as api from '@/services/arte-ai';
import {chatConfigSchema, DEFAULT_CHAT_CONFIG} from './config';
import {useChatSession} from './useChatSession';
import {useConversations} from './useConversations';
import {clearAccountSession, readOperation, readValue, saveOperation, storageKey, writeValue} from './storage';
import MarkdownText from './MarkdownText';
import BusinessChatPanel from './BusinessChatPanel';
import type {ChatDraftSources} from './ChatSourcesPanel';
import ReconciliationPanel from './ReconciliationPanel';
import {discoverToolChat, submitToolChat} from '@/services/arte-ai/toolChat';
import {listToolBindings} from '@/services/arte-ai/tool';
import * as publicChat from '@/services/arte-ai/chatCommands';
import {availableToolBudgets} from '@/services/arte-ai/toolInvocation';
import {
  type ChatImageDraft,
  previewChatImage,
  readImageContent,
  registerChatImage,
  uploadChatImage
} from '@/services/arte-ai/images';

vi.mock('@/services/arte-ai/chatCommands', async original => ({
  ...await original<typeof import('@/services/arte-ai/chatCommands')>(),
  getChatDefaults: vi.fn(), getChatCommandStatus: vi.fn(), getRecentChatCommands: vi.fn(),
  preflightChat: vi.fn(), sendChatCommand: vi.fn(),
}));
vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/arte-ai/images', async original => ({
  ...await original<typeof import('@/services/arte-ai/images')>(), readImageContent: vi.fn(),
  registerChatImage: vi.fn(), uploadChatImage: vi.fn(), previewChatImage: vi.fn(),
}));
vi.mock('@/services/arte-ai/toolChat', async original => ({
  ...(await original<typeof import('@/services/arte-ai/toolChat')>()),
  discoverToolChat: vi.fn(),
  submitToolChat: vi.fn(),
}));
vi.mock('@/services/arte-ai/tool', () => ({listToolBindings: vi.fn()}));
vi.mock('@/services/arte-ai/toolInvocation', async original => ({
  ...(await original<typeof import('@/services/arte-ai/toolInvocation')>()),
  availableToolBudgets: vi.fn(),
}));
vi.mock('@/services/arte-ai', async original => ({
  ...(await original<typeof import('@/services/arte-ai')>()),
  getConversation: vi.fn(),
  getConversationExecutionState: vi.fn(),
  queryTurnsOfConversation: vi.fn(),
  getBudget: vi.fn(),
  getInvocationStatus: vi.fn(),
  getInvocationSnapshot: vi.fn(),
  getInvocationResult: vi.fn(),
  turnsForChat: vi.fn(),
  regenerateChat: vi.fn(),
  cancelInvocation: vi.fn(),
  watchInvocation: vi.fn(),
  createConversation: vi.fn(),
  listConversations: vi.fn(),
  reconciliationReceipt: vi.fn(),
  pendingReconciliations: vi.fn(),
  confirmReconciliation: vi.fn(),
}));
const scope = {tenantId: 'tenant', workspaceId: 'workspace'};
const context = {userId: 'account-a', scope};
const config = chatConfigSchema.parse({
  ...DEFAULT_CHAT_CONFIG, ...scope,
  bindingId: 'binding',
  bindingVersion: 'v1',
  capabilityId: 'text',
  capabilityVersion: 'v1',
  budgetRef: 'budget'
});
const conversation: api.ConversationResponse = {
  conversationId: 'conversation',
  title: '会话',
  version: 3,
  chatProfile: null,
  resources: [],
  state: 'ACTIVE',
  createdAt: '2026-10-10T01:00:00Z',
  updatedAt: '2026-10-10T01:00:00Z'
};
const result = <T, >(data: T) => ({httpStatus: 200, body: {success: true as const, code: '200', desc: 'OK', data}});
const page = <T, >(records: T[] = []) => ({
  httpStatus: 200,
  body: {success: true as const, code: '200', desc: 'OK', records, current: 1, size: 10, total: records.length}
});
const request: api.SubmitChatRequest = {
  scope,
  conversationId: 'conversation',
  expectedVersion: 3,
  text: '原问题',
  capability: {type: 'capability', id: 'text', version: 'v1'},
  binding: {type: 'binding', id: 'binding', version: 'v1'},
  budgetRef: 'budget',
  maxInputTokens: 32768,
  generationOptions: {maxOutputTokens: 512, temperature: null, topP: null, stopSequences: []},
  timeoutSeconds: 60
};
const t = (key: string) => key;
const session = (value = config, enabled = true) => renderHook(() => useChatSession(value, conversation, vi.fn(), undefined, undefined, context, enabled));
beforeEach(() => {
  vi.clearAllMocks();
  sessionStorage.clear();
  localStorage.clear();
  vi.mocked(readImageContent).mockResolvedValue(new Blob([], {type: 'image/png'}));
  vi.mocked(api.getInvocationSnapshot).mockImplementation(async (query, options) => {
    const status = (await api.getInvocationStatus(query, options)).body.data;
    const result = status.resultAvailable && query.knownResultVersion !== status.version && !['ACCEPTED', 'QUEUED', 'RUNNING'].includes(status.state)
      ? (await api.getInvocationResult(query, options)).body.data : null;
    return {invocationId: query.invocationId, status, result, missing: false};
  });
  vi.mocked(api.getConversation).mockResolvedValue(result(conversation));
  vi.mocked(api.getConversationExecutionState).mockImplementation(async query => {
    const value = (await vi.mocked(api.getConversation).getMockImplementation()!(query)).body.data;
    return {
      httpStatus: 200, body: {
        success: true, code: '200', desc: 'OK', data: {
          conversationId: query.conversationId,
          version: value.version,
          activeExecution: null,
          observedAt: '2026-11-08T00:00:00Z'
        }
      }
    };
  });
  vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page());
  vi.mocked(api.listConversations).mockResolvedValue(page());
  vi.mocked(api.getBudget).mockResolvedValue(result({
    budgetRef: 'budget',
    accountRef: {tenantId: 'tenant', type: 'budget-account' as const, resourceId: 'budget'},
    reconciliationHandling: {status: 'UNASSIGNED' as const, responsible: null},
    currency: 'CNY',
    limit: '100',
    held: '0',
    charged: '0',
    available: '100.000000000000000001',
    rateVersion: {type: 'rate', id: 'rate', version: 'v1'},
    version: 0
  }));
  vi.mocked(api.turnsForChat).mockRejectedValue(new TypeError('network'));
  vi.mocked(api.regenerateChat).mockRejectedValue(new TypeError('network'));
  vi.mocked(api.watchInvocation).mockImplementation(async (_query, _handler, options) => new Promise<void>(resolve => options?.signal?.addEventListener('abort', () => resolve(), {once: true})));
});
afterEach(() => {
  cleanup();
  Modal.destroyAll();
  vi.unstubAllGlobals();
});

describe('文章侧栏默认资料', () => {
  const reference = (version: string) => ({resourceType: 'article', resourceId: 'a1', version});
  const model: api.ChatModelOption = {
    displayName: '测试模型', binding: request.binding, capability: request.capability,
    contextWindowTokens: 32768, budgetRefs: ['budget'], toolCallsSupported: true,
    limits: {
      maxInputTokens: 32768,
      maxOutputTokens: 512,
      maxInputBytes: 65536,
      maxOutputBytes: 65536,
      maxTimeoutSeconds: 120
    },
    defaults: {maxInputTokens: 32768, maxOutputTokens: 512, timeoutSeconds: 60},
  };

  function panel(version?: string, unsaved = false, articleContextLabel?: string, onDraftSources?: (draft: ChatDraftSources) => void) {
    return <ConfigProvider theme={{token: {motion: false}}}><BusinessChatPanel
      config={config} context={context} conversation={conversation} options={[model]} dirty={false}
      presentation={{
        publicSend: true,
        workArea: version ? 'article:a1' : 'chat',
        articleContextLabel,
        onDraftSources,
        defaultArticle: version ? {
          label: '示例正文', selection: reference(version), hasUnsavedChanges: unsaved,
        } : undefined
      }}
      t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()} onChooseModel={vi.fn()}
      onInteraction={vi.fn()} onOpenToolSettings={vi.fn()}/></ConfigProvider>;
  }

  function setupSend(tools: publicChat.ChatDefaultSettings['tools'] = []) {
    const settings = {assistant: null, tools};
    vi.mocked(publicChat.getChatDefaults).mockResolvedValue({version: 7, settings});
    vi.mocked(publicChat.getChatCommandStatus).mockResolvedValue(null);
    vi.mocked(publicChat.getRecentChatCommands).mockResolvedValue([]);
    vi.mocked(discoverToolChat).mockResolvedValue(result({enabled: true}));
    vi.mocked(availableToolBudgets).mockResolvedValue(result({price: null, accounts: []}));
    vi.mocked(publicChat.preflightChat).mockImplementation(async ({intent}) => ({
      confirmation: 'preview-token',
      effective: settings,
      kind: 'toolLimits' in intent && intent.toolLimits ? 'RUN' : 'INVOCATION',
      fees: [{currency: 'CNY', amount: '0.20'}],
      inputTokens: 30,
      maxInputTokens: 32768,
      maxOutputTokens: 512,
      historyTurnIds: [],
      materials: null,
      expiresAt: '2099-11-14T10:00:00Z',
      canReuse: false,
      canRemember: true,
      accountRefs: ['budget'],
    }));
    vi.mocked(publicChat.sendChatCommand).mockImplementation(async ({intent}, operationKey) => ({
      conversationId: conversation.conversationId, operationKey,
      kind: 'toolLimits' in intent && intent.toolLimits ? 'RUN' : 'INVOCATION', state: 'ACCEPTED',
      deadline: '2099-11-14T10:00:00Z', acceptedAt: conversation.createdAt,
      turnId: 'turn', executionId: 'execution',
    }));
  }

  const compose = (text: string) => fireEvent.change(screen.getByRole('textbox', {name: '输入问题'}), {target: {value: text}});
  const send = () => screen.getByRole('button', {name: '发送'});
  const article = () => screen.queryByRole('button', {name: '查看文章 · 示例正文'});
  const openAdd = () => fireEvent.click(screen.getByRole('button', {name: '添加附件或资料'}));

  it('同步到真实聊天草稿，并在改题后恢复判别前的资料', async () => {
    setupSend();
    const onDraftSources = vi.fn<(draft: ChatDraftSources) => void>();
    const sources = () => onDraftSources.mock.lastCall?.[0];
    render(panel('3', false, undefined, onDraftSources));
    compose('原问题');
    await waitFor(() => expect(sources()?.onSyncQuestion).toBeDefined());
    const original = sources()?.items[0];
    expect(original).toBeDefined();
    act(() => {
      expect(sources()?.onApplyTrial?.(original!, {
        ...original!.selection,
        rangeRef: '@auto-classified-v1', credential: 'prepared'
      })).toBe(true);
    });
    expect(sources()?.autoSelected).toBe(true);
    act(() => {
      expect(sources()?.onSyncQuestion?.('不同的问题', '错误的旧问题')).toBe(false);
      expect(sources()?.onSyncQuestion?.('同步后的问题', '原问题')).toBe(true);
    });
    expect(screen.getByRole('textbox', {name: '输入问题'})).toHaveValue('同步后的问题');
    expect(sources()?.items).toEqual([original]);
    expect(sources()?.autoSelected).toBe(false);
    expect(publicChat.preflightChat).not.toHaveBeenCalled();
  });

  it('关闭跨文章提示后仍向原会话发送默认引用', async () => {
    setupSend();
    render(panel('3', false, '会话关联《原文 A》'));
    const notice = '会话关联《原文 A》 · 本轮引用《示例正文》';
    expect(screen.getByText(notice)).toBeVisible();
    fireEvent.click(screen.getByRole('button', {name: '关闭会话引用提示'}));
    expect(screen.queryByText(notice)).not.toBeInTheDocument();
    expect(article()).toBeVisible();
    compose('请对照副本');
    await waitFor(() => expect(send()).toBeEnabled());
    fireEvent.click(send());
    await waitFor(() => expect(publicChat.sendChatCommand).toHaveBeenCalledOnce());
    expect(vi.mocked(publicChat.sendChatCommand).mock.calls[0][0].intent).toMatchObject({
      conversationId: conversation.conversationId, resources: [reference('3')],
    });
  });

  it('默认引用，保留会话内的移除选择，快捷加回后跟随已保存版本', async () => {
    setupSend();
    const first = render(panel('3'));
    expect(article()).toBeInTheDocument();
    openAdd();
    let shortcut = await screen.findByRole('button', {name: '引用当前文章'});
    expect(shortcut).toHaveAttribute('aria-disabled', 'true');
    expect(shortcut).toHaveAccessibleDescription('已引用');
    fireEvent.click(shortcut);
    expect(screen.getAllByRole('button', {name: '查看文章 · 示例正文'})).toHaveLength(1);
    fireEvent.click(screen.getByRole('button', {name: '移除文章 · 示例正文'}));
    first.rerender(panel('4'));
    expect(article()).not.toBeInTheDocument();
    first.unmount();
    const view = render(panel('4'));
    expect(article()).not.toBeInTheDocument();
    openAdd();
    shortcut = await screen.findByRole('button', {name: '引用当前文章'});
    expect(shortcut).toHaveAttribute('aria-disabled', 'false');
    fireEvent.click(shortcut);
    expect(article()).toBeInTheDocument();
    expect(publicChat.preflightChat).not.toHaveBeenCalled();
    view.rerender(panel('5', true));
    expect(screen.getByText('本轮引用已保存的正式正文。')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', {name: '查看文章 · 示例正文'}));
    expect(await screen.findByText('版本 5')).toBeInTheDocument();
    compose('请点评新版');
    await waitFor(() => expect(send()).toBeEnabled());
    fireEvent.click(send());
    await waitFor(() => expect(publicChat.sendChatCommand).toHaveBeenCalledOnce());
    expect(vi.mocked(publicChat.sendChatCommand).mock.calls[0][0].intent).toMatchObject({resources: [reference('5')]});
    view.unmount();
    render(panel('6'));
    expect(article()).toBeInTheDocument();
  });

  it('用普通聊天页时没有默认资料和快捷项', async () => {
    setupSend();
    render(panel());
    openAdd();
    expect(await screen.findByRole('button', {name: '上传图片'})).toBeInTheDocument();
    expect(screen.queryByRole('button', {name: '引用当前文章'})).not.toBeInTheDocument();
    expect(article()).not.toBeInTheDocument();
  });

  it('文章在预检期间保存新版时，保留问题并按新版重新预检', async () => {
    setupSend();
    const quote = vi.mocked(publicChat.preflightChat).getMockImplementation();
    if (!quote) throw new Error('需要预检响应');
    let releasePreflight = () => {
    };
    const paused = new Promise<void>(resolve => {
      releasePreflight = resolve;
    });
    vi.mocked(publicChat.preflightChat).mockImplementationOnce(async (...args) => {
      await paused;
      return quote(...args);
    });
    const view = render(panel('4'));
    compose('请核对最新版');
    await waitFor(() => expect(send()).toBeEnabled());
    fireEvent.click(send());
    await waitFor(() => expect(publicChat.preflightChat).toHaveBeenCalledOnce());
    view.rerender(panel('5'));
    releasePreflight();
    await screen.findAllByText('发送内容或配置已更改，请重新发送。');
    expect(publicChat.sendChatCommand).not.toHaveBeenCalled();
    expect(screen.getByRole('textbox', {name: '输入问题'})).toHaveValue('请核对最新版');
    fireEvent.click(send());
    await waitFor(() => expect(publicChat.sendChatCommand).toHaveBeenCalledOnce());
    expect(vi.mocked(publicChat.sendChatCommand).mock.calls[0][0].intent).toMatchObject({resources: [reference('5')]});
  });

  it.each(['带文章，本轮停用工具', '使用工具，本轮跳过文章'])('工具冲突选择「%s」只作用于本轮', async action => {
    const tools = [{type: 'binding' as const, id: 'tool', version: '1'}];
    setupSend(tools);
    render(panel('7'));
    compose('保留这条问题');
    const resolve = await screen.findByRole('button', {name: action});
    expect(article()).toBeInTheDocument();
    expect(send()).toBeDisabled();
    fireEvent.click(resolve);
    expect(screen.getByRole('textbox', {name: '输入问题'})).toHaveValue('保留这条问题');
    const skipArticle = action.startsWith('使用工具');
    if (skipArticle) {
      expect(article()).not.toBeInTheDocument();
      expect(screen.getByText('本轮跳过文章 · 示例正文')).toBeInTheDocument();
      fireEvent.click(await screen.findByRole('button', {name: '设置工具预算'}));
      fireEvent.change(await screen.findByRole('textbox', {name: '工具聊天总费用上限'}), {target: {value: '2.00'}});
      fireEvent.click(within(screen.getByRole('dialog')).getByRole('button', {name: 'Close'}));
    }
    await waitFor(() => expect(send()).toBeEnabled());
    fireEvent.click(send());
    await waitFor(() => expect(publicChat.sendChatCommand).toHaveBeenCalledOnce());
    expect(vi.mocked(publicChat.sendChatCommand).mock.calls[0][0].intent).toMatchObject({
      text: '保留这条问题', resources: skipArticle ? [] : [reference('7')],
      tools: {mode: skipArticle ? 'INHERIT' : 'NONE', values: []}, historyMode: 'DEFAULT',
    });
    expect(await screen.findByRole('button', {name: '带文章，本轮停用工具'})).toBeInTheDocument();
    expect(article()).toBeInTheDocument();
  });
});

it.each([11, 20, 21])('loads the latest ten turns first and can load all earlier turns (%i total)', async total => {
  const turns: api.ConversationTurnResponse[] = Array.from({length: total}, (_, index) => ({
    turnId: `turn-${index + 1}`, conversationId: conversation.conversationId, sequence: index + 1,
    parentTurnId: null, supersedesTurnId: null, selectedInvocationId: null, invocationIds: [], version: 1,
    userMessage: {
      messageId: `message-${index + 1}`,
      role: 'USER',
      content: [{text: `问题 ${index + 1}`}],
      toolCalls: [],
      toolCallId: null
    },
    createdAt: conversation.createdAt, updatedAt: conversation.updatedAt,
  }));
  vi.mocked(api.queryTurnsOfConversation).mockImplementation(async query => ({
    ...page(turns.slice((query.page.current - 1) * 10, query.page.current * 10)),
    body: {
      ...page().body,
      records: turns.slice((query.page.current - 1) * 10, query.page.current * 10),
      current: query.page.current,
      total
    },
  }));
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()} onChooseModel={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()}/>);
  expect(await screen.findByText(`问题 ${total - 9}`)).toBeInTheDocument();
  expect(screen.getByText(`问题 ${total}`)).toBeInTheDocument();
  expect(screen.queryByText(`问题 ${total - 10}`)).not.toBeInTheDocument();
  while (screen.queryByRole('button', {name: '加载较早消息'})) {
    const previousCalls = vi.mocked(api.queryTurnsOfConversation).mock.calls.length;
    fireEvent.click(screen.getByRole('button', {name: '加载较早消息'}));
    await waitFor(() => expect(vi.mocked(api.queryTurnsOfConversation).mock.calls.length).toBeGreaterThan(previousCalls));
    await waitFor(() => expect(screen.queryByRole('status')).not.toBeInTheDocument());
  }
  for (let n = 1; n <= total; n++) expect(screen.getAllByText(`问题 ${n}`)).toHaveLength(1);
});

it.each([false, true])('shows examples only for a confirmed empty conversation, compact=%s', async compact => {
  let resolveFirst!: (value: ReturnType<typeof page<api.ConversationTurnResponse>>) => void;
  let resolveRefresh!: (value: ReturnType<typeof page<api.ConversationTurnResponse>>) => void;
  vi.mocked(api.queryTurnsOfConversation)
    .mockReset()
    .mockImplementationOnce(() => new Promise(resolve => {
      resolveFirst = resolve;
    }))
    .mockImplementationOnce(() => new Promise(resolve => {
      resolveRefresh = resolve;
    }));
  vi.mocked(publicChat.getChatDefaults).mockResolvedValue({version: 1, settings: {assistant: null, tools: []}});
  vi.mocked(publicChat.getChatCommandStatus).mockResolvedValue(null);
  vi.mocked(publicChat.getRecentChatCommands).mockResolvedValue([]);
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            presentation={{
                              workArea: compact ? 'article:a1' : 'chat',
                              publicSend: true,
                              initiallyCompact: compact
                            }}
                            t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()} onChooseModel={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()}/>);
  await waitFor(() => expect(api.queryTurnsOfConversation).toHaveBeenCalledTimes(1));
  expect(screen.queryByRole('button', {name: '示例问题'})).not.toBeInTheDocument();
  await act(async () => resolveFirst(page()));
  expect(await screen.findByRole('button', {name: '示例问题'})).toBeInTheDocument();
  const historyButton = screen.getByRole('button', {name: '刷新历史'});
  const statusButton = screen.getByRole('button', {name: 'recovery.refresh'});
  const execution = Promise.withResolvers<Awaited<ReturnType<typeof api.getConversationExecutionState>>>();
  vi.mocked(api.getConversationExecutionState).mockReturnValueOnce(execution.promise);
  fireEvent.click(historyButton);
  await waitFor(() => expect(statusButton).toBeDisabled());
  for (const button of [historyButton, statusButton]) {
    expect(button).toBeDisabled();
    expect(button.querySelector('svg')).toBeNull();
  }
  await act(async () => execution.resolve(result({
    conversationId: conversation.conversationId, version: conversation.version,
    activeExecution: null, observedAt: conversation.updatedAt,
  })));
  await waitFor(() => expect(api.queryTurnsOfConversation).toHaveBeenCalledTimes(2));
  expect(screen.getByRole('button', {name: '示例问题'})).toBeInTheDocument();
  const turn: api.ConversationTurnResponse = {
    turnId: 'turn', conversationId: conversation.conversationId, sequence: 1,
    parentTurnId: null, supersedesTurnId: null, selectedInvocationId: null, invocationIds: [], version: 1,
    userMessage: {messageId: 'message', role: 'USER', content: [{text: '已有历史'}], toolCalls: [], toolCallId: null},
    createdAt: conversation.createdAt, updatedAt: conversation.updatedAt,
  };
  await act(async () => resolveRefresh(page([turn])));
  expect(await screen.findByText('已有历史')).toBeInTheDocument();
  expect(historyButton).toBeEnabled();
  expect(statusButton).toBeEnabled();
  expect(screen.queryByRole('button', {name: '示例问题'})).not.toBeInTheDocument();
});

it('does not show examples when history could not be verified', async () => {
  vi.mocked(api.queryTurnsOfConversation).mockRejectedValue(new TypeError('offline'));
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()} onChooseModel={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()}/>);
  await waitFor(() => expect(api.queryTurnsOfConversation).toHaveBeenCalled());
  expect(screen.queryByRole('button', {name: '示例问题'})).not.toBeInTheDocument();
});

it.each([false, true])('hides examples when opening a conversation with existing messages, compact=%s', async compact => {
  const turn: api.ConversationTurnResponse = {
    turnId: 'existing-turn', conversationId: conversation.conversationId, sequence: 1,
    parentTurnId: null, supersedesTurnId: null, selectedInvocationId: null, invocationIds: [], version: 1,
    userMessage: {
      messageId: 'existing-message',
      role: 'USER',
      content: [{text: '之前的问题'}],
      toolCalls: [],
      toolCallId: null
    },
    createdAt: conversation.createdAt, updatedAt: conversation.updatedAt,
  };
  vi.mocked(api.queryTurnsOfConversation).mockReset().mockResolvedValue(page([turn]));
  vi.mocked(publicChat.getChatDefaults).mockResolvedValue({version: 1, settings: {assistant: null, tools: []}});
  vi.mocked(publicChat.getChatCommandStatus).mockResolvedValue(null);
  vi.mocked(publicChat.getRecentChatCommands).mockResolvedValue([]);
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            presentation={{
                              workArea: compact ? 'article:a1' : 'chat',
                              publicSend: true,
                              initiallyCompact: compact
                            }}
                            t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()} onChooseModel={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()}/>);
  expect(await screen.findByText('之前的问题')).toBeInTheDocument();
  expect(screen.queryByRole('button', {name: '示例问题'})).not.toBeInTheDocument();
});

it('shows the model icon and name in the composer and capability labels in the menu', async () => {
  const option: api.ChatModelOption = {
    displayName: 'qwen4-max', binding: request.binding, capability: request.capability,
    contextWindowTokens: 65536, toolCallsSupported: true, budgetRefs: ['budget'],
    limits: {
      maxInputTokens: 32768,
      maxOutputTokens: 4096,
      maxInputBytes: 100000,
      maxOutputBytes: 100000,
      maxTimeoutSeconds: 120
    },
    defaults: {maxInputTokens: 32768, maxOutputTokens: 512, timeoutSeconds: 60},
  };
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[option]}
                            dirty={false}
                            onUpdated={vi.fn()} onChooseModel={vi.fn()} onConfigurationRejected={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()} t={t}/>);
  const select = screen.getByRole('combobox', {name: '当前发送模型'});
  const control = select.closest('.ant-select') as HTMLElement;
  expect(control.querySelector('.ant-select-suffix')).toBeNull();
  expect(control.querySelector('.anticon-qwen')).toHaveAttribute('aria-hidden', 'true');
  expect(within(control).getByText('qwen4-max')).toBeInTheDocument();
  expect(within(control).queryByText(/binding@v1/)).not.toBeInTheDocument();
  fireEvent.mouseDown(select);
  const label = await screen.findByText('qwen4-max', {selector: '.ai-model-option .ai-choice-text'});
  const row = label.closest('.ai-model-option') as HTMLElement;
  expect(within(row).getByText('工具')).toBeInTheDocument();
  expect(row).not.toHaveTextContent('binding@v1');
});

describe('browser recovery uses original operations', () => {
  it('clears an unavailable restored conversation without automatically creating another', async () => {
    writeValue(storageKey(context, 'selectedConversation'), 'deleted');
    vi.mocked(api.getConversation).mockRejectedValue(new api.AiApiError(404, {desc: 'not found'}));
    const hook = renderHook(() => useConversations(scope, context));
    await waitFor(() => expect(hook.result.current.selectionNotice).not.toBeNull());
    expect(hook.result.current.selectedId).toBeNull();
    expect(readValue(storageKey(context, 'selectedConversation')).value).toBeNull();
    expect(api.createConversation).not.toHaveBeenCalled();
  });
  it('restores an uncertain message across unmount and keeps the original config and key', async () => {
    const first = session();
    await waitFor(() => expect(first.result.current.historyLoading).toBe(false));
    await waitFor(() => expect(first.result.current.budget).not.toBeNull());
    act(() => first.result.current.setDraft('原问题'));
    await act(async () => {
      await first.result.current.send();
    });
    const [original, key] = vi.mocked(api.turnsForChat).mock.calls[0];
    first.unmount();
    const second = session({...config, bindingId: 'changed', budgetRef: 'new-budget'});
    expect(second.result.current.pending?.key).toBe(key);
    expect(second.result.current.draft).toBe('原问题');
    await act(async () => {
      await second.result.current.send();
    });
    expect(vi.mocked(api.turnsForChat).mock.calls[1].slice(0, 2)).toEqual([original, key]);
  });
  it('preserves a separately edited draft after confirming an earlier submission', async () => {
    saveOperation(context, 'send', 'conversation', {key: 'old-key', request});
    writeValue(storageKey(context, 'draft', 'conversation'), '下一个问题');
    vi.mocked(api.turnsForChat).mockResolvedValue({
      ...result({
        invocationId: 'accepted',
        conversationId: 'conversation',
        kind: 'INVOCATION',
        acceptedAt: 'now',
        titleMetadata: {
          title: '首个问题的名称',
          metadataVersion: 1,
          titleManuallyEdited: false,
          autoTitleResolved: true
        }
      } as api.ChatAcceptedResponse), httpStatus: 202
    });
    vi.mocked(api.getInvocationStatus).mockResolvedValue(result({
      invocationId: 'accepted',
      blocksConversation: false,
      kind: 'GENERATION',
      conversation: {conversationId: conversation.conversationId, conversationVersion: 0, turnId: 'turn'},
      state: 'RUNNING',
      version: 1,
      budgetState: 'RESERVED',
      activeAttemptId: 'attempt',
      resultAvailable: false,
      partial: null,
      error: null,
      acceptedAt: 'now',
      updatedAt: 'now'
    }));
    const onTitle = vi.fn();
    const hook = renderHook(() => useChatSession(config, conversation, vi.fn(), undefined, undefined, context, true, true, onTitle));
    await act(async () => {
      await hook.result.current.send();
    });
    expect(hook.result.current.draft).toBe('下一个问题');
    expect(onTitle).toHaveBeenCalledWith('conversation', {
      title: '首个问题的名称',
      metadataVersion: 1,
      titleManuallyEdited: false,
      autoTitleResolved: true
    });
    expect(api.listConversations).not.toHaveBeenCalled();
    expect(readOperation<api.SubmitChatRequest>(context, 'send', 'conversation').value?.acceptedId).toBe('accepted');
  });
  it('does not release the original snapshot on an idempotency conflict', async () => {
    saveOperation(context, 'send', 'conversation', {key: 'old-key', request});
    vi.mocked(api.turnsForChat).mockRejectedValue(new api.AiApiError(409, {code: '205027', desc: 'conflict'}));
    const hook = session();
    await act(async () => {
      await hook.result.current.send();
    });
    expect(hook.result.current.pending?.key).toBe('old-key');
  });
  it('restores regenerate with its exact source and expected version', async () => {
    const original = {scope, originalInvocationId: 'source', expectedConversationVersion: 2, timeoutSeconds: 30};
    saveOperation(context, 'regenerate', 'conversation', {key: 'regen-key', request: original});
    const hook = session();
    await act(async () => {
      await hook.result.current.regenerate('another');
    });
    expect(api.regenerateChat).toHaveBeenCalledWith(original, 'regen-key', expect.anything());
  });
  it('restores stop with its original invocation and key', async () => {
    saveOperation(context, 'stop', 'conversation', {key: 'stop-key', request: {scope, invocationId: 'active'}});
    vi.mocked(api.cancelInvocation).mockRejectedValue(new TypeError('network'));
    const hook = session();
    await act(async () => {
      hook.result.current.retryStop();
    });
    await waitFor(() => expect(api.cancelInvocation).toHaveBeenCalledWith({
      scope,
      invocationId: 'active'
    }, 'stop-key', expect.anything()));
  });
  it('restores create with exact title and key instead of accepting edited parameters', async () => {
    saveOperation(context, 'create', '', {key: 'create-key', request: {scope, title: '原标题'}});
    vi.mocked(api.createConversation).mockRejectedValue(new TypeError('network'));
    const hook = renderHook(() => useConversations(scope, context));
    await act(async () => {
      await hook.result.current.create('新标题');
    });
    expect(api.createConversation).toHaveBeenCalledWith({scope, title: '原标题'}, 'create-key', expect.anything());
  });
  it('blocks new operations when recovery storage is corrupt', async () => {
    sessionStorage.setItem(storageKey(context, 'send', 'conversation'), '{broken');
    const hook = session();
    expect(hook.result.current.recoveryBlocked).toBe(true);
    act(() => hook.result.current.setDraft('新问题'));
    await act(async () => {
      await hook.result.current.send();
    });
    expect(api.turnsForChat).not.toHaveBeenCalled();
  });
  it.each([null, false, 0, ''])('blocks a present recovery envelope containing invalid value %s', value => {
    writeValue(storageKey(context, 'send', 'conversation'), value);
    expect(readOperation(context, 'send', 'conversation').warning).not.toBeNull();
  });
  it('isolates storage by account, workspace and conversation and clears account session on logout', () => {
    const key = storageKey(context, 'draft', 'conversation');
    writeValue(key, 'draft');
    expect(readValue(storageKey({...context, userId: 'account-b'}, 'draft', 'conversation')).value).toBeNull();
    expect(readValue(storageKey({
      ...context,
      scope: {...scope, workspaceId: 'other'}
    }, 'draft', 'conversation')).value).toBeNull();
    expect(readValue(storageKey(context, 'draft', 'other')).value).toBeNull();
    clearAccountSession(context.userId);
    expect(readValue(key).value).toBeNull();
  });
  it('reads history without a model and does not query a pretend budget or submit', async () => {
    const hook = session({...config, bindingId: '', budgetRef: ''}, false);
    await waitFor(() => expect(hook.result.current.historyLoading).toBe(false));
    expect(api.getConversation).not.toHaveBeenCalled();
    expect(api.queryTurnsOfConversation).toHaveBeenCalled();
    expect(api.getBudget).not.toHaveBeenCalled();
    act(() => hook.result.current.setDraft('问题'));
    await act(async () => {
      await hook.result.current.send();
    });
    expect(api.turnsForChat).not.toHaveBeenCalled();
  });
});

it('renders GFM tables and code while rejecting raw HTML and unsafe links', () => {
  render(<MarkdownText
    text={'| a | b |\n| - | - |\n| 1 | 2 |\n\n```js\nconst a = 1\n```\n\n<script>alert(1)</script>\n\n[unsafe](javascript:alert(1))'}/>);
  expect(screen.getByRole('table')).toBeInTheDocument();
  expect(screen.getByRole('button', {name: '复制代码'})).toBeInTheDocument();
  expect(document.querySelector('script')).toBeNull();
  expect(screen.getByText('unsafe').getAttribute('href')).not.toContain('javascript:');
});

it('keeps Shift+Enter and composing Enter from sending, then allows ordinary Enter', async () => {
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()} onChooseModel={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()}/>);
  await waitFor(() => expect(screen.getByRole('button', {name: '发送'})).toBeDisabled());
  const input = screen.getByLabelText('输入问题');
  fireEvent.change(input, {target: {value: '中文问题'}});
  await waitFor(() => expect(screen.getByRole('button', {name: '发送'})).not.toBeDisabled());
  fireEvent.keyDown(input, {key: 'Enter', shiftKey: true});
  expect(api.turnsForChat).not.toHaveBeenCalled();
  fireEvent.compositionStart(input);
  fireEvent.keyDown(input, {key: 'Enter'});
  expect(api.turnsForChat).not.toHaveBeenCalled();
  fireEvent.compositionEnd(input);
  fireEvent.keyDown(input, {key: 'Enter'});
  await waitFor(() => expect(api.turnsForChat).toHaveBeenCalledTimes(1));
});

it.each([
  {workArea: 'article:a1', initiallyCompact: true},
  {workArea: 'chat', initiallyCompact: false},
] as const)('sends on the first action and pins recovery to the same toolbar in $workArea', async ({
                                                                                                     workArea,
                                                                                                     initiallyCompact
                                                                                                   }) => {
  const assistant = {type: 'chat-profile' as const, id: 'writer', version: '1'};
  const settings = {assistant, tools: []};
  vi.mocked(publicChat.getChatDefaults).mockResolvedValue({version: 7, settings});
  vi.mocked(publicChat.getChatCommandStatus).mockResolvedValue(null);
  vi.mocked(publicChat.getRecentChatCommands).mockResolvedValue([]);
  vi.mocked(publicChat.preflightChat).mockResolvedValue({
    confirmation: 'preview-token', effective: settings, kind: 'INVOCATION', fees: [{currency: 'CNY', amount: '0.20'}],
    inputTokens: 30, maxInputTokens: 32768, maxOutputTokens: 512, historyTurnIds: [], materials: null,
    expiresAt: '2099-11-14T10:00:00Z', canReuse: false, canRemember: true, accountRefs: ['budget'],
  });
  vi.mocked(publicChat.sendChatCommand).mockImplementation(async (_, operationKey) => ({
    conversationId: conversation.conversationId,
    operationKey,
    kind: 'INVOCATION',
    state: 'PENDING',
    deadline: '2099-11-14T10:00:00Z',
  }));
  const selection = {resourceType: 'article', resourceId: 'a1', version: 'v3'};
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            presentation={{
                              workArea, publicSend: true, initiallyCompact,
                              initialMaterials: [{label: '正文', selection}]
                            }}
                            t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()} onChooseModel={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()}/>);
  expect(screen.getByRole('combobox', {name: '当前发送模型'})).toBeInTheDocument();
  expect(screen.getByRole('combobox', {name: '助手使用方式'})).toBeInTheDocument();
  if (initiallyCompact) fireEvent.click(screen.getByRole('button', {name: '更多配置'}));
  expect(screen.getByRole('button', {name: '工具使用方式'})).toBeInTheDocument();
  if (initiallyCompact) fireEvent.click(screen.getByRole('button', {name: '更多配置'}));
  const input = screen.getByLabelText('输入问题');
  fireEvent.change(input, {target: {value: '检查正文'}});
  const send = screen.getByRole('button', {name: '发送'});
  const sendArea = send.closest('.ai-compose-send');
  expect(sendArea?.parentElement).toHaveClass('ai-compose-actions');
  await waitFor(() => expect(send).toBeEnabled());
  let focusRefresh: AbortSignal | undefined;
  vi.mocked(publicChat.getChatDefaults).mockImplementationOnce((_, request) => new Promise((_resolve, reject) => {
    focusRefresh = request?.signal;
    focusRefresh?.addEventListener('abort', () => reject(focusRefresh?.reason), {once: true});
  }));
  act(() => window.dispatchEvent(new Event('focus')));
  expect(focusRefresh).toBeDefined();
  await waitFor(() => expect(send).toBeEnabled());
  expect(focusRefresh?.aborted).toBe(false);
  if (initiallyCompact) {
    fireEvent.compositionStart(input);
    fireEvent.keyDown(input, {key: 'Enter'});
    expect(publicChat.preflightChat).not.toHaveBeenCalled();
    fireEvent.compositionEnd(input);
    fireEvent.keyDown(input, {key: 'Enter'});
  } else {
    fireEvent.click(send);
  }
  await waitFor(() => expect(publicChat.sendChatCommand).toHaveBeenCalledOnce());
  expect(focusRefresh?.aborted).toBe(true);
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  expect(api.turnsForChat).not.toHaveBeenCalled();
  expect(publicChat.preflightChat).toHaveBeenCalledOnce();
  const [{scope, intent}] = vi.mocked(publicChat.preflightChat).mock.calls[0];
  expect(intent).toMatchObject({
    text: '检查正文', defaultsVersion: 7, resources: [selection], historyMode: 'DEFAULT',
    assistant: {mode: 'INHERIT', values: []}, tools: {mode: 'INHERIT', values: []},
  });
  expect(publicChat.sendChatCommand).toHaveBeenCalledWith({
    scope, intent, confirmation: 'preview-token', mode: 'ONCE'
  }, expect.any(String), expect.anything());
  await waitFor(() => expect(sendArea).toHaveTextContent('核对发送结果'));
  const recover = screen.getByText('核对发送结果');
  expect(recover.closest('.ai-compose-send')).toBe(sendArea);
  expect(input).toHaveValue('检查正文');
});

it.each(['article:a1', 'chat'])('explains missing model configuration with a direct action in %s', async workArea => {
  vi.mocked(publicChat.getChatDefaults).mockResolvedValue({version: 7, settings: {assistant: null, tools: []}});
  vi.mocked(publicChat.getChatCommandStatus).mockResolvedValue(null);
  vi.mocked(publicChat.getRecentChatCommands).mockResolvedValue([]);
  const onOpenConfiguration = vi.fn();
  render(<BusinessChatPanel config={null} context={context} conversation={conversation} options={[]} dirty={false}
                            presentation={{workArea, publicSend: true, onOpenConfiguration}}
                            t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()} onChooseModel={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()}/>);
  expect(await screen.findByText('请选择模型和兼容预算。')).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '查看配置'}));
  expect(onOpenConfiguration).toHaveBeenCalledOnce();
  expect(screen.getByRole('button', {name: '发送'})).toBeDisabled();
});

it.each([
  {workArea: 'chat', prompt: '识别文字'},
  {workArea: 'article:a1', prompt: ''},
])('sends a ready picture in $workArea with one action and the fee ticket', async ({workArea, prompt}) => {
  vi.stubGlobal('URL', class extends URL {
    static createObjectURL = vi.fn(() => 'blob:ready-picture');
    static revokeObjectURL = vi.fn();
  });
  const settings = {assistant: null, tools: []};
  const expiresAt = '2099-11-14T10:00:00Z';
  const file = new File(['image'], 'image.png', {type: 'image/png'});
  const uploaded: ChatImageDraft = {
    draftId: 'image-draft', name: file.name, mediaType: file.type, size: file.size,
    state: 'UPLOADING', phase: 'WAITING_FOR_FILE', version: 1, canUpload: true, uploadTicket: 'upload-ticket', expiresAt,
  };
  vi.mocked(registerChatImage).mockResolvedValue(uploaded);
  vi.mocked(uploadChatImage).mockResolvedValue({
    ...uploaded, state: 'READY', phase: null, version: 2, contentVersion: 3, canUpload: false,
  });
  vi.mocked(previewChatImage).mockResolvedValue(file);
  vi.mocked(publicChat.getChatDefaults).mockResolvedValue({version: 7, settings});
  vi.mocked(publicChat.getChatCommandStatus).mockResolvedValue(null);
  vi.mocked(publicChat.getRecentChatCommands).mockResolvedValue([]);
  vi.mocked(publicChat.preflightChat).mockResolvedValue({
    confirmation: 'vision-fee-ticket', effective: settings, kind: 'INVOCATION', fees: [{currency: 'CNY', amount: '0.05'}],
    inputTokens: 200, maxInputTokens: 32768, maxOutputTokens: 512, historyTurnIds: [], materials: null,
    expiresAt, canReuse: false, canRemember: false, accountRefs: ['budget'], requiresImageConfirmation: true,
  });
  vi.mocked(publicChat.sendChatCommand).mockImplementation(async (_, operationKey) => ({
    conversationId: conversation.conversationId, operationKey, kind: 'INVOCATION', state: 'PENDING', deadline: expiresAt,
  }));
  const option: api.ChatModelOption = {
    displayName: 'deepseek-flash', binding: request.binding, capability: request.capability,
    contextWindowTokens: 32768, budgetRefs: ['budget'], imageInputSupported: true,
    limits: {maxInputTokens: 32768, maxOutputTokens: 512, maxInputBytes: 65536, maxOutputBytes: 65536, maxTimeoutSeconds: 120},
    defaults: {maxInputTokens: 32768, maxOutputTokens: 512, timeoutSeconds: 60},
  };
  const article = {resourceType: 'article', resourceId: 'a1', version: '7'};
  const panel = (selected: api.ChatModelOption) => <ConfigProvider theme={{token: {motion: false}}}><BusinessChatPanel
                            config={{...config, bindingId: selected.binding.id}} context={context}
                            conversation={conversation} options={[selected]} dirty={false}
                            presentation={{
                              workArea,
                              publicSend: true,
                              initiallyCompact: workArea.startsWith('article:'),
                              initialMaterials: [{label: 'ARTE 评测', selection: article}]
                            }}
                            onUpdated={vi.fn()} onChooseModel={vi.fn()} onConfigurationRejected={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()} t={t}/></ConfigProvider>;
  const view = render(panel(option));
  const add = screen.getByRole('button', {name: '添加附件或资料'});
  expect(add.closest('.ai-compose-actions')).not.toBeNull();
  expect(screen.queryByRole('button', {name: '添加附件'})).not.toBeInTheDocument();
  fireEvent.click(add);
  const imageInput = view.container.querySelector<HTMLInputElement>('input[type="file"][accept*=".png"]')!;
  const openImagePicker = vi.spyOn(imageInput, 'click');
  fireEvent.click(await screen.findByRole('button', {name: '上传图片'}));
  expect(openImagePicker).toHaveBeenCalledOnce();
  fireEvent.change(imageInput, {target: {files: [file]}});
  const attachments = within(screen.getByRole('list', {name: '本轮添加内容'}));
  expect(attachments.getByRole('button', {name: '查看文章 · ARTE 评测'})).toBeVisible();
  await waitFor(() => expect(attachments.getByRole('button', {name: '查看图片 · image.png'}).querySelector('img')).toBeInTheDocument());
  if (prompt) {
    fireEvent.change(screen.getByLabelText('输入问题'), {target: {value: prompt}});
    const pro = {...option, displayName: 'deepseek-v4-pro', binding: {...option.binding, id: 'pro'}, imageInputSupported: false};
    view.rerender(panel(pro));
    expect(attachments.getByRole('button', {name: '查看图片 · image.png'})).toBeVisible();
    expect(await screen.findByText('请切回带「读图」标签的模型，或移除图片。')).toBeVisible();
    const rejected = new File(['another image'], 'other.png', {type: 'image/png'});
    fireEvent.drop(view.container.querySelector('.ai-composer')!, {dataTransfer: {files: [rejected]}});
    expect(registerChatImage).toHaveBeenCalledOnce();
    expect(screen.getByText('请选择带「读图」标签的模型。')).toBeVisible();
    fireEvent.click(add);
    expect(await screen.findByRole('button', {name: '上传图片'})).toHaveAttribute('aria-disabled', 'true');
    expect(screen.getByRole('button', {name: '上传文档'})).toHaveAttribute('aria-disabled', 'false');
    fireEvent.keyDown(screen.getByRole('group', {name: '添加到消息'}), {key: 'Escape'});
    expect(add).toHaveFocus();
    view.rerender(panel(option));
  }
  const send = screen.getByRole('button', {name: '发送'});
  await waitFor(() => expect(send).toBeEnabled());
  fireEvent.click(send);
  await waitFor(() => expect(publicChat.sendChatCommand).toHaveBeenCalledOnce());
  expect(screen.queryByText('确认本轮费用')).not.toBeInTheDocument();
  expect(publicChat.preflightChat).toHaveBeenCalledOnce();
  const [preflight] = vi.mocked(publicChat.preflightChat).mock.calls[0];
  expect(preflight.intent).toMatchObject({
    resources: [article], content: [
    ...(prompt ? [{type: 'TEXT', text: prompt}] : []),
    {type: 'IMAGE', source: {kind: 'DRAFT', draftId: 'image-draft', version: 3}},
  ]});
  expect(publicChat.sendChatCommand).toHaveBeenCalledWith({
    ...preflight, confirmation: 'vision-fee-ticket', mode: 'ONCE',
  }, expect.any(String), expect.anything());
});

it.each(['chat', 'article:a1'])('submits a fresh image request directly from %s with the preflight ticket', async workArea => {
  const media: api.ChatMediaOption = {
    displayName: 'qwen-image-3.0',
    binding: {type: 'binding', id: 'qwen-image', version: '1'},
    capability: {type: 'capability', id: 'media', version: '1'},
    budgetRefs: ['image-budget'],
    image: {size: '1024x1024', quality: 'standard', outputFormat: 'png'},
  };
  const settings = {assistant: null, tools: []};
  vi.mocked(publicChat.getChatDefaults).mockResolvedValue({version: 7, settings});
  vi.mocked(publicChat.getChatCommandStatus).mockResolvedValue(null);
  vi.mocked(publicChat.getRecentChatCommands).mockResolvedValue([]);
  vi.mocked(publicChat.preflightChat).mockResolvedValue({
    confirmation: 'image-preview-token', effective: settings, kind: 'INVOCATION', fees: [{currency: 'CNY', amount: '0.18'}],
    inputTokens: 0, maxInputTokens: 0, maxOutputTokens: 0, historyTurnIds: [], materials: null,
    expiresAt: '2099-11-14T10:00:00Z', canReuse: false, canRemember: false, accountRefs: ['image-budget'],
    requiresImageConfirmation: true,
  });
  vi.mocked(publicChat.sendChatCommand).mockImplementation(async (_, operationKey) => ({
    conversationId: conversation.conversationId, operationKey, kind: 'INVOCATION',
    state: 'PENDING', deadline: '2099-11-14T10:00:00Z',
  }));
  function Chat() {
    const [selected, setSelected] = useState<api.ChatMediaOption>();
    return <BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                              presentation={{workArea, publicSend: true}}
                              mediaOptions={[media]} selectedMediaKey={selected ? JSON.stringify([selected.binding.id, selected.binding.version]) : undefined}
                              onChooseMedia={setSelected} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()}
                              onChooseModel={vi.fn()} onInteraction={vi.fn()} onOpenToolSettings={vi.fn()} t={t}/>;
  }
  render(<Chat/>);
  const input = screen.getByLabelText('输入问题');
  fireEvent.change(input, {target: {value: '一座红色灯塔'}});
  const picker = screen.getByRole('combobox', {name: '当前发送模型'});
  await waitFor(() => expect(picker).not.toBeDisabled());
  fireEvent.mouseDown(picker);
  fireEvent.click(await screen.findByText(media.displayName, {selector: '.ai-model-option .ai-choice-text'}));
  expect(input).toHaveValue('一座红色灯塔');
  expect(input).toHaveAttribute('placeholder', '描述你想生成的图片');
  const send = screen.getByRole('button', {name: '发送'});
  await waitFor(() => expect(send).toBeEnabled());
  fireEvent.click(send);
  await waitFor(() => expect(publicChat.sendChatCommand).toHaveBeenCalledOnce());
  expect(publicChat.preflightChat).toHaveBeenCalledOnce();
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  expect(publicChat.sendChatCommand).toHaveBeenCalledWith(expect.objectContaining({
    intent: expect.objectContaining({mode: 'IMAGE_GENERATION', prompt: '一座红色灯塔', binding: media.binding, modelBudgetRef: 'image-budget'}),
    confirmation: 'image-preview-token', mode: 'ONCE',
  }), expect.any(String), expect.anything());
});

function renderImageTurn(state: 'RUNNING' | 'UNKNOWN' | 'SUCCEEDED') {
  const invocationId = 'image-invocation';
  const hasImage = state === 'SUCCEEDED';
  vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([{
    turnId: 'image-turn', conversationId: conversation.conversationId, sequence: 1, parentTurnId: null, supersedesTurnId: null,
    selectedInvocationId: invocationId, invocationIds: [invocationId], version: 1,
    userMessage: {messageId: 'image-question', role: 'USER', content: [{text: '一座红色灯塔'}], toolCalls: [], toolCallId: null},
    createdAt: conversation.createdAt, updatedAt: conversation.updatedAt,
  }]));
  vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
    invocationId, missing: false,
    result: hasImage ? {
      invocationId, kind: 'MEDIA', result: {value: {
        artifacts: [{artifactId: 'lighthouse', version: '1', mediaType: 'image/png', byteSize: 465}],
        usage: {basis: 'PROVIDER_REPORTED', inputTokens: 0, outputTokens: 0, totalTokens: 0},
      }},
    } : null,
    status: {
      invocationId, kind: 'MEDIA', state, blocksConversation: false, version: 1,
      conversation: {conversationId: conversation.conversationId, conversationVersion: 3, turnId: 'image-turn'},
      activeAttemptId: null, budgetState: hasImage ? 'SETTLED' : state === 'RUNNING' ? 'RESERVED' : 'PENDING_RECONCILIATION',
      resultAvailable: hasImage, partial: null, error: null,
      acceptedAt: conversation.createdAt, updatedAt: conversation.updatedAt,
    },
  });
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            presentation={{workArea: 'chat', publicSend: true}}
                            onUpdated={vi.fn()} onChooseModel={vi.fn()} onConfigurationRejected={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()} t={t}/>);
}

it.each([
  ['WAITING_QUERY_AUTHORIZATION', '原任务查询授权未通过'],
  ['WAITING_QUERY_CREDENTIAL', '原任务查询凭据或权限异常'],
])('explains %s without showing a download in progress', async (activeMediaStage, message) => {
  vi.mocked(api.getConversationExecutionState).mockResolvedValue(result({
    conversationId: conversation.conversationId, version: conversation.version, activeExecution: null,
    activeMediaInvocationId: 'image-invocation', activeMediaStage, observedAt: '2026-01-01T00:00:30Z',
  }));
  renderImageTurn('RUNNING');
  await waitFor(() => expect(screen.getAllByText(new RegExp(message))).toHaveLength(2));
  expect(screen.getByText(/无需重新生成/)).toBeVisible();
  expect(screen.queryByText(/重试下载/)).not.toBeInTheDocument();
  expect(document.querySelector('.ai-reply-placeholder .ant-spin')).toBeNull();
});

it('keeps the image stage during history refresh and reports an overdue save in both places', async () => {
  const saving = {
    conversationId: conversation.conversationId, version: conversation.version, activeExecution: null,
    activeMediaInvocationId: 'image-invocation', activeMediaStage: 'SAVING', observedAt: '2026-01-01T00:00:30Z',
    mediaProgress: {acceptedAt: Date.parse('2026-01-01T00:00:00Z'), saveUntil: Date.parse('2026-01-01T00:30:00Z')},
  };
  vi.mocked(api.getConversationExecutionState).mockResolvedValue(result(saving));
  renderImageTurn('RUNNING');
  await waitFor(() => expect(screen.getAllByText('正在保存图片')).toHaveLength(2));
  const refresh = Promise.withResolvers<Awaited<ReturnType<typeof api.getConversationExecutionState>>>();
  vi.mocked(api.getConversationExecutionState).mockReturnValueOnce(refresh.promise);
  const history = screen.getByRole('button', {name: '刷新历史'});
  fireEvent.click(history);
  await waitFor(() => expect(history).toBeDisabled());
  expect(screen.getAllByText('正在保存图片')).toHaveLength(2);
  expect(screen.queryByText('图片生成中')).not.toBeInTheDocument();
  await act(async () => refresh.resolve(result({...saving, observedAt: '2026-01-01T00:31:00Z'})));
  await waitFor(() => expect(screen.getAllByText('图片保存已超时，正在处理任务及费用')).toHaveLength(2));
  expect(screen.queryByRole('button', {name: '重新生图'})).not.toBeInTheDocument();
});

it.each([
  {state: 'RUNNING', message: '图片生成中', spinning: true},
  {state: 'UNKNOWN', message: '生成结果和费用待核对', spinning: false},
  {state: 'SUCCEEDED', message: '用于下一轮提问', spinning: false},
] as const)('renders media status and image actions ($state)', async ({state, message, spinning}) => {
  renderImageTurn(state);
  if (state === 'SUCCEEDED') {
    const useImage = await screen.findByRole('button', {name: message});
    const regenerate = screen.getByRole('button', {name: '重新生图'});
    expect(useImage.parentElement).toHaveClass('ant-flex');
    expect(useImage.nextElementSibling).toBe(regenerate);
    return;
  }
  const status = (await screen.findByText(message)).closest('[role="status"]');
  expect(status).not.toBeNull();
  expect(status?.querySelector('.ant-spin') !== null).toBe(spinning);
  if (state === 'UNKNOWN') {
    expect(screen.getByRole('button', {name: '重新生图'})).toBeInTheDocument();
  }
});

it('keeps the latest successful image in the chat and preserves the open gallery selection across regeneration', async () => {
  const turnId = 'image-turn';
  const viewport = Object.assign(new EventTarget(), {height: 800});
  vi.stubGlobal('visualViewport', viewport);
  vi.stubGlobal('innerHeight', 800);
  vi.stubGlobal('innerWidth', 400);
  const invocationIds = ['original', 'second', 'latest'];
  let latestReady = false;
  let failedRerun = false;
  vi.stubGlobal('IntersectionObserver', undefined);
  const blobUrls = new WeakMap<Blob, string>();
  vi.mocked(readImageContent).mockImplementation(async (_target, id) => {
    const image = new Blob([], {type: 'image/png'});
    blobUrls.set(image, `blob:${id}`);
    return image;
  });
  const objectUrl = vi.spyOn(URL, 'createObjectURL').mockImplementation(blob => blobUrls.get(blob as Blob) ?? '');
  vi.mocked(api.getConversationExecutionState).mockImplementation(async () => result({
    conversationId: conversation.conversationId, version: conversation.version, activeExecution: null,
    activeMediaInvocationId: latestReady ? null : 'latest', observedAt: conversation.updatedAt,
  }));
  vi.mocked(api.queryTurnsOfConversation).mockImplementation(async () => page([{
    turnId, conversationId: conversation.conversationId, sequence: 1, parentTurnId: null, supersedesTurnId: null,
    selectedInvocationId: 'original', invocationIds: failedRerun ? [...invocationIds, 'failed'] : invocationIds, version: 3,
    userMessage: {messageId: 'image-question', role: 'USER', content: [{text: '一座红色灯塔'}], toolCalls: [], toolCallId: null},
    createdAt: conversation.createdAt, updatedAt: conversation.updatedAt,
  }]));
  vi.mocked(api.getInvocationSnapshot).mockImplementation(async ({invocationId}) => {
    const state = invocationId === 'failed' ? 'FAILED' : invocationId === 'latest' && !latestReady ? 'RUNNING' : 'SUCCEEDED';
    const success = state === 'SUCCEEDED';
    const artifact = {artifactId: invocationId, version: '1', mediaType: 'image/png', byteSize: 465};
    return {
      invocationId, missing: false,
      status: {
        invocationId, kind: 'MEDIA', state, blocksConversation: false, version: success ? 2 : 1,
        conversation: {conversationId: conversation.conversationId, conversationVersion: 3, turnId},
        activeAttemptId: null, budgetState: success ? 'SETTLED' : state === 'FAILED' ? 'RELEASED' : 'RESERVED', resultAvailable: success,
        partial: null, error: null, acceptedAt: conversation.createdAt, updatedAt: conversation.updatedAt,
      },
      result: success ? {invocationId, kind: 'MEDIA', result: {value: {
        artifacts: invocationId === 'original'
          ? [artifact, {...artifact, artifactId: 'original-extra', byteSize: 9 * 1024 * 1024}]
          : [artifact],
        usage: {basis: 'PROVIDER_REPORTED', inputTokens: 0, outputTokens: 0, totalTokens: 0},
      }}} : null,
    };
  });
  const panel = <ConfigProvider theme={{token: {motion: false}}}>
    <BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                       presentation={{workArea: 'chat', publicSend: true}}
                       onUpdated={vi.fn()} onChooseModel={vi.fn()} onConfigurationRejected={vi.fn()}
                       onInteraction={vi.fn()} onOpenToolSettings={vi.fn()} t={t}/>
  </ConfigProvider>;

  try {
    const mounted = render(panel);
    await screen.findByRole('button', {name: '查看 2 个版本'});
    expect(screen.getByText('正在生成新版本')).toBeVisible();
    const thumbnail = await screen.findByRole('button', {name: '查看聊天图片大图'});
    expect(within(thumbnail).getByRole('img')).toHaveAttribute('src', 'blob:second');
    expect(thumbnail.closest('a')).toBeNull();
    fireEvent.click(thumbnail);
    const title = await screen.findByText('图片预览');
    const dialog = within(title.closest<HTMLElement>('[role="dialog"]')!);
    await waitFor(() => expect(dialog.getByText('第 2 版 / 共 2 版')).toBeVisible());
    expect(vi.mocked(readImageContent).mock.calls.filter(([, artifactId]) => artifactId === 'second')).toHaveLength(1);
    async function chooseVersion(version: string) {
      fireEvent.mouseDown(dialog.getByRole('combobox', {name: '图片版本'}));
      fireEvent.click(await screen.findByText(version));
    }
    await chooseVersion('第 1 版 / 共 2 版');
    expect(await dialog.findByRole('img', {name: '聊天图片'})).toHaveAttribute('src', 'blob:original');
    fireEvent.keyDown(dialog.getByRole('button', {name: '下一张图片'}), {key: 'ArrowRight'});
    await waitFor(() => expect(dialog.getByRole('img', {name: '聊天图片'})).toHaveAttribute('src', 'blob:original-extra'));

    latestReady = true;
    const newVersion = await dialog.findByRole('button', {name: '新版本已生成，查看'}, {timeout: 7000});
    expect(dialog.getByTitle('第 1 版 / 共 3 版')).toBeVisible();
    expect(dialog.getByRole('img', {name: '聊天图片'})).toHaveAttribute('src', 'blob:original-extra');
    fireEvent.click(newVersion);
    expect(await dialog.findByRole('img', {name: '聊天图片'})).toHaveAttribute('src', 'blob:latest');
    expect(dialog.getByTitle('第 3 版 / 共 3 版')).toBeVisible();

    await chooseVersion('第 1 版 / 共 3 版');
    const stage = dialog.getByRole('img', {name: '聊天图片'}).closest('.ai-image-viewer-viewport')!;
    fireEvent.touchStart(stage, {touches: [{clientX: 100, clientY: 30}]});
    fireEvent.touchEnd(stage, {touches: [], changedTouches: [{clientX: 30, clientY: 31}]});
    await waitFor(() => expect(dialog.getByRole('img', {name: '聊天图片'})).toHaveAttribute('src', 'blob:original-extra'));
    fireEvent.click(dialog.getByRole('button', {name: '用于下一轮提问'}));
    fireEvent.click(await screen.findByRole('button', {name: /取\s*消/}));
    expect(dialog.getByRole('img', {name: '聊天图片'})).toHaveAttribute('src', 'blob:original-extra');
    fireEvent.click(dialog.getByRole('button', {name: '用于下一轮提问'}));
    fireEvent.click(await screen.findByRole('button', {name: '使用规范化图片'}));
    const dock = within(await screen.findByRole('region', {name: '提问参考图片'}));
    const attachment = await screen.findByRole('button', {name: '查看图片 · 本会话生成图片'});
    expect(attachment.querySelector('img')).toHaveAttribute('src', 'blob:original-extra');
    expect(dock.getByRole('img', {name: '聊天图片'})).toHaveAttribute('src', 'blob:original-extra');
    expect(dock.getByText('已加入本轮')).toBeVisible();
    expect(dock.getByRole('button', {name: '缩小预览'})).toHaveAttribute('aria-expanded', 'true');
    const input = screen.getByRole('textbox', {name: '输入问题'});
    await waitFor(() => expect(input).toHaveFocus());
    fireEvent.change(input, {target: {value: '保留灯塔，换成白天'}});
    fireEvent.click(dock.getByRole('button', {name: '缩小预览'}));
    act(() => {
      viewport.height = 450;
      viewport.dispatchEvent(new Event('resize'));
    });
    expect(dock.getByRole('button', {name: '展开'})).toBeDisabled();
    expect(input).toBeVisible();
    act(() => {
      viewport.height = 800;
      viewport.dispatchEvent(new Event('resize'));
    });
    expect(dock.getByRole('button', {name: '放大预览'})).toBeVisible();
    fireEvent.click(dock.getByRole('button', {name: '放大'}));
    const zoom = dock.getByRole('button', {name: '适应窗口'}).textContent;
    fireEvent.click(dock.getByRole('button', {name: '完整预览'}));
    const full = within(await screen.findByRole('dialog'));
    expect(full.getByRole('img', {name: '聊天图片'})).toHaveAttribute('src', 'blob:original-extra');
    fireEvent.click(full.getByRole('button', {name: '上一张图片'}));
    expect(full.getByRole('img', {name: '聊天图片'})).toHaveAttribute('src', 'blob:original');
    expect(attachment.querySelector('img')).toHaveAttribute('src', 'blob:original-extra');
    fireEvent.keyDown(full.getByRole('img', {name: '聊天图片'}), {key: 'Escape', keyCode: 27});
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    expect(dock.getByRole('button', {name: '适应窗口'}).textContent).toBe(zoom);
    expect(dock.getByRole('img', {name: '聊天图片'})).toHaveAttribute('src', 'blob:original-extra');
    fireEvent.click(dock.getByRole('button', {name: '放大预览'}));
    expect(input).toBeVisible();
    fireEvent.click(dock.getByRole('button', {name: '上一张图片'}));
    expect(dock.getByRole('img', {name: '聊天图片'})).toHaveAttribute('src', 'blob:original');
    expect(dock.queryByText('已加入本轮')).not.toBeInTheDocument();
    expect(attachment.querySelector('img')).toHaveAttribute('src', 'blob:original-extra');
    fireEvent.click(dock.getByRole('img', {name: '聊天图片'}));
    const replacement = within(await screen.findByRole('dialog'));
    expect(replacement.getByRole('img', {name: '聊天图片'})).toHaveAttribute('src', 'blob:original');
    fireEvent.click(replacement.getByRole('button', {name: '替换本轮图片'}));
    const updated = within(screen.getByRole('region', {name: '提问参考图片'}));
    expect(updated.getByText('已加入本轮')).toBeVisible();
    expect(updated.getByRole('button', {name: '缩小预览'})).toBeVisible();
    expect(input).toHaveValue('保留灯塔，换成白天');
    fireEvent.click(updated.getByRole('button', {name: '收起'}));
    expect(updated.getByRole('button', {name: '展开'})).toBeVisible();
    expect(screen.getByRole('button', {name: '查看图片 · 本会话生成图片'}).querySelector('img')).toHaveAttribute('src', 'blob:original');
    fireEvent.click(updated.getByRole('button', {name: '展开'}));
    expect(updated.getByRole('button', {name: '缩小预览'})).toBeVisible();
    fireEvent.click(updated.getByRole('button', {name: '下一张图片'}));
    expect(updated.getByRole('button', {name: '替换本轮图片'})).toBeVisible();
    fireEvent.click(screen.getByRole('button', {name: '查看图片 · 本会话生成图片'}));
    expect(within(screen.getByRole('region', {name: '提问参考图片'})).getByRole('img', {name: '聊天图片'}))
      .toHaveAttribute('src', 'blob:original');
    fireEvent.click(screen.getByRole('button', {name: '移除图片 · 本会话生成图片'}));
    expect(screen.queryByRole('region', {name: '提问参考图片'})).not.toBeInTheDocument();
    expect(input).toHaveValue('保留灯塔，换成白天');

    mounted.unmount();
    failedRerun = true;
    render(panel);
    expect(await screen.findByText('新版本生成未完成，仍显示上一张成功图片')).toBeVisible();
    await screen.findByRole('button', {name: '查看 3 个版本'});
    expect(within(await screen.findByRole('button', {name: '查看聊天图片大图'})).getByRole('img'))
      .toHaveAttribute('src', 'blob:latest');
  } finally {
    objectUrl.mockRestore();
  }
});

it('collapses chat operations to one expand button and preserves the draft without submitting', async () => {
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()} onChooseModel={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()}/>);
  const input = screen.getByLabelText('输入问题');
  fireEvent.change(input, {target: {value: '收起工具栏时保留的草稿'}});
  await waitFor(() => expect(screen.getByRole('button', {name: '发送'})).not.toBeDisabled());
  fireEvent.click(screen.getByRole('button', {name: '收起聊天操作'}));
  expect(screen.getByRole('button', {name: '展开聊天操作'})).toHaveAttribute('aria-expanded', 'false');
  expect(screen.queryByRole('button', {name: '刷新历史'})).not.toBeInTheDocument();
  expect(screen.queryByRole('button', {name: '查看费用'})).not.toBeInTheDocument();
  expect(input).toHaveValue('收起工具栏时保留的草稿');
  fireEvent.click(screen.getByRole('button', {name: '展开聊天操作'}));
  expect(screen.getByRole('button', {name: '收起聊天操作'})).toHaveAttribute('aria-expanded', 'true');
  expect(screen.getByRole('button', {name: '刷新历史'})).toBeVisible();
  expect(screen.getByRole('button', {name: '查看费用'})).toBeVisible();
  expect(input).toHaveValue('收起工具栏时保留的草稿');
  expect(api.turnsForChat).not.toHaveBeenCalled();
});

it('shares sidebar tool settings with the composer and submission, then resets them for another conversation', async () => {
  vi.mocked(discoverToolChat).mockResolvedValue(result({enabled: true}));
  vi.mocked(listToolBindings).mockResolvedValue(result({
    records: [{
      bindingId: 'count',
      toolId: 'count',
      version: 'v1',
      name: '文字统计',
      enabled: true,
      createdAt: '',
      updatedAt: ''
    }],
    scanned: 1, exhausted: true, nextCursor: null,
  }));
  vi.mocked(availableToolBudgets).mockResolvedValue(result({price: null, accounts: []}));
  vi.mocked(submitToolChat).mockRejectedValue(new TypeError('network'));
  const options: api.ChatModelOption[] = [{
    displayName: '工具模型', binding: request.binding, capability: request.capability,
    contextWindowTokens: 65536, toolCallsSupported: true, budgetRefs: ['budget'],
    limits: {
      maxInputTokens: 32768,
      maxOutputTokens: 4096,
      maxInputBytes: 100000,
      maxOutputBytes: 100000,
      maxTimeoutSeconds: 120
    },
    defaults: {maxInputTokens: 32768, maxOutputTokens: 512, timeoutSeconds: 60},
  }];

  function Harness({conversationId = 'conversation'}: { conversationId?: string }) {
    const [target, setTarget] = useState<HTMLDivElement | null>(null);
    const [active, setActive] = useState(false);
    return <>
      <aside aria-label="工具侧栏" hidden={!active}>
        <div ref={setTarget}/>
      </aside>
      <button onClick={() => setActive(false)}>收起工具侧栏</button>
      <BusinessChatPanel key={conversationId} config={config} context={context}
                         conversation={{...conversation, conversationId}} options={options} dirty={false}
                         t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()} onChooseModel={vi.fn()}
                         onInteraction={vi.fn()} onOpenToolSettings={() => setActive(true)}
                         toolSettingsContainer={target} toolSettingsActive={active}/>
    </>;
  }

  const view = render(<Harness/>);
  expect(discoverToolChat).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '工具设置'}));
  const toggle = screen.getByRole('switch', {name: '允许助手调用工具'});
  expect(toggle.closest('aside')).toHaveAccessibleName('工具侧栏');
  await waitFor(() => expect(toggle).toBeEnabled());
  fireEvent.click(toggle);
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '允许使用的工具'}));
  fireEvent.click(await screen.findByText('文字统计'));
  expect(screen.getByRole('button', {name: '工具已开启 · 1 项'})).toBeEnabled();
  fireEvent.change(screen.getByRole('textbox', {name: '工具聊天总费用上限'}), {target: {value: '2.50'}});
  fireEvent.click(screen.getByRole('button', {name: '收起工具侧栏'}));
  fireEvent.click(screen.getByRole('button', {name: '工具已开启 · 1 项'}));
  expect(screen.getByRole('textbox', {name: '工具聊天总费用上限'})).toHaveValue('2.50');
  fireEvent.change(screen.getByLabelText('输入问题'), {target: {value: '统计这段文字'}});
  await waitFor(() => expect(screen.getByRole('button', {name: '发送'})).toBeEnabled());
  fireEvent.click(screen.getByRole('button', {name: '发送'}));
  await waitFor(() => expect(submitToolChat).toHaveBeenCalledTimes(1));
  expect(vi.mocked(submitToolChat).mock.calls[0][0]).toMatchObject({
    conversationId: 'conversation', toolBindingIds: ['count'],
    budgetLimits: [{currency: 'CNY', amount: '2.50'}],
  });
  expect(api.turnsForChat).not.toHaveBeenCalled();
  expect(screen.getByRole('switch', {name: '允许助手调用工具'})).toBeDisabled();
  view.rerender(<Harness conversationId="another-conversation"/>);
  expect(screen.getByRole('switch', {name: '允许助手调用工具'})).not.toBeChecked();
  expect(screen.getByRole('button', {name: '工具设置'})).toBeInTheDocument();
  expect(screen.queryByRole('textbox', {name: '工具聊天总费用上限'})).toBeNull();
});

it('restores a reconciliation and queries the receipt without issuing a new charge', async () => {
  const original = {
    scope,
    budgetRef: 'budget',
    invocationId: 'unknown',
    invocationVersion: 2,
    reservationId: 'reservation',
    reservationVersion: 1,
    actualCharge: '0.000000000000000001',
    currency: 'CNY',
    evidenceRef: 'evidence',
    note: '核实',
    executionEnded: true
  };
  saveOperation(context, 'reconcile', 'budget', {key: 'reconcile-key', request: original});
  vi.mocked(api.pendingReconciliations).mockResolvedValue(result({
    page: page<api.PendingReconciliation>().body,
    canReconcile: false
  }));
  vi.mocked(api.reconciliationReceipt).mockRejectedValue(new api.AiApiError(404, {desc: 'not found'}));
  render(<ReconciliationPanel context={context} config={config} t={t} onConfirmed={vi.fn()}/>);
  fireEvent.click(await screen.findByText('查询原核对回执'));
  await waitFor(() => expect(api.reconciliationReceipt).toHaveBeenCalledWith({
    scope,
    budgetRef: 'budget',
    invocationId: 'unknown',
    key: 'reconcile-key'
  }, expect.anything()));
  expect(api.confirmReconciliation).not.toHaveBeenCalled();
  expect(readOperation(context, 'reconcile', 'budget').value?.key).toBe('reconcile-key');
});


describe('progressive history and asynchronous notification refresh', () => {
  const completed: api.InvocationStatusResponse = {
    blocksConversation: false,
    invocationId: 'inv',
    kind: 'GENERATION',
    conversation: {conversationId: conversation.conversationId, conversationVersion: 0, turnId: 'turn'},
    state: 'SUCCEEDED',
    version: 3,
    activeAttemptId: 'attempt', budgetState: 'SETTLED', resultAvailable: false, partial: null,
    error: null, acceptedAt: conversation.createdAt, updatedAt: conversation.updatedAt,
  };
  const historyTurn: api.ConversationTurnResponse = {
    turnId: 'turn', conversationId: conversation.conversationId, sequence: 1,
    parentTurnId: null, supersedesTurnId: null, selectedInvocationId: 'inv', invocationIds: ['inv'], version: 1,
    userMessage: {messageId: 'message', role: 'USER', content: [{text: '先显示问题'}], toolCalls: [], toolCallId: null},
    createdAt: conversation.createdAt, updatedAt: conversation.updatedAt,
  };
  it('空会话居中显示首问提示，刷新出消息后恢复正常消息布局', async () => {
    const view = render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]}
                                           dirty={false} t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()}
                                           onChooseModel={vi.fn()}
                                           onInteraction={vi.fn()} onOpenToolSettings={vi.fn()}/>);
    const empty = await screen.findByText('开始你的第一个问题');
    expect(empty.closest('.ai-message-content')).toHaveClass('is-empty');
    expect(screen.getByLabelText('消息历史')).toContainElement(empty);

    vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([historyTurn]));
    vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
      invocationId: 'inv',
      status: completed,
      result: null,
      missing: false
    });
    fireEvent.click(screen.getByRole('button', {name: '刷新历史'}));
    expect(await screen.findByText('先显示问题')).toBeVisible();
    expect(view.container.querySelector('.ai-message-content')).not.toHaveClass('is-empty');
    expect(screen.queryByText('开始你的第一个问题')).not.toBeInTheDocument();
  });

  it('在正文下方显示生成和断线恢复状态，完整结果上屏后移除提示', async () => {
    const firstConnection = Promise.withResolvers<void>();
    vi.mocked(api.watchInvocation).mockImplementationOnce(async (_query, _handler, options) => {
      options.onConnected?.();
      await firstConnection.promise;
    }).mockImplementationOnce(async (_query, _handler, options) => {
      options.onConnected?.();
      await new Promise<void>(resolve => options.signal.addEventListener('abort', () => resolve(), {once: true}));
    });
    vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([historyTurn]));
    vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
      invocationId: 'inv',
      status: {...completed, state: 'RUNNING', version: 1, budgetState: 'RESERVED', blocksConversation: true},
      result: null,
      missing: false,
    });
    render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                              t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()} onChooseModel={vi.fn()}
                              onInteraction={vi.fn()} onOpenToolSettings={vi.fn()}/>);
    await waitFor(() => expect(api.watchInvocation).toHaveBeenCalledOnce());
    const deliverText = vi.mocked(api.watchInvocation).mock.calls[0][2].onText;
    if (!deliverText) throw new Error('需要流式文字处理函数');
    await act(async () => deliverText({executionId: 'inv', attemptId: 'attempt', offset: 0, text: '首段回复'}));
    const visible = await screen.findByText('首段回复');
    const bubble = visible.closest<HTMLElement>('.ai-answer');
    if (!bubble) throw new Error('需要回答消息框');
    const reply = within(bubble);
    expect(reply.getByText('正在生成…').closest('[role="status"]')).toBeInTheDocument();
    await act(async () => firstConnection.reject(new TypeError('disconnected')));
    expect(reply.getByText('连接中断，正在恢复接收…')).toBeVisible();
    fireEvent.click(screen.getByRole('button', {name: 'recovery.refresh'}));
    await waitFor(() => expect(api.watchInvocation).toHaveBeenCalledTimes(2));
    expect(reply.getByText('正在生成…')).toBeVisible();

    const completeText = '首段回复和完整的最后一段。';
    vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
      invocationId: 'inv', status: {...completed, resultAvailable: true}, missing: false,
      result: {
        invocationId: 'inv', kind: 'GENERATION', result: {
          value: {
            resultId: 'answer', model: {providerId: 'qwen', modelId: 'qwen4-max', revision: null},
            outputs: [{
              messageId: 'assistant-final',
              role: 'ASSISTANT',
              content: [{text: completeText}],
              toolCalls: [],
              toolCallId: null
            }],
            finishReason: 'STOP', complete: true, structuredOutput: null,
            usage: {basis: 'UNKNOWN', inputTokens: null, outputTokens: null, totalTokens: null}, sources: [],
          }
        }
      },
    });
    const onEvent = vi.mocked(api.watchInvocation).mock.calls[1][1];
    await act(async () => onEvent({executionId: 'inv', sequence: 1, kind: 'TERMINAL'}));
    expect(await reply.findByText(completeText)).toBeVisible();
    expect(bubble.querySelector('.ai-reply-stream-status')).not.toBeInTheDocument();
  });

  it('preserves manual reading during streaming and follows layout growth after returning to the bottom', async () => {
    const originalObserver = globalThis.ResizeObserver;
    const observations: { callback: ResizeObserverCallback; targets: Set<Element>; disconnected: boolean }[] = [];
    globalThis.ResizeObserver = class {
      record: typeof observations[number];

      constructor(callback: ResizeObserverCallback) {
        this.record = {callback, targets: new Set(), disconnected: false};
        observations.push(this.record);
      }

      observe(target: Element) {
        this.record.targets.add(target);
      }

      unobserve(target: Element) {
        this.record.targets.delete(target);
      }

      disconnect() {
        this.record.disconnected = true;
      }
    };
    vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([historyTurn]));
    vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
      invocationId: 'inv',
      status: {...completed, state: 'RUNNING', version: 1, budgetState: 'RESERVED', blocksConversation: true},
      result: null,
      missing: false
    });
    const view = render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]}
                                           dirty={false} t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()}
                                           onChooseModel={vi.fn()} onInteraction={vi.fn()}
                                           onOpenToolSettings={vi.fn()}/>);
    try {
      await waitFor(() => expect(api.watchInvocation).toHaveBeenCalledOnce());
      const node = screen.getByLabelText('消息历史');
      let height = 1200, viewport = 240, top = 0;
      Object.defineProperties(node, {
        clientHeight: {configurable: true, get: () => viewport},
        scrollHeight: {configurable: true, get: () => height},
        scrollTop: {
          configurable: true, get: () => top, set: (value: number) => {
            top = Math.max(0, Math.min(value, height - viewport));
          }
        }
      });
      const resize = () => {
        const observation = observations.findLast(value => value.targets.has(node) && !value.disconnected);
        if (!observation) throw new Error('Message resize observer is not attached');
        observation.callback([], {} as ResizeObserver);
      };
      await act(async () => resize());
      await waitFor(() => expect(top).toBe(height - viewport));
      node.scrollTop = 100;
      fireEvent.scroll(node);
      expect(top).toBe(100);
      expect(screen.getByRole('button', {name: '回到底部'})).toBeVisible();

      height += 400;
      const text = vi.mocked(api.watchInvocation).mock.calls[0][2].onText;
      if (!text) throw new Error('Streaming text handler is not attached');
      await act(async () => text({executionId: 'inv', attemptId: 'attempt', offset: 0, text: '最新上屏的内容'}));
      await screen.findByText('最新上屏的内容');
      expect(top).toBe(100);
      await act(async () => {
        resize();
        await new Promise<void>(resolve => requestAnimationFrame(() => resolve()));
      });
      expect(top).toBe(100);
      fireEvent.click(screen.getByRole('button', {name: '回到底部'}));
      expect(top).toBe(height - viewport);

      // 无 React 更新的异步排版，以及输入框增高引起的视口变化，也必须继续跟随。
      height += 300;
      node.scrollTop += 30;
      fireEvent.scroll(node);
      await act(async () => resize());
      await waitFor(() => expect(top).toBe(height - viewport));
      viewport = 180;
      await act(async () => resize());
      await waitFor(() => expect(top).toBe(height - viewport));

      const answerText = screen.getByText('最新上屏的内容');
      const selection = document.getSelection()!;
      const range = document.createRange();
      range.selectNodeContents(answerText);
      selection.addRange(range);
      fireEvent(document, new Event('selectionchange'));
      const topBeforeSelectionGrowth = top;
      height += 150;
      await act(async () => {
        resize();
        await new Promise<void>(resolve => requestAnimationFrame(() => resolve()));
      });
      expect(top).toBe(topBeforeSelectionGrowth);
      selection.removeAllRanges();

      vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
        invocationId: 'inv',
        status: completed,
        result: null,
        missing: false
      });
      await act(async () => vi.mocked(api.watchInvocation).mock.calls[0][1]({
        executionId: 'inv',
        sequence: 2,
        kind: 'TERMINAL'
      }));
      await screen.findByText('execution.SUCCEEDED');
      node.scrollTop = 100;
      fireEvent.scroll(node);
      expect(screen.getByRole('button', {name: '回到底部'})).toBeVisible();
      height += 200;
      await act(async () => {
        resize();
        await new Promise<void>(resolve => requestAnimationFrame(() => resolve()));
      });
      expect(top).toBe(100);
      fireEvent.click(screen.getByRole('button', {name: '回到底部'}));
      expect(top).toBe(height - viewport);
      expect(screen.queryByRole('button', {name: '回到底部'})).not.toBeInTheDocument();
      expect(api.turnsForChat).not.toHaveBeenCalled();
    } finally {
      view.unmount();
      globalThis.ResizeObserver = originalObserver;
    }
  });

  it('starts following a new reply when sending from an earlier scroll position', async () => {
    const nextTurn = {
      ...historyTurn,
      turnId: 'next-turn',
      sequence: 2,
      selectedInvocationId: 'next',
      invocationIds: ['next'],
      userMessage: {...historyTurn.userMessage, messageId: 'next-message', content: [{text: '下一轮提问'}]}
    };
    vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([historyTurn]));
    vi.mocked(api.getInvocationSnapshot).mockImplementation(async ({invocationId}) => ({
      invocationId,
      status: invocationId === 'next' ? {
        ...completed, invocationId, state: 'RUNNING', version: 1, budgetState: 'RESERVED', blocksConversation: true,
      } : completed,
      result: null,
      missing: false,
    }));
    vi.mocked(api.turnsForChat).mockImplementation(async () => {
      vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([historyTurn, nextTurn]));
      return {
        ...result({
          invocationId: 'next',
          conversationId: conversation.conversationId,
          kind: 'INVOCATION',
          acceptedAt: conversation.createdAt,
        } as api.ChatAcceptedResponse), httpStatus: 202
      };
    });
    render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]}
                              dirty={false} t={t} onUpdated={vi.fn()} onConfigurationRejected={vi.fn()}
                              onChooseModel={vi.fn()} onInteraction={vi.fn()} onOpenToolSettings={vi.fn()}/>);
    const node = screen.getByLabelText('消息历史');
    const viewport = 240;
    let height = 1200, top = height - viewport;
    Object.defineProperties(node, {
      clientHeight: {configurable: true, get: () => viewport},
      scrollHeight: {configurable: true, get: () => height},
      scrollTop: {
        configurable: true, get: () => top, set: (value: number) => {
          top = Math.max(0, Math.min(value, height - viewport));
        }
      },
    });
    await screen.findByText('execution.SUCCEEDED');
    fireEvent.change(screen.getByRole('textbox', {name: '输入问题'}), {target: {value: '下一轮提问'}});
    const send = screen.getByRole('button', {name: '发送'});
    await waitFor(() => expect(send).toBeEnabled());
    node.scrollTop = 100;
    fireEvent.scroll(node);
    expect(screen.getByRole('button', {name: '回到底部'})).toBeVisible();

    fireEvent.click(send);
    expect(top).toBe(height - viewport);
    await waitFor(() => expect(api.watchInvocation).toHaveBeenCalledWith(
      expect.objectContaining({invocationId: 'next'}), expect.any(Function), expect.any(Object),
    ));
    const text = vi.mocked(api.watchInvocation).mock.calls.find(([query]) => query.invocationId === 'next')?.[2].onText;
    expect(text).toBeDefined();
    height += 180;
    await act(async () => text?.({executionId: 'next', attemptId: 'attempt', offset: 0, text: '正在生成的新回答'}));
    await screen.findByText('正在生成的新回答');
    expect(top).toBe(height - viewport);
    expect(screen.queryByRole('button', {name: '回到底部'})).not.toBeInTheDocument();
  });

  it('shows questions while snapshots are pending and prevents submitting with unverified history', async () => {
    let finish!: (value: api.InvocationSnapshotResponse) => void;
    vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([historyTurn]));
    vi.mocked(api.getInvocationSnapshot).mockReturnValue(new Promise(resolve => {
      finish = resolve;
    }));
    const hook = session();
    await waitFor(() => expect(hook.result.current.turns).toEqual([historyTurn]));
    expect(hook.result.current.historyLoading).toBe(true);
    act(() => hook.result.current.setDraft('下一题'));
    await act(async () => hook.result.current.send());
    expect(api.turnsForChat).not.toHaveBeenCalled();
    await act(async () => {
      finish({invocationId: 'inv', status: completed, result: null, missing: false});
    });
    await waitFor(() => expect(hook.result.current.historyLoading).toBe(false));
    expect(hook.result.current.historyError).toBeNull();
  });
  it('returns from a burst of SSE callbacks before slow HTTP completes and coalesces the refresh', async () => {
    vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([historyTurn]));
    vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
      invocationId: 'inv',
      status: {...completed, state: 'RUNNING', version: 1, budgetState: 'RESERVED'},
      result: null,
      missing: false
    });
    const hook = session();
    await waitFor(() => expect(hook.result.current.historyLoading).toBe(false));
    await waitFor(() => expect(api.watchInvocation).toHaveBeenCalledOnce());
    const reads = vi.mocked(api.getInvocationSnapshot).mock.calls.length;
    let finish!: (value: api.InvocationSnapshotResponse) => void;
    vi.mocked(api.getInvocationSnapshot).mockImplementation(() => new Promise(resolve => {
      finish = resolve;
    }));
    const notify = vi.mocked(api.watchInvocation).mock.calls[0][1];
    await act(async () => {
      await notify({executionId: 'inv', sequence: 2, kind: 'STARTED'});
      await notify({executionId: 'inv', sequence: 3, kind: 'CONTROL'});
      await notify({executionId: 'inv', sequence: 4, kind: 'TERMINAL'});
    });
    expect(api.getInvocationSnapshot).toHaveBeenCalledTimes(reads);
    await waitFor(() => expect(api.getInvocationSnapshot).toHaveBeenCalledTimes(reads + 1));
    await act(async () => finish({invocationId: 'inv', status: completed, result: null, missing: false}));
    await waitFor(() => expect(hook.result.current.activeIds).toEqual([]));
    expect(hook.result.current.invocations.inv.status?.state).toBe('SUCCEEDED');
    expect(api.getInvocationSnapshot).toHaveBeenCalledTimes(reads + 1);
  });
  it('bounds terminal read retries after the notification cursor is recorded and leaves manual refresh', async () => {
    vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([historyTurn]));
    vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
      invocationId: 'inv',
      status: {...completed, state: 'RUNNING', version: 1, budgetState: 'RESERVED'}, result: null, missing: false
    });
    const hook = session();
    await waitFor(() => expect(hook.result.current.historyLoading).toBe(false));
    await waitFor(() => expect(api.watchInvocation).toHaveBeenCalledOnce());
    const reads = vi.mocked(api.getInvocationSnapshot).mock.calls.length;
    vi.mocked(api.getInvocationSnapshot).mockRejectedValue(new TypeError('offline'));
    vi.mocked(api.getInvocationStatus).mockRejectedValue(new TypeError('offline'));
    vi.useFakeTimers();
    try {
      await act(async () => {
        await vi.mocked(api.watchInvocation).mock.calls[0][1]({executionId: 'inv', sequence: 4, kind: 'TERMINAL'});
        await vi.advanceTimersByTimeAsync(50);
      });
      expect(api.getInvocationSnapshot).toHaveBeenCalledTimes(reads + 1);
      await act(async () => vi.advanceTimersByTimeAsync(1000));
      expect(api.getInvocationSnapshot).toHaveBeenCalledTimes(reads + 2);
      await act(async () => vi.advanceTimersByTimeAsync(3000));
      expect(api.getInvocationSnapshot).toHaveBeenCalledTimes(reads + 3);
      expect(hook.result.current.pollPaused).toBe(true);
      await act(async () => vi.advanceTimersByTimeAsync(30000));
      expect(api.getInvocationSnapshot).toHaveBeenCalledTimes(reads + 3);
      expect(api.turnsForChat).not.toHaveBeenCalled();
      expect(api.regenerateChat).not.toHaveBeenCalled();
      vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
        invocationId: 'inv',
        status: completed,
        result: null,
        missing: false
      });
      await act(async () => hook.result.current.resume());
      await act(async () => vi.advanceTimersByTimeAsync(0));
      expect(hook.result.current.activeIds).toEqual([]);
      expect(hook.result.current.invocations.inv.status?.state).toBe('SUCCEEDED');
    } finally {
      vi.useRealTimers();
    }
  });
  it('stops HTTP fallback after an expired SSE cursor exhausts its bounded reads', async () => {
    vi.useFakeTimers();
    vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([historyTurn]));
    vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
      invocationId: 'inv',
      status: {...completed, blocksConversation: true, state: 'RUNNING', version: 1, budgetState: 'RESERVED'},
      result: null,
      missing: false
    });
    vi.mocked(api.watchInvocation).mockRejectedValueOnce(new api.AiApiError(410, {}));
    const hook = session();
    try {
      await act(async () => vi.advanceTimersByTimeAsync(0));
      expect(api.watchInvocation).toHaveBeenCalledOnce();
      const reads = vi.mocked(api.getInvocationSnapshot).mock.calls.length;
      vi.mocked(api.getInvocationSnapshot).mockRejectedValue(new TypeError('offline'));
      vi.mocked(api.getInvocationStatus).mockRejectedValue(new TypeError('offline'));
      await act(async () => vi.advanceTimersByTimeAsync(14000));
      expect(api.getInvocationSnapshot).toHaveBeenCalledTimes(reads + 3);
      expect(hook.result.current.pollPaused).toBe(true);
      expect(hook.result.current.watching).toBe(false);
      await act(async () => vi.advanceTimersByTimeAsync(30000));
      expect(api.getInvocationSnapshot).toHaveBeenCalledTimes(reads + 3);
      expect(api.turnsForChat).not.toHaveBeenCalled();
    } finally {
      hook.unmount();
      vi.useRealTimers();
    }
  });

});

it('external Run acceptance invalidates a concurrent history read before its old version can be published', async () => {
  let resolve!: (value: Awaited<ReturnType<typeof api.queryTurnsOfConversation>>) => void;
  vi.mocked(api.queryTurnsOfConversation).mockImplementationOnce(() => new Promise(done => {
    resolve = done;
  }));
  vi.mocked(api.getConversation).mockResolvedValue(result({...conversation, version: 4}));
  const updated = vi.fn();
  const hook = renderHook(() => useChatSession(config, conversation, updated, undefined, undefined, context));
  await waitFor(() => expect(api.queryTurnsOfConversation).toHaveBeenCalledTimes(1));
  act(() => hook.result.current.refreshAfterExternalExecution());
  await act(async () => {
    resolve(page<api.ConversationTurnResponse>());
  });
  await waitFor(() => expect(hook.result.current.historyLoading).toBe(false));
  expect(api.queryTurnsOfConversation).toHaveBeenCalledTimes(2);
  expect(updated).toHaveBeenCalledTimes(1);
  expect(updated.mock.calls[0][0].version).toBe(4);
});

it('typed Run history does not read its final model child as a standalone conversation candidate', async () => {
  const candidate = {kind: 'TOOL_CHAT_RUN' as const, executionId: 'run'};
  vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([{
    turnId: 'turn',
    conversationId: conversation.conversationId,
    sequence: 1,
    parentTurnId: null,
    supersedesTurnId: null,
    userMessage: {messageId: 'user', role: 'USER', content: [{text: 'question'}], toolCalls: [], toolCallId: null},
    invocationIds: [],
    selectedInvocationId: 'final-child',
    candidates: [candidate],
    selectedCandidate: candidate,
    version: 1,
    createdAt: conversation.createdAt,
    updatedAt: conversation.updatedAt
  }]));
  const hook = session();
  await waitFor(() => expect(hook.result.current.historyLoading).toBe(false));
  expect(hook.result.current.turns[0].selectedCandidate?.executionId).toBe('run');
  expect(api.getInvocationSnapshot).not.toHaveBeenCalled();
});

describe('ER-4 authority, damaged recovery and explicit draft actions', () => {
  const terminal: api.InvocationStatusResponse = {
    invocationId: 'unknown', blocksConversation: false, kind: 'GENERATION',
    conversation: {conversationId: 'conversation', conversationVersion: 3, turnId: 'turn'},
    state: 'UNKNOWN', version: 4, budgetState: 'PENDING_RECONCILIATION',
    activeAttemptId: null, resultAvailable: false, partial: null,
    error: null, acceptedAt: '2026-11-08T00:00:00Z', updatedAt: '2026-11-08T00:00:00Z',
  };
  const historyTurn: api.ConversationTurnResponse = {
    turnId: 'turn', conversationId: 'conversation', sequence: 1, parentTurnId: null, supersedesTurnId: null,
    userMessage: {messageId: 'message', role: 'USER', content: [{text: '历史原问题'}], toolCalls: [], toolCallId: null},
    invocationIds: ['unknown'], selectedInvocationId: 'unknown', version: 1,
    createdAt: conversation.createdAt, updatedAt: conversation.updatedAt,
  };
  const ready = async (hook: ReturnType<typeof session>) => waitFor(() => {
    expect(hook.result.current.historyLoading).toBe(false);
    expect(hook.result.current.historyError).toBeNull();
    expect(hook.result.current.budget).not.toBeNull();
  });
  const statusRead = (status = terminal) => vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
    invocationId: status.invocationId, status, result: null, missing: false,
  });
  it('recovers by a known ID with an invalid request/key, preserves damaged record and never confirms a write', async () => {
    const key = storageKey(context, 'send', 'conversation');
    writeValue(key, {key: null, request: {broken: true}, acceptedId: 'unknown'});
    const raw = sessionStorage.getItem(key);
    statusRead();
    const hook = session();
    expect(hook.result.current.recoveryBlocked).toBe(true);
    await ready(hook);
    await waitFor(() => expect(hook.result.current.recoveryBlocked).toBe(false));
    expect(hook.result.current.pending).toBeNull();
    expect(hook.result.current.unresolved).toBe(false);
    expect(sessionStorage.getItem(key)).toBe(raw);
    expect(api.turnsForChat).not.toHaveBeenCalled();
    act(() => hook.result.current.setDraft('新问题'));
    await act(async () => hook.result.current.send());
    expect(vi.mocked(api.turnsForChat).mock.calls[0][0]).toMatchObject({
      text: '新问题',
      binding: request.binding,
      expectedVersion: 3
    });
    const archive = Array.from({length: sessionStorage.length}, (_, index) => sessionStorage.key(index)!).find(key => key.startsWith('arte.ai.recovery-damaged-send-'));
    expect(archive).toBeDefined();
    expect(sessionStorage.getItem(archive!)).toBe(raw);
  });
  it('requires authorized conversation ownership for a recovered ID', async () => {
    writeValue(storageKey(context, 'send', 'conversation'), {acceptedId: 'unknown'});
    statusRead({...terminal, conversation: {...terminal.conversation!, conversationId: 'another'}});
    const hook = session();
    await waitFor(() => expect(hook.result.current.historyLoading).toBe(false));
    expect(hook.result.current.recoveryBlocked).toBe(true);
    expect(hook.result.current.historyError ?? hook.result.current.pollError).not.toBeNull();
    expect(hook.result.current.turns).toEqual([]);
    expect(api.turnsForChat).not.toHaveBeenCalled();
  });
  it('isolates an unrecoverable record locally, keeps the original read only, and permits another conversation', async () => {
    const key = storageKey(context, 'send', 'conversation');
    sessionStorage.setItem(key, '{broken');
    const hook = session();
    await ready(hook);
    act(() => {
      hook.result.current.setDraft('保留草稿');
      hook.result.current.isolateRecovery();
    });
    expect(hook.result.current.recoveryIsolated).toBe(true);
    expect(hook.result.current.recoveryBlocked).toBe(true);
    await act(async () => hook.result.current.send());
    expect(api.turnsForChat).not.toHaveBeenCalled();
    expect(sessionStorage.getItem(key)).toBe('{broken');
    expect(readValue(storageKey(context, 'draft', 'conversation')).value).toBe('保留草稿');
    hook.unmount();
    const reopened = session();
    expect(reopened.result.current.recoveryIsolated).toBe(true);
    expect(reopened.result.current.recoveryBlocked).toBe(true);
    const other = renderHook(() => useChatSession(config, {
      ...conversation,
      conversationId: 'other'
    }, vi.fn(), undefined, undefined, context));
    await waitFor(() => expect(other.result.current.historyLoading).toBe(false));
    expect(other.result.current.recoveryBlocked).toBe(false);
    act(() => other.result.current.setDraft('独立问题'));
    await act(async () => other.result.current.send());
    expect(vi.mocked(api.turnsForChat).mock.calls[0][0].conversationId).toBe('other');
    expect(api.createConversation).not.toHaveBeenCalled();
  });
  it.each(['INVOCATION', 'RUN'] as const)('an old nonblocking UNKNOWN cannot override a current %s occupant', async kind => {
    vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([historyTurn]));
    vi.mocked(api.getConversationExecutionState).mockResolvedValue(result({
      conversationId: 'conversation', version: 3,
      activeExecution: {kind, executionId: 'other',}, observedAt: terminal.updatedAt
    }));
    vi.mocked(api.getInvocationSnapshot).mockImplementation(async ({invocationId}) => ({
      invocationId,
      status: invocationId === 'unknown' ? terminal : {
        ...terminal,
        invocationId,
        state: 'RUNNING',
        blocksConversation: true,
        budgetState: 'RESERVED'
      }, result: null, missing: false
    }));
    const hook = session();
    await ready(hook);
    expect(hook.result.current.unresolved).toBe(true);
    act(() => hook.result.current.setDraft('下一轮'));
    await act(async () => hook.result.current.send());
    await act(async () => hook.result.current.regenerate('unknown'));
    expect(api.turnsForChat).not.toHaveBeenCalled();
    expect(api.regenerateChat).not.toHaveBeenCalled();
    expect(hook.result.current.draft).toBe('下一轮');
  });
  it('accepts same-version occupancy release while pending fees remain', async () => {
    vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([historyTurn]));
    statusRead();
    vi.mocked(api.getConversationExecutionState).mockResolvedValue(result({
      conversationId: 'conversation', version: 3,
      activeExecution: {kind: 'RUN', executionId: 'other'}, observedAt: terminal.updatedAt
    }));
    const hook = session();
    await ready(hook);
    expect(hook.result.current.unresolved).toBe(true);
    vi.mocked(api.getConversationExecutionState).mockResolvedValue(result({
      conversationId: 'conversation', version: 3,
      activeExecution: null, observedAt: terminal.updatedAt
    }));
    await act(async () => hook.result.current.resume());
    await ready(hook);
    expect(hook.result.current.unresolved).toBe(false);
    expect(hook.result.current.invocations.unknown.status?.budgetState).toBe('PENDING_RECONCILIATION');
    act(() => hook.result.current.setDraft('继续提问'));
    await act(async () => hook.result.current.send());
    expect(api.turnsForChat).toHaveBeenCalledOnce();
  });
  it('clears stale readable data when current authorization is revoked, without automatic retry or write', async () => {
    vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([historyTurn]));
    statusRead();
    const hook = session();
    await ready(hook);
    vi.mocked(api.getConversationExecutionState).mockRejectedValue(new api.AiApiError(403, {}));
    const reads = vi.mocked(api.getConversationExecutionState).mock.calls.length;
    await act(async () => hook.result.current.resume());
    await waitFor(() => expect(hook.result.current.historyError).not.toBeNull());
    expect(api.getConversationExecutionState).toHaveBeenCalledTimes(reads + 1);
    expect(hook.result.current.turns).toEqual([]);
    expect(hook.result.current.invocations).toEqual({});
    expect(hook.result.current.unresolved).toBe(true);
    expect(api.turnsForChat).not.toHaveBeenCalled();
  });
  it('refreshes occupancy without repeatedly scanning unchanged full history, pauses hidden and refreshes visible', async () => {
    const intervals = vi.spyOn(globalThis, 'setInterval');
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('visible');
    try {
      const hook = session();
      await ready(hook);
      const historyReads = vi.mocked(api.queryTurnsOfConversation).mock.calls.length;
      const stateReads = vi.mocked(api.getConversationExecutionState).mock.calls.length;
      const tick = intervals.mock.calls.find(([, delay]) => delay === 10000)![0] as () => void;
      await act(async () => tick());
      expect(api.getConversationExecutionState).toHaveBeenCalledTimes(stateReads + 1);
      expect(api.queryTurnsOfConversation).toHaveBeenCalledTimes(historyReads);
      visibility.mockReturnValue('hidden');
      act(() => document.dispatchEvent(new Event('visibilitychange')));
      await act(async () => {
        tick();
        tick();
      });
      expect(api.getConversationExecutionState).toHaveBeenCalledTimes(stateReads + 1);
      visibility.mockReturnValue('visible');
      await act(async () => document.dispatchEvent(new Event('visibilitychange')));
      expect(api.getConversationExecutionState).toHaveBeenCalledTimes(stateReads + 2);
      expect(api.queryTurnsOfConversation).toHaveBeenCalledTimes(historyReads + 1);
      expect(api.turnsForChat).not.toHaveBeenCalled();
    } finally {
      visibility.mockRestore();
      intervals.mockRestore();
    }
  });
  it('keeps draft and configuration after a version conflict and never retries the write', async () => {
    const hook = session();
    await ready(hook);
    vi.mocked(api.turnsForChat).mockRejectedValue(new api.AiApiError(409, {code: '205035'}));
    act(() => hook.result.current.setDraft('当前问题'));
    await act(async () => hook.result.current.send());
    await ready(hook);
    expect(api.turnsForChat).toHaveBeenCalledOnce();
    expect(hook.result.current.draft).toBe('当前问题');
    expect(hook.result.current.pending).toBeNull();
    expect(vi.mocked(api.turnsForChat).mock.calls[0][0].binding).toEqual(request.binding);
  });
});

it('copies only a question into the draft, defaults to keep a nonempty draft, and never submits automatically', async () => {
  const messages = (await import('@/locales/zh-CN/aiChat')).default;
  const uiT = (key: string) => messages[`app.aiChat.${key}` as keyof typeof messages] ?? key;
  vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([{
    turnId: 'failed-turn', conversationId: 'conversation', sequence: 1, parentTurnId: null, supersedesTurnId: null,
    selectedInvocationId: 'unknown', invocationIds: ['unknown'], version: 1,
    userMessage: {
      messageId: 'question',
      role: 'USER',
      content: [{text: '可复制的原问题'}],
      toolCalls: [],
      toolCallId: null
    },
    createdAt: conversation.createdAt, updatedAt: conversation.updatedAt,
  }]));
  vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
    invocationId: 'unknown', missing: false, result: null, status: {
      invocationId: 'unknown', blocksConversation: false, kind: 'GENERATION', state: 'UNKNOWN', version: 4,
      conversation: {conversationId: 'conversation', conversationVersion: 3, turnId: 'failed-turn'},
      activeAttemptId: null, budgetState: 'PENDING_RECONCILIATION', resultAvailable: false, partial: null,
      error: null, acceptedAt: conversation.createdAt, updatedAt: conversation.updatedAt,
    }
  });
  writeValue(storageKey(context, 'draft', 'conversation'), '已有草稿');
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            onUpdated={vi.fn()} onChooseModel={vi.fn()} onConfigurationRejected={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()} t={uiT}/>);
  const copy = await screen.findByRole('button', {name: uiT('recovery.copyQuestion')});
  await screen.findByText(uiT('recovery.turnSkipped'));
  expect(screen.getByRole('textbox', {name: '输入问题'})).toHaveValue('已有草稿');
  fireEvent.click(copy);
  const keep = await screen.findByRole('button', {name: uiT('recovery.keepDraft')});
  await waitFor(() => expect(keep).toHaveFocus());
  await act(async () => {
    fireEvent.click(keep);
    await new Promise(resolve => setTimeout(resolve, 30));
  });
  const dialog = screen.getByRole('dialog');
  fireEvent.animationEnd(dialog);
  fireEvent.transitionEnd(dialog);
  expect(screen.getByRole('textbox', {name: '输入问题'})).toHaveValue('已有草稿');
  await waitFor(() => expect(screen.queryByRole('button', {name: uiT('recovery.replace')})).toBeNull());
  fireEvent.click(copy);
  fireEvent.click(await screen.findByRole('button', {name: uiT('recovery.replace')}));
  await waitFor(() => expect(screen.getByRole('textbox', {name: '输入问题'})).toHaveValue('可复制的原问题'));
  fireEvent.mouseOver(copy);
  expect((await screen.findByRole('tooltip')).textContent).toBe(uiT('recovery.copyQuestion'));
  expect(screen.getByLabelText('消息生成信息')).toHaveTextContent('输入 — tokens输出 — tokens模型待返回');
  expect(api.turnsForChat).not.toHaveBeenCalled();
  expect(api.regenerateChat).not.toHaveBeenCalled();
  expect(api.confirmReconciliation).not.toHaveBeenCalled();
});

it('regenerates from the original source without requiring a current model or budget selection', async () => {
  const state: api.InvocationStatusResponse = {
    invocationId: 'source',
    blocksConversation: false,
    kind: 'GENERATION',
    conversation: {conversationId: 'conversation', conversationVersion: 3, turnId: 'turn'},
    state: 'UNKNOWN',
    version: 1,
    activeAttemptId: null,
    budgetState: 'PENDING_RECONCILIATION',
    resultAvailable: false,
    partial: null,
    error: null,
    acceptedAt: conversation.createdAt,
    updatedAt: conversation.updatedAt
  };
  vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
    invocationId: 'source',
    status: state,
    result: null,
    missing: false
  });
  const hook = session({...config, bindingId: '', budgetRef: ''}, false);
  await waitFor(() => expect(hook.result.current.historyLoading).toBe(false));
  await act(async () => hook.result.current.regenerate('source'));
  expect(vi.mocked(api.regenerateChat).mock.calls[0][0]).toEqual({
    scope,
    originalInvocationId: 'source',
    expectedConversationVersion: 3,
    timeoutSeconds: config.timeoutSeconds
  });
  expect(api.turnsForChat).not.toHaveBeenCalled();
});

it.each(['', '已经生成的部分正文'])('explains a Qwen4-Max thinking limit only when the answer is empty (%s)', async answer => {
  const invocationId = 'qwen-truncated';
  vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([{
    turnId: 'turn', conversationId: 'conversation', sequence: 1, parentTurnId: null, supersedesTurnId: null,
    selectedInvocationId: invocationId, invocationIds: [invocationId], version: 1,
    userMessage: {
      messageId: 'question',
      role: 'USER',
      content: [{text: '齐白石的一生'}],
      toolCalls: [],
      toolCallId: null
    },
    createdAt: conversation.createdAt, updatedAt: conversation.updatedAt,
  }]));
  vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
    invocationId, missing: false,
    status: {
      invocationId, kind: 'GENERATION', state: 'FAILED', blocksConversation: false, thinkingEnabled: true,
      conversation: {conversationId: 'conversation', conversationVersion: 3, turnId: 'turn'},
      version: 3, activeAttemptId: null, budgetState: 'SETTLED', resultAvailable: true, partial: null, error: null,
      acceptedAt: conversation.createdAt, updatedAt: conversation.updatedAt,
    },
    result: {
      invocationId, kind: 'GENERATION', result: {
        value: {
          resultId: 'answer', model: {providerId: 'qwen', modelId: 'qwen4-max', revision: null},
          outputs: answer ? [{
            messageId: 'partial-answer', role: 'ASSISTANT', content: [{text: answer}], toolCalls: [], toolCallId: null,
          }] : [],
          finishReason: 'LENGTH', complete: false, structuredOutput: null,
          usage: {basis: 'PROVIDER_REPORTED', inputTokens: 5964, outputTokens: 512, totalTokens: 6476}, sources: [],
        }
      }
    },
  });
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            onUpdated={vi.fn()} onChooseModel={vi.fn()} onConfigurationRejected={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()} t={t}/>);
  if (answer) {
    await screen.findByText(answer);
    expect(screen.queryByText('recovery.qwenThinkingOutputLimit')).not.toBeInTheDocument();
  } else {
    expect(await screen.findByText('recovery.qwenThinkingOutputLimit')).toHaveAttribute('role', 'status');
  }
});

it('shows the recorded response byte limit and uncertainty beside a partial answer', async () => {
  const invocationId = 'limited';
  vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([{
    turnId: 'turn', conversationId: 'conversation', sequence: 1, parentTurnId: null, supersedesTurnId: null,
    selectedInvocationId: invocationId, invocationIds: [invocationId], version: 1,
    userMessage: {messageId: 'question', role: 'USER', content: [{text: '问题'}], toolCalls: [], toolCallId: null},
    createdAt: conversation.createdAt, updatedAt: conversation.updatedAt,
  }]));
  vi.mocked(api.getInvocationSnapshot).mockResolvedValue({
    invocationId, missing: false,
    status: {
      invocationId, kind: 'GENERATION', state: 'UNKNOWN', blocksConversation: false,
      conversation: {conversationId: 'conversation', conversationVersion: 3, turnId: 'turn'},
      version: 3, activeAttemptId: null, budgetState: 'PENDING_RECONCILIATION', resultAvailable: true, partial: true,
      error: {
        code: 'RESPONSE_LIMIT_EXCEEDED', phase: 'OUTPUT', retryable: false, sideEffect: 'POSSIBLE',
        certainty: 'UNKNOWN', correlationId: 'trace'
      },
      acceptedAt: conversation.createdAt, updatedAt: conversation.updatedAt
    },
    result: {
      invocationId, kind: 'GENERATION', result: {
        value: {
          resultId: 'answer', model: {providerId: 'deepseek', modelId: 'deepseek-flash', revision: null},
          outputs: [{
            messageId: 'partial',
            role: 'ASSISTANT',
            content: [{text: '已有部分回答'}],
            toolCalls: [],
            toolCallId: null
          }],
          finishReason: 'OTHER', complete: false, structuredOutput: null,
          usage: {basis: 'UNKNOWN', inputTokens: null, outputTokens: null, totalTokens: null}, sources: [],
        }
      }
    },
  });
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            onUpdated={vi.fn()} onChooseModel={vi.fn()} onConfigurationRejected={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()} t={t}/>);
  expect(await screen.findByText(/模型响应超过连接响应字节上限/)).toHaveTextContent('远端结果及费用仍待核对');
  expect(screen.getByText('部分回复')).toBeInTheDocument();
  expect(screen.getByText('已有部分回答')).toBeInTheDocument();
  expect(screen.getByText('生成中断 · 已保留部分回复')).toBeInTheDocument();
  expect(screen.queryByText('recovery.unknown')).not.toBeInTheDocument();
  expect(api.turnsForChat).not.toHaveBeenCalled();
});

it('marks only a failed viewed candidate when a complete successful answer remains selected for context', async () => {
  const messages = (await import('@/locales/zh-CN/aiChat')).default;
  const uiT = (key: string) => messages[`app.aiChat.${key}` as keyof typeof messages] ?? key;
  vi.mocked(api.queryTurnsOfConversation).mockResolvedValue(page([{
    turnId: 'turn', conversationId: 'conversation', sequence: 1, parentTurnId: null, supersedesTurnId: null,
    selectedInvocationId: 'success', invocationIds: ['success', 'failed'], version: 1,
    userMessage: {
      messageId: 'question',
      role: 'USER',
      content: [{text: '保留旧答案的问题'}],
      toolCalls: [],
      toolCallId: null
    },
    createdAt: conversation.createdAt, updatedAt: conversation.updatedAt,
  }]));
  vi.mocked(api.getInvocationSnapshot).mockImplementation(async ({invocationId}) => ({
    invocationId, missing: false,
    status: {
      invocationId,
      kind: 'GENERATION',
      blocksConversation: false,
      state: invocationId === 'success' ? 'SUCCEEDED' : 'UNKNOWN',
      conversation: {conversationId: 'conversation', conversationVersion: 3, turnId: 'turn'},
      version: 3,
      activeAttemptId: null,
      budgetState: invocationId === 'success' ? 'SETTLED' : 'PENDING_RECONCILIATION',
      resultAvailable: invocationId === 'success',
      partial: null,
      error: null,
      acceptedAt: conversation.createdAt,
      updatedAt: conversation.updatedAt
    },
    result: invocationId !== 'success' ? null : {
      invocationId, kind: 'GENERATION', result: {
        value: {
          resultId: 'answer', model: {providerId: 'provider', modelId: 'model', revision: null},
          outputs: [{
            messageId: 'answer-message',
            role: 'ASSISTANT',
            content: [{text: '原完整成功答案'}],
            toolCalls: [],
            toolCallId: null
          }],
          finishReason: 'STOP', complete: true, structuredOutput: null,
          usage: {basis: 'PROVIDER_REPORTED', inputTokens: 0, outputTokens: 3, totalTokens: 3}, sources: [],
        }
      }
    },
  }));
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            onUpdated={vi.fn()} onChooseModel={vi.fn()} onConfigurationRejected={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()} t={uiT}/>);
  await screen.findByText('原完整成功答案');
  const metadata = screen.getByLabelText('消息生成信息');
  expect([...metadata.children].map(item => item.textContent)).toEqual([
    '输入 0 tokens', '输出 3 tokens', 'model', expect.stringMatching(/^\d{2}:\d{2}$/)
  ]);
  expect(metadata.querySelector('time')).toHaveAttribute('dateTime', conversation.createdAt);
  const footer = metadata.parentElement!;
  expect(within(footer).getAllByRole('button').map(button => button.getAttribute('aria-label'))).toEqual([
    '复制回答', uiT('recovery.copyQuestion'), '重新生成', '展开执行详情'
  ]);
  expect(within(footer).getAllByRole('button').every(button => !button.textContent)).toBe(true);
  const copy = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue(undefined);
  vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
  try {
    await act(async () => { fireEvent.click(within(footer).getByRole('button', {name: '复制回答'})); });
    expect(copy).toHaveBeenCalledWith('原完整成功答案');
    expect(within(footer).getByText('已复制')).toBeInTheDocument();
    expect(within(screen.getByLabelText('输入问题').closest('.ai-composer')!).queryByText('已复制')).not.toBeInTheDocument();
    act(() => { vi.advanceTimersByTime(1_500); });
    expect(screen.queryByText('已复制')).not.toBeInTheDocument();
    fireEvent.click(within(footer).getByRole('button', {name: uiT('recovery.copyQuestion')}));
    expect(screen.getByText(uiT('recovery.copyPrepared'))).toBeInTheDocument();
    act(() => { vi.advanceTimersByTime(1_999); });
    expect(screen.getByText(uiT('recovery.copyPrepared'))).toBeInTheDocument();
    act(() => { vi.advanceTimersByTime(1); });
    expect(screen.queryByText(uiT('recovery.copyPrepared'))).not.toBeInTheDocument();
  } finally {
    vi.useRealTimers();
    copy.mockRestore();
  }
  const detailsToggle = within(footer).getByRole('button', {name: '展开执行详情'});
  expect(detailsToggle).toHaveAttribute('aria-expanded', 'false');
  const details = document.getElementById(detailsToggle.getAttribute('aria-controls')!)!;
  expect(details).not.toBeVisible();
  fireEvent.click(detailsToggle);
  expect(within(footer).getByRole('button', {name: '收起执行详情'})).toHaveAttribute('aria-expanded', 'true');
  expect(details).toBeVisible();
  expect(within(details).getByText('success')).toBeInTheDocument();
  fireEvent.click(detailsToggle);
  expect(detailsToggle).toHaveAttribute('aria-expanded', 'false');
  expect(details).not.toBeVisible();
  expect(screen.getByText('回复 1 · 后续上下文采用')).toBeInTheDocument();
  expect(screen.queryByText(uiT('recovery.turnSkipped'))).toBeNull();
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '浏览第 1 轮候选回复'}));
  fireEvent.click(await screen.findByText('回复 2'));
  await screen.findByText(uiT('recovery.candidateSkipped'));
  expect(screen.queryByText(uiT('recovery.turnSkipped'))).toBeNull();
  expect(api.turnsForChat).not.toHaveBeenCalled();
  expect(api.regenerateChat).not.toHaveBeenCalled();
});

it('uses the newly applied configuration when resuming from focus after initially reading without a model', async () => {
  const hook = renderHook(({enabled}) => useChatSession(enabled ? config : {...config, bindingId: '', budgetRef: ''},
    conversation, vi.fn(), undefined, undefined, context, enabled), {initialProps: {enabled: false}});
  await waitFor(() => expect(hook.result.current.historyLoading).toBe(false));
  expect(api.getBudget).not.toHaveBeenCalled();
  hook.rerender({enabled: true});
  await waitFor(() => expect(hook.result.current.budget?.budgetRef).toBe('budget'));
  await act(async () => window.dispatchEvent(new Event('focus')));
  await waitFor(() => expect(hook.result.current.historyLoading).toBe(false));
  expect(hook.result.current.budget?.available).toBe('100.000000000000000001');
  expect(hook.result.current.budgetError).toBeNull();
  expect(api.turnsForChat).not.toHaveBeenCalled();
});

it('lets the user isolate corrupt recovery through the page and release only the navigation guard', async () => {
  const messages = (await import('@/locales/zh-CN/aiChat')).default;
  const uiT = (key: string) => messages[`app.aiChat.${key}` as keyof typeof messages] ?? key;
  const key = storageKey(context, 'send', 'conversation');
  sessionStorage.setItem(key, '{broken');
  const interaction = vi.fn();
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            onUpdated={vi.fn()} onChooseModel={vi.fn()} onConfigurationRejected={vi.fn()}
                            onInteraction={interaction} onOpenToolSettings={vi.fn()} t={uiT}/>);
  await waitFor(() => expect(interaction.mock.calls.at(-1)?.[0].unsafeToLeave).toBe(true));
  fireEvent.change(screen.getByRole('textbox', {name: '输入问题'}), {target: {value: '保留的问题'}});
  expect(screen.queryByRole('button', {name: '重试确认原提交'})).toBeNull();
  fireEvent.click(screen.getByRole('button', {name: /查看详情|还有 \d+ 项/}));
  fireEvent.click(screen.getByRole('button', {name: uiT('recovery.leave')}));
  const stay = await screen.findByRole('button', {name: uiT('recovery.stay')});
  await waitFor(() => expect(stay).toHaveFocus());
  expect(screen.getByText(uiT('recovery.leaveWarning'))).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: uiT('recovery.isolate')}));
  await waitFor(() => expect(interaction.mock.calls.at(-1)?.[0].unsafeToLeave).toBe(false));
  expect(screen.getByRole('button', {name: '发送'})).toBeDisabled();
  expect(screen.getByRole('textbox', {name: '输入问题'})).toHaveValue('保留的问题');
  expect(sessionStorage.getItem(key)).toBe('{broken');
  expect(api.turnsForChat).not.toHaveBeenCalled();
  expect(api.regenerateChat).not.toHaveBeenCalled();
  expect(api.cancelInvocation).not.toHaveBeenCalled();
  expect(api.createConversation).not.toHaveBeenCalled();
});

it('blocks new questions without showing the busy warning during an active execution', async () => {
  const onInteraction = vi.fn();
  vi.mocked(api.getConversationExecutionState).mockResolvedValue(result({
    conversationId: 'conversation', version: 3,
    activeExecution: {kind: 'RUN', executionId: 'other'}, observedAt: conversation.updatedAt,
  }));
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            onUpdated={vi.fn()} onChooseModel={vi.fn()} onConfigurationRejected={vi.fn()}
                            onInteraction={onInteraction} onOpenToolSettings={vi.fn()} t={t}/>);
  const input = screen.getByRole('textbox', {name: '输入问题'});
  fireEvent.change(input, {target: {value: '下一轮问题'}});
  await waitFor(() => expect(onInteraction).toHaveBeenCalledWith(expect.objectContaining({active: true})));
  await waitFor(() => expect(screen.getByRole('button', {name: '发送'})).toBeDisabled());
  expect(screen.queryByText('recovery.busy')).not.toBeInTheDocument();
  fireEvent.keyDown(input, {key: 'Enter', code: 'Enter'});
  expect(api.turnsForChat).not.toHaveBeenCalled();
  expect(input).toHaveValue('下一轮问题');
});

it('explains insufficient available funds as held money while leaving the record lookup in the costs view', async () => {
  const messages = (await import('@/locales/zh-CN/aiChat')).default;
  const uiT = (key: string) => messages[`app.aiChat.${key}` as keyof typeof messages] ?? key;
  vi.mocked(api.getBudget).mockResolvedValue(result({
    budgetRef: 'budget',
    accountRef: {tenantId: 'tenant', type: 'budget-account' as const, resourceId: 'budget'},
    reconciliationHandling: {status: 'UNASSIGNED' as const, responsible: null},
    currency: 'CNY',
    limit: '10',
    held: '10',
    charged: '0', available: '0', rateVersion: {type: 'rate', id: 'rate', version: 'v1'}, version: 1
  }));
  render(<BusinessChatPanel config={config} context={context} conversation={conversation} options={[]} dirty={false}
                            onUpdated={vi.fn()} onChooseModel={vi.fn()} onConfigurationRejected={vi.fn()}
                            onInteraction={vi.fn()} onOpenToolSettings={vi.fn()} t={uiT}/>);
  fireEvent.change(screen.getByRole('textbox', {name: '输入问题'}), {target: {value: '新问题'}});
  await screen.findByText(`${uiT('recovery.insufficientHeld')} (10 CNY)`);
  expect(screen.getByRole('button', {name: '发送'})).toBeDisabled();
  expect(screen.getByRole('button', {name: '查看费用'})).toBeEnabled();
  expect(screen.queryByText(uiT('recovery.busy'))).toBeNull();
  expect(screen.queryByText(uiT('recovery.insufficientWithPending'))).toBeNull();
  expect(api.confirmReconciliation).not.toHaveBeenCalled();
  expect(api.turnsForChat).not.toHaveBeenCalled();
});
