import {render, screen, waitFor} from '@testing-library/react';
import {expect, it, vi} from 'vitest';
import type {ThinkingView} from '@/services/arte-ai/thinking';
import {ThinkingPanel} from './ThinkingPanel';

const api = vi.hoisted(() => ({get: vi.fn(), watch: vi.fn()}));
vi.mock('@/services/arte-ai/thinking', () => ({
  getInvocationThinking: api.get,
  watchInvocationThinking: api.watch,
}));

const scope = {tenantId: 'tenant', workspaceId: 'workspace'};
const saved: ThinkingView = {
  invocationId: 'invocation',
  attemptId: 'attempt',
  terminal: true,
  state: 'COMPLETE',
  blocks: [{blockId: 'reasoning', blockIndex: 0, kind: 'SUMMARY', text: '供应商返回的摘要'}],
};

it('labels the streamed provider summary and reads it again from the saved invocation', async () => {
  api.watch.mockImplementationOnce(async (_, onView) => onView(saved));
  const live = render(<ThinkingPanel scope={scope} id="invocation" active answerStarted={false} opened/>);
  expect(await screen.findByRole('region', {name: '思考摘要'})).toHaveTextContent('供应商返回的摘要');
  live.unmount();

  api.get.mockResolvedValueOnce(saved);
  render(<ThinkingPanel scope={scope} id="invocation" active={false} answerStarted opened/>);
  expect(await screen.findByRole('region', {name: '思考摘要'})).toHaveTextContent('供应商返回的摘要');
  expect(api.get).toHaveBeenLastCalledWith({scope, invocationId: 'invocation'}, expect.any(AbortSignal));
  expect(screen.queryByText('思考过程')).not.toBeInTheDocument();
});

it('does not invent a summary when the provider returns no summary blocks', async () => {
  api.get.mockResolvedValueOnce({...saved, state: 'UNAVAILABLE', blocks: []});
  render(<ThinkingPanel scope={scope} id="invocation" active={false} answerStarted/>);
  await waitFor(() => expect(screen.getByRole('status')).toHaveTextContent('思考内容无法恢复'));
  expect(screen.queryByRole('button', {name: '思考摘要'})).not.toBeInTheDocument();
});
