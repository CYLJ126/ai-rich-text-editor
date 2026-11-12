import {fireEvent, render, screen, waitFor} from '@testing-library/react';
import {beforeEach, expect, it, vi} from 'vitest';
import {storageKey, writeValue} from '@/features/ainew/storage';
import ArticleAiPanel from './ArticleAiPanel';

const mocks = vi.hoisted(() => ({
  submit: vi.fn(),
  proposal: vi.fn(),
  adopt: vi.fn(),
  snapshot: vi.fn(),
  discover: vi.fn(),
}));
vi.mock('@umijs/max', () => ({history: {push: vi.fn()}, request: vi.fn()}));
vi.mock('@/features/ainew/MarkdownText', () => ({
  default: ({text}: { text: string }) => <span>{text}</span>,
}));
vi.mock('@/services/arte-ai', async (original) => ({
  ...(await original<typeof import('@/services/arte-ai')>()),
  discoverChatOptions: mocks.discover,
  getInvocationSnapshot: mocks.snapshot,
}));
vi.mock('@/services/arte-ai/assistant', async (original) => ({
  ...(await original<typeof import('@/services/arte-ai/assistant')>()),
  listUsableAssistants: async () => ({items: []}),
}));
vi.mock('@/services/arte-article/writing', () => ({
  listWritingArticles: async () => ({items: []}),
}));
vi.mock('@/services/arte-article/ai', () => ({
  listArticleConversations: async () => ({body: {data: []}}),
  listArticleAi: async () => ({body: {data: []}}),
  submitArticleAi: mocks.submit,
  articleAiProposal: mocks.proposal,
  adoptArticleAi: mocks.adopt,
}));

const scope = {tenantId: 'tenant', workspaceId: 'workspace'};
const target = {scope, articleId: 'article'};
const base = {articleVersion: 4, revisionNo: 2};
const selection = {
  material: 'RANGE',
  base,
  range: {nodeId: 'paragraph', from: 2, to: 4},
  before: true,
  after: false,
};
const onAdopt = vi.fn(async () => undefined);
const model = {
  displayName: '测试模型',
  binding: {type: 'binding', id: 'model', version: '1'},
  capability: {type: 'capability', id: 'text', version: '1'},
  contextWindowTokens: 4096,
  defaults: {maxInputTokens: 2048, maxOutputTokens: 128, timeoutSeconds: 30},
  limits: {
    maxInputTokens: 2048,
    maxOutputTokens: 512,
    maxInputBytes: 4096,
    maxOutputBytes: 4096,
    maxTimeoutSeconds: 60,
  },
  budgetRefs: ['budget'],
};

beforeEach(() => {
  sessionStorage.clear();
  vi.clearAllMocks();
  writeValue(
    storageKey(
      {userId: 'owner', scope},
      'article-ai-config',
      target.articleId,
    ),
    {
      ...scope,
      bindingId: 'model',
      bindingVersion: '1',
      capabilityId: 'text',
      capabilityVersion: '1',
      budgetRef: 'budget',
      ...model.defaults,
      temperature: null,
      topP: null,
    },
  );
  mocks.discover.mockResolvedValue({
    body: {data: {modelOptions: [model]}},
  });
  mocks.submit.mockImplementation(async (_input, key: string) => ({
    body: {
      data: {
        key,
        invocationId: 'invoke',
        task: 'POLISH',
        selection,
        acceptedAt: '2026-11-12T00:00:00Z',
      },
    },
  }));
  mocks.snapshot.mockResolvedValue({
    status: {state: 'SUCCEEDED', budgetState: 'SETTLED'},
    result: {
      kind: 'GENERATION',
      result: {value: {complete: true, outputs: []}},
    },
  });
  mocks.proposal.mockResolvedValue({
    body: {
      data: {
        invocationId: 'invoke',
        resultVersion: 1,
        resultDigest: 'a'.repeat(64),
        text: '原始建议',
        originalText: '目标',
        task: 'POLISH',
        selection,
        sources: [],
        truncations: [],
      },
    },
  });
  mocks.adopt.mockResolvedValue({
    body: {
      data: {
        value: {
          target,
          destination: 'EDITOR',
          invocationId: 'invoke',
          articleVersion: 5,
          revisionNo: 3,
        },
      },
    },
  });
});

it('固定选区和前文，编辑预览期间不采纳，确认后提交最终片段', async () => {
  render(
    <ArticleAiPanel
      open
      close={() => {
      }}
      target={target}
      subjectId="owner"
      title="测试文章"
      base={base}
      instance="editor"
      editable
      clean
      documentBytes={64}
      chapters={[]}
      capture={() => ({
        base,
        range: selection.range,
        text: '目标',
        before: '前文',
        after: '后文',
      })}
      onAdopt={onAdopt}
    />,
  );
  fireEvent.click(screen.getByRole('tab', {name: '写作任务'}));
  fireEvent.click(screen.getByRole('button', {name: '使用当前选区'}));
  fireEvent.click(screen.getByRole('checkbox', {name: '附前文'}));
  await waitFor(() =>
    expect(
      screen.getByRole('button', {name: '确认资料并执行'}),
    ).not.toBeDisabled(),
  );
  fireEvent.click(screen.getByRole('button', {name: '确认资料并执行'}));
  expect(mocks.submit).toHaveBeenCalledWith(
    expect.objectContaining({target, selection, task: 'POLISH'}),
    expect.any(String),
    expect.any(Object),
  );
  fireEvent.click(await screen.findByRole('button', {name: '查看提案'}));
  fireEvent.click(await screen.findByRole('button', {name: '编辑建议'}));
  fireEvent.change(screen.getByRole('textbox', {name: '最终确认片段'}), {
    target: {value: '人工修订'},
  });
  expect(mocks.adopt).not.toHaveBeenCalled();
  expect(onAdopt).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '确认采纳编辑后的内容'}));
  await waitFor(() =>
    expect(onAdopt).toHaveBeenCalledWith(
      expect.objectContaining({revisionNo: 3}),
      base,
    ),
  );
  expect(mocks.adopt).toHaveBeenCalledWith(
    expect.objectContaining({
      invocationId: 'invoke',
      edited: '人工修订',
      resultDigest: 'a'.repeat(64),
      destination: 'EDITOR',
    }),
    expect.any(String),
    expect.any(Object),
  );
});
