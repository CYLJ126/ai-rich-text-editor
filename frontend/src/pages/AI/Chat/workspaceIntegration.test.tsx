import React from 'react';
import {history} from '@umijs/max';
import {articleConversationOrigin} from '@/services/arte-article/ai';
import {act, cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import * as api from '@/services/arte-ai';
import type {WorkspaceView} from '@/services/platform/workspace';
import * as platform from '@/services/platform/workspace';
import {getWorkspaceAi} from '@/services/platform/ai';
import * as modelUsage from '@/services/platform/modelUsage';
import ChatPage from './index';
import WorkspaceQuickSelect from '@/features/workspace/WorkspaceQuickSelect';
import messages from '@/locales/zh-CN/aiChat';
import {
  readConversationConfiguration,
  readRecentConversationConfiguration,
  rememberConversationConfiguration,
  saveConversationConfiguration,
} from '@/features/ai/conversationConfiguration';
import {storageKey, writeValue} from '@/features/ai/storage';
import {workspaceStorageKey} from '@/features/workspace/useWorkspace';

const state = vi.hoisted(() => ({workspace: null as WorkspaceView | null, userId: 'page-user'}));
vi.mock('@umijs/max', () => ({
  history: {
    push: vi.fn(), block: vi.fn(() => () => {
    })
  },
  request: vi.fn(),
  useModel: () => ({initialState: {currentUser: {id: state.userId}}}),
  useIntl: () => ({
    formatMessage: ({id, defaultMessage}: {
      id: string;
      defaultMessage?: string
    }) => messages[id as keyof typeof messages] ?? defaultMessage ?? id
  })
}));

vi.mock('@/services/arte-article/ai', async original => ({
  ...(await original<typeof import('@/services/arte-article/ai')>()),
  articleConversationOrigin: vi.fn(),
}));
vi.mock('@/services/platform/workspace', async original => ({
  ...(await original<typeof import('@/services/platform/workspace')>()),
  getWorkspacePreference: vi.fn(), browseAccessibleWorkspaces: vi.fn(), getWorkspace: vi.fn(),
  checkWorkspaceAccess: vi.fn(), updateWorkspacePreference: vi.fn(),
}));
vi.mock('@/services/platform/modelUsage', async original => ({
  ...(await original<typeof import('@/services/platform/modelUsage')>()),
  getModelUsageChecks: vi.fn(), getModelUsagePreparation: vi.fn(), prepareModelUsage: vi.fn(),
}));
vi.mock('@/services/arte-ai', async original => ({
  ...(await original<typeof import('@/services/arte-ai')>()),
  discoverChatOptions: vi.fn(),
  queryConversationWindow: vi.fn(),
  getConversation: vi.fn(),
  getConversationExecutionState: vi.fn(),
  queryTurnsOfConversation: vi.fn(),
  getBudget: vi.fn(),
  turnsForChat: vi.fn(),
  watchInvocation: vi.fn(),
  getInvocationStatus: vi.fn(),
  getInvocationSnapshot: vi.fn(),
}));
let userSequence = 0;
const otherScope = {tenantId: 'other-tenant', workspaceId: 'other-space'};
vi.mock('@/services/platform/ai', () => ({
  getWorkspaceAi: vi.fn(async () => ({
    body: {
      data: {
        needsImport: false,
        models: [],
        canManage: false,
        configuration: null
      }
    }
  })),
  getAiCatalog: vi.fn(), initializeAiCatalog: vi.fn(), updateWorkspaceAi: vi.fn(), updateDefaultAiPolicy: vi.fn(),
  refKey: (ref: { type: string; id: string; version: string }) => JSON.stringify([ref.type, ref.id, ref.version])
}));
const scope = {tenantId: 'tenant', workspaceId: 'workspace'};
const conversation: api.ConversationResponse = {
  conversationId: 'conversation',
  title: '我的会话',
  version: 1,
  chatProfile: null,
  resources: [],
  state: 'ACTIVE',
  createdAt: '2026-10-10T01:00:00Z',
  updatedAt: '2026-10-10T01:00:00Z'
};
const model: api.ChatModelOption = {
  displayName: '模型',
  binding: {type: 'binding', id: 'binding', version: 'v1'},
  capability: {type: 'capability', id: 'text', version: 'v1'},
  contextWindowTokens: 65536,
  limits: {
    maxInputTokens: 60000,
    maxOutputTokens: 4096,
    maxInputBytes: 65536,
    maxOutputBytes: 1000000,
    maxTimeoutSeconds: 120
  },
  defaults: {maxInputTokens: 32768, maxOutputTokens: 512, timeoutSeconds: 60},
  budgetRefs: ['budget']
};
const reply = <T, >(data: T) => ({httpStatus: 200, body: {success: true as const, code: '200', desc: 'OK', data}});
const page = <T, >(records: T[] = []) => ({
  httpStatus: 200,
  body: {success: true as const, code: '200', desc: 'OK', records, current: 1, size: 20, total: records.length}
});
const windowReply = (records: api.ConversationResponse[] = []) => reply({
  pinned: {records: [], nextCursor: null, hasMore: false, total: 0},
  normal: {
    records: records.map(record => ({
      conversationId: record.conversationId, title: record.title,
      metadataVersion: 0, pinned: false, titleManuallyEdited: false, autoTitleResolved: false,
      previewText: null, userMessageCount: 0, lastMessageGeneratedAt: null, sortActivityAt: record.createdAt,
      createdAt: record.createdAt, statisticsReady: true
    })), nextCursor: null, hasMore: false, total: records.length
  },
  anchorConversationId: null, anchorFallback: false,
});
beforeEach(() => {
  vi.clearAllMocks();
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link: null}));
  state.userId = `workspace-integration-${++userSequence}`;
  const preference = {defaultScope: scope, startupScope: null, lastScope: null, favorites: [], version: 0};
  vi.mocked(platform.getWorkspacePreference).mockResolvedValue(reply(preference));
  vi.mocked(platform.getWorkspace).mockImplementation(async selected => reply({
    scope: selected,
    name: selected.workspaceId === scope.workspaceId ? '空间A' : '空间B',
    state: 0,
    currentRole: 0,
    version: 1,
  }));
  vi.mocked(platform.browseAccessibleWorkspaces).mockResolvedValue(reply({
    records: [
    {scope, name: '空间A', state: 0, currentRole: 0, version: 1, defaultWorkspace: true},
    {scope: otherScope, name: '空间B', state: 0, currentRole: 2, version: 1, defaultWorkspace: false},
    ], nextCursor: null, exhausted: true
  }));
  vi.mocked(platform.checkWorkspaceAccess).mockResolvedValue(reply({
    allowed: false,
    reason: 'POLICY_DENIED',
    checkedAt: 'now'
  }));
  vi.mocked(platform.updateWorkspacePreference).mockImplementation(async request => reply({
    operationId: 'preference-operation', status: 1, delivery: 0, value: {
      ...preference,
      startupScope: request.startupScope, lastScope: request.lastScope, favorites: request.favorites, version: 1
    },
    resultVersion: 1, acceptedAt: 'now', completedAt: 'now',
  }));
  sessionStorage.clear();
  localStorage.clear();
  state.workspace = {scope, name: '空间', state: 0, currentRole: 0, version: 1};
  vi.mocked(api.discoverChatOptions).mockResolvedValue(reply({modelOptions: [model]}));
  vi.mocked(api.queryConversationWindow).mockResolvedValue(windowReply([conversation]));
  vi.mocked(api.getInvocationSnapshot).mockImplementation(async (query, options) => {
    const status = (await api.getInvocationStatus(query, options)).body.data;
    const result = status.resultAvailable && query.knownResultVersion !== status.version && !['ACCEPTED', 'QUEUED', 'RUNNING'].includes(status.state)
      ? (await api.getInvocationResult(query, options)).body.data : null;
    return {invocationId: query.invocationId, status, result, missing: false};
  });
  vi.mocked(api.getConversation).mockResolvedValue(reply(conversation));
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
  vi.mocked(api.getBudget).mockResolvedValue(reply({
    budgetRef: 'budget',
    accountRef: {tenantId: 'tenant', type: 'budget-account' as const, resourceId: 'budget'},
    reconciliationHandling: {status: 'UNASSIGNED' as const, responsible: null},
    currency: 'CNY',
    limit: '100',
    held: '0',
    charged: '0',
    available: '100',
    rateVersion: {type: 'rate', id: 'rate', version: 'v1'},
    version: 0
  }));
  vi.mocked(api.turnsForChat).mockRejectedValue(new TypeError('network'));
  vi.mocked(api.watchInvocation).mockImplementation(async (_request, _handler, options) => new Promise<void>(resolve => {
    options?.signal?.addEventListener('abort', () => resolve(), {once: true});
  }));
});
afterEach(() => {
  cleanup();
  window.history.replaceState(null, '', '/');
});

async function chooseConversation() {
  await waitFor(() => expect(screen.queryByRole('button', {name: '收起会话列表'})
    ?? screen.queryByRole('button', {name: '展开会话列表'})).not.toBeNull());
  const expandList = screen.queryByRole('button', {name: '展开会话列表'});
  if (expandList) fireEvent.click(expandList);
  fireEvent.click(await screen.findByRole('button', {name: '打开会话：我的会话'}));
  await screen.findByLabelText('输入问题');
}

it.each(['recent', 'saved', 'other-workspace', 'old-model'])('initializes chat configuration with %s browser preferences', async source => {
  const context = {userId: state.userId, scope};
  const key = storageKey(context, 'configuration', conversation.conversationId);
  const recent = {
    ...scope,
    bindingId: model.binding.id,
    bindingVersion: model.binding.version,
    capabilityId: model.capability.id,
    capabilityVersion: model.capability.version,
    budgetRef: 'budget',
    maxInputTokens: 12_345,
    maxOutputTokens: 2345,
    timeoutSeconds: 75,
    temperature: null,
    topP: null,
  };
  if (source === 'other-workspace') {
    rememberConversationConfiguration({...context, scope: otherScope}, {...recent, ...otherScope});
  } else {
    rememberConversationConfiguration(context, source === 'old-model' ? {...recent, bindingVersion: 'old'} : recent);
  }
  if (source === 'saved') saveConversationConfiguration(key, {...recent, maxInputTokens: 16_000}, 'article');
  app();
  await chooseConversation();
  const expected = source === 'recent' ? recent : source === 'saved' ? {...recent, maxInputTokens: 16_000}
    : {...recent, maxInputTokens: 60_000, maxOutputTokens: 4096, timeoutSeconds: 120};
  await waitFor(() => expect(readConversationConfiguration(key).value).toEqual(expected));
  if (source === 'saved') expect(readRecentConversationConfiguration(context)).toEqual(recent);
});

it.each([[1440, 'three'], [1000, 'two'], [420, 'single']] as const)(
  'shows the chat skeleton and the correct default panels at %ipx while workspace and AI settings load',
  async (width, mode) => {
    const clientWidth = vi.spyOn(HTMLElement.prototype, 'clientWidth', 'get').mockReturnValue(width);
    const pending = Promise.withResolvers<Awaited<ReturnType<typeof platform.getWorkspacePreference>>>();
    const pendingAi = Promise.withResolvers<Awaited<ReturnType<typeof getWorkspaceAi>>>();
    vi.mocked(platform.getWorkspacePreference).mockReturnValueOnce(pending.promise);
    vi.mocked(getWorkspaceAi).mockReturnValueOnce(pendingAi.promise);
    try {
      const {container} = render(<ChatPage/>);
      const panels = () => container.querySelector('.ai-layout');
      expect(screen.getByRole('status')).toHaveTextContent('正在打开聊天…');
      expect(panels()).toHaveAttribute('data-layout-mode', mode);
      expect(panels()?.querySelector('[data-region="settings"]')?.hasAttribute('hidden')).toBe(mode !== 'three');
      expect(screen.queryByText('空间名称')).not.toBeInTheDocument();
      expect(api.queryConversationWindow).not.toHaveBeenCalled();

      pending.resolve(reply({defaultScope: scope, startupScope: null, lastScope: null, favorites: [], version: 0}));
      await screen.findByText('正在加载会话…');
      if (mode !== 'single') expect(screen.getByRole('button', {name: '选择工作空间'})).toHaveTextContent('空间A');
      expect(panels()).toHaveAttribute('data-layout-mode', mode);
      expect(screen.queryByText('管理当前空间模型')).not.toBeInTheDocument();
      expect(api.queryConversationWindow).not.toHaveBeenCalled();

      pendingAi.resolve(reply({
        mode: 'DATABASE', needsImport: false, configuration: null,
        models: [], canManage: false, workspaceVersion: 1, templateVersion: 1, defaults: null
      }));
      await waitFor(() => expect(api.queryConversationWindow).toHaveBeenCalled());
      expect(panels()).toHaveAttribute('data-layout-mode', mode);
      expect(panels()?.querySelector('[data-region="settings"]')?.hasAttribute('hidden')).toBe(mode !== 'three');
    } finally {
      clientWidth.mockRestore();
    }
  });

it('keeps the chat layout and offers retry when the startup space cannot yet be read', async () => {
  vi.mocked(platform.getWorkspacePreference).mockRejectedValueOnce(new api.AiApiError(503, {code: 'UNAVAILABLE'}));
  const {container} = render(<ChatPage/>);
  await screen.findByText('暂时无法恢复工作空间');
  expect(container.querySelector('.ai-layout')).toBeInTheDocument();
  expect(screen.queryByText('空间名称')).not.toBeInTheDocument();
  expect(api.queryConversationWindow).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: /^重\s*试$/}));
  await chooseConversation();
});

it('reuses the workspace model directory when switching conversations', async () => {
  const other = {...conversation, conversationId: 'other-conversation', title: '另一个会话'};
  vi.mocked(api.queryConversationWindow).mockResolvedValue(windowReply([conversation, other]));
  vi.mocked(api.getConversation).mockImplementation(async request => reply(request.conversationId === other.conversationId ? other : conversation));
  app();
  await chooseConversation();
  await waitFor(() => expect(api.getBudget).toHaveBeenCalled());
  const directoryReads = vi.mocked(api.discoverChatOptions).mock.calls.length;
  if (!screen.queryByRole('button', {name: `打开会话：${other.title}`})) fireEvent.click(screen.getByRole('button', {name: '展开会话列表'}));
  fireEvent.click(await screen.findByRole('button', {name: `打开会话：${other.title}`}));
  await waitFor(() => expect(api.queryTurnsOfConversation).toHaveBeenLastCalledWith(expect.objectContaining({conversationId: other.conversationId}), expect.anything()));
  expect(api.discoverChatOptions).toHaveBeenCalledTimes(directoryReads);
});

it.each(['text', 'image'] as const)('prepares a personal budget only after choosing a %s model', async mode => {
  const pro: api.ChatModelOption = {
    ...model, displayName: 'Pro 模型', resourceId: 'pro-resource',
    binding: {...model.binding, id: 'pro'}, budgetRefs: []
  };
  const media: api.ChatMediaOption = {
    displayName: 'qwen-image-3.0', resourceId: 'image-resource',
    binding: {...model.binding, id: 'image'}, capability: {...model.capability, id: 'image'},
    budgetRefs: [], image: {size: '1024x1024', quality: 'standard', outputFormat: 'png'},
  };
  const chosen = mode === 'image' ? media : pro;
  const preparable: modelUsage.ModelUsagePreparation = {
    scope, resource: {tenantId: scope.tenantId, type: 'model', resourceId: chosen.resourceId!}, binding: chosen.binding,
    rate: {type: 'rate', id: 'pro-rate', version: 'v1'}, state: 'PREPARABLE', reason: 'BUDGET_NOT_PREPARED',
    budgetRefs: [], approvedLimit: {amount: '100', currency: 'CNY'}, allowedActions: ['PREPARE_OWN_BUDGET'],
  };
  const ready: modelUsage.ModelUsagePreparation = {
    ...preparable,
    state: 'READY',
    reason: 'READY',
    budgetRefs: ['pro-budget']
  };
  let prepared = false;
  vi.mocked(api.getConversation).mockResolvedValue(reply({...conversation, publicChatCommands: true}));
  vi.mocked(api.discoverChatOptions).mockImplementation(async request => reply({
    modelOptions: [model,
      ...(mode === 'text' && (request.includeUnpreparedModels || prepared) ? [prepared ? {...pro, budgetRefs: ready.budgetRefs} : pro] : [])],
    mediaOptions: mode === 'image' && (request.includeUnpreparedModels || prepared)
      ? [prepared ? {...media, budgetRefs: ready.budgetRefs} : media] : [],
  }));
  vi.mocked(modelUsage.getModelUsageChecks).mockRejectedValue(new Error('无分项检查数据'));
  vi.mocked(modelUsage.getModelUsagePreparation).mockImplementation(async () => prepared ? ready : preparable);
  vi.mocked(modelUsage.prepareModelUsage).mockImplementation(async () => {
    prepared = true;
    return {
      operationId: 'budget-operation',
      status: 1,
      delivery: 0,
      value: ready,
      resultVersion: 0,
      acceptedAt: 'now',
      completedAt: 'now'
    };
  });
  app();
  await chooseConversation();
  const composer = screen.getByRole('combobox', {name: '当前发送模型'});
  expect(modelUsage.prepareModelUsage).not.toHaveBeenCalled();
  await waitFor(() => expect(composer).not.toBeDisabled());
  fireEvent.mouseDown(composer);
  const option = await screen.findByText(chosen.displayName, {selector: '.ai-model-option .ai-choice-text'});
  const discoveryReads = vi.mocked(api.discoverChatOptions).mock.calls.length;
  expect(modelUsage.prepareModelUsage).not.toHaveBeenCalled();
  if (mode === 'image') {
    expect(within(option.closest('.ai-model-option') as HTMLElement).getByText('生图')).toBeInTheDocument();
  }
  fireEvent.click(option);
  await waitFor(() => expect(modelUsage.prepareModelUsage).toHaveBeenCalledExactlyOnceWith(
    {scope, resourceId: chosen.resourceId, binding: chosen.binding}, expect.any(String)));
  if (mode === 'image') {
    await screen.findByPlaceholderText('描述你想生成的图片');
    await waitFor(() => expect(vi.mocked(api.discoverChatOptions).mock.calls.length).toBeGreaterThan(discoveryReads));
    await waitFor(() => expect(composer).not.toBeDisabled());
    expect(screen.queryByRole('combobox', {name: '聊天方式'})).not.toBeInTheDocument();
    expect(screen.queryByRole('button', {name: '准备此模型用于聊天'})).not.toBeInTheDocument();
    expect(screen.queryByRole('button', {name: '工具使用方式'})).not.toBeInTheDocument();
    fireEvent.mouseDown(composer);
    fireEvent.click(await screen.findByText(model.displayName, {selector: '.ai-model-option .ai-choice-text'}));
    await screen.findByPlaceholderText('输入问题，Enter 发送，Shift+Enter 换行');
    expect(modelUsage.prepareModelUsage).toHaveBeenCalledOnce();
    return;
  }
  const form = within(await screen.findByRole('form', {name: messages['app.aiChat.configuration']}));
  await waitFor(() => expect(form.getByRole('textbox', {name: messages['app.aiChat.field.budgetRef']})).toHaveValue('pro-budget'));
  await waitFor(() => expect(within(composer.closest('.ant-select') as HTMLElement).getByText(pro.displayName)).toBeInTheDocument());
});


function app() {
  return render(<><WorkspaceQuickSelect userId={state.userId}/><ChatPage/></>);
}

async function selectFromHeader(name: string) {
  fireEvent.click(screen.getAllByLabelText('选择工作空间')[0]);
  const target = await screen.findByRole('menuitem', {name});
  await waitFor(() => expect(target).not.toHaveAttribute('aria-disabled', 'true'));
  fireEvent.click(target);
}

it('protects unapplied chat configuration when selecting a space from the global header', async () => {
  app();
  await chooseConversation();
  await waitFor(() => expect(screen.getByLabelText('最大输出 Token')).toHaveValue('4096'));
  fireEvent.change(screen.getByLabelText('最大输出 Token'), {target: {value: '2048'}});
  await selectFromHeader('空间B');
  await screen.findByText('有未应用配置');
  expect(platform.getWorkspace).not.toHaveBeenCalledWith(otherScope, expect.anything());
  fireEvent.click(screen.getByRole('button', {name: '留在当前会话'}));
  expect(screen.getAllByLabelText('选择工作空间')[0]).toHaveTextContent('空间A');
  expect(screen.getByLabelText('最大输出 Token')).toHaveValue('2048');
});
it('isolates scope, drafts and uncertain writes when switching away and back through the header', async () => {
  vi.mocked(api.discoverChatOptions).mockImplementation(async request => reply({modelOptions: request.scope.workspaceId === scope.workspaceId ? [model] : []}));
  vi.mocked(api.queryConversationWindow).mockImplementation(async request => windowReply(request.scope.workspaceId === scope.workspaceId ? [conversation] : []));
  app();
  await chooseConversation();
  fireEvent.change(screen.getByLabelText('输入问题'), {target: {value: '原空间问题'}});
  await waitFor(() => expect(screen.getByRole('button', {name: '发送'})).toBeEnabled());
  fireEvent.click(screen.getByRole('button', {name: '发送'}));
  await screen.findByText('重试确认原提交');
  const original = vi.mocked(api.turnsForChat).mock.calls[0].slice(0, 2);
  fireEvent.change(screen.getByLabelText('输入问题'), {target: {value: '下一条草稿'}});
  await selectFromHeader('空间B');
  await waitFor(() => expect(screen.getAllByLabelText('选择工作空间')[0]).toHaveTextContent('空间B'));
  await screen.findByText('此空间尚无可用 AI 模型或兼容预算。');
  expect(screen.queryByLabelText('输入问题')).not.toBeInTheDocument();
  expect(api.turnsForChat).toHaveBeenCalledTimes(1);
  expect(api.discoverChatOptions).toHaveBeenCalledWith({
    scope: otherScope,
    includeUnpreparedModels: true
  }, expect.anything());
  await selectFromHeader('空间A');
  await screen.findByText('重试确认原提交');
  expect(screen.getByLabelText('输入问题')).toHaveValue('下一条草稿');
  fireEvent.click(screen.getByText('重试确认原提交'));
  await waitFor(() => expect(api.turnsForChat).toHaveBeenCalledTimes(2));
  expect(vi.mocked(api.turnsForChat).mock.calls[1].slice(0, 2)).toEqual(original);
});

it('uses the unified scope for discovery, conversations, history, budgets and submissions', async () => {
  writeValue(workspaceStorageKey(state.userId, 'currentWorkspace'), otherScope);
  app();
  await chooseConversation();
  fireEvent.change(screen.getByLabelText('输入问题'), {target: {value: '目标空间的问题'}});
  await waitFor(() => expect(screen.getByRole('button', {name: '发送'})).toBeEnabled());
  fireEvent.click(screen.getByRole('button', {name: '发送'}));
  await screen.findByText('重试确认原提交');
  for (const method of [api.discoverChatOptions, api.queryConversationWindow, api.getConversation, api.queryTurnsOfConversation, api.getBudget, api.turnsForChat]) {
    expect(method).toHaveBeenCalled();
    for (const [request] of vi.mocked(method).mock.calls) expect(request.scope).toEqual(otherScope);
  }
});

it('keeps the explicit FIXED connection after a failed public selection and clears it only after a successful selection', async () => {
  const fixedScope = {tenantId: 'fixed-tenant', workspaceId: 'fixed-space'};
  writeValue(`arte.ai.fixedScope.v1.${encodeURIComponent(JSON.stringify([state.userId]))}`, fixedScope);
  const loadWorkspace = vi.mocked(platform.getWorkspace).getMockImplementation()!;
  vi.mocked(platform.getWorkspace).mockImplementation(async selected => {
    if (selected.workspaceId === otherScope.workspaceId) throw new api.AiApiError(403, {desc: '目标空间已不可访问'});
    return loadWorkspace(selected);
  });
  app();
  await chooseConversation();
  await screen.findByText('当前使用手动指定的已有 AI scope');
  expect(vi.mocked(api.discoverChatOptions).mock.calls.every(([request]) => request.scope.workspaceId === fixedScope.workspaceId)).toBe(true);
  await selectFromHeader('空间B');
  expect((await screen.findAllByText('目标空间已不可访问')).some(element => !element.closest('[hidden]'))).toBe(true);
  expect(screen.getByText('当前使用手动指定的已有 AI scope')).toBeInTheDocument();
  expect(screen.getAllByLabelText('选择工作空间')[0]).toHaveTextContent('空间A');
  vi.mocked(platform.getWorkspace).mockImplementation(loadWorkspace);
  await selectFromHeader('空间B');
  await waitFor(() => expect(screen.queryByText('当前使用手动指定的已有 AI scope')).not.toBeInTheDocument());
  await waitFor(() => expect(api.discoverChatOptions).toHaveBeenLastCalledWith({
    scope: otherScope,
    includeUnpreparedModels: true
  }, expect.anything()));
  expect(api.turnsForChat).not.toHaveBeenCalled();
});

it('restores the current space, original pending request and independent draft without resubmitting on remount', async () => {
  app();
  await chooseConversation();
  fireEvent.change(screen.getByLabelText('输入问题'), {target: {value: '原问题'}});
  await waitFor(() => expect(screen.getByRole('button', {name: '发送'})).toBeEnabled());
  fireEvent.click(screen.getByRole('button', {name: '发送'}));
  await screen.findByText('重试确认原提交');
  const original = vi.mocked(api.turnsForChat).mock.calls[0].slice(0, 2);
  fireEvent.change(screen.getByLabelText('输入问题'), {target: {value: '刷新后保留的新草稿'}});
  cleanup();
  app();
  await screen.findByText('重试确认原提交');
  expect(screen.getAllByLabelText('选择工作空间')[0]).toHaveTextContent('空间A');
  expect(screen.getByLabelText('输入问题')).toHaveValue('刷新后保留的新草稿');
  expect(api.turnsForChat).toHaveBeenCalledTimes(1);
  fireEvent.click(screen.getByText('重试确认原提交'));
  await waitFor(() => expect(api.turnsForChat).toHaveBeenCalledTimes(2));
  expect(vi.mocked(api.turnsForChat).mock.calls[1].slice(0, 2)).toEqual(original);
});

it('returns to chat with the space selected in another module and keeps the old chat draft isolated', async () => {
  vi.mocked(api.queryConversationWindow).mockImplementation(async request => windowReply(request.scope.workspaceId === scope.workspaceId ? [conversation] : []));
  const renderModule = (chat: boolean) => <><WorkspaceQuickSelect userId={state.userId}/>{chat ? <ChatPage/> :
    <main>其他模块</main>}</>;
  const view = render(renderModule(true));
  await chooseConversation();
  fireEvent.change(screen.getByLabelText('输入问题'), {target: {value: '空间A的草稿'}});
  view.rerender(renderModule(false));
  await selectFromHeader('空间B');
  await waitFor(() => expect(screen.getAllByLabelText('选择工作空间')[0]).toHaveTextContent('空间B'));
  view.rerender(renderModule(true));
  await waitFor(() => expect(api.queryConversationWindow).toHaveBeenLastCalledWith(expect.objectContaining({scope: otherScope}), expect.anything()));
  expect(screen.queryByLabelText('输入问题')).not.toBeInTheDocument();
  await selectFromHeader('空间A');
  await waitFor(() => expect(screen.getByLabelText('输入问题')).toHaveValue('空间A的草稿'));
});

it('ignores another tab changing startup, recent scope or cached configuration', async () => {
  app();
  await chooseConversation();
  fireEvent.change(screen.getByLabelText('输入问题'), {target: {value: '本标签草稿'}});
  vi.mocked(platform.getWorkspacePreference).mockResolvedValue(reply({
    defaultScope: scope,
    startupScope: otherScope,
    lastScope: otherScope,
    favorites: [],
    version: 2
  }));
  act(() => window.dispatchEvent(new StorageEvent('storage', {
    key: workspaceStorageKey(state.userId, 'currentWorkspace'),
    newValue: JSON.stringify(otherScope)
  })));
  act(() => window.dispatchEvent(new StorageEvent('storage', {
    key: storageKey({
      userId: state.userId,
      scope
    }, 'recentConfiguration'), newValue: '{}'
  })));
  await screen.findByText('另一标签页更新了配置偏好，请刷新目录并重新校验；当前选择和原操作保持不变。');
  expect(screen.getAllByLabelText('选择工作空间')[0]).toHaveTextContent('空间A');
  expect(screen.getByLabelText('输入问题')).toHaveValue('本标签草稿');
  expect(vi.mocked(api.discoverChatOptions).mock.calls.every(([request]) => request.scope.workspaceId === scope.workspaceId)).toBe(true);
  expect(api.turnsForChat).not.toHaveBeenCalled();
});

it('never sends AI requests to an inaccessible startup preference before falling back to the default space', async () => {
  vi.mocked(platform.getWorkspacePreference).mockResolvedValue(reply({
    defaultScope: scope,
    startupScope: otherScope,
    lastScope: otherScope,
    favorites: [],
    version: 1
  }));
  vi.mocked(platform.getWorkspace).mockImplementation(async selected => {
    if (selected.workspaceId === otherScope.workspaceId) throw new api.AiApiError(404, {code: 'PLATFORM_NOT_FOUND'});
    return reply({scope: selected, name: '空间A', state: 0, currentRole: 0, version: 1});
  });
  app();
  await chooseConversation();
  expect(platform.getWorkspace).toHaveBeenCalledWith(otherScope, expect.anything());
  for (const method of [api.discoverChatOptions, api.queryConversationWindow, api.getConversation, api.queryTurnsOfConversation, api.getBudget]) {
    for (const [request] of vi.mocked(method).mock.calls) expect(request.scope).toEqual(scope);
  }
  fireEvent.click(screen.getAllByLabelText('选择工作空间')[0]);
  expect((await screen.findAllByText('原空间已不可访问，已回到个人默认空间。')).some(element => !element.closest('[hidden]'))).toBe(true);
});

it('shows FIXED authorization denial without borrowing models or budgets from the previous space', async () => {
  vi.mocked(api.discoverChatOptions).mockImplementation(async request => {
    if (request.scope.workspaceId === otherScope.workspaceId) throw new api.AiApiError(403, {code: '205001'});
    return reply({modelOptions: [model]});
  });
  app();
  await chooseConversation();
  await waitFor(() => expect(api.getBudget).toHaveBeenCalled());
  await selectFromHeader('空间B');
  await screen.findByText('当前账号暂无此空间的 AI 使用权限');
  await chooseConversation();
  fireEvent.change(screen.getByLabelText('输入问题'), {target: {value: '没有授权时不能发送'}});
  expect(screen.getByRole('button', {name: '发送'})).toBeDisabled();
  expect(vi.mocked(api.getBudget).mock.calls.every(([request]) => request.scope.workspaceId === scope.workspaceId)).toBe(true);
  expect(api.turnsForChat).not.toHaveBeenCalled();
  expect(screen.getByRole('combobox', {name: '当前发送模型'})).toHaveValue('');
});

it.each(['resolve', 'reject'])('aborts old model and conversation reads and ignores their late %s after switching', async outcome => {
  let finishModels!: () => void;
  let finishList!: () => void;
  vi.mocked(api.discoverChatOptions).mockImplementation(request => request.scope.workspaceId === scope.workspaceId
    ? new Promise((resolve, reject) => {
      finishModels = () => outcome === 'resolve' ? resolve(reply({modelOptions: [model]})) : reject(new api.AiApiError(403, {code: '205001'}));
    })
    : Promise.resolve(reply({modelOptions: []})));
  vi.mocked(api.queryConversationWindow).mockImplementation(request => request.scope.workspaceId === scope.workspaceId
    ? new Promise((resolve, reject) => {
      finishList = () => outcome === 'resolve' ? resolve(windowReply([conversation])) : reject(new api.AiApiError(403, {code: '205001'}));
    })
    : Promise.resolve(windowReply()));
  app();
  await waitFor(() => expect(finishModels).toBeTypeOf('function'));
  const modelSignal = vi.mocked(api.discoverChatOptions).mock.calls[0][1]?.signal;
  const listSignal = vi.mocked(api.queryConversationWindow).mock.calls[0][1]?.signal;
  await selectFromHeader('空间B');
  await screen.findByText('此空间尚无可用 AI 模型或兼容预算。');
  expect(modelSignal?.aborted).toBe(true);
  expect(listSignal?.aborted).toBe(true);
  await act(async () => {
    finishModels();
    finishList();
  });
  expect(screen.getAllByLabelText('选择工作空间')[0]).toHaveTextContent('空间B');
  expect(screen.queryByText('我的会话')).not.toBeInTheDocument();
  expect(screen.queryByText('当前账号暂无此空间的 AI 使用权限')).not.toBeInTheDocument();
  expect(api.getBudget).not.toHaveBeenCalled();
  expect(api.turnsForChat).not.toHaveBeenCalled();
});

it('aborts the old history and budget reads even when the target space has the same conversation ID', async () => {
  let finishHistory!: () => void;
  const finishBudgets: (() => void)[] = [];
  vi.mocked(api.discoverChatOptions).mockImplementation(async request => reply({modelOptions: request.scope.workspaceId === scope.workspaceId ? [model] : []}));
  const oldTurn: api.ConversationTurnResponse = {
    turnId: 'old-turn',
    conversationId: conversation.conversationId,
    sequence: 1,
    parentTurnId: null,
    supersedesTurnId: null,
    userMessage: {
      messageId: 'old-message',
      role: 'USER',
      content: [{text: '只属于空间A的历史'}],
      toolCalls: [],
      toolCallId: null
    },
    invocationIds: [],
    selectedInvocationId: null,
    version: 1,
    createdAt: 'now',
    updatedAt: 'now',
  };
  vi.mocked(api.queryTurnsOfConversation).mockImplementation(request => request.scope.workspaceId === scope.workspaceId
    ? new Promise(resolve => {
      finishHistory = () => resolve(page([oldTurn]));
    }) : Promise.resolve(page()));
  vi.mocked(api.getBudget).mockImplementation(() => new Promise(resolve => {
    finishBudgets.push(() => resolve(reply({
      budgetRef: 'budget',
      accountRef: {tenantId: 'tenant', type: 'budget-account' as const, resourceId: 'budget'},
      reconciliationHandling: {status: 'UNASSIGNED' as const, responsible: null},
      currency: 'CNY',
      limit: '999',
      held: '0',
      charged: '0',
      available: '999',
      rateVersion: {type: 'rate', id: 'rate', version: 'v1'}, version: 1,
    })));
  }));
  app();
  await chooseConversation();
  await waitFor(() => expect(finishHistory).toBeTypeOf('function'));
  await waitFor(() => expect(finishBudgets.length).toBeGreaterThan(0));
  const historySignal = vi.mocked(api.queryTurnsOfConversation).mock.calls[0][1]?.signal;
  const budgetSignals = vi.mocked(api.getBudget).mock.calls.map(([, options]) => options?.signal);
  await selectFromHeader('空间B');
  await screen.findByText('此空间尚无可用 AI 模型或兼容预算。');
  await chooseConversation();
  await waitFor(() => expect(api.queryTurnsOfConversation).toHaveBeenLastCalledWith(expect.objectContaining({scope: otherScope}), expect.anything()));
  expect(historySignal?.aborted).toBe(true);
  expect(budgetSignals.every(signal => signal?.aborted)).toBe(true);
  await act(async () => {
    finishHistory();
    finishBudgets.forEach(finish => finish());
  });
  expect(screen.queryByText('只属于空间A的历史')).not.toBeInTheDocument();
  expect(screen.queryByText(/999/)).not.toBeInTheDocument();
  expect(screen.getByRole('button', {name: '发送'})).toBeDisabled();
  expect(api.turnsForChat).not.toHaveBeenCalled();
});

it('cancels the old invocation observer on switching and resumes only the original scope on returning', async () => {
  vi.mocked(api.queryConversationWindow).mockImplementation(async request => windowReply(request.scope.workspaceId === scope.workspaceId ? [conversation] : []));
  vi.mocked(api.turnsForChat).mockResolvedValue({
    ...reply({
      invocationId: 'accepted-in-A', conversationId: conversation.conversationId,
      kind: 'INVOCATION', acceptedAt: 'now'
    }), httpStatus: 202
  });
  vi.mocked(api.getInvocationStatus).mockResolvedValue(reply({
    blocksConversation: false,
    invocationId: 'accepted-in-A',
    kind: 'GENERATION',
    conversation: {conversationId: conversation.conversationId, conversationVersion: 0, turnId: 'turn'},
    state: 'RUNNING',
    version: 1,
    budgetState: 'RESERVED', activeAttemptId: 'attempt', resultAvailable: false, partial: null, error: null,
    acceptedAt: 'now', updatedAt: 'now',
  }));
  app();
  await chooseConversation();
  fireEvent.change(screen.getByLabelText('输入问题'), {target: {value: '开始旧空间的调用'}});
  await waitFor(() => expect(screen.getByRole('button', {name: '发送'})).toBeEnabled());
  fireEvent.click(screen.getByRole('button', {name: '发送'}));
  await waitFor(() => expect(api.watchInvocation).toHaveBeenCalled());
  const observer = vi.mocked(api.watchInvocation).mock.calls[0];
  expect(observer[0]).toEqual(expect.objectContaining({scope, invocationId: 'accepted-in-A'}));
  await selectFromHeader('空间B');
  await waitFor(() => expect(screen.getAllByLabelText('选择工作空间')[0]).toHaveTextContent('空间B'));
  expect(observer[2]?.signal?.aborted).toBe(true);
  expect(api.turnsForChat).toHaveBeenCalledTimes(1);
  await selectFromHeader('空间A');
  await waitFor(() => expect(api.watchInvocation).toHaveBeenCalledTimes(2));
  expect(vi.mocked(api.watchInvocation).mock.calls[1][0]).toEqual(expect.objectContaining({
    scope,
    invocationId: 'accepted-in-A'
  }));
  expect(api.turnsForChat).toHaveBeenCalledTimes(1);
});

it('opens the real workspace picker from a denied AI state and recovers in another authorized space', async () => {
  vi.mocked(api.discoverChatOptions).mockImplementation(async request => {
    if (request.scope.workspaceId === scope.workspaceId) throw new api.AiApiError(403, {code: '200000', desc: '失败'});
    return reply({modelOptions: [model]});
  });
  vi.mocked(api.queryConversationWindow).mockImplementation(async request => {
    if (request.scope.workspaceId === scope.workspaceId) throw new api.AiApiError(403, {code: '200000', desc: '失败'});
    return windowReply([conversation]);
  });
  app();
  await screen.findByText('此空间的 AI 功能暂不可用');
  fireEvent.click(screen.getByRole('button', {name: '切换工作空间'}));
  fireEvent.click(await screen.findByRole('menuitem', {name: '空间B'}));
  await screen.findByRole('button', {name: '打开会话：我的会话'});
  expect(screen.queryByText('此空间的 AI 功能暂不可用')).not.toBeInTheDocument();
  expect(screen.getByRole('button', {name: '新建会话'})).toBeEnabled();
  expect(api.queryConversationWindow).toHaveBeenLastCalledWith(expect.objectContaining({scope: otherScope}), expect.anything());
  expect(api.turnsForChat).not.toHaveBeenCalled();
});

it('keeps workspace details separate from the quick selector and offers no management menu', async () => {
  render(<ChatPage/>);
  await chooseConversation();
  const reads = vi.mocked(api.queryConversationWindow).mock.calls.length;
  fireEvent.change(screen.getByLabelText('输入问题'), {target: {value: '空间详情草稿'}});
  fireEvent.click(screen.getByRole('button', {name: '选择工作空间'}));
  expect(await screen.findByRole('menuitem', {name: '空间B'})).toBeInTheDocument();
  expect(screen.queryByRole('menuitem', {name: '管理工作空间'})).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '选择工作空间'}));
  fireEvent.click(screen.getByRole('tab', {name: '工作空间'}));
  expect(await screen.findByLabelText('工作空间详情表单')).toBeVisible();
  expect(screen.queryByRole('region', {name: '工作空间管理'})).not.toBeInTheDocument();
  expect(api.queryConversationWindow).toHaveBeenCalledTimes(reads);
  expect(screen.getByLabelText('输入问题')).toHaveValue('空间详情草稿');
  expect(document.querySelector('.ant-drawer-open')).toBeNull();
});


it('reveals a failed quick workspace selection beside the selector while retaining the current chat', async () => {
  render(<ChatPage/>);
  await chooseConversation();
  const reads = vi.mocked(api.queryConversationWindow).mock.calls.length;
  const composer = screen.getByLabelText('输入问题');
  fireEvent.change(composer, {target: {value: '切换失败不能丢稿'}});
  vi.mocked(platform.getWorkspace).mockRejectedValueOnce(new Error('空间详情暂时无法读取'));
  fireEvent.click(screen.getByRole('button', {name: '选择工作空间'}));
  fireEvent.click(await screen.findByRole('menuitem', {name: '空间B'}));
  expect(await screen.findByText('空间详情暂时无法读取')).toBeVisible();
  expect(screen.getByLabelText('输入问题')).toBe(composer);
  expect(composer).toHaveValue('切换失败不能丢稿');
  expect(api.queryConversationWindow).toHaveBeenCalledTimes(reads);
});

it('opens the same article conversation and rechecks the origin before returning', async () => {
  const linked = {...conversation, conversationId: 'article-conversation'};
  vi.mocked(api.getConversation).mockResolvedValue(reply(linked));
  vi.mocked(api.queryConversationWindow).mockResolvedValue(windowReply([linked]));
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({
    link: {
      conversationId: linked.conversationId,
      target: {scope: otherScope, articleId: 'article'},
      title: '关联文章',
      chatProfile: null,
    }
  }));
  window.history.replaceState(null, '', `/AI/Chat?${new URLSearchParams({articleConversation: linked.conversationId, ...otherScope})}`);
  render(<ChatPage/>);
  const back = await screen.findByRole('button', {name: '返回文章 · 关联文章'});
  expect(api.getConversation).toHaveBeenCalledWith({
    scope: otherScope,
    conversationId: linked.conversationId
  }, expect.any(Object));
  expect(api.turnsForChat).not.toHaveBeenCalled();
  expect(platform.updateWorkspacePreference).not.toHaveBeenCalled();
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link: null}));
  fireEvent.click(back);
  await waitFor(() => expect(screen.queryByRole('button', {name: '返回文章 · 关联文章'})).toBeNull());
  expect(history.push).not.toHaveBeenCalled();
});
