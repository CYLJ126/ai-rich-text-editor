import {cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import type {ComponentProps} from 'react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import BusinessChatPanel from '@/features/ai/BusinessChatPanel';
import {type ChatMediaOption, type ChatModelOption, type ConversationResponse, discoverChatOptions, getConversation} from '@/services/arte-ai';
import {type ArticleAiLink, articleChatWindow, articleConversationOrigin} from '@/services/arte-article/ai';
import {getWorkspace} from '@/services/platform/workspace';
import ArticleAiSidebar from './ArticleAiSidebar';
import ArticleImageGeneration from './ArticleImageGeneration';

vi.mock('@umijs/max', () => ({getLocale: () => 'zh-CN', history: {push: vi.fn()}, request: vi.fn()}));
vi.mock('@/features/ai/BusinessChatPanel', () => ({default: vi.fn(() => <div>已打开文章聊天</div>)}));
vi.mock('@/services/arte-ai', async original => ({
  ...await original<typeof import('@/services/arte-ai')>(), discoverChatOptions: vi.fn(), getConversation: vi.fn(),
}));
vi.mock('@/services/arte-article/ai', async original => ({
  ...await original<typeof import('@/services/arte-article/ai')>(), articleChatWindow: vi.fn(), articleConversationOrigin: vi.fn(),
}));
vi.mock('@/services/platform/workspace', async original => ({
  ...await original<typeof import('@/services/platform/workspace')>(), getWorkspace: vi.fn(),
}));
vi.mock('./ArticleAiPanel', () => ({default: () => null, articleAiCompactControlsTheme: {}}));
vi.mock('./ArticleImageGeneration', () => ({default: vi.fn(() => <div>独立插图任务</div>)}));

const scope = {tenantId: 'tenant', workspaceId: 'workspace'};
const target = {scope, articleId: 'article'};
const timestamp = '2026-12-03T04:00:00Z';
const conversation: ConversationResponse = {
  conversationId: 'conversation', title: '文章聊天', version: 0, state: 'ACTIVE',
  chatProfile: null, resources: [], createdAt: timestamp, updatedAt: timestamp,
};
const link: ArticleAiLink = {conversationId: conversation.conversationId, title: conversation.title, target, chatProfile: null};
const model: ChatModelOption = {
  displayName: '视觉模型', binding: {type: 'binding', id: 'vision', version: '1'},
  capability: {type: 'capability', id: 'text', version: '1'}, contextWindowTokens: 8192,
  budgetRefs: ['budget'], imageInputSupported: true,
  limits: {maxInputTokens: 4096, maxOutputTokens: 512, maxInputBytes: 65536, maxOutputBytes: 65536, maxTimeoutSeconds: 120},
  defaults: {maxInputTokens: 2048, maxOutputTokens: 256, timeoutSeconds: 30},
};
const media: ChatMediaOption = {
  displayName: '千问生图', binding: {type: 'binding', id: 'image', version: '1'},
  capability: {type: 'capability', id: 'media', version: '1'}, budgetRefs: ['image-budget'],
  image: {size: '1024x1024', quality: 'standard', outputFormat: 'png'},
};
const reply = <T,>(data: T) => ({httpStatus: 200, body: {success: true as const, code: '200', desc: 'OK', data}});
const emptyPage = {records: [], nextCursor: null, hasMore: false, total: 0};
const props: ComponentProps<typeof ArticleAiSidebar> = {
  target, active: true, focusRequest: 0, subjectId: 'subject', title: '待验文章', initialConversationId: conversation.conversationId,
  base: {articleVersion: 1, revisionNo: 1}, instance: 'editor', clean: true, editable: true, chapters: [], documentBytes: 0,
  capture: vi.fn(), onAdopt: vi.fn(), onNavigate: vi.fn(),
};

beforeEach(() => {
  vi.clearAllMocks();
  localStorage.clear();
  sessionStorage.clear();
  vi.mocked(discoverChatOptions).mockResolvedValue(reply({modelOptions: [model], mediaOptions: [media]}));
  vi.mocked(getWorkspace).mockResolvedValue(reply({scope, name: '工作空间', state: 0, currentRole: 0, version: 1}));
  vi.mocked(articleChatWindow).mockResolvedValue(reply({pinned: emptyPage, normal: emptyPage, anchorConversationId: null, anchorFallback: false}));
  vi.mocked(getConversation).mockResolvedValue(reply(conversation));
});
afterEach(cleanup);

it('核实关联后将视觉和生图选项交给同一文章聊天入口', async () => {
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link}));
  render(<ArticleAiSidebar {...props}/>);
  await screen.findByText('已打开文章聊天');
  expect(getConversation).toHaveBeenCalledWith({scope, conversationId: conversation.conversationId}, expect.anything());
  expect(vi.mocked(BusinessChatPanel).mock.calls.some(([value]) => value.options[0]?.imageInputSupported === true
    && value.mediaOptions?.[0]?.binding.id === media.binding.id && value.presentation?.publicSend === true
    && value.context.scope.workspaceId === scope.workspaceId && value.conversation.conversationId === conversation.conversationId)).toBe(true);
});

it('拒绝使用来自另一篇文章的会话进入图片或媒体聊天', async () => {
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link: {...link, target: {...target, articleId: 'other'}}}));
  render(<ArticleAiSidebar {...props}/>);
  await screen.findByText('此会话与当前文章没有可用关联。');
  expect(getConversation).not.toHaveBeenCalled();
  expect(BusinessChatPanel).not.toHaveBeenCalled();
});

it('文章生图页签使用独立任务和显式插入回调', async () => {
  const insert = vi.fn(async () => undefined);
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link}));
  render(<ArticleAiSidebar {...props} onInsertImage={insert} canInsertImage/>);
  await screen.findByText('已打开文章聊天');
  expect(screen.queryByText('独立插图任务')).toBeNull();
  fireEvent.click(screen.getByRole('tab', {name: '文章生图'}));
  await screen.findByText('独立插图任务');
  await waitFor(() => expect(vi.mocked(ArticleImageGeneration).mock.calls.some(([received]) =>
    received.active && received.editable && received.canInsert && received.target.articleId === target.articleId
    && received.models[0]?.binding.id === media.binding.id && received.onInsert === insert)).toBe(true));
});
