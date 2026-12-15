import React from 'react';
import {cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import type {ChatPreview} from '@/services/arte-ai/chatCommands';
import {applyArticleChatTrial, prepareArticleChatTrial} from '@/services/arte-article/ai';
import {getWritingCapabilities} from '@/services/arte-article/writing';
import ChatSourcesPanel from './ChatSourcesPanel';

vi.mock('./ChatResultActions', () => ({default: () => <div>原回答取证</div>}));
vi.mock('@/services/arte-article/ai', () => ({
  prepareArticleChatTrial: vi.fn(), applyArticleChatTrial: vi.fn(),
}));
vi.mock('@/services/arte-article/writing', () => ({getWritingCapabilities: vi.fn()}));
afterEach(cleanup);

const context = {userId: 'user', scope: {tenantId: 'tenant', workspaceId: 'workspace'}};
const reference = {resourceType: 'article', resourceId: 'article', version: '4', contentDigest: 'digest'};

it('does not show another conversation’s draft, preview or answer', () => {
  render(<ChatSourcesPanel context={context} conversationId="new"
                          draft={{conversationId: 'old', items: [{label: '其他会话资料', selection: reference}],
                            preparing: false, awaitingReceipt: true}}
                          result={{candidate: {conversationId: 'old', turnId: 'turn',
                            candidate: {kind: 'INVOCATION', executionId: 'execution'}}}}
                          onReturnToDraft={vi.fn()}/>);
  expect(screen.queryByText('其他会话资料')).not.toBeInTheDocument();
  expect(screen.queryByText('发送状态待核对')).not.toBeInTheDocument();
  expect(screen.queryByText('原回答取证')).not.toBeInTheDocument();
});

it('displays preflight coverage for the selected answer and returns to the draft', () => {
  const onReturnToDraft = vi.fn();
  const preview = {inputTokens: 42, maxInputTokens: 100, materials: {coverage: [{
    reference, citationId: null, includedCharacters: 0, omittedCharacters: 8, previewText: null,
  }]}} as ChatPreview;
  const props = {context, conversationId: 'conversation', onReturnToDraft, draft: {
    conversationId: 'conversation', items: [{label: '全文资料', selection: reference}],
    preparing: false, awaitingReceipt: true
  }};
  const {rerender} = render(<ChatSourcesPanel {...props} result={{candidate: {conversationId: 'conversation',
    turnId: 'turn', candidate: {kind: 'INVOCATION', executionId: 'execution'}}, preview}}/>);
  expect(screen.getByText('原回答取证')).toBeVisible();
  expect(screen.getByText('未选入 · 修订 4')).toBeVisible();
  expect(screen.queryByText('全文资料')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '返回草稿资料'}));
  expect(onReturnToDraft).toHaveBeenCalledOnce();
  rerender(<ChatSourcesPanel {...props}/>);
  expect(screen.getByText('全文资料')).toBeVisible();
  expect(screen.getByText('发送状态待核对')).toBeVisible();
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
