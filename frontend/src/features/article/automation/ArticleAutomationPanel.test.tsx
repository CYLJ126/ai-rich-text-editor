import {fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {beforeEach, expect, it, vi} from 'vitest';
import {DEFAULT_CHAT_CONFIG} from '@/features/ai/config';
import type {ChatModelOption} from '@/services/arte-ai';
import type {AutomationRun} from '@/services/arte-article/automation';
import ArticleAutomationPanel from './ArticleAutomationPanel';

const post = vi.hoisted(() => vi.fn());
vi.mock('@/services/arte-article/automation', () => ({automationPost: post}));

const target = {
  articleId: 'article',
  scope: {tenantId: 'tenant', workspaceId: 'space'},
};
const model: ChatModelOption = {
  displayName: '写作模型',
  binding: {type: 'binding', id: 'model', version: '1'},
  capability: {type: 'capability', id: 'generation', version: '1'},
  contextWindowTokens: 36_864,
  limits: {
    maxInputTokens: 32_768, maxOutputTokens: 8_192,
    maxInputBytes: 65_536, maxOutputBytes: 65_536, maxTimeoutSeconds: 600,
  },
  defaults: {maxInputTokens: 32_768, maxOutputTokens: 512, timeoutSeconds: 60},
  budgetRefs: ['budget'],
};
const outlineDigest = 'b'.repeat(64);
const pendingOutline: AutomationRun = {
  id: 'a'.repeat(64),
  revision: 3,
  intent: {
    kind: 'DRAFTING',
    skill: null,
    target: {version: '5'},
    maxCost: {amount: '1', currency: 'CNY'},
  },
  state: 'WAITING_CONFIRMATION',
  deadline: '2026-11-12T10:00:00Z',
  perStep: {amount: '0.1', currency: 'CNY'},
  steps: [
    {
      kind: 'OUTLINE',
      invocationId: 'outline',
      requestDigest: outlineDigest,
      outputDigest: outlineDigest,
    },
  ],
  next: 'DRAFT',
  reason: null,
  reusedOutlineFrom: null,
};

beforeEach(() => {
  sessionStorage.clear();
  post.mockReset().mockImplementation(async (path: string) => {
    if (path === 'skills/list' || path === 'runs/recent') return [];
    if (path === 'runs/start') return pendingOutline;
    if (path === 'runs/output')
      return {text: '固定提纲内容', digest: outlineDigest, sources: []};
    if (path === 'runs/advance')
      return {...pendingOutline, state: 'RUNNING', revision: 4};
    throw new Error(path);
  });
});

it('准备逐章审阅后显示覆盖范围，明确确认费用才执行首段', async () => {
  const readyReview: AutomationRun = {
    ...pendingOutline,
    state: 'READY',
    steps: [],
    next: 'REVIEW_CHAPTER',
    intent: {
      ...pendingOutline.intent,
      kind: 'CHAPTER_REVIEW',
      sources: [{resourceType: 'article', resourceId: target.articleId, version: '5', rangeRef: '@md1:review-blocks:0:2'}],
    },
  };
  post.mockImplementation(async (path: string) => {
    if (path === 'runs/chapter-review-recent') return [];
    if (path === 'runs/start-chapter-review') return readyReview;
    if (path === 'runs/chapter-review-fees') return {confirmedTotal: {amount: '0', currency: 'CNY'}, steps: []};
    if (path === 'runs/chapter-review-source') return {reference: readyReview.intent.sources?.[0], markdown: '## 固定章节'};
    if (path === 'runs/advance') return {...readyReview, state: 'RUNNING', revision: 4};
    throw new Error(path);
  });
  render(<ArticleAutomationPanel target={target} subjectId="writer" revisionNo={5} articleVersion={8} clean editable
                                config={{...DEFAULT_CHAT_CONFIG, ...target.scope, maxInputTokens: 16_000, temperature: null, topP: null}}
                                 model={model}
                                 sources={[]} reviewOnly chapters={[
    {id: 'chapter', title: '支付方式', level: 2},
    {id: 'child', title: '银行卡支付', level: 3},
  ]}/>);
  expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '审阅章节'}));
  const child = await screen.findByText('银行卡支付', {selector: 'span'});
  expect(child).toHaveStyle({paddingInlineStart: '12px'});
  fireEvent.click(child);
  fireEvent.change(screen.getByRole('textbox', {name: '任务费用上限'}), {target: {value: '1'}});
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '预算币种'}));
  const currencyList = (await screen.findByText('CNY 人民币', {selector: '.ant-select-item-option-content'}))
    .closest('.ant-select-dropdown');
  expect(Array.from(currencyList?.querySelectorAll('.ant-select-item-option-content') ?? []).slice(0, 2)
    .map(option => option.textContent)).toEqual(['CNY 人民币', 'USD 美元']);
  fireEvent.click(screen.getByText('CNY 人民币', {selector: '.ant-select-item-option-content'}));
  expect(screen.getByText('秒')).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '准备审阅计划'}));
  const start = await screen.findByRole('button', {name: '确认费用并执行首段'});
  expect(post).toHaveBeenCalledWith('runs/start-chapter-review',
    expect.objectContaining({maxCost: {amount: '1', currency: 'CNY'}, timeoutSeconds: 600, outputTokens: 4096}),
    expect.any(AbortSignal), expect.any(String));
  expect(await screen.findByText('已确认费用 0 CNY')).toBeVisible();
  expect(post.mock.calls.some(([path]) => path === 'runs/advance')).toBe(false);
  fireEvent.click(screen.getByRole('button', {name: '查看固定原文'}));
  expect(await screen.findByRole('heading', {level: 2, name: '固定章节'})).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '收起原文'}));
  expect(screen.queryByRole('heading', {level: 2, name: '固定章节'})).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '查看固定原文'}));
  expect(screen.getByRole('heading', {level: 2, name: '固定章节'})).toBeVisible();
  expect(post.mock.calls.filter(([path]) => path === 'runs/chapter-review-source')).toHaveLength(1);
  fireEvent.click(start);
  await waitFor(() => expect(post).toHaveBeenCalledWith('runs/advance',
    {target, command: {id: readyReview.id, revision: readyReview.revision, confirmOutputDigest: undefined}}, expect.any(AbortSignal)));
});

it('暂存审阅区间和汇总 Markdown，重新打开时直接显示', async () => {
  const completedReview: AutomationRun = {
    ...pendingOutline,
    state: 'COMPLETED',
    next: null,
    intent: {...pendingOutline.intent, kind: 'CHAPTER_REVIEW'},
    steps: [
      {...pendingOutline.steps[0], kind: 'REVIEW_CHAPTER'},
      {
        kind: 'REVIEW_SUMMARY', invocationId: 'summary',
        requestDigest: 'c'.repeat(64), outputDigest: 'd'.repeat(64),
      },
    ],
  };
  post.mockImplementation(async (path: string, body: { step?: number }) => {
    if (path === 'runs/chapter-review-recent') return [completedReview];
    if (path === 'runs/chapter-review-fees') return {confirmedTotal: {amount: '0.01', currency: 'CNY'}, steps: []};
    if (path === 'runs/output') return {
      digest: completedReview.steps[body.step ?? 0].outputDigest,
      text: body.step === 0 ? '## 审阅结论\n\n- **事实风险**' : '## 汇总结论\n\n| 区间 | 状态 |\n| --- | --- |\n| 一 | 已核对 |',
    };
    throw new Error(path);
  });
  render(<ArticleAutomationPanel target={target} subjectId="writer" revisionNo={5} articleVersion={8}
                                 clean editable config={null} sources={[]} reviewOnly/>);
  fireEvent.click(await screen.findByRole('button', {name: '查看审阅区间 1'}));
  const result = within(await screen.findByRole('region', {name: '固定步骤结果'}));
  expect(result.getByRole('heading', {level: 2, name: '审阅结论'})).toBeVisible();
  expect(result.getByRole('listitem').querySelector('strong')).toHaveTextContent('事实风险');
  const collapseReview = screen.getByRole('button', {name: '收起审阅区间 1'});
  expect(collapseReview).toHaveAttribute('aria-expanded', 'true');
  fireEvent.click(collapseReview);
  expect(screen.queryByRole('region', {name: '固定步骤结果'})).not.toBeInTheDocument();
  const review = screen.getByRole('button', {name: '查看审阅区间 1'});
  expect(review).toHaveAttribute('aria-expanded', 'false');
  fireEvent.click(review);
  expect(screen.getByRole('heading', {level: 2, name: '审阅结论'})).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '查看汇总逐章结果'}));
  expect(await screen.findByRole('heading', {level: 2, name: '汇总结论'})).toBeVisible();
  expect(within(screen.getByRole('region', {name: '固定步骤结果'})).getByRole('table')).toBeVisible();
  expect(review).toHaveAttribute('aria-expanded', 'false');
  const collapseSummary = screen.getByRole('button', {name: '收起汇总逐章结果'});
  expect(collapseSummary).toHaveAttribute('aria-expanded', 'true');
  fireEvent.click(collapseSummary);
  expect(screen.queryByRole('region', {name: '固定步骤结果'})).not.toBeInTheDocument();
  const summary = screen.getByRole('button', {name: '查看汇总逐章结果'});
  expect(summary).toHaveAttribute('aria-expanded', 'false');
  fireEvent.click(summary);
  expect(screen.getByRole('heading', {level: 2, name: '汇总结论'})).toBeVisible();
  fireEvent.click(review);
  expect(screen.getByRole('heading', {level: 2, name: '审阅结论'})).toBeVisible();
  expect(post.mock.calls.filter(([path]) => path === 'runs/output').map(([, body]) => body.step)).toEqual([0, 1]);
});

it('登记任务时不启动付费步骤，读取固定提纲后显式确认其摘要', async () => {
  render(
    <ArticleAutomationPanel
      target={target}
      subjectId="writer"
      revisionNo={5}
      articleVersion={8}
      clean
      editable
      config={{
        ...DEFAULT_CHAT_CONFIG,
        ...target.scope,
        temperature: null,
        topP: null,
      }}
      model={model}
      sources={[]}
      close={() => undefined}
    />,
  );
  fireEvent.change(screen.getByRole('textbox', {name: '任务费用上限'}), {
    target: {value: '1'},
  });
  fireEvent.change(screen.getByRole('textbox', {name: '预算币种'}), {
    target: {value: 'CNY'},
  });
  fireEvent.click(screen.getByRole('button', {name: '登记任务'}));
  const confirm = await screen.findByRole('button', {
    name: '确认此提纲并起草',
  });
  expect(post).toHaveBeenCalledWith('runs/start', expect.objectContaining({outputTokens: 4096}),
    expect.any(AbortSignal), expect.any(String));
  expect(confirm).toBeDisabled();
  expect(post.mock.calls.some(([path]) => path === 'runs/advance')).toBe(false);
  fireEvent.click(screen.getByRole('button', {name: '查看提纲'}));
  expect(await screen.findByText('固定提纲内容')).toBeVisible();
  await waitFor(() => expect(confirm).toBeEnabled());
  fireEvent.click(confirm);
  await waitFor(() =>
    expect(post).toHaveBeenCalledWith(
      'runs/advance',
      {
        target,
        command: {
          id: pendingOutline.id,
          revision: pendingOutline.revision,
          confirmOutputDigest: outlineDigest,
        },
      },
      expect.any(AbortSignal),
    ),
  );
});
