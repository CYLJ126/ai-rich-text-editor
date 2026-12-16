import React from 'react';
import {act, cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {type ChatPreview, type ChatResultEvidence, getChatResultEvidence, getChatTurnArticles} from '@/services/arte-ai/chatCommands';
import {applyArticleChatTrial, prepareArticleChatTrial} from '@/services/arte-article/ai';
import {getWritingCapabilities} from '@/services/arte-article/writing';
import ChatSourcesPanel from './ChatSourcesPanel';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/arte-ai/chatCommands', () => ({getChatResultEvidence: vi.fn(), getChatTurnArticles: vi.fn()}));
vi.mock('@/services/arte-article/ai', () => ({
  prepareArticleChatTrial: vi.fn(), applyArticleChatTrial: vi.fn(),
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
  expect(getChatResultEvidence).not.toHaveBeenCalled();
  expect(getChatTurnArticles).not.toHaveBeenCalled();
});

it('displays preflight coverage for the selected answer and returns to the draft', async () => {
  const onReturnToDraft = vi.fn();
  const preview = {inputTokens: 42, maxInputTokens: 100, materials: {coverage: [{
    reference, citationId: null, includedCharacters: 0, omittedCharacters: 8, previewText: null,
  }]}} as ChatPreview;
  const props = {context, conversationId: 'conversation', onReturnToDraft, draft: {
    conversationId: 'conversation', items: [{label: '全文资料', selection: reference}],
    preparing: false, awaitingReceipt: true
  }};
  const {rerender} = render(<ChatSourcesPanel {...props} result={{candidate: evidence.query, preview}}/>);
  expect(await screen.findByText('回答来源 · 0 项')).toBeVisible();
  expect(screen.getByText('未选入 · 修订 4')).toBeVisible();
  expect(screen.queryByText('全文资料')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '返回草稿资料'}));
  expect(onReturnToDraft).toHaveBeenCalledOnce();
  rerender(<ChatSourcesPanel {...props}/>);
  expect(screen.getByText('全文资料')).toBeVisible();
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
