import {act, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {beforeEach, expect, it, vi} from 'vitest';
import {storageKey, writeValue} from '@/features/ainew/storage';
import ArticleAiPanel from './ArticleAiPanel';

const mocks = vi.hoisted(() => ({
  submit: vi.fn(),
  tasks: vi.fn(),
  prepare: vi.fn(),
  undo: vi.fn(),
  proposal: vi.fn(),
  adopt: vi.fn(),
  snapshot: vi.fn(),
  discover: vi.fn(),
  settings: vi.fn(),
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
vi.mock('@/services/arte-article/governance', () => ({writingSettings: mocks.settings}));
vi.mock('@/services/arte-article/ai', () => ({
  listArticleConversations: async () => ({body: {data: []}}),
  listArticleAi: async () => ({body: {data: []}}),
  listArticleAiTasks: mocks.tasks,
  prepareArticleAi: mocks.prepare,
  undoArticleContinuation: mocks.undo,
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
const onAdopt = vi.fn(async (): Promise<void> => undefined);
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
  mocks.tasks.mockResolvedValue({body: {data: []}});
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
  let synchronized!: () => void;
  onAdopt.mockImplementationOnce(() => new Promise<void>(resolve => {
    synchronized = resolve;
  }));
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
    expect.objectContaining({target, selection, task: 'POLISH', usePreferences: undefined}),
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
  expect(screen.queryByText('已采纳并同步')).not.toBeInTheDocument();
  synchronized();
  expect(await screen.findByText('已采纳并同步')).toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '关闭采纳提示'}));
  expect(screen.queryByText('已采纳并同步')).not.toBeInTheDocument();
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

it('明确选择后才为文章任务提交个人写作偏好', async () => {
  mocks.settings.mockResolvedValue({
    personal: {enabled: true, tone: '审慎表达'},
    terms: {enabled: true, terminology: '统一术语', sensitivityNotice: '核对敏感内容'},
  });
  render(<ArticleAiPanel open close={() => undefined} target={target} subjectId="owner" title="测试文章"
                         base={base} instance="editor" editable clean governance documentBytes={64} chapters={[]}
                         capture={() => ({base, range: selection.range, text: '目标', before: '前文', after: '后文'})}
                         onAdopt={onAdopt}/>);
  const preferences = await screen.findByRole('checkbox', {name: /启用个人写作偏好/});
  expect(preferences).not.toBeChecked();
  expect(screen.getByText('核对敏感内容')).toBeVisible();
  fireEvent.click(preferences);
  fireEvent.click(screen.getByRole('tab', {name: '写作任务'}));
  fireEvent.click(screen.getByRole('button', {name: '使用当前选区'}));
  const submit = screen.getByRole('button', {name: '确认资料并执行'});
  await waitFor(() => expect(submit).not.toBeDisabled());
  fireEvent.click(submit);
  expect(mocks.submit).toHaveBeenCalledWith(expect.objectContaining({usePreferences: true}),
    expect.any(String), expect.any(Object));
});

it('摘要任务使用属性选择的模型，确认候选后才采纳为正式摘要', async () => {
  const chosenModel = {...model, displayName: '摘要模型', binding: {...model.binding, id: 'summary-model'}};
  const full = {material: 'FULL', base};
  mocks.discover.mockResolvedValue({body: {data: {modelOptions: [model, chosenModel]}}});
  mocks.proposal.mockResolvedValue({
    body: {
      data: {
        invocationId: 'invoke', resultVersion: 1, resultDigest: 'a'.repeat(64), text: '建议摘要',
        originalText: null, task: 'SUMMARIZE', selection: full, sources: [], truncations: [],
      },
    },
  });
  render(<ArticleAiPanel open close={() => undefined} target={target} subjectId="owner" title="测试文章"
                         summaryAction={{currentSummary: '原文章摘要'}} preferredModelKey='["summary-model","1"]'
                         base={base} instance="editor" editable clean documentBytes={64} chapters={[]}
                         capture={() => {
                           throw new Error('没有选区');
                         }} onAdopt={onAdopt}/>);
  const generate = screen.getByRole('button', {name: '确认资料并生成摘要'});
  expect(generate).toBeDisabled();
  await screen.findByText('摘要模型');
  fireEvent.click(screen.getByRole('button', {name: '应用模型和预算'}));
  await waitFor(() => expect(generate).toBeEnabled());
  fireEvent.change(screen.getByRole('textbox', {name: '任务要求'}), {target: {value: '约 120 字'}});
  fireEvent.click(generate);
  expect(mocks.submit).toHaveBeenCalledWith(expect.objectContaining({
    target, task: 'SUMMARIZE', selection: full, text: '约 120 字',
    binding: {type: 'binding', id: 'summary-model', version: '1'}, budgetRef: 'budget',
  }), expect.any(String), expect.any(Object));
  fireEvent.click(await screen.findByRole('button', {name: '查看提案'}));
  const preview = within(await screen.findByRole('region', {name: '提案预览'}));
  expect(preview.getByText('原文章摘要')).toBeVisible();
  expect(preview.getByText('建议摘要')).toBeVisible();
  fireEvent.click(preview.getByRole('button', {name: '编辑建议'}));
  fireEvent.change(preview.getByRole('textbox', {name: '最终确认片段'}), {target: {value: '人工修订的摘要'}});
  expect(mocks.adopt).not.toHaveBeenCalled();
  fireEvent.click(preview.getByRole('button', {name: '采纳为文章摘要'}));
  await waitFor(() => expect(onAdopt).toHaveBeenCalled());
  expect(mocks.adopt).toHaveBeenCalledWith(expect.objectContaining({
    target, destination: 'FORMAL', edited: '人工修订的摘要',
  }), expect.any(String), expect.any(Object));
});

it('侧栏写作提交后持续禁用按钮，直到结果可读再允许提交', async () => {
  const full = {material: 'FULL', base};
  mocks.proposal.mockResolvedValue({
    body: {
      data: {
        invocationId: 'invoke', resultVersion: 1, resultDigest: 'a'.repeat(64), text: '侧栏候选摘要',
        originalText: null, task: 'SUMMARIZE', selection: full, sources: [], truncations: [],
      }
    }
  });
  let acceptSubmission!: () => void;
  mocks.submit.mockImplementationOnce((_input, key: string) => new Promise(resolve => {
    acceptSubmission = () => resolve({body: {data: {key, invocationId: 'invoke', task: 'SUMMARIZE', selection: full}}});
  }));
  mocks.snapshot.mockResolvedValueOnce({status: {state: 'RUNNING', budgetState: 'RESERVED'}, result: null})
    .mockResolvedValueOnce({status: {state: 'SUCCEEDED', budgetState: 'SETTLED'}, result: null});
  render(<ArticleAiPanel open inlineTasks close={() => undefined} target={target} subjectId="owner" title="测试文章"
                         taskPreset={{task: 'SUMMARIZE', revision: 1}} currentSummary="当前正式摘要" sharedConfig={{
    ...scope, bindingId: 'model', bindingVersion: '1', capabilityId: 'text', capabilityVersion: '1',
    budgetRef: 'budget', ...model.defaults, temperature: null, topP: null,
  }} base={base} instance="editor" editable clean documentBytes={64} chapters={[]}
                         capture={() => {
                           throw new Error('没有选区');
                         }} onAdopt={onAdopt}/>);
  expect(screen.queryByRole('tab', {name: '对话'})).toBeNull();
  expect(mocks.submit).not.toHaveBeenCalled();
  const submit = screen.getByRole('button', {name: '确认资料并执行'});
  await waitFor(() => expect(submit).toBeEnabled());
  vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
  try {
    fireEvent.click(submit);
    expect(submit).toBeDisabled();
    await act(async () => acceptSubmission());
    expect(screen.getByText('RUNNING')).toBeInTheDocument();
    expect(submit).toBeDisabled();
    fireEvent.click(submit);

    await act(async () => vi.advanceTimersByTimeAsync(3000));
    expect(screen.getByText('SUCCEEDED')).toBeInTheDocument();
    expect(submit).toBeDisabled();

    await act(async () => vi.advanceTimersByTimeAsync(3000));
    expect(screen.getByRole('button', {name: '查看提案'})).toBeInTheDocument();
    expect(submit).toBeEnabled();
  } finally {
    vi.useRealTimers();
  }
  expect(mocks.submit).toHaveBeenCalledWith(
    expect.objectContaining({task: 'SUMMARIZE', selection: full}), expect.any(String), expect.any(Object),
  );
  expect(mocks.submit).toHaveBeenCalledTimes(1);
  expect(screen.queryByRole('dialog', {name: '确认本次写作任务'})).not.toBeInTheDocument();
  fireEvent.click(await screen.findByRole('button', {name: '查看提案'}));
  expect(await screen.findByText('当前正式摘要')).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '采纳为文章摘要'}));
  await waitFor(() => expect(onAdopt).toHaveBeenCalledWith(expect.objectContaining({revisionNo: 3}), base, true));
});

it('预览段落后才提交新版续写，格式失败需要手动提取，并且采纳和撤销原地同步', async () => {
  const action = {
    selection: 'PERSONAL', definitionRef: {type: 'action', id: 'continue', version: '2'},
    ref: {presetId: 'personal', presetRevision: '3'}
  };
  mocks.tasks.mockResolvedValue({
    body: {
      data: [
        {task: 'CONTINUE', available: true, reason: null, action, includeBefore: false, includeAfter: false},
      ]
    }
  });
  const paragraph = {base, range: {nodeId: 'paragraph', from: 0, to: 4}, text: '完整段落', before: '', after: ''};
  const capture = vi.fn(() => paragraph);
  const preparedSelection = {material: 'RANGE', base, range: paragraph.range, before: false, after: false};
  mocks.prepare.mockResolvedValue({
    body: {
      data: {
        selection: preparedSelection, preparation: {
          prepareId: 'prepare-1', expiresAt: '2099-01-01T00:00:00Z', action,
          materials: [{role: 'TARGET', source: {citationId: 'target'}, includedCharacters: 4, excerpt: '完整段落'}],
          truncations: [], maximumFee: {amount: 0.001, currency: 'CNY'},
        }
      }
    }
  });
  mocks.submit.mockImplementationOnce(async (_input, key: string) => ({
    body: {
      data: {
        key, invocationId: 'invoke', task: 'CONTINUE', selection: preparedSelection, action,
      }
    }
  }));
  mocks.proposal.mockResolvedValue({
    body: {
      data: {
        invocationId: 'invoke',
        resultVersion: 1,
        resultDigest: 'a'.repeat(64),
        text: null,
        resultStatus: 'INVALID_OUTPUT',
        invalidReason: 'INVALID_JSON',
        rawResult: '分析内容\n新增正文',
        originalText: '完整段落',
        task: 'CONTINUE',
        selection: preparedSelection,
        sources: [],
        truncations: [],
      }
    }
  });
  mocks.adopt.mockResolvedValueOnce({
    body: {
      data: {
        value: {
          target, destination: 'EDITOR', revisionNo: 3, continuation: {nodeId: 'paragraph', insertedText: '新增正文'},
        }
      }
    }
  });
  mocks.undo.mockResolvedValueOnce({body: {data: {value: {target, destination: 'EDITOR', revisionNo: 4}}}});
  render(<ArticleAiPanel open inlineTasks close={() => undefined} target={target} subjectId="owner" title="测试文章"
                         taskPreset={{task: 'CONTINUE', revision: 1}} sharedConfig={{
    ...scope, bindingId: 'model', bindingVersion: '1', capabilityId: 'text', capabilityVersion: '1',
    budgetRef: 'budget', ...model.defaults, temperature: null, topP: null,
  }} base={base} instance="editor" editable clean documentBytes={64} chapters={[]} capture={capture}
                         onAdopt={onAdopt}/>);
  fireEvent.click(await screen.findByRole('button', {name: '预览续写资料'}));
  expect(capture).toHaveBeenCalledWith(true);
  expect(mocks.prepare).toHaveBeenCalledWith(expect.objectContaining({task: 'CONTINUE', selection: preparedSelection}),
    expect.objectContaining({signal: expect.any(AbortSignal)}));
  expect(await screen.findByRole('region', {name: '续写资料预览'})).toHaveTextContent('个人修订 3');
  expect(mocks.submit).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '执行续写'}));
  expect(mocks.submit).toHaveBeenCalledWith(expect.objectContaining({prepareId: 'prepare-1'}), expect.any(String), expect.any(Object));
  fireEvent.click(await screen.findByRole('button', {name: '查看提案'}));
  const proposal = within(await screen.findByRole('region', {name: '提案预览'}));
  expect(proposal.getByRole('button', {name: '直接采纳'})).toBeDisabled();
  fireEvent.click(proposal.getByRole('button', {name: '手动提取正文'}));
  const editor = proposal.getByRole('textbox', {name: '最终确认片段'});
  expect(editor).toHaveValue('');
  fireEvent.change(editor, {target: {value: '新增正文'}});
  fireEvent.click(proposal.getByRole('button', {name: '确认采纳编辑后的内容'}));
  await waitFor(() => expect(onAdopt).toHaveBeenCalledWith(expect.objectContaining({revisionNo: 3}), base, false));
  fireEvent.click(await screen.findByRole('button', {name: '撤销本次续写'}));
  await waitFor(() => expect(onAdopt).toHaveBeenCalledWith(expect.objectContaining({revisionNo: 4}), base));
  expect(mocks.undo.mock.calls[0][1]).toBe(mocks.adopt.mock.calls[0][1]);
});

it('预览标题资料后列出候选，确认只提交所选标题的序号', async () => {
  const action = {selection: 'SYSTEM_DEFAULT', definitionRef: {type: 'action', id: 'title', version: '2'}};
  const full = {material: 'FULL', base};
  mocks.tasks.mockResolvedValue({body: {data: [
    {task: 'TITLE', available: true, reason: null, action, includeBefore: false, includeAfter: false},
  ]}});
  mocks.prepare.mockResolvedValue({body: {data: {selection: full, preparation: {
    prepareId: 'prepare-title', expiresAt: '2099-01-01T00:00:00Z', action,
    materials: [{role: 'TARGET', source: {citationId: 'target'}, includedCharacters: 4, excerpt: '文章正文'}],
    truncations: [], maximumFee: {amount: 0.001, currency: 'CNY'},
  }}}});
  mocks.submit.mockImplementationOnce(async (_input, key: string) => ({body: {data: {
    key, invocationId: 'invoke-title', task: 'TITLE', selection: full, action,
  }}}));
  mocks.proposal.mockResolvedValue({body: {data: {
    invocationId: 'invoke-title', resultVersion: 1, resultDigest: 'a'.repeat(64), text: null, resultStatus: 'VALID',
    titles: ['标题甲', '标题乙'], originalText: null, task: 'TITLE', selection: full, sources: [], truncations: [],
  }}});
  render(<ArticleAiPanel open inlineTasks close={() => undefined} target={target} subjectId="owner" title="原有标题"
                         taskPreset={{task: 'TITLE', revision: 1}} sharedConfig={{
    ...scope, bindingId: 'model', bindingVersion: '1', capabilityId: 'text', capabilityVersion: '1',
    budgetRef: 'budget', ...model.defaults, temperature: null, topP: null,
  }} base={base} instance="editor" editable clean documentBytes={64} chapters={[]}
                         capture={() => { throw new Error('全文任务不读取选区'); }} onAdopt={onAdopt}/>);
  fireEvent.click(await screen.findByRole('button', {name: '预览标题建议资料'}));
  expect(mocks.prepare).toHaveBeenCalledWith(expect.objectContaining({task: 'TITLE', selection: full}), expect.any(Object));
  expect(await screen.findByRole('region', {name: '标题建议资料预览'})).toHaveTextContent('文章正文');
  expect(mocks.submit).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '执行标题建议'}));
  expect(mocks.submit).toHaveBeenCalledWith(expect.objectContaining({prepareId: 'prepare-title'}), expect.any(String), expect.any(Object));
  fireEvent.click(await screen.findByRole('button', {name: '查看提案'}));
  const proposal = within(await screen.findByRole('region', {name: '提案预览'}));
  expect(proposal.getByText('原有标题')).toBeVisible();
  const accept = proposal.getByRole('button', {name: '采纳所选标题'});
  expect(accept).toBeDisabled();
  fireEvent.click(proposal.getByRole('radio', {name: '标题乙'}));
  fireEvent.click(accept);
  expect(mocks.adopt).toHaveBeenCalledWith(expect.objectContaining({
    target, titleCandidate: 1, invocationId: 'invoke-title', destination: 'EDITOR', edited: undefined,
  }), expect.any(String), expect.any(Object));
  await waitFor(() => expect(onAdopt).toHaveBeenCalledWith(expect.objectContaining({revisionNo: 3}), base, true));
});
