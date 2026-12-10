import {act, cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {ConfigProvider} from 'antd';
import type {ComponentProps} from 'react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import BusinessChatPanel from '@/features/ai/BusinessChatPanel';
import {ChatAttachmentMenu} from '@/features/ai/ChatImageUploads';
import {
  type ChatMediaOption,
  type ChatModelOption,
  type ConversationResponse,
  discoverChatOptions,
  getConversation
} from '@/services/arte-ai';
import {type ArticleAiLink, articleChatWindow, articleConversationOrigin} from '@/services/arte-article/ai';
import {getWorkspace} from '@/services/platform/workspace';
import * as modelUsage from '@/services/platform/modelUsage';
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
vi.mock('@/services/platform/modelUsage', async original => ({
  ...await original<typeof import('@/services/platform/modelUsage')>(),
  getModelUsageChecks: vi.fn(), getModelUsagePreparation: vi.fn(), prepareModelUsage: vi.fn(),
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

it('从添加菜单引用当前文章的固定选区', async () => {
  const capture = vi.fn(() => ({
    base: props.base, range: {nodeId: 'paragraph', from: 2, to: 5}, text: '选中文字', before: '', after: '',
  }));
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link}));
  render(<ArticleAiSidebar {...props} capture={capture}/>);
  await screen.findByText('已打开文章聊天');
  const picker = vi.mocked(BusinessChatPanel).mock.lastCall?.[0].presentation?.renderMaterialPicker;
  expect(picker).toBeDefined();
  const onChange = vi.fn();
  render(<ConfigProvider theme={{token: {motion: false}}}>
    <ChatAttachmentMenu unavailable={{}} onFiles={vi.fn()}
      renderMaterials={onClose => picker?.({materials: [], onChange, disabled: false, onClose})}/>
  </ConfigProvider>);
  const add = screen.getByRole('button', {name: '添加附件或资料'});
  fireEvent.click(add);
  fireEvent.click(await screen.findByRole('button', {name: '引用资料'}));
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '选择资料类型'}));
  fireEvent.click(await screen.findByText('当前选区'));
  fireEvent.click(screen.getByRole('button', {name: '添加资料'}));
  expect(capture).toHaveBeenCalledOnce();
  expect(onChange).toHaveBeenCalledWith([{
    label: '正文选区',
    preview: '选中文字',
    selection: {resourceType: 'article', resourceId: target.articleId, version: '1', rangeRef: 'paragraph:2:5'},
  }]);
  expect(add).toHaveAttribute('aria-expanded', 'false');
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

it('侧栏收窄时缩小间距并切换图标，放宽后恢复文字', async () => {
  let width = 500;
  const callbacks: ResizeObserverCallback[] = [];
  const originalRect = HTMLElement.prototype.getBoundingClientRect;
  const rect = vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
    const measured = this.classList.contains('article-ai-sidebar') ? width
      : this.parentElement?.classList.contains('article-ai-tab-measure') ? 56 : undefined;
    return measured === undefined ? originalRect.call(this) : {width: measured, height: 20, top: 0, left: 0,
      right: measured, bottom: 20, x: 0, y: 0, toJSON: () => ({})};
  });
  vi.stubGlobal('ResizeObserver', class {
    constructor(callback: ResizeObserverCallback) { callbacks.push(callback); }
    observe() {}
    unobserve() {}
    disconnect() {}
  });
  try {
    render(<ArticleAiSidebar {...props} initialConversationId={undefined} onInsertImage={vi.fn()}/>);
    const tab = screen.getByRole('tab', {name: '写作任务'});
    expect(tab.querySelector('svg')).toBeNull();
    const resize = (next: number) => {
      width = next;
      act(() => callbacks.forEach(callback => callback([], {} as ResizeObserver)));
    };
    resize(350);
    expect(tab.querySelector('svg')).toBeNull();
    expect(screen.getByRole('tab', {name: '会话列表'}).parentElement).toHaveStyle({marginInlineStart: '13.5px'});
    resize(330);
    const iconTab = screen.getByRole('tab', {name: '写作任务'});
    expect(iconTab.querySelector('svg')).not.toBeNull();
    expect(iconTab.closest('.ant-tabs')).toHaveStyle({'--article-ai-icon-width': '62px'});
    expect(parseFloat(screen.getByRole('tab', {name: '会话列表'}).parentElement!.style.marginInlineStart)).toBe(0);
    resize(180);
    expect(iconTab.closest('.ant-tabs')).toHaveStyle({'--article-ai-icon-width': '36px'});
    resize(340);
    expect(screen.getByRole('tab', {name: '写作任务'}).querySelector('svg')).not.toBeNull();
    resize(350);
    expect(screen.getByRole('tab', {name: '写作任务'}).querySelector('svg')).toBeNull();
  } finally {
    cleanup();
    rect.mockRestore();
    vi.unstubAllGlobals();
  }
});

it.each(['聊天', '插图'] as const)('文章%s主动选用生图模型后才自动准备本人预算', async surface => {
  const unprepared = {...media, resourceId: 'image-resource', budgetRefs: []};
  const preparable: modelUsage.ModelUsagePreparation = {
    scope, resource: {tenantId: scope.tenantId, type: 'model', resourceId: unprepared.resourceId}, binding: media.binding,
    rate: {type: 'rate', id: 'image-rate', version: '1'}, state: 'PREPARABLE',
    reason: 'BUDGET_NOT_PREPARED', budgetRefs: [], allowedActions: ['PREPARE_OWN_BUDGET'],
    approvedLimit: {amount: '100', currency: 'CNY'},
  };
  const ready: modelUsage.ModelUsagePreparation = {...preparable, state: 'READY', reason: 'READY', budgetRefs: media.budgetRefs};
  let prepared = false;
  vi.mocked(discoverChatOptions).mockImplementation(async () => reply({
    modelOptions: [model], mediaOptions: [prepared ? {...unprepared, budgetRefs: ready.budgetRefs} : unprepared],
  }));
  vi.mocked(modelUsage.getModelUsageChecks).mockRejectedValue(new Error('诊断不可读'));
  vi.mocked(modelUsage.getModelUsagePreparation).mockImplementation(async () => prepared ? ready : preparable);
  vi.mocked(modelUsage.prepareModelUsage).mockImplementation(async () => {
    prepared = true;
    return {operationId: 'prepare-image', status: 1, delivery: 0, value: ready, resultVersion: 0, acceptedAt: timestamp, completedAt: timestamp};
  });
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link}));
  render(<ArticleAiSidebar {...props} onInsertImage={vi.fn()} canInsertImage/>);
  await screen.findByText('已打开文章聊天');
  await waitFor(() => expect(vi.mocked(BusinessChatPanel).mock.lastCall?.[0].mediaOptions?.[0]).toEqual(unprepared));
  if (surface === '插图') {
    fireEvent.click(screen.getByRole('tab', {name: '文章生图'}));
    await screen.findByText('独立插图任务');
  }
  expect(modelUsage.prepareModelUsage).not.toHaveBeenCalled();
  const select = surface === '聊天' ? vi.mocked(BusinessChatPanel).mock.lastCall?.[0].onChooseMedia
    : vi.mocked(ArticleImageGeneration).mock.lastCall?.[0].onChooseModel;
  expect(select).toBeDefined();
  act(() => select?.(unprepared));
  await waitFor(() => expect(modelUsage.prepareModelUsage).toHaveBeenCalledExactlyOnceWith(
    {scope, resourceId: unprepared.resourceId, binding: media.binding}, expect.any(String)));
  await waitFor(() => {
    const options = surface === '聊天' ? vi.mocked(BusinessChatPanel).mock.lastCall?.[0].mediaOptions
      : vi.mocked(ArticleImageGeneration).mock.lastCall?.[0].models;
    expect(options?.[0].budgetRefs).toEqual(ready.budgetRefs);
  });
  expect(screen.queryByRole('button', {name: '准备此模型用于聊天'})).not.toBeInTheDocument();
});
