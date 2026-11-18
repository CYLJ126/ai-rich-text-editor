import {act, cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {ArticleCanvasAiPanel} from './ArticleCanvasAiPanel';
import type {CanvasWork} from './articleCanvasRecovery';
import type {CanvasAiOperation, CanvasAiPending} from '@/services/arte-article/canvasAi';
import {AiApiError} from '@/services/arte-ai/request';

const mocks = vi.hoisted(() => ({
  prepare: vi.fn(),
  execute: vi.fn(),
  receipt: vi.fn(),
  candidate: vi.fn(),
  adoptReceipt: vi.fn(),
  selection: vi.fn()
}));
vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/arte-ai/request', async original => ({
  ...await original<typeof import('@/services/arte-ai/request')>(),
  currentAiCredential: () => 'account',
}));
vi.mock('@/services/arte-ai', () => ({
  discoverChatOptions: async () => ({
    body: {
      data: {
        modelOptions: [{
          displayName: '测试模型',
          binding: {type: 'binding', id: 'b', version: '1'},
          capability: {type: 'capability', id: 'c', version: '1'},
          budgetRefs: ['budget'],
          limits: {maxInputTokens: 20000, maxOutputTokens: 4096, maxTimeoutSeconds: 120}
        }]
      }
    }
  }),
  getInvocationSnapshot: async () => ({state: 'SUCCEEDED', fee: 'authoritative'})
}));
vi.mock('@/services/arte-article/canvasAi', async original => ({
  ...await original<typeof import('@/services/arte-article/canvasAi')>(),
  canvasAiTasks: async () => [{
    canvasType: 'mindmap',
    task: 'GENERATE',
    available: true,
    maxOutputTokens: 4096,
    timeoutSeconds: 120
  },
    {canvasType: 'mindmap', task: 'PATCH', available: true, maxOutputTokens: 4096, timeoutSeconds: 120}],
  prepareCanvasAi: mocks.prepare, executeCanvasAi: mocks.execute, canvasAiReceipt: mocks.receipt,
  canvasAiCandidate: mocks.candidate, canvasAiAdoptionReceipt: mocks.adoptReceipt, canvasAiSelection: mocks.selection,
  canvasAiThreads: async () => [], canvasAiTurns: async () => [],
}));
vi.mock('./ArticleNativeCanvas', () => ({
  ArticleNativeCanvas: ({source}: { source: string }) => <pre data-testid="native-preview">{source}</pre>
}));

const work: CanvasWork = {
  scope: {tenantId: 't', workspaceId: 'w'},
  articleId: 'article',
  branch: {kind: 'FORMAL', revisionNo: 1},
  key: 'partitioned-key',
  editorInstance: 'editor',
  position: {kind: 'INSERT_EMPTY'},
  canvasType: 'mindmap',
  title: '导图',
  source: '{"nodeData":{"id":"root","topic":"原文"}}',
  coverPage: 1,
  updatedAt: 0,
  receipt: {canvasDraftId: 'draft', canvasDraftVersion: 1, sourceDigest: 'a'.repeat(64), updatedAt: ''}
};
const targetDraft = {
  canvasDraftId: 'draft',
  canvasDraftVersion: 1,
  editorInstance: 'editor',
  sourceDigest: 'a'.repeat(64),
  targetNode: work.position
};
const operation: CanvasAiOperation = {
  target: {...work}, threadId: 'thread', threadVersion: 2,
  turn: {
    id: 'turn',
    threadId: 'thread',
    materialId: 'material',
    operationKey: 'original-key',
    executionState: 'SUCCEEDED',
    candidateState: 'READY',
    candidateId: 'candidate',
    createdAt: new Date().toISOString()
  }
};
const candidate = {
  candidate: {
    id: 'candidate',
    threadId: 'thread',
    turnId: 'turn',
    materialId: 'material',
    source: '{"nodeData":{"id":"root","topic":"新图"}}',
    sourceDigest: 'b'.repeat(64),
    resultDigest: 'c'.repeat(64),
    result: {summary: '生成了新图'},
    diff: {summary: '新增'},
    expiresAt: new Date(Date.now() + 60000).toISOString()
  }, stale: false
};

beforeEach(() => {
  vi.clearAllMocks();
  mocks.prepare.mockResolvedValue({
    prepareId: 'prepare',
    contentDigest: 'digest',
    expiresAt: new Date(Date.now() + 60000).toISOString(),
    estimatedInputTokens: 100,
    maximumFee: {amount: 1, currency: 'USD'},
    materials: {instruction: '采购流程', history: []},
    truncations: []
  });
  mocks.execute.mockResolvedValue(operation);
  mocks.receipt.mockResolvedValue(operation);
  mocks.candidate.mockResolvedValue(candidate);
  mocks.selection.mockResolvedValue([{id: 'root', label: '中心'}, {id: 'branch', label: '分支'}]);
});
afterEach(() => {
  vi.useRealTimers();
  cleanup();
});

function open(value = work, embedded = false) {
  const events: string[] = [];
  const persist = vi.fn(async (state: NonNullable<CanvasWork['ai']>) => {
    events.push(state.pending ? `persist-${state.pending.kind}` : 'persist');
  });
  const apply = vi.fn(async () => {
    events.push('apply');
  });
  const props = {
    work: value,
    embedded,
    open: true,
    close: vi.fn(),
    getDraft: vi.fn(async () => ({work, draft: targetDraft})),
    persist,
    apply,
    freeze: vi.fn(), newPosition: async () => ({kind: 'INSERT_EMPTY'} as const), applyNew: vi.fn(async () => undefined)
  };
  const view = render(<ArticleCanvasAiPanel {...props}/>);
  return {...props, events, rerender: view.rerender};
}

describe('画布 AI 的准备、采纳和原操作恢复', () => {
  it('嵌入分栏时收起再展开仍保留绘图输入，不创建覆盖抽屉', async () => {
    const props = open(work, true);
    const pane = await screen.findByRole('complementary', {name: '思维导图 AI 绘图'});
    expect(pane.closest('.ant-drawer')).toBeNull();
    fireEvent.change(screen.getByLabelText('绘图要求'), {target: {value: '保留未发送的要求'}});
    fireEvent.click(screen.getByRole('button', {name: '收起 AI 绘图面板'}));
    expect(props.close).toHaveBeenCalledOnce();
    props.rerender(<ArticleCanvasAiPanel {...props} open={false}/>);
    expect(pane).not.toBeVisible();
    props.rerender(<ArticleCanvasAiPanel {...props} open/>);
    expect(screen.getByLabelText('绘图要求')).toHaveValue('保留未发送的要求');
    expect(mocks.execute).not.toHaveBeenCalled();
  });

  it('发送后立即显示受理反馈，权限拒绝显示原因且不重复提交', async () => {
    open();
    fireEvent.change(screen.getByLabelText('绘图要求'), {target: {value: '采购流程'}});
    await waitFor(() => expect(screen.getByText('预检本轮资料')).not.toBeDisabled());
    fireEvent.click(screen.getByText('预检本轮资料'));
    await screen.findByText('本轮实际发送内容');
    let complete!: (value: CanvasAiOperation) => void;
    mocks.execute.mockImplementationOnce(() => new Promise(resolve => {
      complete = resolve;
    }));
    fireEvent.click(screen.getByText('确认发送并生成'));
    await screen.findByText('正在确认生成请求是否受理，请稍候。');
    expect(screen.getByText('确认发送并生成').closest('button')).toHaveClass('ant-btn-loading');
    expect(mocks.execute).toHaveBeenCalledTimes(1);
    await act(async () => complete({
      ...operation, turn: {
        ...operation.turn,
        executionState: 'UNKNOWN',
        candidateState: 'PENDING',
        candidateId: undefined,
        failureCode: 'ACCESS_DENIED'
      }
    }));
    await screen.findByText('本轮受理权限校验未通过。');
    expect(screen.queryByText('尚未确认模型受理，正在核对原操作。')).not.toBeInTheDocument();
    expect(mocks.execute).toHaveBeenCalledTimes(1);
  });

  it('明确区分尚未受理的待核对与过期，并允许过期后重新预检', async () => {
    const waiting: CanvasAiOperation = {
      ...operation,
      turn: {...operation.turn, executionState: 'UNKNOWN', candidateState: 'PENDING', candidateId: undefined}
    };
    mocks.receipt.mockResolvedValueOnce(waiting);
    open({...work, ai: {operation: waiting, targetDraft}});
    await screen.findByText('尚未确认模型受理，正在核对原操作。');
    mocks.receipt.mockResolvedValueOnce({...waiting, turn: {...waiting.turn, executionState: 'EXPIRED'}});
    fireEvent.click(screen.getByText('核对原操作'));
    await screen.findByText('本轮尚未受理，准备已过期，请重新预检后生成。');
    expect(screen.queryByText(/本轮未产生可用候选：EXPIRED/)).not.toBeInTheDocument();
    expect(screen.queryByText('尚未确认模型受理，正在核对原操作。')).not.toBeInTheDocument();
    fireEvent.change(screen.getByLabelText('绘图要求'), {target: {value: '采购流程'}});
    await waitFor(() => expect(screen.getByText('预检本轮资料')).not.toBeDisabled());
    expect(mocks.execute).not.toHaveBeenCalled();
  });

  it('响应超限时显示结果不完整，保留 UNKNOWN 原操作而不自动重发', async () => {
    const limited: CanvasAiOperation = {
      ...operation, turn: {
        ...operation.turn,
        executionState: 'UNKNOWN', candidateState: 'PENDING', candidateId: undefined,
        invocationId: 'limited-invocation', failureCode: 'RESPONSE_LIMIT_EXCEEDED'
      }
    };
    mocks.receipt.mockResolvedValue(limited);
    const props = open({...work, ai: {operation: limited, targetDraft}});
    await screen.findByText(/本轮未获得完整响应，无法生成可采纳的完整候选/);
    expect(screen.getAllByText('响应超限，结果不完整').length).toBeGreaterThan(0);
    expect(screen.queryByText('模型执行状态尚未确认，正在核对原操作。')).toBeNull();
    expect(screen.queryByText('执行状态待核对')).toBeNull();
    fireEvent.click(screen.getByRole('button', {name: '核对原操作'}));
    await waitFor(() => expect(mocks.receipt).toHaveBeenCalledWith(expect.anything(), limited.turn.operationKey));
    expect(props.persist.mock.calls.at(-1)![0].operation?.turn).toMatchObject({
      executionState: 'UNKNOWN', invocationId: 'limited-invocation', failureCode: 'RESPONSE_LIMIT_EXCEEDED',
    });
    expect(mocks.execute).not.toHaveBeenCalled();
    expect(mocks.prepare).not.toHaveBeenCalled();
  });

  it.each([401, 403])('回执查询遇到 %s 时暂停自动核对，保留原键并允许手工恢复', async status => {
    const pending: CanvasAiPending = {
      kind: 'submit', key: 'keep-original-key',
      request: {target: {...work}, prepareId: 'prepared', contentDigest: 'digest', expectedThreadVersion: 0}
    };
    mocks.receipt.mockRejectedValueOnce(new AiApiError(status, {desc: '权限不足'}));
    const props = open({...work, ai: {pending, targetDraft}});
    await screen.findByText(/已暂停自动核对，原操作记录和画布草稿继续保留/);
    expect(mocks.receipt).toHaveBeenCalledTimes(1);
    vi.useFakeTimers();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(8000);
    });
    expect(mocks.receipt).toHaveBeenCalledTimes(1);
    expect(mocks.execute).not.toHaveBeenCalled();
    expect(props.persist.mock.calls.every(([state]) => state.pending?.key === pending.key)).toBe(true);
    vi.useRealTimers();
    fireEvent.click(screen.getByText('核对原操作'));
    await screen.findByText('生成了新图');
    expect(mocks.receipt).toHaveBeenLastCalledWith(expect.anything(), pending.key);
    expect(mocks.execute).not.toHaveBeenCalled();
    expect(mocks.prepare).not.toHaveBeenCalled();
  });

  it('首次提交认证失败也保留提交键，重新打开时先查询原回执', async () => {
    const props = open();
    fireEvent.change(screen.getByLabelText('绘图要求'), {target: {value: '采购流程'}});
    await waitFor(() => expect(screen.getByText('预检本轮资料')).not.toBeDisabled());
    fireEvent.click(screen.getByText('预检本轮资料'));
    await screen.findByText('本轮实际发送内容');
    mocks.execute.mockRejectedValueOnce(new AiApiError(401, {}));
    fireEvent.click(screen.getByText('确认发送并生成'));
    await screen.findByText('登录状态已失效，请重新登录。');
    const state = props.persist.mock.calls.at(-1)![0];
    expect(state.pending).toMatchObject({kind: 'submit', key: mocks.execute.mock.calls[0][0].key});
    expect(mocks.execute).toHaveBeenCalledTimes(1);
    cleanup();
    open({...work, ai: state});
    await screen.findByText('生成了新图');
    expect(mocks.receipt).toHaveBeenLastCalledWith(expect.anything(), state.pending!.key);
    expect(mocks.execute).toHaveBeenCalledTimes(1);
  });

  it('先展示实际资料，持久化提交原键，再预览采纳，期间不写文章正文', async () => {
    const props = open();
    fireEvent.change(screen.getByLabelText('绘图要求'), {target: {value: '采购流程'}});
    await waitFor(() => expect(screen.getByText('预检本轮资料')).not.toBeDisabled());
    fireEvent.click(screen.getByText('预检本轮资料'));
    await screen.findByText('本轮实际发送内容');
    expect(mocks.execute).not.toHaveBeenCalled();
    expect(mocks.prepare.mock.calls[0][0]).toMatchObject({
      history: {mode: 'NONE', maxTurns: 0},
      references: [],
      targetDraft
    });
    expect(props.apply).not.toHaveBeenCalled();
    mocks.execute.mockImplementationOnce(async () => {
      props.events.push('submit');
      return operation;
    });
    fireEvent.click(screen.getByText('确认发送并生成'));
    await screen.findByText('生成了新图');
    expect(props.events.indexOf('persist-submit')).toBeLessThan(props.events.indexOf('submit'));
    fireEvent.click(screen.getByText('预览候选'));
    expect(await screen.findByTestId('native-preview')).toHaveTextContent('新图');
    expect(props.apply).not.toHaveBeenCalled();
    const result = {
      adoptionId: 'adoption',
      threadVersion: 3,
      canvasDraftId: 'draft',
      canvasDraftVersion: 2,
      source: candidate.candidate.source,
      sourceDigest: candidate.candidate.sourceDigest,
      editorInstance: 'editor',
      undoAvailable: true
    };
    mocks.execute.mockResolvedValueOnce(result);
    fireEvent.click(screen.getByText('采纳到当前草稿'));
    await waitFor(() => expect(props.apply).toHaveBeenCalledWith(result));
    expect(props.freeze).toHaveBeenCalledWith(true);
    expect(props.freeze).toHaveBeenLastCalledWith(false);
    expect(mocks.execute.mock.calls[1][0]).toMatchObject({
      kind: 'adopt',
      request: {destination: 'APPLY_DRAFT', expectedThreadVersion: 2, targetDraft}
    });
  });

  it('断网后恢复已持久化提交，使用原操作键，不重新生成', async () => {
    const pending: CanvasAiPending = {
      kind: 'submit',
      key: 'keep-original-key',
      request: {target: {...work}, prepareId: 'prepared', contentDigest: 'digest', expectedThreadVersion: 0}
    };
    open({...work, ai: {pending, targetDraft}});
    await screen.findByText('生成了新图');
    expect(mocks.receipt).toHaveBeenCalledWith(expect.objectContaining({articleId: 'article'}), 'keep-original-key');
    expect(mocks.execute).not.toHaveBeenCalled();
    expect(mocks.prepare).not.toHaveBeenCalled();
  });

  it('继续候选明确选择分支，默认仍不自动发送祖先历史', async () => {
    open({...work, ai: {operation, targetDraft}});
    await screen.findByText('生成了新图');
    fireEvent.click(screen.getByText('继续修改候选'));
    fireEvent.click(screen.getByText('读取可修改范围'));
    await waitFor(() => expect(mocks.selection).toHaveBeenCalledWith(expect.anything(), targetDraft, 'candidate'));
    fireEvent.change(screen.getByLabelText('绘图要求'), {target: {value: '补充风险评估'}});
    await waitFor(() => expect(screen.getByText('预检本轮资料')).not.toBeDisabled());
    fireEvent.click(screen.getByText('预检本轮资料'));
    await waitFor(() => expect(mocks.prepare).toHaveBeenCalled());
    expect(mocks.prepare.mock.calls[0][0]).toMatchObject({
      task: 'PATCH', basis: {kind: 'CANDIDATE', candidateId: 'candidate'}, parentTurnId: 'turn',
      history: {mode: 'NONE'}, selection: {kind: 'WHOLE'}, threadId: 'thread', expectedThreadVersion: 2
    });
  });
});
