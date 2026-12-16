import {act, cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import {ConfigProvider} from 'antd';
import type {ComponentProps} from 'react';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import BusinessChatPanel from '@/features/ai/BusinessChatPanel';
import {
  readConversationConfiguration,
  readRecentConversationConfiguration,
  rememberConversationConfiguration,
  saveConversationConfiguration,
} from '@/features/ai/conversationConfiguration';
import {storageKey, writeValue} from '@/features/ai/storage';
import {ChatAttachmentMenu} from '@/features/ai/ChatImageUploads';
import {
  type ChatMediaOption,
  type ChatModelOption,
  type ConversationListItem,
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
vi.mock('@/features/ai/BusinessChatPanel', () => ({
  default: vi.fn(() => <div>已打开文章聊天<input aria-label="消息草稿"/></div>),
}));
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
  chatProfile: null, resources: [], createdAt: timestamp, updatedAt: timestamp, publicChatCommands: true,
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
  base: {articleVersion: 1, revisionNo: 1},
  savedArticleRevision: 1,
  instance: 'editor',
  clean: true,
  editable: true,
  chapters: [],
  documentBytes: 0,
  capture: vi.fn(), onAdopt: vi.fn(), onNavigate: vi.fn(),
};
const context = {userId: props.subjectId, scope};
const configurationKey = storageKey(context, 'configuration', conversation.conversationId);
const legacyKey = storageKey(context, 'article-sidebar-chat-config', target.articleId);
const initialConfiguration = {
  ...scope, bindingId: model.binding.id, bindingVersion: model.binding.version,
  capabilityId: model.capability.id, capabilityVersion: model.capability.version,
  budgetRef: 'budget', ...model.defaults, temperature: null, topP: null,
};

function listConversations(...items: ConversationResponse[]) {
  const records: ConversationListItem[] = items.map(item => ({
    conversationId: item.conversationId, title: item.title, metadataVersion: 1,
    pinned: false, previewText: null, userMessageCount: 0, lastMessageGeneratedAt: null,
    sortActivityAt: timestamp, createdAt: timestamp, statisticsReady: true,
    titleManuallyEdited: true, autoTitleResolved: false,
  }));
  vi.mocked(articleChatWindow).mockResolvedValue(reply({
    pinned: emptyPage, normal: {...emptyPage, records, total: records.length},
    anchorConversationId: null, anchorFallback: false,
  }));
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>(finish => {
    resolve = finish;
  });
  return {resolve, promise};
}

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

it('AI 子标签支持键盘移动焦点，并关联当前面板', async () => {
  render(<ArticleAiSidebar {...props} initialConversationId={undefined}/>);

  const tasks = screen.getByRole('tab', {name: '写作任务'});
  const directory = screen.getByRole('tab', {name: '会话列表'});
  const sources = screen.getByRole('tab', {name: '资料引用'});
  tasks.focus();
  fireEvent.keyDown(tasks, {key: 'ArrowLeft'});
  expect(sources).toHaveFocus();
  expect(tasks).toHaveAttribute('aria-selected', 'true');
  fireEvent.keyDown(sources, {key: 'Home'});
  expect(tasks).toHaveFocus();
  fireEvent.keyDown(tasks, {key: 'ArrowRight'});
  expect(directory).toHaveFocus();

  fireEvent.keyDown(directory, {key: 'Enter'});
  expect(directory).toHaveAttribute('aria-selected', 'true');
  expect(directory).toHaveAttribute('tabindex', '0');
  const panel = screen.getByRole('tabpanel', {name: '会话列表'});
  expect(panel.id).toBe(directory.getAttribute('aria-controls'));
  expect(await within(panel).findByText('此文章还没有关联会话。')).toBeVisible();
});

it('从待发送资料打开资料引用草稿并保留消息输入', async () => {
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link}));
  render(<ArticleAiSidebar {...props}/>);
  const draft = await screen.findByRole('textbox', {name: '消息草稿'});
  fireEvent.change(draft, {target: {value: '还未发送的问题'}});
  const presentation = vi.mocked(BusinessChatPanel).mock.lastCall?.[0].presentation;
  expect(presentation?.onOpenSources).toBeDefined();
  act(() => presentation?.onOpenSources?.());
  const sources = screen.getByRole('tabpanel', {name: '资料引用'});
  expect(within(sources).getByText('本轮草稿资料')).toBeVisible();
  fireEvent.click(screen.getByRole('tab', {name: '消息列表'}));
  expect(screen.getByRole('textbox', {name: '消息草稿'})).toBe(draft);
  expect(draft).toHaveValue('还未发送的问题');
});

it('未打开会话时，配置和消息页使用统一的入口按钮，附件入口仍打开文件选择', async () => {
  render(<ArticleAiSidebar {...props} initialConversationId={undefined}/>);

  fireEvent.click(screen.getByRole('tab', {name: '会话配置'}));
  const settings = screen.getByRole('tabpanel', {name: '会话配置'});
  const settingsChoose = within(settings).getByRole('button', {name: '选择或创建会话'});
  expect(settingsChoose.closest('.article-ai-scroll')).toBeInTheDocument();
  expect(settingsChoose).toHaveClass('ant-btn-variant-outlined');

  fireEvent.click(screen.getByRole('tab', {name: '消息列表'}));
  const messages = screen.getByRole('tabpanel', {name: '消息列表'});
  const messagesChoose = within(messages).getByRole('button', {name: '选择或创建会话'});
  const attachment = await within(messages).findByRole('button', {name: '添加附件并开始会话'});
  const actions = messages.querySelector('.article-ai-scroll');
  expect(actions).toContainElement(messagesChoose);
  expect(actions).toContainElement(attachment);
  expect(messagesChoose).toHaveClass('ant-btn-variant-outlined');
  expect(attachment).toHaveClass('ant-btn-variant-outlined');

  const fileInput = messages.querySelector<HTMLInputElement>('input[type="file"]')!;
  const openPicker = vi.spyOn(fileInput, 'click');
  fireEvent.click(attachment);
  expect(openPicker).toHaveBeenCalledOnce();

  fireEvent.click(messagesChoose);
  expect(screen.getByRole('tab', {name: '会话列表'})).toHaveAttribute('aria-selected', 'true');
});

it('会话列表的两种空状态均在滚动区居中，搜索和创建保留在工具栏', async () => {
  render(<ArticleAiSidebar {...props} initialConversationId={undefined}/>);
  fireEvent.click(screen.getByRole('tab', {name: '会话列表'}));
  const directory = within(screen.getByRole('tabpanel', {name: '会话列表'}));
  const list = directory.getByRole('region', {name: '会话滚动列表'});
  expect(await within(list).findByText('此文章还没有关联会话。')).toBeVisible();
  expect(list).toHaveClass('is-empty');

  const search = directory.getByRole('textbox', {name: '搜索会话'});
  expect(list).not.toContainElement(search);
  expect(list).not.toContainElement(directory.getByRole('button', {name: '为本文新建会话'}));
  fireEvent.change(search, {target: {value: '无匹配标题'}});
  fireEvent.keyDown(search, {key: 'Enter'});
  const noResult = await directory.findByText('没有匹配的关联会话。');
  expect(noResult.closest('.ai-directory-scroll')).toHaveClass('is-empty');
});

it('本空间可以在侧栏打开独立会话，切回本文仍保留所选会话和草稿', async () => {
  const ordinary = {...conversation, title: '独立讨论'};
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link: null}));
  vi.mocked(getConversation).mockResolvedValue(reply(ordinary));
  render(<ArticleAiSidebar {...props} initialConversationId={undefined}/>);
  fireEvent.click(screen.getByRole('tab', {name: '会话列表'}));
  const search = screen.getByRole('textbox', {name: '搜索会话'});
  const articleScope = screen.getByRole('button', {name: '只显示当前文章会话'});
  expect(articleScope).toHaveAttribute('aria-pressed', 'true');
  fireEvent.change(search, {target: {value: '独立'}});
  fireEvent.keyDown(search, {key: 'Enter'});
  await screen.findByRole('button', {name: '查看本空间会话'});
  listConversations(ordinary);
  fireEvent.click(articleScope);
  expect(articleScope).toHaveAttribute('aria-pressed', 'false');
  expect(search).toHaveValue('独立');
  await waitFor(() => expect(articleChatWindow).toHaveBeenLastCalledWith(target, '独立', expect.anything(), expect.anything(), true));
  const row = (await screen.findByRole('button', {name: '打开会话：独立讨论'})).closest('li')!;
  fireEvent.doubleClick(row);
  const draft = await screen.findByRole('textbox', {name: '消息草稿'});
  fireEvent.change(draft, {target: {value: '独立会话中的草稿'}});
  expect(vi.mocked(BusinessChatPanel).mock.lastCall?.[0].presentation?.defaultArticle).toBeUndefined();
  fireEvent.click(screen.getByRole('tab', {name: '会话列表'}));
  fireEvent.click(articleScope);
  expect(articleScope).toHaveAttribute('aria-pressed', 'true');
  expect(search).toHaveValue('独立');
  await waitFor(() => expect(articleChatWindow).toHaveBeenLastCalledWith(target, '独立', expect.anything(), expect.anything(), false));
  fireEvent.click(screen.getByRole('tab', {name: '消息列表'}));
  expect(screen.getByRole('textbox', {name: '消息草稿'})).toBe(draft);
  expect(draft).toHaveValue('独立会话中的草稿');
});

it('从正文进入写作配置，应用模型后才可显式继续翻译', async () => {
  const continueTranslation = vi.fn();
  const view = render(<ArticleAiSidebar {...props} initialConversationId={undefined}/>);
  fireEvent.click(screen.getByRole('tab', {name: '会话列表'}));
  view.rerender(<ArticleAiSidebar {...props} initialConversationId={undefined}
                                  quickConfigurationRequest={1} onContinueTranslation={continueTranslation}/>);
  expect(screen.getByRole('tab', {name: '写作任务'})).toHaveAttribute('aria-selected', 'true');
  expect(document.activeElement).toHaveAttribute('aria-label', '文章写作模型和预算');
  expect(screen.queryByRole('button', {name: '继续翻译'})).not.toBeInTheDocument();

  fireEvent.mouseDown(await screen.findByRole('combobox', {name: '文章 AI 可用模型'}));
  fireEvent.click(await screen.findByText('视觉模型 · 1', {selector: '.ant-select-item-option-content'}));
  const resume = await screen.findByRole('button', {name: '继续翻译'});
  expect(continueTranslation).not.toHaveBeenCalled();
  fireEvent.click(resume);
  expect(continueTranslation).toHaveBeenCalledOnce();
});

it('立即打开配置页，核对期间显示等待，首次进入消息页才挂载聊天并保留草稿', async () => {
  listConversations(conversation);
  const origin = deferred<Awaited<ReturnType<typeof articleConversationOrigin>>>();
  const detail = deferred<Awaited<ReturnType<typeof getConversation>>>();
  vi.mocked(articleConversationOrigin).mockReturnValue(origin.promise);
  vi.mocked(getConversation).mockReturnValue(detail.promise);
  render(<ArticleAiSidebar {...props} initialConversationId={undefined}/>);

  const settingsTab = screen.getByRole('tab', {name: '会话配置'});
  const directoryTab = screen.getByRole('tab', {name: '会话列表'});
  fireEvent.click(directoryTab);
  fireEvent.click(await screen.findByRole('button', {name: `配置会话：${conversation.title}`}));
  expect(settingsTab).toHaveAttribute('aria-selected', 'true');
  const settings = within(screen.getByRole('tabpanel', {name: '会话配置'}));
  expect(settings.getByRole('status')).toHaveTextContent('正在打开会话…');
  expect(settings.getByText(`会话：${conversation.title}`)).toBeVisible();
  expect(settings.queryByRole('button', {name: '在完整聊天中打开'})).not.toBeInTheDocument();
  expect(getConversation).not.toHaveBeenCalled();

  await act(async () => origin.resolve(reply({link})));
  expect(settings.getByRole('status')).toHaveTextContent('正在打开会话…');
  await act(async () => detail.resolve(reply(conversation)));
  expect(settings.getByRole('button', {name: '查看侧栏消息'})).toBeVisible();
  expect(BusinessChatPanel).not.toHaveBeenCalled();

  fireEvent.click(settings.getByRole('button', {name: '查看侧栏消息'}));
  const draft = await screen.findByRole('textbox', {name: '消息草稿'});
  fireEvent.change(draft, {target: {value: '切页前的草稿'}});
  fireEvent.click(settingsTab);
  fireEvent.click(directoryTab);
  fireEvent.click(screen.getByRole('button', {name: `配置会话：${conversation.title}`}));
  expect(settingsTab).toHaveAttribute('aria-selected', 'true');
  expect(settings.queryByText('正在打开会话…')).not.toBeInTheDocument();
  fireEvent.click(settings.getByRole('button', {name: '查看侧栏消息'}));
  expect(screen.getByRole('textbox', {name: '消息草稿'})).toBe(draft);
  expect(draft).toHaveValue('切页前的草稿');
  expect(articleConversationOrigin).toHaveBeenCalledTimes(1);
  expect(getConversation).toHaveBeenCalledTimes(1);
});

it('双击立即打开消息页，隐藏旧消息，失败可重试且忽略过期响应', async () => {
  const first = {...conversation, conversationId: 'first', title: '待打开 A'};
  const latest = {...conversation, conversationId: 'latest', title: '待打开 B'};
  listConversations(conversation, first, latest);
  const previousDetail = deferred<Awaited<ReturnType<typeof getConversation>>>();
  let latestAttempts = 0;
  vi.mocked(articleConversationOrigin).mockImplementation(async (_scope, id) => {
    if (id === latest.conversationId && ++latestAttempts === 1) throw new Error('暂时无法核对会话关联。');
    return reply({link: {...link, conversationId: id}});
  });
  vi.mocked(getConversation).mockImplementation(async ({conversationId}) => {
    if (conversationId === first.conversationId) return previousDetail.promise;
    return reply(conversationId === latest.conversationId ? latest : conversation);
  });
  render(<ArticleAiSidebar {...props}/>);
  const oldDraft = await screen.findByRole('textbox', {name: '消息草稿'});
  const directoryTab = screen.getByRole('tab', {name: '会话列表'});
  const messagesTab = screen.getByRole('tab', {name: '消息列表'});
  fireEvent.click(directoryTab);
  const firstRow = (await screen.findByRole('button', {name: `打开会话：${first.title}`})).closest('li')!;
  fireEvent.doubleClick(firstRow, {detail: 2});
  expect(messagesTab).toHaveAttribute('aria-selected', 'true');
  expect(screen.getByText('正在打开会话…')).toBeVisible();
  expect(oldDraft).not.toBeVisible();
  await waitFor(() => expect(getConversation).toHaveBeenCalledWith({
    scope,
    conversationId: first.conversationId
  }, expect.anything()));

  fireEvent.click(directoryTab);
  const secondRow = screen.getByRole('button', {name: `打开会话：${latest.title}`}).closest('li')!;
  fireEvent.doubleClick(secondRow, {detail: 2});
  const messages = within(screen.getByRole('tabpanel', {name: '消息列表'}));
  expect(await messages.findByText('暂时无法核对会话关联。')).toBeVisible();
  expect(oldDraft).not.toBeVisible();
  fireEvent.click(messages.getByRole('button', {name: /重\s*试/}));
  expect(await messages.findByRole('textbox', {name: '消息草稿'})).not.toBe(oldDraft);
  await act(async () => previousDetail.resolve(reply(first)));
  expect(vi.mocked(BusinessChatPanel).mock.lastCall?.[0].conversation.conversationId).toBe(latest.conversationId);
  expect(vi.mocked(BusinessChatPanel).mock.calls.some(([value]) => value.conversation.conversationId === first.conversationId)).toBe(false);
});

async function openChatParameters() {
  await screen.findByText('已打开文章聊天');
  fireEvent.click(screen.getByRole('tab', {name: '会话配置'}));
  fireEvent.click(screen.getByText('发送参数', {selector: 'summary'}));
  await waitFor(() => expect(screen.getByLabelText('最大输入 Token')).toBeVisible());
}

it('首次选择会话模型和恢复推荐值时都使用共享额度', async () => {
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link}));
  const large: ChatModelOption = {
    ...model, contextWindowTokens: 128_000,
    limits: {...model.limits, maxInputTokens: 127_999, maxOutputTokens: 64_000, maxTimeoutSeconds: 240},
  };
  vi.mocked(discoverChatOptions).mockResolvedValue(reply({modelOptions: [large]}));
  // A recent configuration from a replaced model version must not become the new conversation's configuration.
  rememberConversationConfiguration(context, {...initialConfiguration, bindingVersion: 'obsolete'});
  render(<ArticleAiSidebar {...props}/>);
  await screen.findByText('已打开文章聊天');
  fireEvent.click(screen.getByRole('tab', {name: '会话配置'}));
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '会话模型'}));
  fireEvent.click(await screen.findByText('视觉模型 · 1', {selector: '.ant-select-item-option-content'}));
  await openChatParameters();
  const recommended = {...initialConfiguration, maxInputTokens: 96_000, maxOutputTokens: 32_000, timeoutSeconds: 120};
  expect(readConversationConfiguration(configurationKey).value).toEqual(recommended);
  expect(readRecentConversationConfiguration(context)).toEqual(recommended);
  fireEvent.change(screen.getByLabelText('最大输出 Token'), {target: {value: '300'}});
  fireEvent.click(screen.getByRole('button', {name: '使用模型推荐值'}));
  expect(screen.getByLabelText('最大输入 Token')).toHaveValue(96_000);
  expect(screen.getByLabelText('最大输出 Token')).toHaveValue(32_000);
  expect(screen.getByLabelText('超时（秒）')).toHaveValue(120);
});

it('继承本空间最近的兼容配置并为该会话保存；重新进入时优先使用已保存值', async () => {
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link}));
  const recent = {
    ...initialConfiguration,
    maxInputTokens: 1234,
    maxOutputTokens: 321,
    timeoutSeconds: 45,
    temperature: 0.3
  };
  rememberConversationConfiguration(context, recent);
  const view = render(<ArticleAiSidebar {...props}/>);
  await openChatParameters();
  await waitFor(() => expect(readConversationConfiguration(configurationKey).value).toEqual(recent));
  view.unmount();
  const newer = {...recent, maxInputTokens: 2000};
  rememberConversationConfiguration(context, newer);
  render(<ArticleAiSidebar {...props}/>);
  await openChatParameters();
  expect(screen.getByLabelText('最大输入 Token')).toHaveValue(1234);
  expect(readRecentConversationConfiguration(context)).toEqual(newer);
});

it('校验实际值域并撤销修改，只应用当前会话的参数', async () => {
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link}));
  writeValue(legacyKey, initialConfiguration);
  const onQuickModel = vi.fn();
  render(<ArticleAiSidebar {...props} onQuickModel={onQuickModel}/>);
  await openChatParameters();
  const input = screen.getByLabelText('最大输入 Token');
  expect(input).toHaveValue(2048);
  expect(input).toHaveAttribute('placeholder', '1～4,096');
  expect(screen.queryByRole('button', {name: '应用参数'})).not.toBeInTheDocument();
  fireEvent.change(input, {target: {value: ''}});
  expect(screen.getByText('请填写此项。')).toBeVisible();
  expect(screen.getByRole('button', {name: '应用参数'})).toBeDisabled();
  fireEvent.change(input, {target: {value: '4100'}});
  expect(screen.getByText('请输入 1～4,096 范围内的整数。')).toBeVisible();
  fireEvent.click(screen.getByRole('button', {name: '取消修改'}));
  expect(input).toHaveValue(2048);
  expect(readConversationConfiguration(configurationKey).value).toBeNull();
  fireEvent.change(input, {target: {value: '1900'}});
  fireEvent.click(screen.getByRole('button', {name: '应用参数'}));
  expect(readConversationConfiguration(configurationKey).value).toEqual({
    ...initialConfiguration,
    maxInputTokens: 1900
  });
  expect(readRecentConversationConfiguration(context)?.maxInputTokens).toBe(1900);
  expect(vi.mocked(BusinessChatPanel).mock.lastCall?.[0].config?.maxInputTokens).toBe(1900);
  expect(onQuickModel).toHaveBeenLastCalledWith(initialConfiguration, model.displayName);
});

it('恢复完整聊天的配置，保护侧栏的参数草稿，并识别清除状态', async () => {
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link}));
  writeValue(legacyKey, initialConfiguration);
  saveConversationConfiguration(configurationKey, {...initialConfiguration, maxInputTokens: 1700}, 'chat');
  render(<ArticleAiSidebar {...props}/>);
  await openChatParameters();
  const input = screen.getByLabelText('最大输入 Token');
  expect(input).toHaveValue(1700);
  fireEvent.change(input, {target: {value: '1600'}});
  act(() => {
    saveConversationConfiguration(configurationKey, {...initialConfiguration, maxInputTokens: 1500}, 'chat');
  });
  expect(input).toHaveValue(1600);
  expect(screen.getByText('已应用配置有更新，请取消修改后再编辑。')).toBeVisible();
  expect(screen.getByRole('button', {name: '应用参数'})).toBeDisabled();
  fireEvent.click(screen.getByRole('button', {name: '取消修改'}));
  expect(input).toHaveValue(1500);
  act(() => {
    saveConversationConfiguration(configurationKey, 'cleared', 'chat');
  });
  expect(screen.queryByLabelText('最大输入 Token')).not.toBeInTheDocument();
  expect(screen.getByText('请先在上方选择可用模型和兼容预算。')).toBeVisible();
});

it('切换会话模型时保留兼容参数并指出具体的调整', async () => {
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link}));
  const small = {
    ...model,
    displayName: '小容量模型',
    binding: {...model.binding, id: 'small'},
    contextWindowTokens: 2200
  };
  vi.mocked(discoverChatOptions).mockResolvedValue(reply({modelOptions: [model, small]}));
  saveConversationConfiguration(configurationKey, initialConfiguration, 'chat');
  render(<ArticleAiSidebar {...props}/>);
  await openChatParameters();
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '会话模型'}));
  fireEvent.click(await screen.findByText('小容量模型 · 1', {selector: '.ant-select-item-option-content'}));
  expect(await screen.findByText('已按当前模型调整 最大输出 Token 256 → 152。')).toBeVisible();
  expect(screen.getByLabelText('最大输入 Token')).toHaveValue(2048);
  expect(screen.getByLabelText('最大输出 Token')).toHaveValue(152);
  expect(screen.getByLabelText('超时（秒）')).toHaveValue(30);
});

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
  render(<ArticleAiSidebar {...props} capture={capture} savedArticleRevision={3}/>);
  await screen.findByText('已打开文章聊天');
  const presentation = vi.mocked(BusinessChatPanel).mock.lastCall?.[0].presentation;
  expect(presentation?.defaultArticle).toEqual({
    label: props.title,
    selection: {resourceType: 'article', resourceId: target.articleId, version: '3', rangeRef: '@md1:whole'},
    hasUnsavedChanges: false,
  });
  const picker = presentation?.renderMaterialPicker;
  expect(picker).toBeDefined();
  const onChange = vi.fn();
  render(<ConfigProvider theme={{token: {motion: false}}}>
    <ChatAttachmentMenu unavailable={{}} onFiles={vi.fn()}
      renderMaterials={onClose => picker?.({materials: [], onChange, disabled: false, onClose})}/>
  </ConfigProvider>);
  const add = screen.getByRole('button', {name: '添加附件或资料'});
  fireEvent.click(add);
  fireEvent.click(await screen.findByRole('button', {name: '引用资料'}));
  fireEvent.click(await screen.findByText('当前选区'));
  fireEvent.click(screen.getByRole('button', {name: '添加资料'}));
  expect(capture).toHaveBeenCalledOnce();
  expect(onChange).toHaveBeenCalledWith([{
    label: '正文选区',
    preview: '选中文字',
    selection: {resourceType: 'article', resourceId: target.articleId, version: '1', rangeRef: '@md1:range:paragraph:2:5'},
  }]);
  expect(add).toHaveAttribute('aria-expanded', 'false');
});

it('固定章节按目录深度缩进，父章节覆盖一并选中的子章节', async () => {
  const chapters = [
    {id: 'payment', title: '支付分类', level: 2},
    {id: 'bank', title: '银行卡收单', level: 4},
    {id: 'online', title: '线上收单', level: 5},
    {id: 'history', title: '支付发展历史', level: 2},
  ];
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link}));
  render(<ArticleAiSidebar {...props} chapters={chapters}/>);
  await screen.findByText('已打开文章聊天');
  const picker = vi.mocked(BusinessChatPanel).mock.lastCall?.[0].presentation?.renderMaterialPicker;
  const onChange = vi.fn();
  render(picker?.({materials: [], onChange, disabled: false, onClose: vi.fn()}));

  fireEvent.click(await screen.findByText('固定章节'));
  fireEvent.mouseDown(screen.getByRole('combobox', {name: '选择固定章节'}));
  const parent = await screen.findByText('支付分类', {selector: 'span'});
  const child = screen.getByText('银行卡收单', {selector: 'span'});
  expect(parseFloat(parent.style.paddingInlineStart)).toBe(0);
  expect(child.style.paddingInlineStart).toBe('12px');
  expect(screen.getByText('线上收单', {selector: 'span'}).style.paddingInlineStart).toBe('24px');
  expect(parseFloat(screen.getByText('支付发展历史', {selector: 'span'}).style.paddingInlineStart)).toBe(0);
  fireEvent.click(parent);
  fireEvent.click(child);
  fireEvent.click(screen.getByRole('button', {name: '添加资料'}));
  expect(onChange).toHaveBeenCalledWith([{
    label: '支付分类',
    selection: {resourceType: 'article', resourceId: target.articleId, version: '1', rangeRef: '@md1:chapter:payment'},
  }]);
});

it('改选光标附近会替换默认全文并保留其他文章', async () => {
  const captureChatCursor = vi.fn(() => ({base: props.base, insertion: {nodeId: 'paragraph', offset: 2},
    hasBefore: true, hasAfter: true}));
  vi.mocked(articleConversationOrigin).mockResolvedValue(reply({link}));
  render(<ArticleAiSidebar {...props} captureChatCursor={captureChatCursor} savedArticleRevision={3}/>);
  await screen.findByText('已打开文章聊天');
  const presentation = vi.mocked(BusinessChatPanel).mock.lastCall?.[0].presentation;
  const original = presentation?.defaultArticle;
  const reference = {label: '其他文章', selection: {resourceType: 'article', resourceId: 'other', version: '1'}};
  const onChange = vi.fn();
  render(<ConfigProvider theme={{token: {motion: false}}}>
    {original && presentation?.renderMaterialPicker?.({materials: [original, reference], onChange, disabled: false, onClose: vi.fn()})}
  </ConfigProvider>);
  fireEvent.click(await screen.findByText('光标附近'));
  fireEvent.click(screen.getByRole('button', {name: '添加资料'}));
  expect(captureChatCursor).toHaveBeenCalledOnce();
  expect(onChange).toHaveBeenCalledWith([
    {label: '光标前文', selection: expect.objectContaining({resourceId: target.articleId, rangeRef: '@md1:before:paragraph:2:1'})},
    {label: '光标后文', selection: expect.objectContaining({resourceId: target.articleId, rangeRef: '@md1:after:paragraph:2:1'})},
    reference,
  ]);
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

it('按最长标签判断显示方式，极窄时保留图标和可访问名称，放宽后恢复文字', async () => {
  let width = 500;
  const callbacks: ResizeObserverCallback[] = [];
  const originalRect = HTMLElement.prototype.getBoundingClientRect;
  const rect = vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
    const measured = this.classList.contains('article-ai-sidebar') ? width
      : this.parentElement?.classList.contains('article-ai-tab-measure') ? (this.textContent === '会话配置' ? 64 : 48) : undefined;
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
    resize(410);
    expect(tab.querySelector('svg')).toBeNull();
    resize(398);
    const iconTab = screen.getByRole('tab', {name: '写作任务'});
    expect(iconTab.querySelector('svg')).not.toBeNull();
    fireEvent.click(screen.getByRole('tab', {name: '会话列表'}));
    resize(180);
    expect(screen.getByRole('tab', {name: '会话列表'})).toHaveAttribute('aria-selected', 'true');
    expect(screen.getByRole('tab', {name: '文章生图'}).querySelector('svg')).not.toBeNull();
    expect(screen.getByRole('tab', {name: '资料引用'}).querySelector('svg')).not.toBeNull();
    resize(404);
    expect(screen.getByRole('tab', {name: '写作任务'}).querySelector('svg')).not.toBeNull();
    resize(410);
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
