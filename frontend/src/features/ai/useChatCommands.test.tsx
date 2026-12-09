import {act, renderHook, waitFor} from '@testing-library/react';
import {beforeEach, describe, expect, it, vi} from 'vitest';
import * as api from '@/services/arte-ai/chatCommands';
import {AiApiError} from '@/services/arte-ai/request';
import {useChatComposerDraft} from './chatComposerDraft';
import {readValue, storageKey} from './storage';
import {useChatCommands} from './useChatCommands';

vi.mock('@/services/arte-ai/chatCommands', () => ({
  CHAT_DEFAULTS_CHANGED: 'arte-ai-chat-defaults-changed',
  closeChatCommand: vi.fn(),
  continueChatCommand: vi.fn(),
  getChatCommandStatus: vi.fn(),
  getChatDefaults: vi.fn(),
  getRecentChatCommands: vi.fn(),
  preflightChat: vi.fn(),
  sendChatCommand: vi.fn(),
}));
vi.mock('@/services/arte-ai/request', async importOriginal => ({
  ...await importOriginal<typeof import('@/services/arte-ai/request')>(),
  currentAiCredential: () => 'test-credential',
}));

const context = {userId: 'user', scope: {tenantId: 'tenant', workspaceId: 'workspace'}};
const conversationId = 'conversation';
const intent: Omit<api.ChatCommandIntent, 'defaultsVersion'> = {
  conversationId, conversationVersion: 1, text: 'first',
  binding: {type: 'binding', id: 'model', version: '1'},
  capability: {type: 'capability', id: 'chat', version: '1'},
  modelBudgetRef: 'budget', maxInputTokens: 2048, generation: {maxOutputTokens: 1024, stopSequences: []},
  timeoutSeconds: 60, assistant: {mode: 'INHERIT', values: []}, tools: {mode: 'NONE', values: []},
  resources: [{resourceType: 'article', resourceId: 'article', version: '1'}], historyMode: 'EXCLUDE_MANAGED',
};
const settings = {assistant: null, tools: []};
const preview: api.ChatPreview = {
  confirmation: 'ticket', effective: settings, kind: 'INVOCATION', fees: [], accountRefs: ['budget'],
  inputTokens: 20, maxInputTokens: 2048, maxOutputTokens: 1024, expiresAt: '2099-01-01T00:00:00Z',
  canRemember: true, canReuse: false, historyTurnIds: [], materials: null,
};
const key = storageKey(context, 'public-chat-send', conversationId);
const accepted = (operationKey: string, kind: 'INVOCATION' | 'RUN' = 'INVOCATION'): Extract<api.ChatSendReceipt, {
  state: 'ACCEPTED'
}> =>
  ({
    conversationId, operationKey, state: 'ACCEPTED', kind, deadline: '2099-01-01T00:00:00Z',
    acceptedAt: '2026-11-14T10:00:00Z', turnId: 'turn', executionId: 'execution'
  });
const pending = (operationKey: string, deadline = '2099-01-01T00:00:00Z'): api.ChatSendReceipt =>
  ({conversationId, operationKey, state: 'PENDING', kind: 'RUN', deadline});

async function mount(workArea: string, onAccepted = vi.fn(), initialText = 'first') {
  const h = renderHook(({identity}: { identity: string }) => {
    const draft = useChatComposerDraft(context, conversationId, workArea, [], initialText);
    const command = useChatCommands(context, conversationId, workArea, true, draft.draft.revision, identity, (receipt, revision, immediate, media) => {
      if (revision) draft.syncAccepted(revision);
      if (media) {
        onAccepted(receipt, revision, immediate, media);
      } else {
        onAccepted(receipt, revision, immediate);
      }
    }, vi.fn());
    return {draft, command};
  }, {initialProps: {identity: 'before'}});
  await waitFor(() => expect(h.result.current.command.ready).toBe(true));
  return {...h, onAccepted};
}

async function start(h: Awaited<ReturnType<typeof mount>>) {
  await act(async () => {
    expect(h.result.current.draft.persist()).toBe(true);
    await h.result.current.command.start(intent, h.result.current.draft.draft.revision);
  });
}

beforeEach(() => {
  vi.resetAllMocks();
  sessionStorage.clear();
  vi.mocked(api.getChatDefaults).mockResolvedValue({version: 3, settings});
  vi.mocked(api.getChatCommandStatus).mockResolvedValue(null);
  vi.mocked(api.getRecentChatCommands).mockResolvedValue([]);
  vi.mocked(api.preflightChat).mockResolvedValue(preview);
});

describe('public chat commands', () => {
  it('requires a fresh one-time confirmation for regeneration and preserves the text draft', async () => {
    const panel = await mount('chat', vi.fn(), '待发送的文字');
    vi.mocked(api.preflightChat).mockResolvedValue({...preview, requiresImageConfirmation: true});
    vi.mocked(api.sendChatCommand).mockImplementation(async (_, operationKey) => accepted(operationKey));
    const regenerate = {
      mode: 'REGENERATE' as const,
      conversationId,
      conversationVersion: 1,
      originalInvocationId: 'original'
    };
    await act(async () => {
      expect(panel.result.current.draft.persist()).toBe(true);
      const revision = panel.result.current.draft.draft.revision;
      await panel.result.current.command.start(regenerate, revision, async () => false);
      expect(api.sendChatCommand).not.toHaveBeenCalled();
      await panel.result.current.command.start(regenerate, revision, async () => true);
    });
    expect(api.sendChatCommand).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      intent: {...regenerate, defaultsVersion: 3}, confirmation: preview.confirmation, mode: 'ONCE',
    }), expect.any(String), expect.anything());
    expect(panel.onAccepted).toHaveBeenCalledWith(expect.anything(), undefined, true, true);
    expect(panel.result.current.draft.draft.text).toBe('待发送的文字');
  });

  it('registers a pure-image message only after the user confirms its fee', async () => {
    const panel = await mount('chat', vi.fn(), '');
    const image = {type: 'IMAGE' as const, source: {kind: 'DRAFT' as const, draftId: 'draft', version: 1}};
    const vision = {...intent, text: undefined, content: [image]};
    const quote = {...preview, requiresImageConfirmation: true, fees: [{currency: 'USD', amount: '0.05'}]};
    vi.mocked(api.preflightChat).mockResolvedValue(quote);
    vi.mocked(api.sendChatCommand).mockImplementation(async (_, operationKey) => accepted(operationKey));
    const confirm = vi.fn().mockResolvedValueOnce(false).mockResolvedValueOnce(true);
    await act(async () => {
      await panel.result.current.command.start(vision, panel.result.current.draft.draft.revision, confirm);
    });
    expect(confirm).toHaveBeenCalledWith(quote);
    expect(api.sendChatCommand).not.toHaveBeenCalled();
    expect(readValue(key).value).toBeNull();
    await act(async () => {
      await panel.result.current.command.start(vision, panel.result.current.draft.draft.revision, confirm);
    });
    expect(api.sendChatCommand).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      intent: expect.objectContaining({content: [image]}), confirmation: quote.confirmation, mode: 'ONCE',
    }), expect.any(String), expect.anything());
  });

  it('uses one-time consent for a document-only message and preserves its version in the send', async () => {
    const panel = await mount('chat', vi.fn(), '');
    const resource = {resourceType: 'chat-document', resourceId: 'word', version: '1', rangeRef: 'chat'};
    const request = {...intent, text: '', resources: [resource]};
    const quote = {...preview, requiresDocumentConfirmation: true};
    vi.mocked(api.preflightChat).mockResolvedValue(quote);
    vi.mocked(api.sendChatCommand).mockImplementation(async (_, operationKey) => accepted(operationKey));
    const consent = vi.fn().mockResolvedValueOnce(false).mockResolvedValueOnce(true);
    await act(async () => {
      await panel.result.current.command.start(request, panel.result.current.draft.draft.revision, consent);
    });
    expect(consent).toHaveBeenCalledWith(quote);
    expect(api.sendChatCommand).not.toHaveBeenCalled();
    await act(async () => {
      await panel.result.current.command.start(request, panel.result.current.draft.draft.revision, consent);
    });
    expect(api.sendChatCommand).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      intent: expect.objectContaining({text: '', resources: [resource]}), confirmation: quote.confirmation, mode: 'ONCE',
    }), expect.any(String), expect.anything());
  });

  it('uses fresh defaults and sends with a durable original key on the same action', async () => {
    const panel = await mount('chat');
    vi.mocked(api.getChatDefaults).mockResolvedValue({version: 4, settings});
    vi.mocked(api.sendChatCommand).mockImplementation(async (request, operationKey) => {
      expect(readValue<{ key: string; request: api.ChatSendRequest }>(key).value).toMatchObject({
        key: operationKey,
        request
      });
      return accepted(operationKey);
    });
    await start(panel);
    const versioned = {...intent, defaultsVersion: 4};
    expect(api.preflightChat).toHaveBeenCalledWith({scope: context.scope, intent: versioned}, expect.anything());
    expect(api.sendChatCommand).toHaveBeenCalledExactlyOnceWith({
      scope: context.scope, intent: versioned, confirmation: preview.confirmation, mode: 'ONCE'
    }, expect.any(String), expect.anything());
    await waitFor(() => expect(panel.onAccepted).toHaveBeenCalledOnce());
    expect(panel.result.current.command.previews).toEqual({'INVOCATION:execution': preview});
    expect(panel.result.current.draft.draft.text).toBe('');
    expect(readValue(key).value).toBeNull();
  });

  it('sends on the first click while a focus refresh is still running', async () => {
    const panel = await mount('chat');
    let refreshSignal: AbortSignal | undefined;
    vi.mocked(api.getChatDefaults)
      .mockImplementationOnce((_, options) => new Promise((_resolve, reject) => {
        refreshSignal = options?.signal;
        refreshSignal?.addEventListener('abort', () => reject(refreshSignal?.reason), {once: true});
      }))
      .mockResolvedValue({version: 4, settings});
    vi.mocked(api.sendChatCommand).mockImplementation(async (_, operationKey) => accepted(operationKey));

    act(() => window.dispatchEvent(new Event('focus')));
    expect(refreshSignal).toBeDefined();
    expect(panel.result.current.command.busy).toBe(false);
    await start(panel);

    expect(refreshSignal?.aborted).toBe(true);
    expect(api.preflightChat).toHaveBeenCalledExactlyOnceWith({
      scope: context.scope, intent: {...intent, defaultsVersion: 4},
    }, expect.anything());
    expect(api.sendChatCommand).toHaveBeenCalledOnce();
    expect(panel.result.current.draft.draft.text).toBe('');
  });

  it('keeps a send failure visible after a successful focus refresh', async () => {
    const panel = await mount('chat');
    vi.mocked(api.preflightChat).mockRejectedValueOnce(new Error('connection lost'));
    await start(panel);
    const problem = panel.result.current.command.problem;
    expect(problem).toContain('预检');

    await act(async () => {
      window.dispatchEvent(new Event('focus'));
    });

    expect(panel.result.current.command.problem).toBe(problem);
    expect(panel.result.current.draft.draft.text).toBe('first');
  });

  it('associates a recovered run preview only with its accepted execution', async () => {
    const panel = await mount('chat');
    vi.mocked(api.sendChatCommand).mockRejectedValueOnce(new Error('connection lost'));
    await start(panel);
    const operationKey = vi.mocked(api.sendChatCommand).mock.calls[0][1];
    expect(panel.result.current.command.previews).toEqual({});
    vi.mocked(api.getChatCommandStatus).mockResolvedValue(accepted(operationKey, 'RUN'));
    await act(async () => {
      await panel.result.current.command.recover('check');
    });
    expect(panel.result.current.command.previews).toEqual({'TOOL_CHAT_RUN:execution': preview});
  });

  it('requires a new send when the applied model changes during preflight', async () => {
    const panel = await mount('chat');
    let resolvePlan!: (plan: api.ChatPreview) => void;
    const preflight = new Promise<api.ChatPreview>(resolve => {
      resolvePlan = resolve;
    });
    vi.mocked(api.preflightChat).mockReturnValueOnce(preflight);
    act(() => {
      void panel.result.current.command.start(intent, panel.result.current.draft.draft.revision);
    });
    await waitFor(() => expect(api.preflightChat).toHaveBeenCalledOnce());
    panel.rerender({identity: 'new applied model'});
    await act(async () => resolvePlan(preview));
    expect(panel.result.current.command.problem).toContain('请重新发送');
    expect(panel.result.current.draft.draft.text).toBe('first');
    expect(api.sendChatCommand).not.toHaveBeenCalled();
    vi.mocked(api.preflightChat).mockResolvedValue({...preview, canReuse: true});
    vi.mocked(api.sendChatCommand).mockImplementation(async (_, operationKey) => accepted(operationKey));
    await start(panel);
    expect(vi.mocked(api.sendChatCommand).mock.calls[0][0].mode).toBe('ONCE');
  });

  it('recovers a lost response in the other entry without restoring a draft', async () => {
    const chat = await mount('chat');
    vi.mocked(api.sendChatCommand).mockRejectedValueOnce(new Error('connection lost'));
    await start(chat);
    await waitFor(() => expect(chat.result.current.command.problem).toContain('核对'));
    const [original, operationKey] = vi.mocked(api.sendChatCommand).mock.calls[0];
    act(() => chat.result.current.draft.patch({text: 'next chat draft'}));
    chat.unmount();
    const article = await mount('article:1', vi.fn(), 'article draft');
    expect(article.result.current.command.unregistered).toBe(true);
    await act(async () => {
      await article.result.current.command.recover('check');
    });
    expect(api.sendChatCommand).toHaveBeenCalledTimes(1);
    vi.mocked(api.sendChatCommand).mockResolvedValueOnce(accepted(operationKey, 'RUN'));
    await act(async () => {
      await article.result.current.command.recover('continue');
    });
    expect(api.sendChatCommand).toHaveBeenLastCalledWith(original, operationKey, expect.anything());
    expect(article.onAccepted).toHaveBeenCalledWith(accepted(operationKey, 'RUN'), undefined, true);
    expect(article.result.current.command.previews).toEqual({});
    expect(article.result.current.draft.draft.text).toBe('article draft');
    const restored = await mount('chat', vi.fn(), '');
    expect(restored.result.current.draft.draft.text).toBe('');
  });

  it('clears only the original work area when another entry observes a matching accepted receipt', async () => {
    const chat = await mount('chat');
    vi.mocked(api.sendChatCommand).mockRejectedValueOnce(new Error('response lost'));
    await start(chat);
    await waitFor(() => expect(chat.result.current.command.problem).toContain('核对'));
    const [, operationKey] = vi.mocked(api.sendChatCommand).mock.calls[0];
    chat.unmount();
    vi.mocked(api.getChatCommandStatus).mockImplementation(async query => query.operationKey ? accepted(operationKey) : null);
    const article = await mount('article:1', vi.fn(), 'article draft');
    expect(article.result.current.draft.draft.text).toBe('article draft');
    expect(article.onAccepted).toHaveBeenCalledWith(accepted(operationKey), undefined, true);
    const restored = await mount('chat', vi.fn(), '');
    expect(restored.result.current.draft.draft.text).toBe('');
  });

  it('finds a registered foreign request and checks its exact key after the active slot disappears', async () => {
    const record = pending('foreign-key');
    vi.mocked(api.getChatCommandStatus).mockResolvedValue(record);
    const panel = await mount('article:1');
    expect(panel.result.current.command.pending).toEqual(record);
    vi.mocked(api.getChatCommandStatus).mockImplementation(async query => query.operationKey ? accepted('foreign-key', 'RUN') : null);
    await act(async () => {
      await panel.result.current.command.recover('check');
    });
    expect(api.getChatCommandStatus).toHaveBeenCalledWith({
      scope: context.scope,
      conversationId,
      operationKey: 'foreign-key'
    }, expect.anything());
    expect(panel.onAccepted).toHaveBeenCalledWith(accepted('foreign-key', 'RUN'), undefined, true);
    expect(panel.result.current.draft.draft.text).toBe('first');
  });

  it('refreshes history on a recent remote receipt without taking over the live observer', async () => {
    vi.mocked(api.getRecentChatCommands).mockResolvedValue([accepted('recent', 'RUN')]);
    const panel = await mount('article:1');
    expect(panel.onAccepted).toHaveBeenCalledWith(accepted('recent', 'RUN'), undefined, false);
    expect(panel.result.current.draft.draft.text).toBe('first');
  });

  it('uses the original registration for continuation and shows a definitive expiry or withdrawal', async () => {
    const record = pending('foreign-key');
    vi.mocked(api.getChatCommandStatus).mockResolvedValue(record);
    vi.mocked(api.continueChatCommand).mockResolvedValue(record);
    const panel = await mount('chat');
    await act(async () => {
      await panel.result.current.command.recover('continue');
    });
    expect(api.continueChatCommand).toHaveBeenCalledWith({
      scope: context.scope,
      conversationId,
      operationKey: 'foreign-key'
    }, expect.anything());
    expect(api.sendChatCommand).not.toHaveBeenCalled();
    const expired = pending('foreign-key', '2020-01-01T00:00:00Z');
    vi.mocked(api.getChatCommandStatus).mockResolvedValue(expired);
    vi.mocked(api.closeChatCommand).mockResolvedValue({
      ...expired,
      state: 'NOT_ACCEPTED',
      reason: 'AI_DEADLINE_EXCEEDED'
    });
    await act(async () => {
      await panel.result.current.command.recover('check');
    });
    expect(api.closeChatCommand).toHaveBeenCalledWith({
      scope: context.scope,
      conversationId,
      operationKey: 'foreign-key'
    }, 'reconcile', expect.anything());
    expect(panel.result.current.command.lastReceipt?.state).toBe('NOT_ACCEPTED');
    expect(panel.result.current.draft.draft.text).toBe('first');
  });

  it('keeps the text after a stale ticket and asks for a new preflight', async () => {
    const panel = await mount('chat');
    vi.mocked(api.sendChatCommand).mockRejectedValue(new AiApiError(409, {code: '205030'}));
    await start(panel);
    await waitFor(() => expect(panel.result.current.command.problem).toContain('再发起预检'));
    expect(panel.result.current.command.unregistered).toBe(false);
    expect(panel.result.current.draft.draft.text).toBe('first');
  });
});
