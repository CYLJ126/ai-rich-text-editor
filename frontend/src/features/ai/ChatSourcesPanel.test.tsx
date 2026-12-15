import React from 'react';
import {cleanup, fireEvent, render, screen} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import type {ChatPreview} from '@/services/arte-ai/chatCommands';
import ChatSourcesPanel from './ChatSourcesPanel';

vi.mock('./ChatResultActions', () => ({default: () => <div>原回答取证</div>}));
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
