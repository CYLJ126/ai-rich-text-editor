import {fireEvent, render, screen, waitFor} from '@testing-library/react';
import {expect, it, vi} from 'vitest';
import type {ChatResultEvidence} from '@/services/arte-ai/chatCommands';
import type {ArticleChatPrepare} from '@/services/arte-article/ai';
import ArticleChatProposal, {readPendingArticleAdoption} from './ArticleChatProposal';

const api = vi.hoisted(() => ({prepare: vi.fn(), adopt: vi.fn(), receipt: vi.fn()}));
vi.mock('@/services/arte-article/ai', () => ({
  prepareArticleChatProposal: api.prepare,
  adoptArticleChatProposal: api.adopt,
  articleChatAdoptionReceipt: api.receipt,
}));

it('采纳响应丢失后重新打开，按原键核对摘要回执并清除恢复记录', async () => {
  sessionStorage.clear();
  const scope = {tenantId: 'tenant', workspaceId: 'workspace'};
  const context = {userId: 'writer', scope};
  const target = {scope, articleId: 'article'};
  const base = {articleVersion: 2, revisionNo: 1};
  const evidence: ChatResultEvidence = {
    query: {conversationId: 'conversation', turnId: 'turn', candidate: {kind: 'INVOCATION', executionId: 'invoke'}},
    result: {resultId: 'result', resultType: 'text', schemaVersion: 1, contentDigest: 'digest', partial: false},
    executionVersion: 1, text: '会话回答', sources: [], truncations: [], adoption: 'ELIGIBLE',
  };
  const adopted = {
    target, originalTarget: target, destination: 'FORMAL', invocationId: 'invoke',
    articleVersion: 3, revisionNo: 2, draftId: null, draftRevision: null,
  };
  api.prepare.mockImplementation(async (selection: ArticleChatPrepare) => ({
    body: {
      data: {
        proposalId: 'proposal', fixed: {selection, expiresAt: new Date(Date.now() + 60_000).toISOString()},
        suggestedText: evidence.text, originalText: '原摘要',
      }
    }
  }));
  api.adopt.mockRejectedValueOnce(new Error('连接中断'));
  api.receipt.mockResolvedValueOnce({body: {data: {status: 1, value: adopted}}});
  const onAdopt = vi.fn(async () => undefined);
  const onClose = vi.fn();
  const capture = vi.fn();
  const props = {
    context, target, base, onAdopt, onClose, capture, clean: true, editable: true,
    articleTitle: '文章', instance: 'writing'
  };

  const first = render(<ArticleChatProposal {...props}
                                            result={{evidence, availability: {actions: ['SUMMARY'], reason: null}}}/>);
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '采纳方式'}));
  fireEvent.click(await screen.findByText('采纳为文章摘要'));
  fireEvent.click(screen.getByRole('button', {name: '预览提案'}));
  fireEvent.click(await screen.findByRole('button', {name: '采纳为文章摘要'}));
  await screen.findByText('连接中断');
  expect(api.adopt).toHaveBeenCalledTimes(1);
  expect(onAdopt).not.toHaveBeenCalled();
  const original = readPendingArticleAdoption(context, target).value!;
  expect(original.input.proposalId).toBe('proposal');
  first.unmount();

  render(<ArticleChatProposal {...props} result={null}/>);
  fireEvent.click(screen.getByRole('button', {name: '核对原采纳操作'}));
  await waitFor(() => expect(onAdopt).toHaveBeenCalledWith(adopted, base, true));
  expect(api.receipt).toHaveBeenCalledWith(target, original.key, expect.any(Object));
  expect(api.adopt).toHaveBeenCalledTimes(1);
  expect(readPendingArticleAdoption(context, target).value).toBeNull();
  expect(onClose).toHaveBeenCalledOnce();
});
