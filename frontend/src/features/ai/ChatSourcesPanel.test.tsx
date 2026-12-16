import React, {useState} from 'react';
import {act, cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {
  type ChatPreview,
  type ChatResultEvidence,
  getChatResultEvidence,
  getChatTurnArticles
} from '@/services/arte-ai/chatCommands';
import {applyArticleChatTrial, prepareArticleChatTrial, quoteArticleChatAuto} from '@/services/arte-article/ai';
import {getWritingCapabilities} from '@/services/arte-article/writing';
import ChatSourcesPanel from './ChatSourcesPanel';
import {DEFAULT_CHAT_CONFIG} from './config';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/arte-ai/chatCommands', () => ({getChatResultEvidence: vi.fn(), getChatTurnArticles: vi.fn()}));
vi.mock('@/services/arte-article/ai', () => ({
  prepareArticleChatTrial: vi.fn(), applyArticleChatTrial: vi.fn(), quoteArticleChatAuto: vi.fn(),
}));
vi.mock('@/services/arte-article/writing', () => ({getWritingCapabilities: vi.fn()}));
afterEach(cleanup);

const context = {userId: 'user', scope: {tenantId: 'tenant', workspaceId: 'workspace'}};
const reference = {resourceType: 'article', resourceId: 'article', version: '4', contentDigest: 'digest'};
const evidence: ChatResultEvidence = {
  query: {conversationId: 'conversation', turnId: 'turn', candidate: {kind: 'INVOCATION', executionId: 'execution'}},
  result: {resultId: 'result', resultType: 'GENERATION', schemaVersion: 1, contentDigest: 'digest', partial: false},
  executionVersion: 1, text: '', sources: [], truncations: [], adoption: 'ELIGIBLE',
};
const submitted = {recorded: true, unavailable: false, articles: []};

beforeEach(() => {
  vi.clearAllMocks();
  vi.mocked(getChatResultEvidence).mockResolvedValue(evidence);
  vi.mocked(getChatTurnArticles).mockResolvedValue(submitted);
});

it('does not show another conversation’s draft, preview or answer', () => {
  render(<ChatSourcesPanel context={context} conversationId="new"
                          draft={{conversationId: 'old', items: [{label: '其他会话资料', selection: reference}],
                            preparing: false, awaitingReceipt: true}}
                          result={{candidate: {conversationId: 'old', turnId: 'turn',
                            candidate: {kind: 'INVOCATION', executionId: 'execution'}}}}
                          onReturnToDraft={vi.fn()}/>);
  expect(screen.queryByText('其他会话资料')).not.toBeInTheDocument();
  expect(screen.queryByText('发送状态待核对')).not.toBeInTheDocument();
  expect(screen.getByText('请在输入区添加或改选资料。')).toBeVisible();
  expect(getChatResultEvidence).not.toHaveBeenCalled();
  expect(getChatTurnArticles).not.toHaveBeenCalled();
});

it('displays preflight coverage for the selected answer and returns to the draft', async () => {
  const onReturnToDraft = vi.fn();
  const preview = {inputTokens: 42, maxInputTokens: 100, materials: {coverage: [{
    reference, citationId: null, includedCharacters: 0, omittedCharacters: 8, previewText: null,
  }]}} as ChatPreview;
  const props = {context, conversationId: 'conversation', onReturnToDraft, draft: {
      conversationId: 'conversation', items: [{label: '全文资料', selection: reference},
        {label: '概述', selection: {...reference, rangeRef: '@md1:chapter:overview'}}],
    preparing: false, awaitingReceipt: true
  }};
  const {rerender} = render(<ChatSourcesPanel {...props} result={{candidate: evidence.query, preview}}/>);
  expect(await screen.findByText('回答来源 · 0 项')).toBeVisible();
  expect(screen.getByText('未选入 · 修订 4')).toBeVisible();
  expect(screen.queryByText('全文资料')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '返回草稿资料'}));
  expect(onReturnToDraft).toHaveBeenCalledOnce();
  rerender(<ChatSourcesPanel {...props}/>);
  const heading = screen.getByText('本轮草稿资料').closest('.ant-typography');
  const firstTag = screen.getByText('全文资料');
  expect(heading?.nextElementSibling).toBe(firstTag);
  expect(firstTag.nextElementSibling).toBe(screen.getByText('概述'));
  expect(screen.getByText('发送状态待核对')).toBeVisible();
});

it.each(['回答来源', '提问资料'])('%s先返回时，两项资料共用一个加载图标', async first => {
  const answer = Promise.withResolvers<ChatResultEvidence>();
  const question = Promise.withResolvers<typeof submitted>();
  vi.mocked(getChatResultEvidence).mockReturnValueOnce(answer.promise);
  vi.mocked(getChatTurnArticles).mockReturnValueOnce(question.promise);
  const {container} = render(<ChatSourcesPanel context={context} conversationId="conversation"
                                             result={{candidate: evidence.query}} onReturnToDraft={vi.fn()}/>);

  expect(getChatResultEvidence).toHaveBeenCalledOnce();
  expect(getChatTurnArticles).toHaveBeenCalledOnce();
  expect(container.querySelectorAll('.ant-spin-spinning')).toHaveLength(1);

  await act(async () => {
    if (first === '回答来源') answer.resolve(evidence);
    else question.resolve(submitted);
  });
  expect(container.querySelectorAll('.ant-spin-spinning')).toHaveLength(1);
  await act(async () => {
    answer.resolve(evidence);
    question.resolve(submitted);
  });
  expect(container.querySelector('.ant-spin-spinning')).toBeNull();
  expect(screen.getByText('回答来源 · 0 项')).toBeVisible();
  expect(screen.getByText('本轮没有引用文章。')).toBeVisible();
});

it('starts a trial explicitly and hands only checked evidence to the active draft', async () => {
  const original = {label: '支付基础', selection: {...reference, rangeRef: '@retrieve-v1'}};
  const fixed = {...reference, rangeRef: '@trial-fixed-v1', credential: 'signed-selection'};
  const onApply = vi.fn(() => true);
  vi.mocked(getWritingCapabilities).mockResolvedValue({data: {capabilities: {chatPassageTrial: true}}} as never);
  vi.mocked(prepareArticleChatTrial).mockResolvedValue({body: {data: {
    token: 'trial-result', topK: 10, expiresAt: new Date(Date.now() + 60_000).toISOString(),
    evidence: [{index: 0, reference, markdown: '# 账务', characters: 4}, {index: 1, reference, markdown: '余量', characters: 2}],
  }}} as never);
  vi.mocked(applyArticleChatTrial).mockResolvedValue({body: {data: fixed}} as never);
  render(<ChatSourcesPanel context={context} conversationId="conversation" onReturnToDraft={vi.fn()} draft={{
    conversationId: 'conversation', items: [original], preparing: false, awaitingReceipt: false,
    question: '如何核对账务？', canApplyTrial: true, onApplyTrial: onApply,
  }}/>);
  fireEvent.click(await screen.findByText('试检索'));
  expect(prepareArticleChatTrial).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', {name: '开始试检索'}));
  const checked = await screen.findByRole('checkbox', {name: '片段 2 · 2 字符'});
  fireEvent.click(checked);
  fireEvent.click(screen.getByRole('button', {name: '加入待发送资料'}));
  await waitFor(() => expect(onApply).toHaveBeenCalledWith(original, fixed));
  expect(applyArticleChatTrial).toHaveBeenCalledWith({
    scope: context.scope, conversationId: 'conversation', articleId: 'article', revision: 4,
  }, 'trial-result', [1], expect.any(AbortSignal));
});

it('keeps edits in the collapsed tools and quotes only the synchronized chat question', async () => {
  vi.mocked(getWritingCapabilities).mockResolvedValue({
    data: {
      capabilities: {
        chatPassageTrial: true, chatArticleAuto: true,
      }
    }
  } as never);
  vi.mocked(quoteArticleChatAuto).mockResolvedValue({
    body: {
      data: {
        preparationId: 'quote', quote: {maximum: {amount: '0.01', currency: 'CNY'}},
        quoteUntil: new Date(Date.now() + 60_000).toISOString(),
      }
    }
  } as never);
  const apply = vi.fn(() => true);

  function Fixture() {
    const [question, setQuestion] = useState('原问题');
    return <>
      <input aria-label="消息草稿" value={question} onChange={event => setQuestion(event.target.value)}/>
      <ChatSourcesPanel context={context} conversationId="conversation" onReturnToDraft={vi.fn()}
                        chapterReview={<div>审阅计划表单</div>} draft={{
        conversationId: 'conversation', items: [{label: '正文', selection: reference}],
        preparing: false, awaitingReceipt: false, question, draftRevision: question,
        model: {...DEFAULT_CHAT_CONFIG, ...context.scope, temperature: null, topP: null},
        canApplyTrial: true, onApplyTrial: apply,
        onSyncQuestion: (text, expected) => {
          if (expected !== question) return false;
          setQuestion(text);
          return true;
        },
      }}/>
    </>;
  }

  render(<Fixture/>);
  const trial = await screen.findByRole('button', {name: '试检索'});
  const auto = screen.getByRole('button', {name: '自动选择'});
  const review = screen.getByRole('button', {name: '逐章审阅'});
  for (const header of [trial, auto, review]) expect(header).toHaveAttribute('aria-expanded', 'false');
  fireEvent.click(trial);
  const trialQuery = screen.getByRole('textbox', {name: '试检索查询词'});
  expect(trialQuery).toHaveValue('原问题');
  fireEvent.change(trialQuery, {target: {value: '试搜用词'}});
  fireEvent.click(trial);
  fireEvent.click(auto);
  const autoQuery = screen.getByRole('textbox', {name: '待判别问题'});
  expect(autoQuery).toHaveValue('原问题');
  fireEvent.change(autoQuery, {target: {value: '正式问题'}});
  const quote = screen.getByRole('button', {name: '获取判别报价'});
  expect(quote).toBeDisabled();
  const autoBlock = auto.closest('.ant-collapse') as HTMLElement;
  const autoSync = within(autoBlock).getByRole('button', {name: '同步到聊天框'});
  expect(autoSync.parentElement?.firstElementChild).toBe(autoSync);
  expect(autoSync.nextElementSibling).toBe(quote);
  fireEvent.click(autoSync);
  expect(screen.getByRole('textbox', {name: '消息草稿'})).toHaveValue('正式问题');
  fireEvent.click(quote);
  expect(await screen.findByText('资料判别费用上限 0.01 CNY')).toBeVisible();
  expect(quoteArticleChatAuto).toHaveBeenCalledWith(expect.objectContaining({question: '正式问题'}), expect.any(AbortSignal));

  fireEvent.click(trial);
  expect(screen.getByRole('textbox', {name: '试检索查询词'})).toHaveValue('试搜用词');
  const trialBlock = trial.closest('.ant-collapse') as HTMLElement;
  const trialSync = within(trialBlock).getByRole('button', {name: '同步到聊天框'});
  expect(trialSync.previousElementSibling).toBe(within(trialBlock).getByRole('button', {name: '开始试检索'}));
  fireEvent.click(trialSync);
  await waitFor(() => expect(screen.getByText('替换聊天框中的新问题？')).toBeVisible());
  expect(screen.getByRole('textbox', {name: '消息草稿'})).toHaveValue('正式问题');
  fireEvent.click(screen.getByRole('button', {name: '替换并同步'}));
  expect(screen.getByRole('textbox', {name: '消息草稿'})).toHaveValue('试搜用词');
  expect(screen.queryByText('资料判别费用上限 0.01 CNY')).not.toBeInTheDocument();
  expect(screen.getByRole('textbox', {name: '待判别问题'})).toHaveValue('试搜用词');
});
