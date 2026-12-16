import {
  Alert,
  Button,
  ConfigProvider,
  Flex,
  Input,
  Select,
  Tabs,
  type TabsProps,
  theme,
  Tooltip,
  Typography
} from 'antd';
import {FilePenLine, FileSearch, Image as ImageIcon, MessageSquareText, MessagesSquare, Settings2} from 'lucide-react';
import {history} from '@umijs/max';
import {useCallback, useEffect, useId, useLayoutEffect, useMemo, useRef, useState} from 'react';
import {MyDynamicIcon as DynamicIcon} from '@/components/DynamicIcon';
import {tinyScrollbarPopups} from '@/components/tinyScrollbarPopups';
import BusinessChatPanel, {type ChatInteractionState} from '@/features/ai/BusinessChatPanel';
import ChatSourcesPanel, {
  CHAT_SOURCES_TAB_LABEL,
  type ChatDraftSources,
  type ChatSourcesView
} from '@/features/ai/ChatSourcesPanel';
import {ChatImageFileTarget, ChatImagePicker, filterChatImageFiles} from '@/features/ai/ChatImageUploads';
import {CHAT_FILE_FORMAT_NOTICE} from '@/services/arte-ai/images';
import ChatConversationDefaults from '@/features/ai/ChatConversationDefaults';
import {referenceKey, toolBindingReference, useChatSelectionDirectory} from '@/features/ai/ChatComposer';
import {type ChatTestConfig, modelOptionKey} from '@/features/ai/config';
import ConversationDirectorySidebar from '@/features/ai/ConversationDirectorySidebar';
import ModelUsagePreparationPanel from '@/features/ai/ModelUsagePreparationPanel';
import {type BrowserContext, readValue, removeValue, storageKey, writeValue} from '@/features/ai/storage';
import {useConversationDirectory} from '@/features/ai/useConversationDirectory';
import {useConversationExecutionState} from '@/features/ai/useConversationExecutionState';
import {ACTION_SUCCESS_NOTICE_MS, useActionNotice} from '@/features/ai/useActionNotice';
import {useSidebarTabIcons} from '@/hooks/useSidebarTabIcons';
import messages from '@/locales/zh-CN/aiChat';
import {type ChatMediaOption, type ChatModelOption, discoverChatOptions, getConversation} from '@/services/arte-ai';
import {
  type ChatDefaultSettings,
  type ChatResultCandidate,
  getChatResultEvidence
} from '@/services/arte-ai/chatCommands';
import {
  type ArticleAiLink,
  articleChatActions,
  articleChatPage,
  articleChatWindow,
  articleConversationOrigin,
  createArticleChat,
  type NewArticleConversation,
} from '@/services/arte-article/ai';
import {getWorkspace} from '@/services/platform/workspace';
import {getWritingCapabilities} from '@/services/arte-article/writing';
import ArticleAutomationPanel from '@/features/article/automation/ArticleAutomationPanel';
import {useComponentHeight} from '@/utils/useDynamicHeight';
import ArticleAiPanel, {articleAiCompactControlsTheme, type ArticleAiPanelProps} from './ArticleAiPanel';
import ArticleChatProposal, {
  articleRejection,
  type CapturedChatCursor,
  type CapturedChatSpan,
  type ChatAdoption,
  readPendingArticleAdoption
} from './ArticleChatProposal';
import ArticleChatMaterials from './ArticleChatMaterials';
import {ARTICLE_MARKDOWN_WHOLE} from '@/features/ai/chatComposerDraft';
import ArticleCopiedChatHistory from './ArticleCopiedChatHistory';
import ArticleImageGeneration, {type ArticleImageResult} from './ArticleImageGeneration';
import ArticleChatParameters, {type ArticleChatParameterValues} from './ArticleChatParameters';
import {useArticleModelSelection} from './useArticleModelSelection';
import './articleAiSidebar.css';

type Tab = 'tasks' | 'images' | 'directory' | 'settings' | 'messages' | 'sources';
type ConversationTab = 'settings' | 'messages';
type ArticleConversation = { articleKey: string; id: string };
type PreparedArticleChat = { key: string; input: NewArticleConversation; question?: string };
const questionKey = (context: BrowserContext, articleId: string, conversationId: string) =>
  storageKey(context, 'article-chat-initial-question', JSON.stringify([articleId, conversationId]));
const tabLabels: Record<Tab, string> = {
  tasks: '写作任务', images: '文章生图', directory: '会话列表', settings: '会话配置', messages: '消息列表', sources: CHAT_SOURCES_TAB_LABEL,
};
const tabIcons = {tasks: FilePenLine, images: ImageIcon, directory: MessagesSquare, settings: Settings2,
  messages: MessageSquareText, sources: FileSearch};
type Props = Omit<ArticleAiPanelProps, 'open' | 'close' | 'inlineTasks' | 'sharedConfig' | 'sharedModel'> & {
  active: boolean;
  focusRequest: number;
  savedArticleRevision: number;
  captureChatCursor?: () => CapturedChatCursor | undefined;
  captureChatSpan?: () => CapturedChatSpan | undefined;
  onNavigate: (open: () => void, description?: string) => void;
  canInsertImage?: boolean;
  onInsertImage?: (result: ArticleImageResult) => Promise<void>;
};

const t = (key: string) => messages[`app.aiChat.${key}` as keyof typeof messages] ?? key;
const settingsSelectProps = {
  virtual: false,
  classNames: {popup: {list: 'tiny-scrollbar'}},
  maxTagCount: 'responsive' as const,
};

const conversationTitleTime = new Intl.DateTimeFormat('en-GB', {
  timeZone: 'Asia/Shanghai', year: 'numeric', month: '2-digit', day: '2-digit',
  hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
});

function defaultConversationTitle(title: string) {
  const {year, month, day, hour, minute} = Object.fromEntries(
    conversationTitleTime.formatToParts(new Date()).map(({type, value}) => [type, value]),
  );
  const timestamp = `${year}${month}${day}${hour}${minute}`;
  const articleTitle = title.trim().slice(0, 256 - timestamp.length).replace(/[\uD800-\uDBFF]$/, '');
  return `${articleTitle}${timestamp}`;
}

export default function ArticleAiSidebar(props: Props) {
  const {target, active, focusRequest} = props;
  const {token: {colorTextTertiary}} = theme.useToken();
  const sidebar = useRef<HTMLElement>(null);
  const writingConfiguration = useRef<HTMLDivElement>(null);
  const lastQuickConfiguration = useRef(0);
  const tabMeasure = useRef<HTMLDivElement>(null);
  const tabsId = useId();
  const hasImageTab = !!props.onInsertImage;
  const tabs: Tab[] = ['tasks', ...(hasImageTab ? ['images' as const] : []), 'directory', 'settings', 'messages', 'sources'];
  const iconsOnly = useSidebarTabIcons(sidebar, tabMeasure, tabs.length, 16, active);
  const [sidebarTop, setSidebarTop] = useState(0);
  const height = useComponentHeight(sidebarTop, 0);
  const lastFocusRequest = useRef(0);
  useLayoutEffect(() => {
    const section = sidebar.current;
    if (!active || !section) return;
    const measureTop = () => {
      if (section.getClientRects().length) setSidebarTop(Math.max(0, section.getBoundingClientRect().top));
    };
    measureTop();
    const observer = new ResizeObserver(measureTop);
    if (section.parentElement) observer.observe(section.parentElement);
    window.addEventListener('resize', measureTop);
    return () => {
      observer.disconnect();
      window.removeEventListener('resize', measureTop);
    };
  }, [active]);
  useEffect(() => {
    if (!active || focusRequest === lastFocusRequest.current) return;
    sidebar.current?.focus({preventScroll: true});
    lastFocusRequest.current = focusRequest;
  }, [active, focusRequest]);

  const context = useMemo<BrowserContext>(() => ({userId: props.chatUserId ?? props.subjectId, scope: target.scope}),
    [props.chatUserId, props.subjectId, target.scope.tenantId, target.scope.workspaceId]);
  const articleKey = JSON.stringify([context.userId, context.scope.tenantId, context.scope.workspaceId, target.articleId]);
  const legacyKey = storageKey(context, 'article-sidebar-chat-config', target.articleId);
  const [parameterEdit, setParameterEdit] = useState<{
    conversationId: string;
    base: ChatTestConfig;
    values: ArticleChatParameterValues;
  }>();
  const [options, setOptions] = useState<ChatModelOption[]>([]);
  const [mediaOptions, setMediaOptions] = useState<ChatMediaOption[]>([]);
  const [mediaSelection, setMediaSelection] = useState<{conversationId: string; key: string}>();
  const [illustrationModelKey, setIllustrationModelKey] = useState<string>();
  const [loading, setLoading] = useState(false);
  const [directoryRestricted, setDirectoryRestricted] = useState(false);
  const [modelError, setModelError] = useState('');
  const [modelRevision, setModelRevision] = useState(0);
  const [workspace, setWorkspace] = useState<{ name: string; writable: boolean }>();
  const [tab, setTab] = useState<Tab>('tasks');
  const [draftSources, setDraftSources] = useState<ChatDraftSources>();
  const [chapterReviewEnabled, setChapterReviewEnabled] = useState(false);
  const [resultSources, setResultSources] = useState<ChatSourcesView>();
  const [query, setQuery] = useState('');
  const [title, setTitle] = useState('');
  const [searchRevision, setSearchRevision] = useState(0);
  const [visited, setVisited] = useState(false);
  const [linked, setLinked] = useState<ArticleConversation & { origin: ArticleAiLink | null }>();
  const [workspaceDirectoryKey, setWorkspaceDirectoryKey] = useState<string>();
  useEffect(() => {
    setWorkspaceDirectoryKey(undefined);
    setQuery('');
    setTitle('');
  }, [articleKey]);
  const workspaceDirectory = workspaceDirectoryKey === articleKey;
  const [visitedMessages, setVisitedMessages] = useState<ArticleConversation>();
  const [opening, setOpening] = useState<ArticleConversation & {
    title?: string;
    error?: string;
    workspace: boolean
  }>();
  const conversationOpening = opening?.articleKey === articleKey ? opening : undefined;
  const navigation = useRef<AbortController | null>(null);
  const cancelOpening = useCallback(() => {
    navigation.current?.abort();
    navigation.current = null;
    setOpening(undefined);
  }, []);
  const [routeError, setRouteError] = useState('');
  const [interaction, setInteraction] = useState<ChatInteractionState>({pending: false, active: false});
  const [result, setResult] = useState<ChatAdoption | null>(null);
  const [copiedConversation, setCopiedConversation] = useState<string>();
  const [bringQuestion, setBringQuestion] = useState<ArticleConversation & { text: string }>();
  const [creationQuestion, setCreationQuestion] = useState<string>();
  const proposalRead = useRef<AbortController | null>(null);
  const [notice, setNotice] = useActionNotice();
  const [creation, setCreation] = useState<'editing' | 'submitting' | null>(null);
  const creating = creation === 'submitting';
  const [newImageFiles, setNewImageFiles] = useState<{conversationId?: string; files: File[]}>({files: []});
  const [startImageCreate, setStartImageCreate] = useState(false);
  const [budgetUnsafe, setBudgetUnsafe] = useState(false);
  const [adoptionRecovery, setAdoptionRecovery] = useState(false);
  const adoption = readPendingArticleAdoption(context, target);
  const directoryId = JSON.stringify(['article', target.articleId]);
  const createKey = storageKey(context, 'article-shared-chat-create', target.articleId);
  const [pendingCreate, setPendingCreate] = useState(() => !!readValue(createKey).value);
  const source = useMemo(() => ({
    window: async (request: { normalSize: number; anchorConversationId?: string }, signal: AbortSignal) => {
      const {normalSize, anchorConversationId} = request;
      return (await articleChatWindow(target, title, {
        normalSize,
        anchorConversationId
      }, {signal}, workspaceDirectory)).body.data;
    },
    next: async (request: { pinned: boolean; size: number; cursor?: string }, signal: AbortSignal) => {
      const {pinned, size, cursor} = request;
      return (await articleChatPage(target, title, {
        pinned,
        size,
        cursor: cursor ?? null
      }, {signal}, workspaceDirectory)).body.data;
    },
  }), [target.articleId, target.scope.tenantId, target.scope.workspaceId, title, workspaceDirectory]);
  const directory = useConversationDirectory(context.scope, context, source, directoryId, false);
  const current = useRef(directory);
  current.current = directory;
  const writable = workspace?.writable === true;
  useEffect(() => {
    const error = directory.listError;
    if (error instanceof Error && 'httpStatus' in error && [401, 403, 404].includes(Number(error.httpStatus))) {
      cancelOpening();
      setDirectoryRestricted(true);
      setLinked(undefined);
    } else if (!directory.listLoading && !error) setDirectoryRestricted(false);
  }, [cancelOpening, directory.listError, directory.listLoading]);
  const conversation = linked?.articleKey === articleKey && directory.selected?.conversationId === linked.id
    ? directory.selected : null;
  const origin = conversation ? linked?.origin : null;
  const ownArticleConversation = origin?.target.articleId === target.articleId;
  const foreignArticle = origin && !ownArticleConversation ? origin : null;
  const conversationId = conversation?.conversationId;
  const hasCopiedHistory = ownArticleConversation &&
    (origin?.hasCopiedHistory === true || copiedConversation === conversationId);
  const selectedQuestion = bringQuestion && bringQuestion.articleKey === articleKey && bringQuestion.id === conversationId ? bringQuestion : undefined;
  const initialQuestionKey = conversationId ? questionKey(context, target.articleId, conversationId) : undefined;
  useEffect(() => () => proposalRead.current?.abort(), [articleKey]);
  const refreshOrigin = !!origin && active;
  useEffect(() => {
    if (!refreshOrigin || !conversationId) return;
    const controller = new AbortController();
    const read = async () => {
      try {
        const {body: {data: {link}}} = await articleConversationOrigin(context.scope, conversationId, {signal: controller.signal});
        if (!controller.signal.aborted) setLinked(previous => previous?.articleKey === articleKey && previous.id === conversationId
          ? {...previous, origin: link} : previous);
      } catch {
        // Opening and sending still perform their own authorization checks.
      }
    };
    const onFocus = () => void read();
    const interval = window.setInterval(() => {
      if (document.visibilityState === 'visible') void read();
    }, 15_000);
    window.addEventListener('focus', onFocus);
    return () => {
      controller.abort();
      window.removeEventListener('focus', onFocus);
      window.clearInterval(interval);
    };
  }, [refreshOrigin, conversationId, articleKey, context]);
  const messagesVisible = active && tab === 'messages' && !conversationOpening;
  const messagesVisited = !!conversationId && visitedMessages?.articleKey === articleKey && visitedMessages.id === conversationId;
  useEffect(() => {
    if (messagesVisible && conversationId) setVisitedMessages({articleKey, id: conversationId});
  }, [messagesVisible, articleKey, conversationId]);
  const ready = !budgetUnsafe && !loading && !modelError;
  const writing = useArticleModelSelection({
    context, legacyKey, options, active: active && tab === 'tasks', ready,
    key: storageKey(context, 'article-writing-model', target.articleId), shared: false
  });
  const chat = useArticleModelSelection({
    context, legacyKey, options,
    active: active && !conversationOpening && (tab === 'settings' || tab === 'messages'),
    ready: ready && writable && !interaction.unsafeToLeave,
    key: conversationId ? storageKey(context, 'configuration', conversationId) : undefined, shared: true
  });
  const edit = parameterEdit?.conversationId === conversationId ? parameterEdit : undefined;
  const staleParameters = !!edit && edit.base !== chat.config;
  const dirty = !!chat.requestedModel || !!edit;
  const modelSettings = tab === 'tasks' ? writing : chat;
  const showModelFeedback = !conversationOpening || tab === 'tasks';
  const {model, requestedModel, selectedModel, compatibleBudgets, budget} = modelSettings;
  const showModel = tab === 'tasks' || tab === 'settings' && !!conversation && !creation && !conversationOpening;
  useEffect(() => {
    if (!active || tab !== 'sources' || !props.automation) return;
    const request = new AbortController();
    void getWritingCapabilities(request.signal).then(({data}) => {
      if (!request.signal.aborted) setChapterReviewEnabled(data.capabilities.chatChapterReview === true);
    }).catch(() => {
      if (!request.signal.aborted) setChapterReviewEnabled(false);
    });
    return () => request.abort();
  }, [active, tab, props.automation]);
  const showModelStatus = showModel && (loading || !!requestedModel || !modelSettings.config || (tab === 'settings' && !!edit));
  const modelDisabled = !ready || (tab !== 'tasks' && (!writable || !!edit || !!interaction.unsafeToLeave));
  useEffect(() => {
    props.onQuickModel?.(writing.requestedModel || modelError || (tab === 'tasks' && budgetUnsafe)
      ? null : writing.config ?? (active ? null : undefined), writing.appliedOption?.displayName);
  }, [props.onQuickModel, writing.config, writing.requestedModel, writing.appliedOption?.displayName, active, modelError, tab, budgetUnsafe]);
  const selectedMediaKey = mediaSelection?.conversationId === conversation?.conversationId ? mediaSelection?.key : undefined;
  const currentMedia = mediaOptions.find(option => modelOptionKey(option) === selectedMediaKey);
  const usageModel = tab === 'images' ? mediaOptions.find(option => modelOptionKey(option) === illustrationModelKey)
    : tab === 'tasks' ? selectedModel : conversationOpening ? undefined : selectedMediaKey ? currentMedia : selectedModel;
  const usageTarget = usageModel?.resourceId && !usageModel.budgetRefs.length
    ? {resourceId: usageModel.resourceId, binding: usageModel.binding}
    : null;

  useEffect(() => {
    if (active) setVisited(true);
  }, [active]);
  useEffect(() => {
    if (props.taskPreset) {
      cancelOpening();
      setTab('tasks');
    }
  }, [cancelOpening, props.taskPreset]);
  useEffect(() => {
    if (props.quickOperation) {
      cancelOpening();
      setTab('tasks');
    }
  }, [cancelOpening, props.quickOperation]);
  useEffect(() => {
    if (!active) return;
    const controller = new AbortController();
    const {signal} = controller;
    setLoading(true);
    setModelError('');
    void discoverChatOptions({scope: context.scope, includeUnpreparedModels: true}, {signal}).then(({body}) => {
      if (!signal.aborted) {
        setOptions(body.data.modelOptions);
        setMediaOptions(body.data.mediaOptions ?? []);
      }
    }).catch(() => {
      if (!signal.aborted) setModelError('暂时无法读取文章所属空间的模型。');
    }).finally(() => {
      if (!signal.aborted) setLoading(false);
    });
    void getWorkspace(context.scope, {signal}).then(({body}) => {
      if (!signal.aborted) setWorkspace({name: body.data.name, writable: body.data.state === 0});
    }).catch(() => {
      if (!signal.aborted) setWorkspace(undefined);
    });
    return () => controller.abort();
  }, [active, context, modelRevision]);
  useEffect(() => {
    if (visited) void current.current.refreshSource();
  }, [visited, title, searchRevision, workspaceDirectory]);

  function beginCreation(question?: string) {
    if (edit) {
      setTab('settings');
      return;
    }
    if (interaction.unsafeToLeave) {
      setRouteError('请先在原会话核对浏览器里的待确认操作。');
      return;
    }
    cancelOpening();
    setRouteError('');
    setCreationQuestion(question);
    setBringQuestion(undefined);
    setCreation('editing');
    setTab('settings');
  }

  function createImageChat(files: File[]) {
    const {accepted, rejected} = filterChatImageFiles(files);
    if (rejected) {
      setNotice(CHAT_FILE_FORMAT_NOTICE);
    }
    if (!accepted.length) {
      return;
    }
    setNewImageFiles(current => ({...current, files: [...current.files, ...accepted].slice(0, 4)}));
    if (!creation) {
      setStartImageCreate(true);
      beginCreation();
    }
  }

  const leaveUnsafe = useRef(false);
  leaveUnsafe.current = !!conversation && !!interaction.unsafeToLeave;

  async function open(id: string, to?: ConversationTab, workspace = workspaceDirectory) {
    if (leaveUnsafe.current && id !== conversationId) {
      setRouteError('请先在原会话核对浏览器里的待确认操作。');
      return;
    }
    if (edit && id !== conversationId) {
      setTab('settings');
      return;
    }
    cancelOpening();
    setRouteError('');
    if (id !== conversationId) {
      proposalRead.current?.abort();
      setBringQuestion(undefined);
    }
    if (to) setTab(to);
    if (id === conversationId && !current.current.editor) return;

    const controller = new AbortController();
    navigation.current = controller;
    const next = {
      articleKey,
      id,
      workspace,
      title: current.current.records.find(item => item.conversationId === id)?.title
    };
    setOpening(next);
    try {
      const {body: {data: {link}}} = await articleConversationOrigin(context.scope, id, {signal: controller.signal});
      if (controller.signal.aborted) return;
      if ((!workspace && link?.target.articleId !== target.articleId) || link && (link.conversationId !== id ||
        link.target.scope.tenantId !== target.scope.tenantId || link.target.scope.workspaceId !== target.scope.workspaceId))
        throw new Error('此会话与当前文章没有可用关联。');
      const {body: {data: detail}} = await getConversation({
        scope: context.scope,
        conversationId: id
      }, {signal: controller.signal});
      if (controller.signal.aborted) return;
      if (detail.conversationId !== id) throw new Error('未能确认要打开的会话。');
      const finished = await current.current.finishEdit();
      if (controller.signal.aborted) return;
      if (leaveUnsafe.current && id !== conversationId) {
        setOpening(undefined);
        setTab('messages');
        setRouteError('请先在原会话核对浏览器里的待确认操作。');
        return;
      }
      if (!finished) throw new Error('请先处理会话列表中的名称修改，再重试。');
      current.current.openPrepared(detail);
      if (id !== conversationId) {
        setParameterEdit(undefined);
        setInteraction({pending: false, active: false});
      }
      setCreation(null);
      setLinked({articleKey, id, origin: link});
      setOpening(undefined);
    } catch (error) {
      if (!controller.signal.aborted) {
        setOpening({...next, error: error instanceof Error && error.message ? error.message : '无法打开该会话。'});
      }
    } finally {
      if (navigation.current === controller) navigation.current = null;
    }
  }

  function prepareQuestion(candidate: ChatResultCandidate, question: string) {
    if (question.trim()) setBringQuestion({articleKey, id: candidate.conversationId, text: question});
  }

  async function openAdoption(candidate: ChatResultCandidate, question: string) {
    if ((!ownArticleConversation && !foreignArticle) || candidate.conversationId !== conversationId || !props.editable || !writable) return;
    const cursor = props.captureChatCursor?.();
    proposalRead.current?.abort();
    const controller = new AbortController();
    proposalRead.current = controller;
    setRouteError('');
    try {
      const evidence = await getChatResultEvidence(context.scope, candidate, {signal: controller.signal});
      controller.signal.throwIfAborted();
      const {body: {data: availability}} = await articleChatActions({
          target,
          candidate,
          sourceArticle: foreignArticle?.target
        },
        {signal: controller.signal});
      controller.signal.throwIfAborted();
      setResult({
        evidence, availability, cursor, sourceArticle: foreignArticle ?? undefined,
        newConversationQuestion: foreignArticle && question.trim() ? question : undefined,
      });
    } catch (error) {
      if (!controller.signal.aborted) setRouteError(error instanceof Error ? error.message : '无法读取采纳资格，请重试。');
    } finally {
      if (proposalRead.current === controller) proposalRead.current = null;
    }
  }

  const latestOpen = useRef(open);
  latestOpen.current = open;
  useEffect(() => {
    if (!visited) return;
    const savedId = readValue<string>(storageKey(context, 'selectedConversation', directoryId)).value;
    if (props.initialConversationId) void latestOpen.current(props.initialConversationId, 'messages');
    else if (savedId) void latestOpen.current(savedId, undefined, true);
    else cancelOpening();
    return () => navigation.current?.abort();
  }, [visited, props.initialConversationId, context, directoryId, cancelOpening]);
  useEffect(() => {
    const request = props.quickConfigurationRequest;
    if (!active || !request || request === lastQuickConfiguration.current) return;
    lastQuickConfiguration.current = request;
    setTab('tasks');
    writingConfiguration.current?.scrollIntoView?.({block: 'nearest'});
    writingConfiguration.current?.focus({preventScroll: true});
  }, [active, props.quickConfigurationRequest]);

  function chooseChatModel(key: string) {
    if (!ready || !writable || edit || interaction.unsafeToLeave) return;
    setMediaSelection(undefined);
    chat.chooseModel(key);
  }

  function chooseMedia(option?: ChatMediaOption) {
    if (!option) {
      setMediaSelection(undefined);
      return;
    }
    if (budgetUnsafe || loading || modelError || !writable || !conversation) {
      return;
    }
    chat.cancelModel();
    setMediaSelection({conversationId: conversation.conversationId, key: modelOptionKey(option)});
  }

  const pane = (key: Tab, child: React.ReactNode) => <div
    className={key === 'messages' || key === 'directory' ? 'article-ai-fill' : 'article-ai-scroll'}>{child}</div>;
  const chooseConversationAction = <Button onClick={() => setTab('directory')}>选择或创建会话</Button>;
  // Equal-width tabs use CSS layout without the default navigation's scroll measurements.
  const renderTabBar: TabsProps['renderTabBar'] = ({onTabClick, rtl}) =>
    <div className="ant-tabs-nav" role="tablist" aria-label="文章 AI 功能">
      {tabs.map((key, index) => {
        const selected = tab === key;
        const disabled = creating && key !== 'settings';
        const Icon = tabIcons[key];
        return <div key={key}
                    className={`ant-tabs-tab${selected ? ' ant-tabs-tab-active' : ''}${disabled ? ' ant-tabs-tab-disabled' : ''}`}>
          <Tooltip title={iconsOnly ? tabLabels[key] : undefined} trigger={['hover', 'focus']}>
            <button type="button" role="tab" className="ant-tabs-tab-btn" id={`${tabsId}-tab-${key}`}
                    aria-label={tabLabels[key]} aria-selected={selected} aria-controls={`${tabsId}-panel-${key}`}
                    disabled={disabled} tabIndex={selected ? 0 : -1} onClick={event => onTabClick(key, event)}
                    onKeyDown={event => {
                      let next = index;
                      switch (event.key) {
                        case 'Enter':
                        case ' ':
                          event.preventDefault();
                          onTabClick(key, event);
                          return;
                        case 'ArrowLeft': next += rtl ? 1 : -1; break;
                        case 'ArrowRight': next += rtl ? -1 : 1; break;
                        case 'Home': next = 0; break;
                        case 'End': next = tabs.length - 1; break;
                        default: return;
                      }
                      event.preventDefault();
                      const nextTab = tabs[(next + tabs.length) % tabs.length];
                      document.getElementById(`${tabsId}-tab-${nextTab}`)?.focus();
                    }}>
              {iconsOnly ? <Icon size={16} aria-hidden="true"/> : tabLabels[key]}
            </button>
          </Tooltip>
          {selected && <span className="ant-tabs-ink-bar" aria-hidden="true"/>}
        </div>;
      })}
    </div>;
  const openingContent = (destination: ConversationTab) => {
    if (!conversationOpening || tab !== destination) return null;
    return <Flex vertical gap={8} className={destination === 'messages' ? 'article-ai-scroll' : undefined}>
      {conversationOpening.title && <Typography.Text strong className="article-ai-conversation-title">
        会话：{conversationOpening.title}
      </Typography.Text>}
      {conversationOpening.error
        ? <Alert type="warning" title={conversationOpening.error}
                 action={<Button size="small"
                                 onClick={() => void open(conversationOpening.id, destination, conversationOpening.workspace)}>重试</Button>}/>
        : <Typography.Text type="secondary" role="status">正在打开会话…</Typography.Text>}
    </Flex>;
  };
  return <ConfigProvider {...tinyScrollbarPopups}>
    <section ref={sidebar}
             className="article-ai-sidebar tiny-scrollbar-scope" aria-label="文章 AI" tabIndex={-1} style={{height}}>
    <div ref={tabMeasure} className="article-ai-tab-measure" aria-hidden="true">
      {tabs.map(key => <span key={key}>{tabLabels[key]}</span>)}
    </div>
    <Flex ref={writingConfiguration} vertical gap={6} className="article-ai-model" tabIndex={-1}
          aria-label={tab === 'tasks' ? '文章写作模型和预算' : undefined}>
      {showModel &&
        <Select aria-label={tab === 'tasks' ? '文章 AI 可用模型' : '会话模型'}
                placeholder={tab === 'tasks' ? '选择文章写作模型' : '选择会话模型'} value={model} loading={loading}
                showSearch={{optionFilterProp: 'label'}}
                onSelect={tab === 'tasks' ? writing.chooseModel : chooseChatModel}
                disabled={modelDisabled || !options.length}
              options={options.map(item => ({
                value: modelOptionKey(item),
                label: `${item.displayName} · ${item.binding.version}${item.budgetRefs.length ? '' : ' · 预算待准备'}`
              }))}/>}
      {(showModel || messagesVisible && !!requestedModel && !selectedMediaKey) && compatibleBudgets.length > 1 &&
        <Select aria-label="文章 AI 兼容预算" placeholder="选择兼容预算" value={budget}
                disabled={modelDisabled} onChange={modelSettings.chooseBudget}
                options={compatibleBudgets.map(value => ({value, label: value}))}/>}
      {showModelStatus && <Typography.Text type="secondary" role="status">
        {edit && tab === 'settings' ? '发送参数有未应用的修改' : loading ? '正在加载可用模型…' : requestedModel
          ? !selectedModel || modelSettings.error ? '模型尚未应用' : compatibleBudgets.length > 1 && !budget
            ? '待应用 · 请选择兼容预算' : budget ? '待应用 · 正在核对模型和预算' : '待应用 · 预算待准备'
          : modelSettings.unavailable ? '原配置已失效，请重新选择模型' : '尚未应用模型'}
      </Typography.Text>}
      {usageTarget &&
        <Typography.Text type="secondary">首次选用模型时按空间规则准备本人预算。</Typography.Text>}
      {showModelFeedback && requestedModel && !selectedModel && !loading && !modelError &&
        <Typography.Text type="warning">所选模型已不可用，请重新选择。</Typography.Text>}
      <details hidden={!usageTarget && !budgetUnsafe}
        open={tab === 'images' || !!requestedModel || !!selectedMediaKey || budgetUnsafe || undefined}>
        <summary>本人预算状态</summary>
        <ModelUsagePreparationPanel context={context}
                                    target={usageTarget}
                                    disabled={!writable}
                                    autoPrepare={active && (tab === 'images' ? !!illustrationModelKey : !!requestedModel || !!selectedMediaKey)}
                                    onPrepared={() => {
                                      setModelRevision(n => n + 1);
                                    }} onUnsafeChange={setBudgetUnsafe}/>
      </details>
      {showModelFeedback && modelSettings.error && <Alert type="warning" title={modelSettings.error}/>}
      {showModelFeedback && modelSettings.adjustment && tab !== 'images' && tab !== 'directory' &&
        <Typography.Text type="secondary" role="status">{modelSettings.adjustment}</Typography.Text>}
      {modelError && <Alert type="warning" title={modelError}
                            action={<Button size="small" onClick={() => setModelRevision(n => n + 1)}>重试</Button>}/>}
      {active && !loading && !modelError && !options.length && !mediaOptions.length &&
        <Typography.Text type="secondary">该工作空间暂无可用模型。</Typography.Text>}
      {tab === 'tasks' && props.onContinueTranslation && ready && writing.config && !writing.requestedModel &&
        <Button size="small" type="primary" className="self-start"
                onClick={props.onContinueTranslation}>继续翻译</Button>}
      {directoryRestricted && <Alert type="warning" title="当前文章的关联会话不可读。"
                                     action={<Button size="small"
                                                     onClick={() => setSearchRevision(n => n + 1)}>重新核对权限</Button>}/>}
      {routeError && <Alert type="warning" title={routeError}/>}
      {notice && <Typography.Text role="status">{notice}</Typography.Text>}
    </Flex>
    <Tabs id={tabsId} className="article-ai-tabs"
          classNames={{body: 'article-ai-tabs-body', content: 'article-ai-tab-content'}}
          size="small" activeKey={tab} onChange={value => {
      if (value !== 'settings' && value !== 'messages') cancelOpening();
      setTab(value as Tab);
    }}
          renderTabBar={renderTabBar}
          destroyOnHidden={false} items={[
      {
        key: 'tasks',
        label: tabLabels.tasks,
        disabled: creating,
        children: pane('tasks', visited && <ArticleAiPanel {...props} close={() => undefined}
                                                           inlineTasks open
                                                           sharedConfig={writing.requestedModel ? null : writing.config}
                                                           sharedModel={writing.appliedOption}/>)
      },
      ...(props.onInsertImage ? [{
        key: 'images',
        label: tabLabels.images,
        disabled: creating,
        children: pane('images', <ArticleImageGeneration key={JSON.stringify([context.userId, target.scope, target.articleId])}
          active={active && tab === 'images'} editable={props.editable && writable}
          canInsert={props.canInsertImage === true} context={context} target={target} models={mediaOptions}
          modelSelectionDisabled={budgetUnsafe || loading || !!modelError}
          onChooseModel={option => setIllustrationModelKey(modelOptionKey(option))}
          onInsert={props.onInsertImage}/>),
      }] : []),
      {
        key: 'directory',
        label: tabLabels.directory,
        disabled: creating,
        children: pane('directory', <ConversationDirectorySidebar
          directory={{...directory, creating: creating || directory.creating, hasPendingCreate: pendingCreate}}
          writable={writable}
          readBlocked={directoryRestricted} createBesideSearch
          createActionLabel="为本文新建会话"
          scopeControl={<Tooltip title={workspaceDirectory ? '显示本空间会话' : '只显示当前文章会话'}
                                 trigger={['hover', 'focus']}>
            <Button type="text" aria-label="只显示当前文章会话" aria-pressed={!workspaceDirectory}
                    icon={<DynamicIcon iconName="FileDoneOutlined" style={{fontSize: '2em'}}
                                       color={workspaceDirectory ? colorTextTertiary : '#64bd89'} aria-hidden="true"/>}
                    onClick={() => setWorkspaceDirectoryKey(workspaceDirectory ? undefined : articleKey)}/>
          </Tooltip>}
          onCreate={() => beginCreation()}
          onOpen={id => void open(id, 'messages')}
          presentation={{
            onConfigure: id => void open(id, 'settings'), mouseShortcuts: true, hideUnavailableActions: true,
            emptyText: workspaceDirectory ? (title ? '没有匹配的会话。' : '此空间还没有会话。')
              : title ? '没有匹配的关联会话。' : '此文章还没有关联会话。', centerEmptyState: true,
            emptyAction: !workspaceDirectory &&
              <Button type="link" onClick={() => setWorkspaceDirectoryKey(articleKey)}>查看本空间会话</Button>,
          }}
          titleSearch={{
            active: !!title, input: query, change: setQuery, composition: () => undefined,
            submit: async () => {
              setTitle(query.trim());
              setSearchRevision(value => value + 1);
            },
            exit: async () => {
              setQuery('');
              setTitle('');
            }, error: '', results: directory
          }}
        />)
      },
      {
        key: 'settings', label: tabLabels.settings, children: <ConfigProvider theme={articleAiCompactControlsTheme}>
          {pane('settings', creation ?
          <CreateArticleChat target={target} context={context} title={props.title} writable={writable} busy={creating}
                             autoSubmit={startImageCreate || !!creationQuestion} question={creationQuestion}
                             onBusy={busy => setCreation(value => value && (busy ? 'submitting' : 'editing'))}
                             onClose={() => {
                               setCreation(null);
                               setStartImageCreate(false);
                               setCreationQuestion(undefined);
                               setNewImageFiles({files: []});
                               setTab('directory');
                             }} onPending={setPendingCreate}
                             onCreated={id => {
                               setCreation(null);
                               setStartImageCreate(false);
                               setCreationQuestion(undefined);
                               setNewImageFiles(current => ({...current, conversationId: id}));
                               setQuery('');
                               setTitle('');
                               setSearchRevision(n => n + 1);
                               void open(id, 'messages');
                             }}/> : <>
              {openingContent('settings')}
              <div hidden={!!conversationOpening}>
                <Flex vertical gap={8} className="article-ai-settings">
            {conversation ? <>
              <Typography.Text strong
                               className="article-ai-conversation-title">会话：{conversation.title}</Typography.Text>
              <ChatConversationDefaults key={`defaults:${conversation.conversationId}`} context={context}
                                        conversationId={conversation.conversationId}
                                        writable={writable}
                                        active={active && tab === 'settings' && !conversationOpening}
                                        selectProps={settingsSelectProps}/>
              <ArticleChatParameters key={`parameters:${conversation.conversationId}`} config={chat.config}
                                     option={chat.appliedOption}
                                     draft={edit?.values} stale={staleParameters}
                                     disabled={!ready || !writable || !!chat.requestedModel || !!interaction.unsafeToLeave}
                                     onChange={values => setParameterEdit(values && chat.config ? {
                                       conversationId: conversation.conversationId,
                                       base: edit?.base ?? chat.config,
                                       values,
                                     } : undefined)} onApply={values => {
                if (chat.appliedOption && chat.save(chat.appliedOption, values)) setParameterEdit(undefined);
              }}/>
              <ArticleChatInfo context={context} conversation={conversation} articleTitle={origin?.title}
                                                space={workspace?.name ?? target.scope.workspaceId}
                                                onEnter={() => setTab('messages')}
                               active={active && tab === 'settings' && !conversationOpening}
                               configurationEdited={!!edit}
                               onOpen={() => props.onNavigate(() => {
                                 if (chat.persistLegacy()) history.push(`/AI/Chat?${new URLSearchParams({[origin ? 'articleConversation' : 'conversationId']: conversation.conversationId, ...target.scope})}`);
                               })}/>
            </> : chooseConversationAction}
                </Flex>
              </div>
            </>)}
        </ConfigProvider>
      },
      {
        key: 'messages',
        label: tabLabels.messages,
        disabled: creating,
        children: pane('messages', <>
          {openingContent('messages')}
          {conversation && (messagesVisible || messagesVisited) &&
            <div hidden={!!conversationOpening} className={conversationOpening ? undefined : 'article-ai-fill'}>
              <Flex wrap gap={6} align="center" className="article-ai-message-heading">
                <Typography.Text strong
                                 className="article-ai-conversation-title">会话：{conversation.title}</Typography.Text>
                {ownArticleConversation && <Typography.Text type="secondary">关联文章 · 本文</Typography.Text>}
                {foreignArticle && <Button type="link" size="small"
                                           onClick={() => props.onNavigate(() => history.push(`/Article?${new URLSearchParams({
                                             articleId: foreignArticle.target.articleId,
                                             aiConversation: conversation.conversationId,
                                           })}`))}>关联文章 · {foreignArticle.title}</Button>}
              </Flex>
              <BusinessChatPanel key={JSON.stringify([articleKey, conversation.conversationId])} config={chat.config}
                                 conversation={conversation}
                               context={context}
                               initialImageFiles={newImageFiles.conversationId === conversation.conversationId ? newImageFiles.files : undefined}
                               onInitialImagesConsumed={() => setNewImageFiles({files: []})}
                               options={options} mediaOptions={mediaOptions} dirty={!!dirty} t={t}
                               selectedMediaKey={selectedMediaKey} onChooseMedia={chooseMedia}
                                 modelSelectionDisabled={!ready || !!edit || !!interaction.unsafeToLeave}
                               onUpdated={directory.updateConversation}
                               onTitleUpdated={directory.onTitleUpdated}
                                 onConfigurationRejected={() => setModelRevision(n => n + 1)}
                                 onChooseModel={chooseChatModel}
                               onOpenToolSettings={() => undefined}
                               onInteraction={setInteraction} writable={writable}
                               presentation={{
                                 workArea: directoryId,
                                 publicSend: conversation.publicChatCommands === true,
                                 initiallyCompact: true,
                                 initialQuestion: initialQuestionKey ? readValue<string>(initialQuestionKey).value ?? undefined : undefined,
                                 onInitialQuestionUsed: initialQuestionKey ? () => removeValue(initialQuestionKey) : undefined,
                                 articleContextLabel: foreignArticle ? `会话关联《${foreignArticle.title}》` : undefined,
                                 historicalArticleMaterials: true,
                                 onDraftSources: setDraftSources,
                                 onOpenSources: view => {
                                   setResultSources(view);
                                   setTab('sources');
                                 },
                                 hasHistoryPrefix: hasCopiedHistory,
                                 historyPrefix: hasCopiedHistory &&
                                   <ArticleCopiedChatHistory context={context} target={target}
                                                             conversationId={conversation.conversationId}
                                                             focusAnswer={copiedConversation === conversation.conversationId}/>,
                                 answerAction: !props.editable ? undefined : ownArticleConversation || foreignArticle ? {
                                   label: '采纳到本文正文',
                                   onClick: (candidate, question) => void openAdoption(candidate, question),
                                 } : {
                                   label: '在本文生成可采纳回答',
                                   onClick: prepareQuestion,
                                 },
                                 composerNotice: selectedQuestion && <Alert type="info" showIcon={false}
                                                                            title={<Flex vertical gap={4}>
                                                                              <Typography.Text>{foreignArticle ? `当前会话关联《${foreignArticle.title}》。` : ''}将在《{props.title}》新建会话，用这条问题生成新回答。新回答生成后可采纳到正文。</Typography.Text>
                                                                              <Flex wrap gap={6}>
                                                                                <Button size="small" type="primary"
                                                                                        disabled={pendingCreate || interaction.unsafeToLeave}
                                                                                        onClick={() => beginCreation(selectedQuestion.text)}>在《{props.title}》准备提问</Button>
                                                                                <Button size="small"
                                                                                        onClick={() => setBringQuestion(undefined)}>继续当前问答</Button>
                                                                              </Flex>
                                                                            </Flex>}/>,
                                 configurationPendingMessage: edit ? '请在会话配置中应用或取消发送参数的修改。'
                                   : chat.compatibleBudgets.length > 1 && !chat.budget ? '请为所选模型选择兼容预算。'
                                     : '所选模型尚未就绪，请核对模型和预算状态。',
                                 configurationUnavailableMessage: !loading && !chat.requestedModel && chat.unavailable
                                   ? '会话配置已失效，请重新选择模型和预算。' : undefined,
                                 onOpenConfiguration: () => setTab('settings'),
                                 defaultArticle: origin ? {
                                   label: props.title,
                                   selection: {
                                     resourceType: 'article', resourceId: target.articleId,
                                     version: String(props.savedArticleRevision), rangeRef: ARTICLE_MARKDOWN_WHOLE,
                                   },
                                   hasUnsavedChanges: !props.clean || !!props.base.draftId,
                                 } : undefined,
                                 renderMaterialPicker: controls => <ArticleChatMaterials {...controls} target={target}
                                                                                         base={props.base}
                                                                                         savedRevision={props.savedArticleRevision}
                                                                                         currentSummary={props.currentSummary}
                                                                                         active={messagesVisible}
                                                                                         clean={props.clean}
                                                                                         chapters={props.chapters}
                                                                                         captureCursor={props.captureChatCursor}
                                                                                         captureSpan={props.captureChatSpan}
                                                                                         capture={props.capture}/>,
                               }}/>
            </div>}
          {!conversation && !conversationOpening &&
            <div className="article-ai-scroll">
              <ConfigProvider theme={articleAiCompactControlsTheme}>
                <ChatImageFileTarget onFiles={writable && !directoryRestricted ? createImageChat : undefined}>
                  <Flex vertical gap={8} tabIndex={0}>
                    {chooseConversationAction}
                    {writable && !directoryRestricted &&
                      <ChatImagePicker outlined onFiles={createImageChat} text="添加附件并开始会话"/>}
                  </Flex>
                </ChatImageFileTarget>
              </ConfigProvider>
            </div>}
        </>)
      },
      {
        key: 'sources',
        label: tabLabels.sources,
        disabled: creating,
        children: pane('sources', <ChatSourcesPanel key={articleKey} context={context}
                                                    conversationId={conversation?.conversationId} draft={draftSources}
                                                    result={resultSources}
                                                    onReturnToDraft={() => setResultSources(undefined)}
                                                    chapterReview={props.automation && chapterReviewEnabled && writable && props.savedArticleRevision > 0 &&
                                                      <ArticleAutomationPanel target={target}
                                                                              subjectId={props.subjectId}
                                                                              revisionNo={props.savedArticleRevision}
                                                                              articleVersion={props.base.articleVersion}
                                                                              clean={props.clean}
                                                                              editable={props.editable}
                                                                              config={dirty ? null : chat.config ?? null}
                                                                              model={chat.appliedOption}
                                                                              sources={[]} reviewOnly
                                                                              initialInstruction={draftSources?.question}
                                                                              chapters={props.chapters}/>}/>),
      },
    ]}/>
    {visited && !result && !adoptionRecovery &&
      (adoption.value || adoption.warning) &&
      <Button size="small" onClick={() => setAdoptionRecovery(true)}>核对原采纳操作</Button>}
    {visited && (result || adoptionRecovery) &&
      <ArticleChatProposal context={context} target={target} result={result} base={props.base} clean={props.clean}
                           editable={props.editable} instance={props.instance} capture={props.capture}
                           onPrepareQuestion={pendingCreate || interaction.unsafeToLeave || edit || !writable ? undefined : beginCreation}
                           onAdoptionPendingChange={props.onAdoptionPendingChange}
                           articleTitle={props.title}
                           onClose={() => {
                             setResult(null);
                             setAdoptionRecovery(false);
                           }} onAdopt={async (value, original, metadataOnly) => {
        await props.onAdopt(value, original, metadataOnly);
        if (value.copiedConversationId) {
          setCopiedConversation(value.copiedConversationId);
          await open(value.copiedConversationId, 'messages', false);
          void current.current.refreshSource();
        }
        setNotice(value.copiedConversationId ? '历史已复制，提案已采纳。'
          : metadataOnly ? '文章摘要已采纳。' : '提案已采纳。', ACTION_SUCCESS_NOTICE_MS);
      }}/>}
    </section>
  </ConfigProvider>;
}

function ArticleChatInfo({context, conversation, articleTitle, space, active, configurationEdited, onEnter, onOpen}: {
  context: BrowserContext; conversation: import('@/services/arte-ai').ConversationResponse;
  articleTitle?: string;
  space: string;
  active: boolean;
  configurationEdited: boolean;
  onEnter: () => void;
  onOpen: () => void;
}) {
  const execution = useConversationExecutionState(context.scope, conversation.conversationId, active);
  return <Flex vertical gap={8}>
    <Typography.Text>{articleTitle ? `关联文章 ${articleTitle} · ` : ''}{space}</Typography.Text>
    <Typography.Text>最近活动 {new Date(conversation.updatedAt).toLocaleString('zh-CN')}</Typography.Text>
    <Typography.Text>{execution.loading ? '正在核对会话状态…' : execution.error ? '会话状态待核对' : execution.state?.activeExecution ? '有活动执行' : '无活动执行'}</Typography.Text>
    <Button type="primary" onClick={onEnter}>查看侧栏消息</Button>
    <Button disabled={configurationEdited} onClick={onOpen}>在完整聊天中打开</Button>
  </Flex>;
}

function CreateArticleChat({
                             target,
                             context,
                             title,
                             writable,
                             busy,
                             autoSubmit,
                             question,
                             onBusy,
                             onClose,
                             onCreated,
                             onPending
                           }: {
  target: Props['target']; context: BrowserContext; title: string; writable: boolean;
  busy: boolean; onBusy: (busy: boolean) => void;
  onClose: () => void; onCreated: (id: string) => void; onPending: (pending: boolean) => void; autoSubmit?: boolean;
  question?: string;
}) {
  const key = storageKey(context, 'article-shared-chat-create', target.articleId);
  const [restored, setRestored] = useState(() => readValue<PreparedArticleChat>(key));
  const [name, setName] = useState(() => restored.value?.input?.title ?? defaultConversationTitle(title));
  const [settings, setSettings] = useState<ChatDefaultSettings>({assistant: null, tools: []});
  const [failure, setFailure] = useState('');
  const request = useRef<AbortController | null>(null);
  const choices = useChatSelectionDirectory(context, true);
  useEffect(() => {
    choices.open();
    return () => request.current?.abort();
  }, []);

  function submit() {
    const stored = readValue<PreparedArticleChat>(key);
    if (stored.warning) {
      setRestored(stored);
      return;
    }
    if (stored.value && (!stored.value.key || !stored.value.input?.settings ||
      stored.value.input.target?.articleId !== target.articleId ||
      stored.value.input.target.scope?.tenantId !== target.scope.tenantId ||
      stored.value.input.target.scope?.workspaceId !== target.scope.workspaceId)) {
      setFailure('原创建记录与当前文章不匹配。');
      return;
    }
    if (request.current || !writable || restored.warning || (!restored.value && !name.trim())) return;
    const value = stored.value ?? {key: crypto.randomUUID(), input: {target, title: name.trim(), settings}, question};
    if (!writeValue(key, value)) {
      setFailure('浏览器无法保存原创建键，请检查存储。');
      return;
    }
    setRestored({value, warning: null});
    onPending(true);
    onBusy(true);
    setFailure('');
    const controller = new AbortController();
    request.current = controller;
    void createArticleChat(value.input, value.key, {signal: controller.signal}).then(({body: {data}}) => {
      if (controller.signal.aborted) return;
      if (data.target.articleId !== target.articleId || data.target.scope.tenantId !== target.scope.tenantId ||
        data.target.scope.workspaceId !== target.scope.workspaceId || !data.conversationId)
        throw new Error('会话创建结果待核对。');
      if (value.question && !writeValue(questionKey(context, target.articleId, data.conversationId), value.question))
        throw new Error('会话已创建，提问草稿待保存。请核对原创建。');
      if (!removeValue(key)) throw new Error('会话已创建，浏览器恢复记录仍待清理。');
      onPending(false);
      onCreated(data.conversationId);
    }).catch(error => {
      if (controller.signal.aborted) return;
      if (articleRejection(error) && removeValue(key)) {
        setRestored({value: null, warning: null});
        onPending(false);
      }
      setFailure(error instanceof Error ? error.message : '会话创建结果待确认，请核对原操作。');
    }).finally(() => {
      request.current = null;
      if (!controller.signal.aborted) onBusy(false);
    });
  }

  useEffect(() => {
    // StrictMode 的首次卸载不会留下已中断、不可重放的创建请求。
    if (!autoSubmit) {
      return;
    }
    const timer = setTimeout(submit, 0);
    return () => clearTimeout(timer);
  }, [autoSubmit]);

  return <Flex vertical gap={8}>
    <Input aria-label="会话名称" value={restored.value?.input?.title ?? name} maxLength={256}
           readOnly={!!restored.value || !!restored.warning || busy || !writable}
           onChange={event => setName(event.target.value)}/>
    {restored.warning && <Alert type="warning" title={restored.warning}/>}
    {failure && <Alert type="warning" title={failure}/>}
    {!restored.value && !restored.warning && <>
      <Select {...settingsSelectProps} aria-label="新会话默认助手" placeholder="默认助手 · 无" allowClear
              loading={choices.loading}
              value={settings.assistant ? referenceKey(settings.assistant) : undefined}
              options={choices.assistants.map(item => ({
                value: referenceKey(item.chatProfile),
                label: item.displayName
              }))}
              onChange={value => setSettings({
                ...settings,
                assistant: choices.assistants.find(item => referenceKey(item.chatProfile) === value)?.chatProfile ?? null
              })}/>
      <Select {...settingsSelectProps} mode="multiple" aria-label="新会话默认工具" placeholder="默认工具 · 无"
              loading={choices.loading}
              value={settings.tools.map(referenceKey)}
              options={choices.tools.map(item => ({
                value: referenceKey(toolBindingReference(item)),
                label: item.name
              }))}
              onChange={values => setSettings({
                ...settings,
                tools: choices.tools.map(toolBindingReference).filter(ref => values.includes(referenceKey(ref)))
              })}/>
      {choices.issue &&
        <Alert type="warning" title={choices.issue} action={<Button onClick={choices.retry}>重读目录</Button>}/>}
    </>}
    <Button type="primary" loading={busy} onClick={submit}
            disabled={!writable || !!restored.warning || (!restored.value && !name.trim())}>
      {restored.value && !busy ? '核对原创建' : '进入聊天'}
    </Button>
    <Button disabled={busy} onClick={onClose}>返回会话列表</Button>
  </Flex>;
}
