import {cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import type {ComponentProps} from 'react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {getInvocationResult, getInvocationStatus} from '@/services/arte-ai';
import {openArticleImageSession} from '@/services/arte-article/ai';
import ArticleImageGeneration from './ArticleImageGeneration';

const mocks = vi.hoisted(() => ({
  refresh: vi.fn(),
  start: vi.fn(),
  confirm: vi.fn(),
}));
vi.mock('@/features/ai/useChatCommands', () => ({
  useChatCommands: () => ({ready: true, pending: null, start: mocks.start}),
}));
vi.mock('@/features/ai/useConversationExecutionState', () => ({
  useConversationExecutionState: () => ({state: state, refresh: mocks.refresh}),
}));
vi.mock('@/features/ai/ChatImageUploads', () => ({
  HistoricalChatImage: () => <img alt="插图预览"/>,
}));
vi.mock('@/services/arte-ai', async original => ({
  ...await original<typeof import('@/services/arte-ai')>(), getInvocationStatus: vi.fn(), getInvocationResult: vi.fn(),
}));
vi.mock('@/services/arte-article/ai', () => ({openArticleImageSession: vi.fn()}));
vi.mock('antd', async original => ({
  ...await original<typeof import('antd')>(), Modal: {useModal: () => [{confirm: mocks.confirm}, null]},
}));

const scope = {tenantId: 'p03-tenant', workspaceId: 'p03-workspace'};
const target = {scope, articleId: 'p03-article'};
const conversationId = 'p03-image-conversation';
const invocationId = 'p03-invocation';
const artifact = {artifactId: 'p03-picture', version: '1', mediaType: 'image/png', byteSize: 465, contentDigest: 'digest'};
const state = {version: 1, latestMediaInvocationId: invocationId};
const onInsert = vi.fn(async () => undefined);
const props: ComponentProps<typeof ArticleImageGeneration> = {
  context: {scope, userId: 'p03-subject'}, target, models: [{
    displayName: 'Qwen Image',
    binding: {type: 'binding', id: 'qwen', version: '1'},
    capability: {type: 'capability', id: 'image', version: '1'},
    budgetRefs: ['p03-budget'],
    image: {size: '1024x1024', quality: 'standard', outputFormat: 'png'},
  }],
  active: true, editable: true, canInsert: true, onInsert,
};
const reply = <T,>(data: T) => ({httpStatus: 200, body: {success: true as const, code: '200', desc: 'OK', data}});

beforeEach(() => {
  vi.resetAllMocks();
  mocks.refresh.mockResolvedValue(state);
  vi.mocked(openArticleImageSession).mockResolvedValue(reply({
    target, conversationId, title: '文章生图', chatProfile: null,
  }));
});
afterEach(cleanup);

it('浏览器没有提交记录时仍恢复服务端最近的图片，确认插入后才提交给编辑器', async () => {
  vi.mocked(getInvocationStatus).mockImplementation(async () => reply({
    kind: 'MEDIA', invocationId, conversation: {conversationId}, state: 'SUCCEEDED', budgetState: 'SETTLED', resultAvailable: true,
  }) as never);
  vi.mocked(getInvocationResult).mockImplementation(async () => reply({
    kind: 'MEDIA', invocationId, result: {value: {artifacts: [artifact]}},
  }) as never);
  render(<ArticleImageGeneration {...props}/>);
  await screen.findByAltText('插图预览');
  expect(onInsert).not.toHaveBeenCalled();
  expect(getInvocationStatus).toHaveBeenCalledWith({scope, invocationId}, expect.anything());
  fireEvent.click(screen.getByRole('button', {name: '插入正文'}));
  await screen.findByText('图片已在当前正文中，可随文章保存。');
  expect(onInsert).toHaveBeenCalledOnce();
  expect(onInsert).toHaveBeenCalledWith({conversationId, invocationId, artifact});
});

it('权限不足时不打开会话，生成确认显示服务端费用并将取消结果交回原命令', async () => {
  const {rerender} = render(<ArticleImageGeneration {...props} editable={false}/>);
  expect(screen.getByText('需要文章编辑权限才能生成插图。')).toBeTruthy();
  expect(openArticleImageSession).not.toHaveBeenCalled();
  mocks.refresh.mockResolvedValue({version: 0});
  mocks.confirm.mockResolvedValue(false);
  mocks.start.mockImplementation(async (intent, _draft, confirm) => {
    expect(intent).toMatchObject({mode: 'IMAGE_GENERATION', conversationId, prompt: '红圈', modelBudgetRef: 'p03-budget'});
    expect(await confirm({fees: [{amount: '0.18', currency: 'CNY'}]})).toBe(false);
  });
  rerender(<ArticleImageGeneration {...props}/>);
  fireEvent.change(await screen.findByRole('textbox', {name: '插图描述'}), {target: {value: '红圈'}});
  fireEvent.click(screen.getByRole('button', {name: '生成插图'}));
  await waitFor(() => expect(mocks.confirm).toHaveBeenCalledWith(expect.objectContaining({
    title: '确认生成一张文章插图', content: expect.objectContaining({props: {children: ['本次费用上限 ', '0.18 CNY', '。']}}),
  })));
  expect(onInsert).not.toHaveBeenCalled();
});
