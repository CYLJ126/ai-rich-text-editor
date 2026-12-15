import {fireEvent, render, screen, waitFor} from '@testing-library/react';
import {beforeEach, expect, it, vi} from 'vitest';
import {DEFAULT_CHAT_CONFIG} from '@/features/ai/config';
import type {AutomationRun} from '@/services/arte-article/automation';
import ArticleAutomationPanel from './ArticleAutomationPanel';

const post = vi.hoisted(() => vi.fn());
vi.mock('@/services/arte-article/automation', () => ({automationPost: post}));

const target = {
  articleId: 'article',
  scope: {tenantId: 'tenant', workspaceId: 'space'},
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
                                sources={[]} reviewOnly close={() => undefined}/>);
  fireEvent.change(screen.getByRole('textbox', {name: '任务费用上限'}), {target: {value: '1'}});
  fireEvent.change(screen.getByRole('textbox', {name: '预算币种'}), {target: {value: 'CNY'}});
  fireEvent.click(screen.getByRole('button', {name: '准备审阅计划'}));
  const start = await screen.findByRole('button', {name: '确认费用并执行首段'});
  expect(await screen.findByText('已确认费用 0 CNY')).toBeVisible();
  expect(post.mock.calls.some(([path]) => path === 'runs/advance')).toBe(false);
  fireEvent.click(screen.getByRole('button', {name: '查看固定原文'}));
  expect(await screen.findByText('## 固定章节')).toBeVisible();
  fireEvent.click(start);
  await waitFor(() => expect(post).toHaveBeenCalledWith('runs/advance',
    {target, command: {id: readyReview.id, revision: readyReview.revision, confirmOutputDigest: undefined}}, expect.any(AbortSignal)));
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
