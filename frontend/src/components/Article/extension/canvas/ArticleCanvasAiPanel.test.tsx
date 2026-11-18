import {cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {ArticleCanvasAiPanel} from './ArticleCanvasAiPanel';
import type {CanvasWork} from './articleCanvasRecovery';
import type {CanvasAiOperation, CanvasAiPending} from '@/services/arte-article/canvasAi';

const mocks = vi.hoisted(() => ({
  prepare: vi.fn(),
  execute: vi.fn(),
  receipt: vi.fn(),
  candidate: vi.fn(),
  adoptReceipt: vi.fn(),
  selection: vi.fn()
}));
vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/arte-ai/request', () => ({
  currentAiCredential: () => 'account', AiApiError: class extends Error {
    httpStatus = 0;
  }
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
afterEach(cleanup);

function open(value = work) {
  const events: string[] = [];
  const persist = vi.fn(async (state: NonNullable<CanvasWork['ai']>) => {
    events.push(state.pending ? `persist-${state.pending.kind}` : 'persist');
  });
  const apply = vi.fn(async () => {
    events.push('apply');
  });
  const props = {
    work: value, open: true, close: vi.fn(), getDraft: vi.fn(async () => ({work, draft: targetDraft})), persist, apply,
    freeze: vi.fn(), newPosition: async () => ({kind: 'INSERT_EMPTY'} as const), applyNew: vi.fn(async () => undefined)
  };
  render(<ArticleCanvasAiPanel {...props}/>);
  return {...props, events};
}

describe('画布 AI 的准备、采纳和原操作恢复', () => {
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
