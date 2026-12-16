import {act, renderHook, waitFor} from '@testing-library/react';
import {beforeEach, describe, expect, it, vi} from 'vitest';
import type {ChatTestConfig} from '@/features/ai/config';
import {removeValue, storageKey, writeValue} from '@/features/ai/storage';
import {AiApiError} from '@/services/arte-ai/request';
import type {ArticleAiBase, ArticleAiProposal, ArticleAiSelection} from '@/services/arte-article/ai';
import {type QuickAiEntry, useArticleQuickAi} from './useArticleQuickAi';
import {observeQuickInvocation, quickResultText} from './articleQuickAi';

const mocks = vi.hoisted(() => ({
  discover: vi.fn(), tasks: vi.fn(), prepare: vi.fn(), submit: vi.fn(), proposal: vi.fn(), adopt: vi.fn(),
  snapshot: vi.fn(), watch: vi.fn(), cancel: vi.fn(), createChat: vi.fn(), conversation: vi.fn(), defaults: vi.fn(),
  preflight: vi.fn(), sendChat: vi.fn(), adoptionReceipt: vi.fn(),
}));
vi.mock('@/services/arte-ai', async original => ({
  ...await original<typeof import('@/services/arte-ai')>(), discoverChatOptions: mocks.discover,
  getInvocationSnapshot: mocks.snapshot, watchInvocation: mocks.watch, cancelInvocation: mocks.cancel,
  getConversation: mocks.conversation,
}));
vi.mock('@/services/arte-ai/chatCommands', async original => ({
  ...await original<typeof import('@/services/arte-ai/chatCommands')>(), getChatDefaults: mocks.defaults,
  preflightChat: mocks.preflight, sendChatCommand: mocks.sendChat,
}));
vi.mock('@/services/arte-article/ai', async original => ({
  ...await original<typeof import('@/services/arte-article/ai')>(), listArticleAiTasks: mocks.tasks,
  prepareArticleAi: mocks.prepare, submitArticleAi: mocks.submit, articleAiProposal: mocks.proposal,
  adoptArticleAi: mocks.adopt, createArticleChat: mocks.createChat, articleAdoptionReceipt: mocks.adoptionReceipt,
}));

const scope = {tenantId: 'test', workspaceId: 'writing'};
const target = {scope, articleId: 'doc'};
const context = {userId: 'editor', scope};
const base = {articleVersion: 4, revisionNo: 3};
const config: ChatTestConfig = {
  ...scope, capabilityId: 'generation', capabilityVersion: '1', bindingId: 'flash', bindingVersion: '2',
  budgetRef: 'personal', maxInputTokens: 2048, maxOutputTokens: 512, timeoutSeconds: 30,
  temperature: null, topP: null,
};
const entry: QuickAiEntry = {
  task: 'TRANSLATE', rect: {top: 30, left: 30}, selection: {material: 'RANGE', range: {nodeId: 'p', from: 1, to: 3}},
};
const value = (data: unknown) => ({body: {data}});
const successfulSnapshot = {
  status: {state: 'SUCCEEDED'}, result: {
    kind: 'GENERATION', result: {
      value: {
        complete: true, outputs: [{content: [{text: '回答'}]}],
      }
    }
  },
};

function mount(modelConfigured = true) {
  const synchronize = vi.fn(async (next: QuickAiEntry): Promise<ArticleAiSelection> => ({...next.selection, base}));
  const savedBase = vi.fn<() => ArticleAiBase | undefined>(() => base);
  const onAdopt = vi.fn(async () => {
  });
  const hook = renderHook(() => useArticleQuickAi({
    target, context, instance: 'instance', title: '测试文章', enabled: true,
    shared: true, synchronize, savedBase, onAdopt, onAdopting: vi.fn(),
  }));
  if (modelConfigured) act(() => hook.result.current.onModel(config, 'DeepSeek Flash'));
  return {...hook, savedBase, onAdopt, synchronize};
}

describe('文章正文 AI 快捷执行', () => {
  beforeEach(() => {
    vi.resetAllMocks();
    mocks.discover.mockResolvedValue(value({
      modelOptions: [{
        binding: {id: config.bindingId, version: config.bindingVersion},
        capability: {id: config.capabilityId, version: config.capabilityVersion}, budgetRefs: [config.budgetRef],
        displayName: 'DeepSeek Flash',
        contextWindowTokens: 8192,
        limits: {maxInputTokens: 4096, maxOutputTokens: 4096},
      }]
    }));
    mocks.tasks.mockResolvedValue(value(['TRANSLATE', 'WRITE_AT_CURSOR', 'INLINE_COMPLETE'].map(task => ({
      task, available: true,
    }))));
    mocks.prepare.mockResolvedValue(value({preparation: {prepareId: 'prepared'}}));
    mocks.submit.mockResolvedValue(value({key: 'operation', invocationId: 'invocation'}));
    mocks.watch.mockResolvedValue(undefined);
    mocks.snapshot.mockResolvedValue(successfulSnapshot);
    mocks.proposal.mockImplementation(async (): Promise<ReturnType<typeof value>> => value({
      invocationId: 'invocation', resultDigest: 'result', resultStatus: 'VALID', text: '结果',
      selection: mocks.submit.mock.lastCall?.[0].selection,
    } as ArticleAiProposal));
    mocks.adopt.mockResolvedValue(value({value: {invocationId: 'invocation'}}));
  });

  it('SSE 建连期间等终态事件，取得权威结果前只读取一次初始快照', async () => {
    vi.useFakeTimers();
    const controller = new AbortController();
    let terminal!: () => void;
    mocks.watch.mockImplementation((_query, onEvent, {onConnected, onReconciliationAvailable}) => {
      onConnected?.();
      onReconciliationAvailable?.();
      terminal = () => onEvent({kind: 'TERMINAL'});
      return new Promise<void>(() => {});
    });
    mocks.snapshot.mockResolvedValue({status: {state: 'RUNNING'}});
    const observed = observeQuickInvocation(scope, 'invocation', 'text', controller.signal, vi.fn());
    const settled = observed.catch(() => undefined);
    try {
      await vi.advanceTimersByTimeAsync(21000);
      expect(mocks.snapshot).toHaveBeenCalledTimes(1);
      mocks.snapshot.mockResolvedValue(successfulSnapshot);
      terminal();
      await expect(observed).resolves.toEqual(successfulSnapshot.result);
      expect(mocks.snapshot).toHaveBeenCalledTimes(2);
    } finally {
      controller.abort();
      await settled;
      vi.useRealTimers();
    }
  });

  it('由服务端补读的 SSE 断开后立即恢复快照查询', async () => {
    vi.useFakeTimers();
    const controller = new AbortController();
    let disconnect!: () => void;
    mocks.watch.mockImplementation((_query, _onEvent, {onConnected, onReconciliationAvailable}) => {
      onConnected?.();
      onReconciliationAvailable?.();
      return new Promise<void>(resolve => { disconnect = resolve; });
    });
    mocks.snapshot.mockResolvedValueOnce({status: {state: 'RUNNING'}});
    const observed = observeQuickInvocation(scope, 'invocation', 'text', controller.signal, vi.fn());
    const settled = observed.catch(() => undefined);
    try {
      await vi.advanceTimersByTimeAsync(100);
      disconnect();
      await vi.advanceTimersByTimeAsync(0);
      expect(mocks.snapshot).toHaveBeenCalledTimes(2);
      await expect(observed).resolves.toEqual(successfulSnapshot.result);
    } finally {
      controller.abort();
      await settled;
      vi.useRealTimers();
    }
  });

  it('旧版服务端没有补读能力标记时继续读取快照', async () => {
    vi.useFakeTimers();
    const controller = new AbortController();
    mocks.watch.mockImplementation((_query, _onEvent, {onConnected}) => {
      onConnected?.();
      return new Promise<void>(() => {});
    });
    mocks.snapshot.mockResolvedValueOnce({status: {state: 'RUNNING'}});
    const observed = observeQuickInvocation(scope, 'invocation', 'text', controller.signal);
    try {
      await vi.advanceTimersByTimeAsync(10000);
      await expect(observed).resolves.toEqual(successfulSnapshot.result);
      expect(mocks.snapshot).toHaveBeenCalledTimes(2);
    } finally {
      controller.abort();
      vi.useRealTimers();
    }
  });

  it('初始快照仍在读取时收到终态事件，旧快照返回后立即补读', async () => {
    vi.useFakeTimers();
    const controller = new AbortController();
    let terminal!: () => void;
    let finishSnapshot!: () => void;
    mocks.watch.mockImplementation((_query, onEvent, {onConnected}) => {
      onConnected?.();
      terminal = () => onEvent({kind: 'TERMINAL'});
      return new Promise<void>(() => {});
    });
    mocks.snapshot.mockImplementationOnce(() => new Promise(resolve => {
      finishSnapshot = () => resolve({status: {state: 'RUNNING'}});
    }));
    const observed = observeQuickInvocation(scope, 'invocation', 'text', controller.signal, vi.fn());
    const settled = observed.catch(() => undefined);
    try {
      await vi.advanceTimersByTimeAsync(0);
      terminal();
      finishSnapshot();
      await vi.advanceTimersByTimeAsync(0);
      expect(mocks.snapshot).toHaveBeenCalledTimes(2);
      await expect(observed).resolves.toEqual(successfulSnapshot.result);
    } finally {
      controller.abort();
      await settled;
      vi.useRealTimers();
    }
  });

  it('侧栏未打开时，从已保存配置恢复斜杠任务的模型名称', async () => {
    const key = storageKey(context, 'article-sidebar-chat-config', target.articleId);
    writeValue(key, config);
    try {
      const {result} = mount(false);
      act(() => result.current.open({...entry, task: 'WRITE_AT_CURSOR'}));
      await waitFor(() => expect(result.current.modelName).toBe('DeepSeek Flash'));
      expect(mocks.discover).toHaveBeenCalledExactlyOnceWith({
        scope,
        includeUnpreparedModels: true
      }, expect.any(Object));
      expect(mocks.prepare).not.toHaveBeenCalled();
      expect(mocks.submit).not.toHaveBeenCalled();
    } finally {
      removeValue(key);
    }
  });

  it('选区翻译复用侧栏模型、准备一次、仅在点击采纳后写入固定选区', async () => {
    const {result, onAdopt} = mount();
    await act(async () => result.current.execute(entry, '目标语言：英语'));
    expect(mocks.prepare).toHaveBeenCalledOnce();
    expect(mocks.submit).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      binding: {type: 'binding', id: 'flash', version: '2'}, budgetRef: 'personal', prepareId: 'prepared',
      selection: expect.objectContaining({base, range: entry.selection.range}),
    }), expect.any(String), expect.any(Object));
    expect(mocks.adopt).not.toHaveBeenCalled();
    await act(async () => result.current.apply());
    expect(mocks.adopt).toHaveBeenCalledOnce();
    expect(onAdopt).toHaveBeenCalledWith(expect.any(Object), base);
  });

  it.each(['REPLACE', 'APPEND_INLINE', 'INSERT_QUOTE'] as const)('快捷翻译 %s 收到结果后直接应用，不等待确认', async translationMode => {
    const {result, onAdopt} = mount();
    await act(async () => result.current.execute({...entry, translationMode}, '目标语言：日语'));
    expect(mocks.prepare).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      task: 'TRANSLATE', text: '目标语言：日语', binding: {type: 'binding', id: 'flash', version: '2'},
    }), expect.any(Object));
    expect(mocks.adopt).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      invocationId: 'invocation',
      destination: 'EDITOR',
      editorInstance: 'instance',
      translationPlacement: translationMode,
    }), expect.any(String), expect.any(Object));
    expect(onAdopt).toHaveBeenCalledWith(expect.any(Object), base);
    expect(result.current.entry).toBeUndefined();
    expect(result.current.busy).toBe(false);
  });

  it('快捷查看翻译只展示结果，不修改正文', async () => {
    const {result, onAdopt} = mount();
    await act(async () => result.current.execute({...entry, translationMode: 'PREVIEW'}, '目标语言：法语'));
    expect(result.current.result?.text).toBe('结果');
    expect(mocks.adopt).not.toHaveBeenCalled();
    expect(onAdopt).not.toHaveBeenCalled();
  });

  it('配置模型后等待明确继续，沿用原选区、译入方式和目标语言', async () => {
    const {result, synchronize} = mount(false);
    const pending = {...entry, translationMode: 'APPEND_INLINE'} as const;
    await act(async () => result.current.execute(pending, '目标语言：日语'));
    expect(result.current.configuration).toBe('prompt');
    act(() => result.current.configureInSidebar());
    expect(result.current.canContinueTranslation).toBe(true);
    act(() => result.current.onModel(config));
    expect(synchronize).not.toHaveBeenCalled();
    expect(mocks.submit).not.toHaveBeenCalled();

    act(() => result.current.retryTranslation());
    await waitFor(() => expect(result.current.entry).toBeUndefined());
    expect(synchronize).toHaveBeenCalledExactlyOnceWith(pending, expect.any(AbortSignal));
    expect(mocks.submit).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({text: '目标语言：日语'}),
      expect.any(String), expect.any(Object));
    expect(mocks.adopt).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({translationPlacement: 'APPEND_INLINE'}),
      expect.any(String), expect.any(Object));
  });

  it('重试已失败的翻译，启动新调用并且只写入一次', async () => {
    const {result} = mount();
    mocks.snapshot.mockResolvedValueOnce({status: {state: 'FAILED'}});
    await act(async () => result.current.execute({...entry, translationMode: 'REPLACE'}, '目标语言：英语'));
    expect(result.current.error).toBe('本次生成未成功。');
    expect(mocks.adopt).not.toHaveBeenCalled();

    act(() => result.current.retryTranslation());
    await waitFor(() => expect(result.current.entry).toBeUndefined());
    expect(mocks.submit).toHaveBeenCalledTimes(2);
    expect(mocks.submit.mock.calls[0][1]).not.toBe(mocks.submit.mock.calls[1][1]);
    expect(mocks.adopt).toHaveBeenCalledOnce();
  });

  it('停止等待中的翻译，即使随后读到成功结果也不写入正文', async () => {
    const {result, onAdopt} = mount();
    let finish!: (snapshot: typeof successfulSnapshot) => void;
    mocks.snapshot.mockReturnValueOnce(new Promise(resolve => {
      finish = resolve;
    }));
    let execution!: Promise<void>;
    act(() => {
      execution = result.current.execute({...entry, translationMode: 'REPLACE'}, '目标语言：英语');
    });
    await waitFor(() => expect(mocks.snapshot).toHaveBeenCalledOnce());
    expect(result.current.busy).toBe(true);

    act(() => result.current.close(true));
    await act(async () => {
      finish(successfulSnapshot);
      await execution;
    });
    expect(mocks.cancel).toHaveBeenCalledExactlyOnceWith({scope, invocationId: 'invocation'}, expect.any(String));
    expect(mocks.adopt).not.toHaveBeenCalled();
    expect(onAdopt).not.toHaveBeenCalled();
    expect(result.current.entry).toBeUndefined();
  });

  it('快捷翻译生成期间正文有编辑时保留译文，不自动覆盖', async () => {
    const {result, savedBase} = mount();
    mocks.proposal.mockImplementation(async () => {
      savedBase.mockReturnValue(undefined);
      return value({
        invocationId: 'invocation', resultDigest: 'result', text: '结果',
        selection: {...entry.selection, base}
      });
    });
    await act(async () => result.current.execute({...entry, translationMode: 'REPLACE'}, '目标语言：英语'));
    expect(mocks.adopt).not.toHaveBeenCalled();
    expect(result.current.error).toContain('正文已修改');
    expect(result.current.result?.text).toBe('结果');
  });

  it('快捷翻译应用响应丢失后核对原回执，不重复生成或写入', async () => {
    const {result, onAdopt} = mount();
    mocks.adopt.mockRejectedValueOnce(new Error('应用响应丢失'));
    mocks.adoptionReceipt.mockRejectedValueOnce(new AiApiError(404, {}))
      .mockResolvedValue(value({value: {invocationId: 'invocation'}}));
    await act(async () => result.current.execute({...entry, translationMode: 'APPEND_INLINE'}, '目标语言：英语'));
    expect(result.current.recovery).toBe(true);
    expect(onAdopt).not.toHaveBeenCalled();
    const key = mocks.adopt.mock.calls[0][1];
    await act(async () => result.current.recover());
    expect(mocks.adoptionReceipt).toHaveBeenCalledTimes(2);
    expect(mocks.adoptionReceipt).toHaveBeenNthCalledWith(1, target, key, expect.any(Object));
    expect(mocks.adoptionReceipt).toHaveBeenNthCalledWith(2, target, key, expect.any(Object));
    expect(mocks.submit).toHaveBeenCalledOnce();
    expect(mocks.adopt).toHaveBeenCalledOnce();
    expect(onAdopt).toHaveBeenCalledOnce();
    expect(result.current.entry).toBeUndefined();
  });

  it('状态读取短暂 503 且写回响应丢失时，自动用原回执完成引用插入', async () => {
    vi.useFakeTimers();
    try {
      const {result, onAdopt} = mount();
      mocks.snapshot.mockRejectedValueOnce(new AiApiError(503, {code: 'PLATFORM_AUTHORITY_UNAVAILABLE'}));
      mocks.adopt.mockRejectedValueOnce(new Error('应用响应丢失'));
      mocks.adoptionReceipt.mockResolvedValue(value({value: {invocationId: 'invocation'}}));
      await act(async () => {
        const execution = result.current.execute({...entry, translationMode: 'INSERT_QUOTE'}, '目标语言：英语');
        await vi.advanceTimersByTimeAsync(1000);
        await execution;
      });
      expect(mocks.snapshot).toHaveBeenCalledTimes(2);
      expect(mocks.submit).toHaveBeenCalledOnce();
      expect(mocks.adopt).toHaveBeenCalledOnce();
      expect(mocks.adoptionReceipt).toHaveBeenCalledExactlyOnceWith(target, mocks.adopt.mock.calls[0][1], expect.any(Object));
      expect(onAdopt).toHaveBeenCalledOnce();
      expect(result.current.entry).toBeUndefined();
    } finally {
      vi.useRealTimers();
    }
  });

  it('把空段写作和行内补全提交为插入点，正文变化后不会采纳旧结果', async () => {
    const {result, savedBase} = mount();
    for (const task of ['WRITE_AT_CURSOR', 'INLINE_COMPLETE'] as const) {
      await act(async () => result.current.execute({
        ...entry, task, selection: {material: 'INSERTION', insertion: {nodeId: 'p', offset: 0}},
      }, '写一段'));
      expect(mocks.submit.mock.lastCall?.[0]).toMatchObject({
        task, selection: {
          material: 'INSERTION', insertion: {nodeId: 'p', offset: 0},
        }
      });
    }
    expect(mocks.submit.mock.lastCall?.[0].generation.maxOutputTokens).toBe(512);
    savedBase.mockReturnValue({...base, revisionNo: 8});
    await act(async () => result.current.apply());
    expect(result.current.error).toMatch(/基准已变化/);
    expect(mocks.adopt).not.toHaveBeenCalled();
  });

  it.each([
    ['INCOMPLETE', '模型只返回了部分内容'],
    ['INVALID_JSON', '模型返回的内容无法解析为 JSON'],
    ['SCHEMA_MISMATCH', '模型返回的字段不符合任务要求'],
    ['LIMIT_EXCEEDED', '生成结果超出任务的字数或条数限制'],
  ])('行内补全校验失败时显示 %s 的具体原因', async (invalidReason, explanation) => {
    const {result} = mount();
    mocks.proposal.mockResolvedValue(value({resultStatus: 'INVALID_OUTPUT', invalidReason}));
    await act(async () => result.current.execute({
      ...entry, task: 'INLINE_COMPLETE', selection: {material: 'INSERTION', insertion: {nodeId: 'p', offset: 3}},
    }, ''));
    expect(result.current.error).toContain(explanation);
    expect(result.current.result).toBeUndefined();
    expect(result.current.handoff?.operation?.invocationId).toBe('invocation');
    expect(mocks.adopt).not.toHaveBeenCalled();
  });

  it('正文提问使用公共会话，后续提问与侧栏共享同一会话', async () => {
    mocks.createChat.mockResolvedValue(value({conversationId: 'article-chat'}));
    mocks.conversation.mockResolvedValue(value({version: 5}));
    mocks.defaults.mockResolvedValue({version: 1});
    mocks.preflight.mockResolvedValue({confirmation: 'confirmed'});
    mocks.sendChat.mockResolvedValue({state: 'ACCEPTED', executionId: 'invocation'});
    const {result} = mount();
    await act(async () => result.current.execute({...entry, task: 'QUESTION'}, '解释这段'));
    await act(async () => result.current.execute({...entry, task: 'QUESTION'}, '补一个例子', true));
    expect(mocks.createChat).toHaveBeenCalledOnce();
    expect(mocks.sendChat.mock.lastCall?.[0].intent).toMatchObject({
      conversationId: 'article-chat', historyMode: 'DEFAULT',
      resources: [expect.objectContaining({resourceId: 'doc', rangeRef: 'p:1:3'})],
    });
    expect(result.current.handoff).toEqual({conversationId: 'article-chat'});
    expect(mocks.adopt).not.toHaveBeenCalled();
  });

  it('缺少兼容预算时在同步和受理前拒绝', async () => {
    const {result, synchronize} = mount();
    mocks.discover.mockResolvedValue(value({
      modelOptions: [{
        binding: {id: 'flash', version: '2'}, capability: {id: 'generation', version: '1'}, budgetRefs: [],
      }]
    }));
    await act(async () => result.current.execute(entry, '目标语言：英语'));
    await waitFor(() => expect(result.current.error).toMatch(/兼容预算/));
    expect(synchronize).not.toHaveBeenCalled();
    expect(mocks.submit).not.toHaveBeenCalled();
  });

  it('停用的行内补全被单独拦截，翻译仍可执行', async () => {
    mocks.tasks.mockResolvedValue(value([
      {task: 'INLINE_COMPLETE', available: false, reason: '任务已停用'},
      {task: 'TRANSLATE', available: true},
    ]));
    const {result, synchronize} = mount();
    await act(async () => result.current.execute({
      ...entry, task: 'INLINE_COMPLETE', selection: {material: 'INSERTION', insertion: {nodeId: 'p', offset: 3}},
    }, ''));
    expect(result.current.error).toBe('任务已停用');
    expect(synchronize).not.toHaveBeenCalled();
    expect(mocks.submit).not.toHaveBeenCalled();
    await act(async () => result.current.execute(entry, '目标语言：中文（繁体）'));
    expect(mocks.prepare).toHaveBeenCalledWith(expect.objectContaining({
      task: 'TRANSLATE',
      text: '目标语言：中文（繁体）'
    }), expect.any(Object));
    expect(mocks.submit).toHaveBeenCalledOnce();
  });

  it('结构化实时预览只显示连续的正文，不显示 JSON 包装或半个代理对', () => {
    expect(quickResultText('{"text":" 继续\\uD83D', 'json')).toBe(' 继续');
    expect(quickResultText('{"text":" 继续\\uD83D\\uDE42"}', 'json')).toBe(' 继续🙂');
    expect(quickResultText('{"reasoning":"private"}', 'json')).toBe('');
  });

  it('行内补全流式预览兼容纯文本和围栏 JSON', () => {
    expect(quickResultText(' 继续书写', 'inline')).toBe(' 继续书写');
    expect(quickResultText('```js', 'inline')).toBe('');
    expect(quickResultText('```json\n{"text":"继续书写', 'inline')).toBe('继续书写');
    expect(quickResultText('第一行\n第二行', 'inline')).toBe('');
    expect(quickResultText('{"text":"第一行\\n第二行"}', 'inline')).toBe('');
    expect(quickResultText(' 继续书写', 'json')).toBe('');
  });
});
