import {DownOutlined} from '@ant-design/icons';
import {history} from '@umijs/max';
import {
  Alert,
  AutoComplete,
  Button,
  ConfigProvider,
  Drawer,
  Input,
  message,
  Select,
  Space,
  Tabs,
  Tag,
  Typography
} from 'antd';
import {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import {
  type ChatTestConfig,
  DEFAULT_CHAT_CONFIG,
  modelOptionKey,
  selectedChatConfigSchema,
} from '@/features/ai/config';
import MarkdownText from '@/features/ai/MarkdownText';
import ChatMarkdownCitations from '@/features/ai/ChatMarkdownCitations';
import ModelUsagePreparationPanel from '@/features/ai/ModelUsagePreparationPanel';
import {type BrowserContext, readValue, removeValue, storageKey, writeValue,} from '@/features/ai/storage';
import ToolChatRunPanel from '@/features/ai/ToolChatRunPanel';
import ToolChatSettings from '@/features/ai/ToolChatSettings';
import ArticleAutomationPanel from '@/features/article/automation/ArticleAutomationPanel';
import {hasAvailableBudget, HISTORY_PAGE_SIZE, isActive, useChatSession,} from '@/features/ai/useChatSession';
import {useToolChatCommand} from '@/features/ai/useToolChatCommand';
import {ACTION_SUCCESS_NOTICE_MS, useActionNotice} from '@/features/ai/useActionNotice';
import {
  AiApiError,
  type AnswerCandidate,
  cancelInvocation,
  type ChatModelOption,
  type ConversationResponse,
  discoverChatOptions,
  getConversation,
  getInvocationSnapshot,
  type InvocationSnapshotResponse,
} from '@/services/arte-ai';
import {type AssistantSummary, getConversationAssistant, listUsableAssistants,} from '@/services/arte-ai/assistant';
import {sameArticleBase} from '@/services/arte-article/contract';
import type {ToolChatChoice} from '@/services/arte-ai/toolChat';
import {
  adoptArticleAi,
  articleAdoptionReceipt,
  type ArticleAiAdopted,
  type ArticleAiApply,
  type ArticleAiBase,
  type ArticleAiDestination,
  type ArticleAiLink,
  type ArticleAiOperation,
  type ArticleAiProposal,
  articleAiProposal,
  type ArticleAiRange,
  articleAiReceipt,
  type ArticleAiSelection,
  type ArticleAiSubmit,
  type ArticleAiTask,
  type ArticleAiTaskAvailability,
  type ArticleAiTaskPreview,
  type ArticleChatContext,
  type ArticleSectionSummary,
  createArticleConversation,
  createArticleTemplateTrialSource,
  getArticleSection,
  listArticleAi,
  listArticleAiTasks,
  listArticleConversations,
  prepareArticleAi,
  prepareArticleAiRepeat,
  repeatArticleAi,
  resumeArticleAi,
  saveArticleSection,
  submitArticleAi,
  undoArticleContinuation,
} from '@/services/arte-article/ai';
import {type Collection, listCollections,} from '@/services/arte-article/organization';
import {type WritingSettings, writingSettings} from '@/services/arte-article/governance';
import {
  type ArticleSummary,
  type ArticleTarget,
  getWritingArticle,
  listWritingArticles,
} from '@/services/arte-article/writing';
import ArticleSources from './ArticleSources';
import {articleAiResultProblems} from './articleAiResultProblems';
import {
  defaultTranslationLanguage,
  translationLanguage,
  translationLanguages,
  useActionConfigurationRevision
} from './articleAiPreferences';

export const articleAiCompactControlsTheme = {
  components: {
    Button: {controlHeight: 26, controlHeightSM: 26},
    Select: {controlHeight: 26, controlHeightSM: 26},
  },
};

const writingTaskSelectScroll = {
  virtual: false,
  classNames: {popup: {list: 'tiny-scrollbar'}},
};

const tasks: Record<ArticleAiTask, string> = {
  WRITE_AT_CURSOR: '正文写作',
  INLINE_COMPLETE: '行内补全',
  POLISH: '润色',
  PROOFREAD: '纠错',
  TRANSLATE: '翻译',
  REWRITE: '改写',
  CONTINUE: '续写',
  SUMMARIZE: '摘要',
  TITLE: '标题建议',
  EXPAND: '扩写',
  CONDENSE: '缩写',
  OUTLINE: '提纲',
  EXPLAIN: '解读',
  COMPARE: '比较',
  REVIEW: '审阅',
  FORMULA_SUGGESTION: '公式说明与建议',
  DIAGRAM_SUGGESTION: '图表结构建议',
  SECTION_SUMMARY: '章节摘要',
};

const rangeTasks = new Set<ArticleAiTask>([
  'POLISH',
  'PROOFREAD',
  'TRANSLATE',
  'REWRITE',
  'CONTINUE',
  'EXPAND',
  'CONDENSE',
]);

const configurableTasks = new Set<ArticleAiTask>([
  ...rangeTasks, 'TITLE', 'SUMMARIZE', 'SECTION_SUMMARY', 'OUTLINE',
]);

export interface CapturedRange {
  range: ArticleAiRange;
  text: string;
  before: string;
  after: string;
  adjacentBefore?: string;
  adjacentAfter?: string;
  base: ArticleAiBase;
}

export interface ArticleAiPanelProps {
  open: boolean;
  inlineTasks?: boolean;
  sharedConfig?: ChatTestConfig | null;
  sharedModel?: ChatModelOption;
  taskPreset?: { task: ArticleAiTask; range?: CapturedRange; revision: number };
  quickOperation?: ArticleAiOperation;
  quickConfigurationRequest?: number;
  onContinueTranslation?: () => void;
  onQuickModel?: (config: ChatTestConfig | null | undefined, label?: string) => void;
  translationLanguage?: string;
  onTranslationLanguage?: (value: string) => void;
  currentSummary?: string;

  close(): void;

  target: ArticleTarget;
  subjectId: string;
  chatUserId?: string;
  title: string;
  initialConversationId?: string;
  editorAction?: { task: 'POLISH' | 'TRANSLATE' | 'CONTINUE'; range: CapturedRange };
  summaryAction?: { currentSummary: string };
  preferredModelKey?: string;
  base: ArticleAiBase;
  instance: string;
  clean: boolean;
  editable: boolean;
  governance?: boolean;
  automation?: boolean;
  automationAgent?: boolean;
  documentBytes: number;
  chapters: Array<{ id: string; title: string; level?: number }>;

  capture(wholeBlock?: boolean): CapturedRange;

  onRefreshArticle?(signal: AbortSignal): Promise<void>;

  onAdopt(
    value: ArticleAiAdopted,
    original: ArticleAiBase | undefined,
    metadataOnly?: boolean,
  ): Promise<void>;

  onAdoptionPendingChange?(pending: boolean): void;

  onNavigate?(open: () => void, description?: string): void;
}

type Pending<T> = { key: string; input: T; base?: ArticleAiBase; metadataOnly?: boolean };
const adoptionSyncedNotice = '已采纳并同步';
const reselectArticleNotice = '文章内容有变化，请重新选择';
const materialLabels = {TARGET: '目标正文', BEFORE: '附前文', AFTER: '附后文', USER_SELECTED: '参考资料'};
const preparedSelectionLabel = (action: NonNullable<ArticleAiTaskAvailability['action']>) =>
  action.ref ? `个人修订 ${action.ref.presetRevision}` : '系统默认';

const description = (failure: unknown) =>
  failure instanceof Error ? failure.message : '操作暂不可用';
const refreshableArticleErrors = new Set(['VERSION_CONFLICT', 'DRAFT_CONFLICT', 'STALE_ANCHOR']);
const explicitRejection = (failure: unknown) =>
  failure instanceof AiApiError &&
  failure.httpStatus >= 400 &&
  failure.httpStatus < 500 &&
  failure.httpStatus !== 408 &&
  !['205027', 'IDEMPOTENCY_CONFLICT'].includes(failure.code ?? '');

export default function ArticleAiPanel(props: ArticleAiPanelProps) {
  const {target, subjectId, base, open} = props;
  const [feedback, messageContext] = message.useMessage();
  const context = useMemo<BrowserContext>(
    () => ({userId: subjectId, scope: target.scope}),
    [subjectId, target.scope.tenantId, target.scope.workspaceId],
  );
  const chatContext = useMemo<BrowserContext>(
    () => ({userId: props.chatUserId ?? subjectId, scope: context.scope}),
    [props.chatUserId, context, subjectId],
  );
  const summaryAction = props.summaryAction;
  const actionTask = summaryAction ? 'SUMMARIZE' : props.editorAction?.task;
  const key = (kind: string) => storageKey(context,
    actionTask && kind !== 'config' ? `article-ai-${actionTask}-${kind}` : `article-ai-${kind}`, target.articleId);
  const [links, setLinks] = useState<ArticleAiLink[]>([]);
  const [recent, setRecent] = useState<ArticleAiOperation[]>([]);
  const [models, setModels] = useState<ChatModelOption[]>([]);
  const [modelsLoading, setModelsLoading] = useState(false);
  const [modelRefresh, setModelRefresh] = useState(0);
  const [assistants, setAssistants] = useState<AssistantSummary[]>([]);
  const [assistant, setAssistant] = useState<string>();
  const [conversation, setConversation] = useState<ConversationResponse>();
  const [model, setModel] = useState(props.preferredModelKey ?? '');
  const [budget, setBudget] = useState('');
  const [applied, setApplied] = useState<ChatTestConfig | null>(
    () => readValue<ChatTestConfig>(key('config')).value,
  );
  const [workspaceArticles, setWorkspaceArticles] = useState<ArticleSummary[]>(
    [],
  );
  const [referenceIds, setReferenceIds] = useState<string[]>([]);
  const [collections, setCollections] = useState<Collection[]>([]);
  const [collectionId, setCollectionId] = useState<string>();
  const collection = collections.find(
    (value) => value.resource.resourceId === collectionId,
  );
  const [heading, setHeading] = useState<string>();
  const [section, setSection] = useState<ArticleSectionSummary | null>(null);
  const [sectionDraft, setSectionDraft] = useState('');
  const [sectionRevision, setSectionRevision] = useState(0);
  const [existingId, setExistingId] = useState<string>();
  const [material, setMaterial] =
    useState<ArticleAiSelection['material']>(summaryAction ? 'FULL' : 'NONE');
  const [range, setRange] = useState<CapturedRange | undefined>(props.editorAction?.range);
  const [before, setBefore] = useState(false);
  const [after, setAfter] = useState(false);
  const [task, setTask] = useState<ArticleAiTask>(actionTask ?? 'POLISH');
  const [taskAvailability, setTaskAvailability] = useState<ArticleAiTaskAvailability[]>([]);
  const [taskDiscovery, setTaskDiscovery] = useState<'loading' | 'ready' | 'error'>('loading');
  const [preparation, setPreparation] = useState<{
    value: ArticleAiTaskPreview;
    input: ArticleAiSubmit;
    key: string
  }>();
  const [repeatPreparation, setRepeatPreparation] = useState<{
    value: ArticleAiTaskPreview;
    input: ArticleAiSubmit;
    invocationId: string
  }>();
  const [reversibleAdoption, setReversibleAdoption] = useState<string>();
  const [summaryMode, setSummaryMode] = useState<'formal' | 'section' | 'general'>('formal');
  const [localLanguage, setLocalLanguage] = useState(defaultTranslationLanguage);
  const language = props.translationLanguage ?? localLanguage;
  const setLanguage = props.onTranslationLanguage ?? setLocalLanguage;
  const configurationRevision = useActionConfigurationRevision(target.scope);
  useEffect(() => {
    if (!props.taskPreset) return;
    setTask(props.taskPreset.task);
    setSummaryMode('formal');
    setRange(props.taskPreset.range);
    setMaterial(props.taskPreset.range ? 'RANGE' : 'FULL');
    setBefore(false);
    setAfter(false);
    setSelectedOperation(undefined);
    setPreview(undefined);
  }, [props.taskPreset]);
  const [instruction, setInstruction] = useState(
    () => readValue<string>(key('instruction')).value ?? '',
  );
  const [selectedOperation, setSelectedOperation] =
    useState<ArticleAiOperation>();
  useEffect(() => {
    const operation = props.quickOperation;
    if (!operation) return;
    setRecent(items => [operation, ...items.filter(item => item.key !== operation.key)]);
    setSelectedOperation(operation);
    setPreview(undefined);
  }, [props.quickOperation]);
  const [submittedInvocationId, setSubmittedInvocationId] = useState<string>();
  const submittedExecution = useArticleExecution(context, submittedInvocationId, open);
  const waitingForTaskResult = !!submittedInvocationId && submittedExecution.waitingForResult;
  const [preview, setPreview] = useState<ArticleAiProposal>();
  const [titleCandidate, setTitleCandidate] = useState<number>();
  const [edited, setEdited] = useState<string>();
  const [destination, setDestination] =
    useState<ArticleAiDestination>('EDITOR');
  const [newTitle, setNewTitle] = useState('');
  const [pendingTask, setPendingTask] = useState(
    () => readValue<Pending<ArticleAiSubmit>>(key('task')).value,
  );
  const [pendingCreate, setPendingCreate] = useState(
    () =>
      readValue<
        Pending<{
          target: ArticleTarget;
          chatProfile?: AssistantSummary['chatProfile'];
        }>
      >(key('create')).value,
  );
  const [pendingAdoption, setPendingAdoption] = useState(
    () => readValue<Pending<ArticleAiApply>>(key('adopt')).value,
  );
  const [working, setWorking] = useState(false);
  const [budgetPreparationPending, setBudgetPreparationPending] = useState(false);
  const quickConfiguration = useRef<HTMLDetailsElement>(null);
  const lastQuickConfiguration = useRef(0);
  const focusQuickConfiguration = () => {
    const request = props.quickConfigurationRequest;
    const settings = quickConfiguration.current;
    if (!open || !settings || !request || request === lastQuickConfiguration.current) return;
    lastQuickConfiguration.current = request;
    settings.open = true;
    settings.scrollIntoView?.({block: 'nearest'});
    settings.querySelector('summary')?.focus({preventScroll: true});
  };
  useEffect(focusQuickConfiguration, [open, props.quickConfigurationRequest]);
  const [error, setError] = useState<string | AiApiError>('');
  const [refreshError, setRefreshError] = useState('');
  const canRefreshArticle = !!props.onRefreshArticle && error instanceof AiApiError &&
    refreshableArticleErrors.has(error.code ?? '');
  const canUseArticle = props.clean && !(working && canRefreshArticle);
  const [notice, setNotice] = useActionNotice();
  const [automationOpen, setAutomationOpen] = useState(false);
  const [settings, setSettings] = useState<WritingSettings>();
  const [settingsError, setSettingsError] = useState(false);
  const [usePreferences, setUsePreferences] = useState(false);
  const activeRequest = useRef<AbortController | undefined>(undefined);
  const openRequest = useRef<AbortController | undefined>(undefined);
  const personalPreferences = props.governance && settings?.personal.enabled && usePreferences ? true : undefined;

  useEffect(() => {
    setSettings(undefined);
    setSettingsError(false);
    setUsePreferences(false);
    if (!open || !props.governance) return;
    const controller = new AbortController();
    void writingSettings(context.scope, controller.signal).then((value) => {
      if (!controller.signal.aborted) setSettings(value);
    }).catch(() => {
      if (!controller.signal.aborted) setSettingsError(true);
    });
    return () => controller.abort();
  }, [context, open, props.governance]);

  const selectedModel = models.find(
    (option) => modelOptionKey(option) === model,
  );
  const appliedModel = models.find(
    (option) =>
      applied &&
      modelOptionKey(option) ===
      JSON.stringify([applied.bindingId, applied.bindingVersion]),
  );
  const config = props.inlineTasks ? props.sharedConfig ?? null :
    applied &&
    appliedModel &&
    (!props.preferredModelKey || (modelOptionKey(appliedModel) === model && applied.budgetRef === budget)) &&
    selectedChatConfigSchema(appliedModel).safeParse(applied).success
      ? applied
      : null;
  useEffect(() => {
    if (!props.inlineTasks && open && props.onQuickModel)
      props.onQuickModel(config, appliedModel?.displayName);
  }, [props.inlineTasks, open, props.onQuickModel, config, appliedModel?.displayName]);

  const currentRange =
    range && sameArticleBase(range.base, base)
      ? range
      : undefined;
  const chosenHeading = props.chapters.find((item) => item.id === heading);
  const materialReady =
    material === 'NONE' ||
    (canUseArticle &&
      (material !== 'RANGE' || !!currentRange) &&
      (material !== 'CHAPTER' || !!chosenHeading));
  const references = workspaceArticles
    .filter((item) => referenceIds.includes(item.articleId))
    .map(({articleId, revisionNo}) => ({articleId, revisionNo}));
  const summaryChoice = props.inlineTasks && task === 'SUMMARIZE';
  const taskKind = summaryChoice && summaryMode === 'section' ? 'SECTION_SUMMARY'
    : summaryChoice && summaryMode === 'general' ? 'EXPLAIN' : task;
  const taskInstruction = taskKind === 'TRANSLATE'
    ? [`目标语言：${translationLanguage(language)}`, instruction.trim()].filter(Boolean).join('\n')
    : summaryChoice && summaryMode === 'general'
      ? ['总结所选资料的要点。', instruction.trim()].filter(Boolean).join('\n') : instruction.trim();
  const isConfigurableTask = configurableTasks.has(taskKind);
  const configuredTask = taskAvailability.find(item => item.task === taskKind);
  const defaultBefore = configuredTask?.includeBefore;
  const defaultAfter = configuredTask?.includeAfter;
  const configuredVersion = configuredTask?.action?.definitionRef.version;
  const configuredPreset = configuredTask?.action?.ref?.presetId;
  const configuredRevision = configuredTask?.action?.ref?.presetRevision;
  const configuredAvailable = configuredTask?.available;
  const isPreparedTask = isConfigurableTask && !!configuredTask?.available;
  const isPreparedContinuation = isPreparedTask && taskKind === 'CONTINUE';
  const isPreparedTitle = isPreparedTask && taskKind === 'TITLE';
  const preparedLabel = tasks[taskKind];
  const canIncludeAdjacent = !isPreparedTask || rangeTasks.has(taskKind);
  const taskSelection: ArticleAiSelection =
    taskKind === 'SECTION_SUMMARY'
      ? {material: 'CHAPTER', base, headingId: heading}
      : (rangeTasks.has(task) || material === 'RANGE') && currentRange
        ? {material: 'RANGE', base, range: currentRange.range,
          before: canIncludeAdjacent && before, after: canIncludeAdjacent && after}
        : rangeTasks.has(task) || material === 'RANGE'
          ? {material: 'RANGE', base}
          : material === 'CHAPTER'
            ? {material, base, headingId: heading}
            : {material: 'FULL', base};
  const beforeText = currentRange?.before.trim() ? currentRange.before
    : isPreparedTask && canIncludeAdjacent ? currentRange?.adjacentBefore ?? '' : '';
  const afterText = currentRange?.after.trim() ? currentRange.after
    : isPreparedTask && canIncludeAdjacent ? currentRange?.adjacentAfter ?? '' : '';
  const taskReady =
    canUseArticle &&
    (!(summaryAction || (props.inlineTasks || isPreparedTask) && taskKind === 'SUMMARIZE') || (props.editable && !base.draftId)) &&
    !!config &&
    (taskSelection.material !== 'RANGE' || !!currentRange || isPreparedContinuation) &&
    (!isConfigurableTask || taskDiscovery === 'ready') && (!configuredTask || configuredTask.available) &&
    (!isPreparedTitle || props.editable && !base.draftId) &&
    (taskSelection.material !== 'CHAPTER' || !!chosenHeading) &&
    (taskKind !== 'SECTION_SUMMARY' || !base.draftId) &&
    (taskKind !== 'COMPARE' || references.length > 0) && taskInstruction.length <= 4096;
  const selection: ArticleAiSelection = {
    material,
    base,
    ...(material === 'RANGE' && currentRange
      ? {range: currentRange.range}
      : {}),
    ...(material === 'CHAPTER' ? {headingId: heading} : {}),
  };
  const formalSummary = !!summaryAction || (props.inlineTasks || (preview ? !!preview.resultStatus : isPreparedTask))
    && (preview ? preview.task === 'SUMMARIZE' : taskKind === 'SUMMARIZE');
  const finalSummary = formalSummary && preview ? (edited ?? preview.text ?? '').replace(/\r\n?/g, '\n') : undefined;
  const titleProposal = preview?.task === 'TITLE' && preview.resultStatus !== undefined;
  const titleReady = !!titleProposal && preview.resultStatus === 'VALID' && titleCandidate !== undefined &&
    !!preview.titles?.[titleCandidate] && !base.draftId && sameArticleBase(preview.selection.base, base);
  const invalidSummary = finalSummary !== undefined && (!finalSummary.trim() || finalSummary.length > 1000);
  const staleSummary = formalSummary && !!preview &&
    (preview.selection.base?.articleVersion !== base.articleVersion || preview.selection.base?.revisionNo !== base.revisionNo);
  const modelNeedsBudget = !!props.preferredModelKey && !!selectedModel && !selectedModel.budgetRefs.length;

  useEffect(
    () => () => {
      activeRequest.current?.abort();
      openRequest.current?.abort();
    },
    [],
  );

  useEffect(() => {
    if (!open) return;
    const controller = new AbortController();
    const options = {signal: controller.signal};
    if (!actionTask && !props.inlineTasks) void listArticleConversations(target, options)
      .then(({body}) => {
        setLinks(body.data);
        const id =
          props.initialConversationId ??
          readValue<string>(key('conversation')).value;
        if (id && body.data.some((link) => link.conversationId === id)) {
          return getConversation(
            {scope: target.scope, conversationId: id},
            options,
          ).then((result) => setConversation(result.body.data));
        }
        return undefined;
      })
      .catch((failure) => {
        if (!controller.signal.aborted) setError(description(failure));
      });
    void listArticleAi(target, options)
      .then(({body}) => setRecent(actionTask ? body.data.filter(item => item.task === actionTask) : body.data))
      .catch((failure) => {
        if (!controller.signal.aborted) setError(description(failure));
      });
    if (!actionTask) void listWritingArticles(
      {workspaceFilters: [target.scope], limit: 50},
      controller.signal,
    )
      .then((result) => {
        if (!controller.signal.aborted)
          setWorkspaceArticles(
            result.items.filter((item) => item.articleId !== target.articleId),
          );
      })
      .catch(() => undefined);
    if (!actionTask && !props.inlineTasks) void listUsableAssistants(
      {scope: target.scope, cursor: null, limit: 50},
      options,
    )
      .then((result) => setAssistants(result.items))
      .catch(() => undefined);
    return () => controller.abort();
  }, [
    open,
    target.articleId,
    target.scope.tenantId,
    target.scope.workspaceId,
    props.initialConversationId,
    actionTask,
  ]);

  useEffect(() => {
    if (!open || props.inlineTasks) return;
    const controller = new AbortController();
    const {signal} = controller;
    const preferred = props.preferredModelKey;
    setModelsLoading(true);
    if (preferred) setModels([]);
    void discoverChatOptions({scope: target.scope, ...(preferred && {includeUnpreparedModels: true})}, {signal})
      .then(({body}) => {
        if (signal.aborted) return;
        const options = body.data.modelOptions;
        setModels(options);
        const saved = readValue<ChatTestConfig>(key('config')).value;
        const savedModel = saved && JSON.stringify([saved.bindingId, saved.bindingVersion]);
        const selected = preferred ?? savedModel ?? '';
        const budgets = options.find(option => modelOptionKey(option) === selected)?.budgetRefs ?? [];
        setModel(selected);
        setBudget(saved && savedModel === selected && budgets.includes(saved.budgetRef)
          ? saved.budgetRef : preferred && budgets.length === 1 ? budgets[0] : '');
      })
      .catch((failure) => {
        if (!signal.aborted) setError(description(failure));
      }).finally(() => {
        if (!signal.aborted) setModelsLoading(false);
      });
    return () => controller.abort();
  }, [open, context, target.articleId, props.preferredModelKey, modelRefresh]);

  useEffect(() => {
    if (!open || !conversation) return;
    const controller = new AbortController();
    void listCollections(target.scope, 1, controller.signal)
      .then((page) => {
        if (!controller.signal.aborted)
          setCollections(page.records.map((item) => item.collection));
      })
      .catch(() => {
        if (!controller.signal.aborted) setCollections([]);
      });
    return () => controller.abort();
  }, [
    open,
    conversation?.conversationId,
    target.scope.tenantId,
    target.scope.workspaceId,
  ]);

  useEffect(() => {
    setSection(null);
    setSectionDraft('');
    if (!open || !heading || base.draftId || !props.clean) return;
    const controller = new AbortController();
    void getArticleSection(
      {target, base, headingId: heading},
      {signal: controller.signal},
    )
      .then(({body}) => {
        if (!controller.signal.aborted) {
          setSection(body.data.section);
          setSectionDraft(body.data.section?.summary ?? '');
        }
      })
      .catch(() => undefined);
    return () => controller.abort();
  }, [
    open,
    heading,
    base.articleVersion,
    base.revisionNo,
    base.draftId,
    props.clean,
    sectionRevision,
  ]);

  const preparationKey = (selected = currentRange, selectedMaterial = material) => JSON.stringify([
    target, base, selected?.range, selectedMaterial, heading, before, after, taskKind, taskInstruction, references, config, personalPreferences,
  ]);
  const preparedKey = preparationKey();
  const confirmedPreparation = isPreparedTask && preparation?.key === preparedKey ? preparation : undefined;

  const clearTaskMaterials = useCallback(() => {
    setRange(undefined);
    setBefore(false);
    setAfter(false);
    setPreparation(undefined);
    setRepeatPreparation(undefined);
  }, []);

  const staleTaskMaterials = (!!range && !currentRange) ||
    [preparation, repeatPreparation].some(item => {
      const preparedBase = item?.input.selection.base;
      return !!preparedBase && !sameArticleBase(preparedBase, base);
    });

  useEffect(() => {
    if (!open || !canUseArticle || working || !staleTaskMaterials) return;
    clearTaskMaterials();
    if (canRefreshArticle) {
      setError('');
      setRefreshError('');
    }
    void feedback.info(reselectArticleNotice);
  }, [open, canUseArticle, working, staleTaskMaterials, clearTaskMaterials, canRefreshArticle, feedback]);

  useEffect(() => {
    if (!open) {
      setPreparation(undefined);
      setRepeatPreparation(undefined);
      activeRequest.current?.abort();
      return;
    }
    const controller = new AbortController();
    setTaskDiscovery('loading');
    void listArticleAiTasks(target, {signal: controller.signal}, configurationRevision)
      .then(({body}) => {
        if (controller.signal.aborted) return;
        setTaskAvailability(body.data);
        setTaskDiscovery('ready');
      })
      .catch(failure => {
        if (controller.signal.aborted) return;
        setTaskDiscovery(failure instanceof AiApiError && failure.httpStatus === 404 ? 'ready' : 'error');
      });
    return () => controller.abort();
  }, [open, target.articleId, target.scope.tenantId, target.scope.workspaceId, subjectId, configurationRevision]);

  useEffect(() => {
    if (defaultBefore === undefined || defaultAfter === undefined || !rangeTasks.has(taskKind)) return;
    setBefore(defaultBefore);
    setAfter(defaultAfter);
    setPreparation(undefined);
  }, [taskKind, defaultBefore, defaultAfter, configuredVersion, configuredPreset, configuredRevision, configuredAvailable]);

  function applyConfig() {
    if (!selectedModel?.budgetRefs.includes(budget)) return;
    const next: ChatTestConfig = {
      ...target.scope,
      capabilityId: selectedModel.capability.id,
      capabilityVersion: selectedModel.capability.version,
      bindingId: selectedModel.binding.id,
      bindingVersion: selectedModel.binding.version,
      budgetRef: budget,
      ...selectedModel.defaults,
      temperature: null,
      topP: null,
    };
    if (!selectedChatConfigSchema(selectedModel).safeParse(next).success) {
      setError('当前模型的默认容量或预算不可用');
      return;
    }
    setApplied(next);
    if (!writeValue(key('config'), next))
      setError('浏览器无法记住配置，本次仍可使用');
  }

  async function chooseConversation(id: string) {
    openRequest.current?.abort();
    const request = new AbortController();
    openRequest.current = request;
    try {
      const {body} = await getConversation(
        {scope: target.scope, conversationId: id},
        {signal: request.signal},
      );
      if (!request.signal.aborted) {
        setConversation(body.data);
        writeValue(key('conversation'), id);
      }
    } catch (failure) {
      if (!request.signal.aborted) setError(description(failure));
    }
  }

  async function run(work: (signal: AbortSignal) => Promise<void>,
                     {adopting = false, refreshing = false} = {}) {
    if (activeRequest.current) return;
    const request = new AbortController();
    activeRequest.current = request;
    setWorking(true);
    if (!refreshing) setError('');
    setRefreshError('');
    setNotice('');
    if (adopting) props.onAdoptionPendingChange?.(true);
    try {
      await work(request.signal);
    } catch (failure) {
      if (!request.signal.aborted) {
        if (refreshing) setRefreshError(description(failure));
        else setError(failure instanceof AiApiError ? failure : description(failure));
      }
    } finally {
      activeRequest.current = undefined;
      setWorking(false);
      if (adopting) props.onAdoptionPendingChange?.(false);
    }
  }

  function refreshArticle() {
    const refresh = props.onRefreshArticle;
    if (!refresh) return;
    void run(async signal => {
      await refresh(signal);
      signal.throwIfAborted();
      setError('');
      clearTaskMaterials();
      setMaterial(summaryAction ? 'FULL' : 'NONE');
      setHeading(undefined);
      setPreview(undefined);
      setEdited(undefined);
      setTitleCandidate(undefined);
      setSelectedOperation(undefined);
      setReversibleAdoption(undefined);
      void feedback.info(reselectArticleNotice);
    }, {refreshing: true});
  }

  function create() {
    void run(async (signal) => {
      const next = pendingCreate ?? {
        key: crypto.randomUUID(),
        input: {
          target,
          chatProfile: assistants.find((item) => item.assistantId === assistant)
            ?.chatProfile,
        },
      };
      if (!writeValue(key('create'), next))
        throw new Error('浏览器无法记录原操作键');
      setPendingCreate(next);
      try {
        const {body} = await createArticleConversation(next.input, next.key, {
          signal,
        });
        setLinks((items) => [
          body.data,
          ...items.filter(
            (item) => item.conversationId !== body.data.conversationId,
          ),
        ]);
        removeValue(key('create'));
        setPendingCreate(null);
        await chooseConversation(body.data.conversationId);
      } catch (failure) {
        if (explicitRejection(failure)) {
          removeValue(key('create'));
          setPendingCreate(null);
        }
        throw failure;
      }
    });
  }

  function capture(wholeBlock = false) {
    try {
      setRange(props.capture(wholeBlock));
      setMaterial('RANGE');
      setBefore(isPreparedTask && canIncludeAdjacent && !!configuredTask?.includeBefore);
      setAfter(isPreparedTask && canIncludeAdjacent && !!configuredTask?.includeAfter);
      setPreparation(undefined);
      setError('');
    } catch (failure) {
      setError(description(failure));
    }
  }

  function trialWithArticle() {
    if (!canUseArticle || !currentRange) return;
    const selection: ArticleAiSelection = {
      material: 'RANGE', base, range: currentRange.range, before, after,
    };
    void run(async signal => {
      const {body} = await createArticleTemplateTrialSource({
        entryId: 'continue', target, selection, references,
      }, {signal});
      signal.throwIfAborted();
      const params = new URLSearchParams({...body.data.scope, task: 'continue', trialSource: body.data.sourceId});
      const navigate = () => history.push(`/AI/Tools?${params}`);
      if (props.onNavigate) props.onNavigate(navigate, '打开模板试跑');
      else navigate();
    });
  }

  function runTask() {
    if (waitingForTaskResult) return;
    if (!pendingTask) {
      if (!config || !taskReady) return;
      if (confirmedPreparation) {
        if (Date.parse(confirmedPreparation.value.preparation.expiresAt) > Date.now()) {
          submitTask(confirmedPreparation.input);
          return;
        }
        setPreparation(undefined);
      }
      let chosen = currentRange;
      if (isPreparedContinuation && !chosen) {
        try {
          chosen = props.capture(true);
          setRange(chosen);
          setMaterial('RANGE');
        } catch (failure) {
          setError(description(failure));
          return;
        }
      }
      const input: ArticleAiSubmit = {
        target,
        selection: isPreparedTask && canIncludeAdjacent && chosen ? {
          material: 'RANGE', base, range: chosen.range,
          before: before && !!(chosen.before.trim() || chosen.adjacentBefore?.trim()),
          after: after && !!(chosen.after.trim() || chosen.adjacentAfter?.trim())
        } : taskSelection,
        references,
        usePreferences: personalPreferences,
        task: taskKind,
        text: taskInstruction,
        capability: {type: 'capability', id: config.capabilityId, version: config.capabilityVersion},
        binding: {type: 'binding', id: config.bindingId, version: config.bindingVersion},
        budgetRef: config.budgetRef,
        maxInputTokens: config.maxInputTokens,
        generation: {maxOutputTokens: Math.min(2048, config.maxOutputTokens), stopSequences: []},
        timeoutSeconds: config.timeoutSeconds,
      };
      if (isPreparedTask) {
        const key = preparationKey(chosen, isPreparedContinuation ? 'RANGE' : material);
        void run(async signal => {
          const {body} = await prepareArticleAi(input, {signal});
          signal.throwIfAborted();
          setPreparation({value: body.data, input: {...input, prepareId: body.data.preparation.prepareId}, key});
        });
      } else submitTask(input);
      return;
    }
    submitTask();
  }

  function submitTask(input?: ArticleAiSubmit) {
    void run(async signal => {
      const next = pendingTask ?? (input && {key: crypto.randomUUID(), input});
      if (!next) return;
      if (!pendingTask) {
        if (!writeValue(key('task'), next)) throw new Error('浏览器无法记录原操作键');
        setPendingTask(next);
      }
      try {
        const confirmed = pendingTask
          ? await articleAiReceipt(target, next.key, {signal})
            .then((response) => response.body.data)
            .catch((failure) => {
              if (failure instanceof AiApiError && failure.httpStatus === 404)
                return null;
              throw failure;
            })
          : null;
        const operation = confirmed?.invocationId
          ? confirmed
          : (await submitArticleAi(next.input, next.key, {signal})).body.data;
        signal.throwIfAborted();
        setPreparation(undefined);
        setRepeatPreparation(undefined);
        setSelectedOperation(operation);
        setRecent((items) => [
          operation,
          ...items.filter((item) => item.key !== operation.key),
        ]);
        if (operation.invocationId) {
          setSubmittedInvocationId(operation.invocationId);
          removeValue(key('task'));
          setPendingTask(null);
        }
      } catch (failure) {
        if (explicitRejection(failure)) {
          if (next.input.prepareId) {
            setPreparation(undefined);
            setRepeatPreparation(undefined);
          }
          removeValue(key('task'));
          setPendingTask(null);
        }
        throw failure;
      }
    });
  }

  function recoverTask(operation: ArticleAiOperation) {
    void run(async (signal) => {
      const confirmed = (
        await articleAiReceipt(target, operation.key, {signal})
      ).body.data;
      setRecent((items) =>
        items.map((item) => (item.key === confirmed.key ? confirmed : item)),
      );
      setSelectedOperation(confirmed);
      if (!confirmed.invocationId)
        setNotice('尚无受理回执。可以用已登记的原请求恢复。');
    });
  }

  function propose(id: string) {
    void run(async (signal) => {
      const result = await articleAiProposal(target, id, {signal});
      signal.throwIfAborted();
      if (summaryAction && result.body.data.task !== 'SUMMARIZE') {
        throw new Error('当前结果无法作为文章摘要采纳。');
      }
      setPreview(result.body.data);
      setEdited(undefined);
      setTitleCandidate(undefined);
      setDestination(result.body.data.resultStatus ? 'EDITOR'
        : (summaryAction || props.inlineTasks && result.body.data.task === 'SUMMARIZE') ? 'FORMAL' : props.editable ? 'EDITOR' : 'NEW_ARTICLE');
    });
  }

  function accept() {
    void run(async (signal) => {
      let next = pendingAdoption;
      if (!next) {
        if (
          !preview?.resultDigest || (titleProposal && !titleReady) ||
          (preview.resultStatus !== undefined && preview.resultStatus !== 'VALID' && (!preview.rawResult || !edited?.trim())) ||
          (formalSummary && (invalidSummary || staleSummary || !!base.draftId)) ||
          (destination === 'EXISTING_ARTICLE' && !existingId) ||
          (!['NEW_ARTICLE', 'EXISTING_ARTICLE'].includes(destination) &&
            (!props.editable || !canUseArticle))
        )
          return;
        const existing =
          destination === 'EXISTING_ARTICLE' && existingId
            ? {scope: target.scope, articleId: existingId}
            : undefined;
        const chosen = existing
          ? (await getWritingArticle(existing, signal)).article
          : undefined;
        next = {
          key: crypto.randomUUID(),
          base: preview.selection.base,
          metadataOnly: (formalSummary || preview.task === 'TITLE') && !preview.selection.base?.draftId &&
            ['EDITOR', 'FORMAL'].includes(destination),
          input: {
            target,
            invocationId: preview.invocationId,
            resultDigest: preview.resultDigest,
            destination,
            edited: formalSummary && edited !== undefined ? finalSummary : edited,
            title: titleProposal ? undefined : newTitle.trim() || undefined,
            titleCandidate: titleProposal ? titleCandidate : undefined,
            editorInstance: props.instance,
            existing,
            existingBase: chosen
              ? {
                articleVersion: chosen.articleVersion,
                revisionNo: chosen.revisionNo,
              }
              : undefined,
          },
        };
      }
      if (!writeValue(key('adopt'), next))
        throw new Error('浏览器无法记录原采纳键');
      setPendingAdoption(next);
      let value: ArticleAiAdopted;
      try {
        const recovered = pendingAdoption
          ? await articleAdoptionReceipt(target, next.key, {signal}).catch(
            (failure) => {
              if (failure instanceof AiApiError && failure.httpStatus === 404)
                return null;
              throw failure;
            },
          )
          : null;
        value = (
          recovered ?? (await adoptArticleAi(next.input, next.key, {signal}))
        ).body.data.value;
      } catch (failure) {
        if (explicitRejection(failure)) {
          removeValue(key('adopt'));
          setPendingAdoption(null);
        }
        throw failure;
      }
      signal.throwIfAborted();
      if (props.inlineTasks || next.metadataOnly) await props.onAdopt(value, next.base, next.metadataOnly);
      else await props.onAdopt(value, next.base);
      if (value.destination === 'EDITOR' || value.destination === 'FORMAL') clearTaskMaterials();
      if (value.continuation) setReversibleAdoption(next.key);
      removeValue(key('adopt'));
      setPendingAdoption(null);
      setPreview(undefined);
      setSectionRevision((revision) => revision + 1);
      const adoptionNotice = titleProposal ? '文章标题已更新' : formalSummary ? '文章摘要已采纳' : value.destination === 'PRIVATE_DRAFT'
          ? '已保存为私有草稿'
          : value.destination === 'NEW_ARTICLE'
            ? '已另存文章'
            : adoptionSyncedNotice;
      setNotice(adoptionNotice, formalSummary || adoptionNotice === adoptionSyncedNotice ? ACTION_SUCCESS_NOTICE_MS : undefined);
    }, {adopting: true});
  }

  function prepareRepeat(id: string) {
    void run(async signal => {
      const {body} = await prepareArticleAiRepeat(target, id, {signal});
      signal.throwIfAborted();
      const input = body.data.request;
      if (!input?.prepareId) throw new Error('服务端未返回原任务的准备凭证。');
      setRepeatPreparation({value: body.data, input, invocationId: id});
    });
  }

  function undoContinuation() {
    if (!reversibleAdoption || !canUseArticle || !props.editable) return;
    void run(async signal => {
      const {body} = await undoArticleContinuation(target, reversibleAdoption, props.instance, {signal});
      signal.throwIfAborted();
      await props.onAdopt(body.data.value, base);
      clearTaskMaterials();
      setReversibleAdoption(undefined);
      setNotice('已撤销本次续写');
    }, {adopting: true});
  }

  function preparationMaterials(value: ArticleAiTaskPreview, title: string) {
    const {action, materials, truncations, maximumFee} = value.preparation;
    return <section aria-label={title} className="space-y-2 rounded border p-2 text-xs">
      <Typography.Text strong>{title} · {preparedSelectionLabel(action)}</Typography.Text>
      {materials.map(material => <div key={material.source.citationId}>
        <div>{materialLabels[material.role]} · {material.includedCharacters} 字符</div>
        <div className="max-h-24 overflow-auto whitespace-pre-wrap">{material.excerpt}</div>
      </div>)}
      {truncations.length > 0 && <div>已按输入额度裁剪相邻资料。</div>}
      <div>费用上限 {maximumFee.amount} {maximumFee.currency}</div>
    </section>;
  }

  const scopeLabel = base.draftId
    ? `已同步草稿 v${base.draftRevision}`
    : `正式修订 ${base.revisionNo}`;
  const captureControls = (
    <Space wrap className="article-ai-task-actions">
      <Button size="small" disabled={!canUseArticle} onMouseDown={event => event.preventDefault()}
              onClick={() => capture()}>
        使用当前选区
      </Button>
      <Button
        size="small"
        disabled={!canUseArticle}
        onMouseDown={event => event.preventDefault()}
        onClick={() => capture(true)}
      >
        使用当前段落
      </Button>
      {currentRange && (
        <Button
          size="small"
          onClick={() => {
            setRange(undefined);
            setMaterial('NONE');
          }}
        >
          清除选区
        </Button>
      )}
    </Space>
  );

  const chapterChooser = (
    <Select
      aria-label="正文所在章节"
      placeholder="选择固定章节"
      value={heading}
      onChange={setHeading}
      options={props.chapters.map((item) => ({
        value: item.id,
        label: item.title,
      }))}
    />
  );
  const taskSelectScroll = props.inlineTasks ? writingTaskSelectScroll : undefined;
  const referenceChooser = (
    <Select
      {...taskSelectScroll}
      aria-label="同空间参考文章"
      mode="multiple"
      maxCount={4}
      maxTagCount={props.inlineTasks ? 'responsive' : undefined}
      placeholder="选择同空间参考文章（可选）"
      value={referenceIds}
      onChange={setReferenceIds}
      options={workspaceArticles.map((item) => ({
        value: item.articleId,
        label: `${item.title} · 修订 ${item.revisionNo}`,
      }))}
    />
  );

  const content = <>
    {messageContext}
    <div className={props.inlineTasks ? 'article-ai-writing-tasks article-ai-task-stack' : 'space-y-3'}>
        {!props.inlineTasks && <div className="flex flex-wrap items-center gap-2">
          <Typography.Text strong>{props.title}</Typography.Text>
          <Tag>{target.scope.workspaceId}</Tag>
          <Tag>{scopeLabel}</Tag>
          {props.automation && <Button onClick={() => setAutomationOpen(true)}>写作自动化</Button>}
        </div>}
      {error && <Alert type="error" title={typeof error === 'string' ? error : description(error)} showIcon
                       description={canRefreshArticle ? refreshError || undefined : undefined}
                       action={canRefreshArticle && <Button size="small" aria-label="刷新文章" loading={working}
                                                            disabled={working}
                                                            onClick={refreshArticle}>刷新文章</Button>}/>}
      {notice && <Alert type="success" title={notice} showIcon
                        closable={notice === adoptionSyncedNotice && {
                          'aria-label': '关闭采纳提示', onClose: () => setNotice(''),
                        }}/>}
        {settingsError && <Alert type="warning" title="暂时无法读取写作偏好。"/>}
        {settings?.terms.enabled && settings.terms.sensitivityNotice &&
          <Alert type="info" title={settings.terms.sensitivityNotice} showIcon/>}
        {settings?.terms.enabled && (settings.terms.terminology || settings.terms.preserve) &&
          <Typography.Text type="secondary">文章 AI 优先应用工作空间术语和保留要求。</Typography.Text>}
        {settings?.personal.enabled && <label className="flex items-center gap-2">
          <input type="checkbox" checked={usePreferences}
                 onChange={(event) => setUsePreferences(event.target.checked)}/>
          为本次打开的面板启用个人写作偏好
        </label>}
        {(settings?.terms.enabled || personalPreferences) && settings && <details>
          <summary>查看本次写作约定</summary>
          {settings.terms.enabled && <div className="whitespace-pre-wrap">
            空间术语（冲突时优先） {settings.terms.terminology}。保留 {settings.terms.preserve}
          </div>}
          {personalPreferences && <div className="whitespace-pre-wrap">
            个人偏好 · 语气 {settings.personal.tone} · 语言 {settings.personal.language} ·
            篇幅 {settings.personal.length}
            {' · '}术语 {settings.personal.terminology} · 保留 {settings.personal.preserve}
          </div>}
        </details>}
      {!props.inlineTasks && <details ref={quickConfiguration} open={!config || undefined}>
          <summary>
            执行配置
            {appliedModel && config
              ? ` · ${appliedModel.displayName} · ${config.budgetRef}`
              : ''}
          </summary>
          <div className="mt-2 grid gap-2 sm:grid-cols-2">
            {summaryAction ? <Typography.Text>
              {modelsLoading ? '正在读取模型…' : selectedModel?.displayName ?? '所选模型当前不可用'}
            </Typography.Text> : <Select
              aria-label="固定模型"
              placeholder="选择固定模型"
              loading={modelsLoading}
              disabled={budgetPreparationPending}
              value={model || undefined}
              onChange={(value) => {
                setModel(value);
                setBudget('');
              }}
              options={models.map((option) => ({
                value: modelOptionKey(option),
                label: `${option.displayName} · ${option.binding.version}`,
              }))}
            />}
            <Select
              aria-label="兼容预算"
              placeholder="选择兼容预算"
              value={budget || undefined}
              onChange={setBudget}
              options={
                selectedModel?.budgetRefs.map((value) => ({
                  value,
                  label: value,
                })) ?? []
              }
            />
            <Button disabled={!selectedModel || !budget} onClick={applyConfig}>
              应用模型和预算
            </Button>
            {config && (
              <span className="text-xs opacity-75">
                输入上限 {config.maxInputTokens} · 输出上限{' '}
                {config.maxOutputTokens} tokens
              </span>
            )}
          </div>
        {props.onContinueTranslation && config && !modelsLoading && !budgetPreparationPending &&
          <Button className="mt-2" size="small" type="primary" onClick={props.onContinueTranslation}>继续翻译</Button>}
          {props.preferredModelKey && !modelsLoading && (!selectedModel || modelNeedsBudget) &&
            <Alert className="mt-2" type="info" title={selectedModel
              ? '正在核对模型和本人预算。' : '请确认模型仍可在文章所属空间使用。'}
                   action={<Button size="small" disabled={budgetPreparationPending}
                                   onClick={() => setModelRefresh(value => value + 1)}>重新读取</Button>}/>}
          {modelNeedsBudget && selectedModel?.resourceId &&
            <ModelUsagePreparationPanel context={context}
                                        target={{resourceId: selectedModel.resourceId, binding: selectedModel.binding}}
                                        autoPrepare={open}
                                        onPrepared={() => setModelRefresh(value => value + 1)}
                                        onUnsafeChange={setBudgetPreparationPending}/>}
        </details>}
        {renderTasksAndChat([
            {
              key: 'chat',
              label: '对话',
              children: (
                <div className="space-y-3">
                  <div className="grid gap-2 sm:grid-cols-2">
                    <Select
                      aria-label="本人会话"
                      placeholder="选择本人会话"
                      value={conversation?.conversationId}
                      onChange={(value) => void chooseConversation(value)}
                      options={links.map((link) => ({
                        value: link.conversationId,
                        label: link.title,
                      }))}
                    />
                    <Select
                      aria-label="新会话助手"
                      allowClear
                      placeholder="新会话可选固定助手"
                      value={assistant}
                      onChange={setAssistant}
                      options={assistants.map((item) => ({
                        value: item.assistantId,
                        label: `${item.displayName} · v${item.chatProfile.version}`,
                      }))}
                    />
                  </div>
                  <Space wrap>
                    <Button
                      loading={working && !!pendingCreate}
                      onClick={create}
                    >
                      {pendingCreate ? '恢复原会话创建' : '新建会话'}
                    </Button>
                    {conversation && (
                      <Button
                        onClick={() =>
                          history.push(
                            `/AI/Chat?${new URLSearchParams({
                              articleConversation: conversation.conversationId,
                              ...target.scope,
                            })}`,
                          )
                        }
                      >
                        在 AI 聊天中打开
                      </Button>
                    )}
                  </Space>
                  {conversation && (
                    <>
                      <Select
                        aria-label="本次资料范围"
                        disabled={!!collection}
                        value={collection ? 'NONE' : material}
                        onChange={setMaterial}
                        options={[
                          {value: 'NONE', label: '本次不附正文'},
                          {
                            value: 'FULL',
                            label: base.draftId ? '整篇已同步草稿' : '整篇文章',
                          },
                          {value: 'RANGE', label: '选区或当前段落'},
                          {value: 'CHAPTER', label: '固定章节'},
                        ]}
                      />
                      {collections.length > 0 && (
                        <Select
                          aria-label="选择知识集合"
                          placeholder="选择知识集合"
                          allowClear
                          value={collectionId}
                          options={collections.map((item) => ({
                            value: item.resource.resourceId,
                            label: item.name,
                          }))}
                          onChange={setCollectionId}
                        />
                      )}
                      {collection && (
                        <div className="text-xs opacity-75">
                          成员版本 {collection.membershipVersion}
                          。按集合顺序选入最多 8
                          篇允许读取及外发的正式文章，覆盖以实际来源为准。
                        </div>
                      )}
                      {!collection && referenceChooser}
                      {!collection && material === 'CHAPTER' && chapterChooser}
                      {!collection && material === 'RANGE' && captureControls}
                      {!collection && material === 'RANGE' && currentRange && (
                        <blockquote className="max-h-24 overflow-auto whitespace-pre-wrap border-l-2 pl-3">
                          {currentRange.text}
                        </blockquote>
                      )}
                      {!collection && material === 'FULL' && (
                        <div className="text-xs opacity-75">
                          {scopeLabel} · 正文约 {props.documentBytes} UTF-8 字节
                          · 发送时核验完整容量与外发权限
                        </div>
                      )}
                      {!collection &&
                        material === 'FULL' &&
                        config &&
                        props.documentBytes >= config.maxInputTokens && (
                          <Alert
                            type="info"
                            title="全文可能超过模型容量，可改选段落、选区或本次不附正文。"
                          />
                        )}
                      <ArticleChat
                        key={conversation.conversationId}
                        context={chatContext}
                        conversation={conversation}
                        config={config}
                        maxInputBytes={appliedModel?.limits.maxInputBytes}
                        modelSupportsTools={
                          appliedModel?.toolCallsSupported === true
                        }
                        article={
                          collection
                            ? {
                              target,
                              usePreferences: personalPreferences,
                              selection: {material: 'NONE', base},
                              collection: {
                                collectionId: collection.resource.resourceId,
                                membershipVersion:
                                collection.membershipVersion,
                              },
                            }
                            : {target, selection, references, usePreferences: personalPreferences}
                        }
                        ready={!!collection || materialReady}
                        onUpdated={setConversation}
                        onProposal={propose}
                      />
                    </>
                  )}
                </div>
              ),
            },
            {
              key: 'tasks',
              label: '写作任务',
              children: (
                <div className={props.inlineTasks ? 'article-ai-task-stack' : 'space-y-3'}>
                  {taskRow('article-ai-task-options', <>
                    {!actionTask && <Select
                      {...taskSelectScroll}
                      aria-label="写作动作"
                      value={task}
                      onChange={value => {
                        setTask(value);
                        setSummaryMode('formal');
                        setPreview(undefined);
                        if (props.inlineTasks) setSelectedOperation(undefined);
                      }}
                      options={Object.entries(tasks).filter(([value]) => value !== 'WRITE_AT_CURSOR' && value !== 'INLINE_COMPLETE').map(([value, label]) => ({
                        value,
                        label,
                        disabled: taskAvailability.some(item => item.task === value && !item.available),
                      }))}
                    />}
                    {summaryChoice && <Select aria-label="摘要用途" value={summaryMode} onChange={setSummaryMode}
                                              options={[
                                                {value: 'formal', label: '正式文章摘要'},
                                                {value: 'section', label: '章节摘要'},
                                                {value: 'general', label: '普通总结'},
                                              ]}/>}
                    {!rangeTasks.has(taskKind) && taskKind !== 'SECTION_SUMMARY' && (
                      <Select
                        aria-label="任务资料范围"
                        value={taskSelection.material}
                        onChange={setMaterial}
                        options={[
                          {value: 'FULL', label: '整篇当前版本'},
                          {value: 'RANGE', label: '当前选区'},
                          {value: 'CHAPTER', label: '固定章节'},
                        ]}
                      />
                    )}
                    {taskSelection.material === 'CHAPTER' && chapterChooser}
                    {!actionTask && referenceChooser}
                  </>)}
                  {(rangeTasks.has(task) || material === 'RANGE') && <div>{captureControls}</div>}
                  {taskSelection.material === 'RANGE' && currentRange ? (
                    <div className={props.inlineTasks ? 'article-ai-task-stack' : 'space-y-2'}>
                      <blockquote className="max-h-24 overflow-auto whitespace-pre-wrap border-l-2 pl-3">
                        {currentRange.text}
                      </blockquote>
                      {canIncludeAdjacent && <Space wrap>
                        <label>
                          <input
                            type="checkbox"
                            checked={before}
                            disabled={!canUseArticle || !beforeText.trim()}
                            onChange={(event) =>
                              setBefore(event.target.checked)
                            }
                          />{' '}
                          附前文
                        </label>
                        <label>
                          <input
                            type="checkbox"
                            checked={after}
                            disabled={!canUseArticle || !afterText.trim()}
                            onChange={(event) => setAfter(event.target.checked)}
                          />{' '}
                          附后文
                        </label>
                      </Space>}
                      {canIncludeAdjacent && before && beforeText.trim() && (
                        <div className="max-h-20 overflow-auto whitespace-pre-wrap text-xs">
                          前文 {beforeText}
                        </div>
                      )}
                      {canIncludeAdjacent && after && afterText.trim() && (
                        <div className="max-h-20 overflow-auto whitespace-pre-wrap text-xs">
                          后文 {afterText}
                        </div>
                      )}
                    </div>
                  ) : (
                    <div className="text-xs opacity-75">
                      {task === 'CONTINUE'
                        ? isPreparedContinuation ? '未选中文字时，预览当前段落，续写接在段落末尾。' : '将续写插入选区末尾或当前光标位置。'
                        : rangeTasks.has(task)
                          ? '请在正文中选择要处理的文字。'
                        : taskSelection.material === 'CHAPTER'
                          ? (chosenHeading?.title ?? '请选择固定章节')
                          : `将发送完整${scopeLabel}`}
                    </div>
                  )}
                  {taskKind === 'SECTION_SUMMARY' && heading && !base.draftId && (
                    <div className={`${props.inlineTasks ? 'article-ai-task-stack' : 'space-y-2'} rounded border p-2`}>
                      {section?.stale && (
                        <Tag color="gold">原章节有更新 · 摘要待更新</Tag>
                      )}
                      <Input.TextArea
                        aria-label="章节摘要"
                        placeholder="手工维护章节摘要"
                        value={sectionDraft}
                        maxLength={4000}
                        onChange={(event) =>
                          setSectionDraft(event.target.value)
                        }
                      />
                      <Button
                        size="small"
                        disabled={
                          !canUseArticle ||
                          !props.editable ||
                          !sectionDraft.trim()
                        }
                        onClick={() =>
                          void run(async (signal) => {
                            const input = {
                              target,
                              base,
                              headingId: heading,
                              summary: sectionDraft.trim(),
                            };
                            const saved = await saveArticleSection(
                              input,
                              JSON.stringify(input) ===
                              readValue<string>(key('section-input')).value
                                ? (readValue<string>(key('section-key'))
                                  .value ?? crypto.randomUUID())
                                : (() => {
                                  const operation = crypto.randomUUID();
                                  if (
                                    !writeValue(
                                      key('section-input'),
                                      JSON.stringify(input),
                                    ) ||
                                    !writeValue(key('section-key'), operation)
                                  ) {
                                    throw new Error(
                                      '浏览器无法记录章节摘要的原操作键',
                                    );
                                  }
                                  return operation;
                                })(),
                              {signal},
                            );
                            setSection(saved.body.data.value);
                            setNotice('章节摘要已保存');
                          })
                        }
                      >
                        保存章节摘要
                      </Button>
                    </div>
                  )}
                  {taskKind === 'TRANSLATE' && <AutoComplete<string> {...taskSelectScroll}
                                                                     aria-label="翻译目标语言"
                                                                     placeholder="选择或输入目标语言" value={language}
                                                                     suffixIcon={<DownOutlined/>}
                                                                     showSearch={{filterOption: false}}
                                                                     onChange={setLanguage}
                                                                     onBlur={() => setLanguage(translationLanguage(language))}
                                                                     options={translationLanguages.map(value => ({value}))}/>}
                  <Input.TextArea
                    aria-label="任务要求"
                    placeholder="补充写作要求"
                    maxLength={4096}
                    value={instruction}
                    onChange={(event) => {
                      setInstruction(event.target.value);
                      writeValue(key('instruction'), event.target.value);
                    }}
                  />
                  {(isConfigurableTask && taskDiscovery === 'error' || configuredTask && !configuredTask.available) && (
                    <Alert type="warning" title={configuredTask?.reason ?? '无法读取任务配置，请重新打开面板。'}/>
                  )}
                  {isPreparedTitle && base.draftId && <Alert type="info" title="请打开正式文章后生成并采纳标题。"/>}
                  {configuredTask && <div className="flex items-center justify-between gap-2 text-sm">
                    <span>{configuredTask.action && preparedSelectionLabel(configuredTask.action)}</span>
                    <Button type="link" size="small" onClick={() => {
                      const params = new URLSearchParams({...target.scope, task: taskKind.toLowerCase().replaceAll('_', '-')});
                      const navigate = () => history.push(`/AI/Tools?${params}`);
                      if (props.onNavigate) props.onNavigate(navigate, '打开任务配置');
                      else navigate();
                    }}>管理任务配置</Button>
                    {taskKind === 'CONTINUE' && configuredTask.templateTrialAvailable &&
                      <Button type="link" size="small"
                              disabled={working || !configuredTask.available || !canUseArticle || !currentRange}
                              onClick={trialWithArticle}>用所选资料试跑模板</Button>}
                  </div>}
                  {confirmedPreparation && preparationMaterials(confirmedPreparation.value, `${preparedLabel}资料预览`)}
                  {taskRow('article-ai-task-row', <>
                    <Button
                      type="primary"
                      loading={waitingForTaskResult || working && !!pendingTask}
                      disabled={
                        working || waitingForTaskResult || !pendingTask &&
                        (!taskReady || taskKind === 'REWRITE' && !instruction.trim())
                      }
                      onMouseDown={event => {
                        if (isPreparedContinuation && !currentRange) event.preventDefault();
                      }}
                      onClick={runTask}
                    >
                      {pendingTask ? '核对并恢复原任务' : summaryAction ? '确认资料并生成摘要'
                        : isPreparedTask ? confirmedPreparation ? `执行${preparedLabel}` : `预览${preparedLabel}资料` : '确认资料并执行'}
                    </Button>
                    <Select
                      aria-label="最近写作任务"
                      placeholder="恢复最近任务"
                      value={selectedOperation?.key}
                      options={recent.flatMap((item) =>
                        item.task
                          ? [
                            {
                              value: item.key,
                              label: `${tasks[item.task]} · ${item.acceptedAt ? new Date(item.acceptedAt).toLocaleString() : '受理待确认'}`,
                            },
                          ]
                          : [],
                      )}
                      onChange={(value) => {
                        const operation = recent.find(
                          (item) => item.key === value,
                        );
                        if (operation?.invocationId)
                          setSelectedOperation(operation);
                        else if (operation) recoverTask(operation);
                      }}
                    />
                  </>)}
                  {selectedOperation && !selectedOperation.invocationId && (
                    <Button
                      loading={working}
                      onClick={() =>
                        void run(async (signal) => {
                          const restored = (
                            await resumeArticleAi(
                              target,
                              selectedOperation.key,
                              {signal},
                            )
                          ).body.data;
                          setRecent((items) =>
                            items.map((item) =>
                              item.key === restored.key ? restored : item,
                            ),
                          );
                          setSelectedOperation(restored);
                        })
                      }
                    >
                      核对并恢复已登记的原任务
                    </Button>
                  )}
                  {repeatPreparation?.invocationId === selectedOperation?.invocationId && repeatPreparation &&
                    sameArticleBase(repeatPreparation.input.selection.base, base) && <div className="space-y-2">
                      {preparationMaterials(repeatPreparation.value, '原任务重新执行预览')}
                      <Button size="small" type="primary"
                              disabled={working || waitingForTaskResult || !canUseArticle || !!pendingTask}
                              onClick={() => submitTask(repeatPreparation.input)}>确认重新执行</Button>
                      <Button size="small" disabled={working}
                              onClick={() => setRepeatPreparation(undefined)}>取消</Button>
                    </div>}
                  {selectedOperation?.invocationId && (
                    <ArticleExecution
                      key={selectedOperation.invocationId}
                      context={context}
                      invocationId={selectedOperation.invocationId}
                      execution={selectedOperation.invocationId === submittedInvocationId ? submittedExecution : undefined}
                      open={open}
                      onProposal={propose}
                      prepared={!!selectedOperation.action}
                      onRepeat={(id) => selectedOperation.action ? prepareRepeat(id) :
                        void run(async (signal) => {
                          const storage = key(`repeat-${id}`);
                          const operationKey =
                            readValue<string>(storage).value ??
                            crypto.randomUUID();
                          if (!writeValue(storage, operationKey))
                            throw new Error('浏览器无法记录原操作键');
                          const {body} = await repeatArticleAi(
                            target,
                            id,
                            operationKey,
                            {signal},
                          );
                          if (body.data.invocationId) removeValue(storage);
                          setSelectedOperation(body.data);
                          setRecent((items) => [
                            body.data,
                            ...items.filter(
                              (item) => item.key !== body.data.key,
                            ),
                          ]);
                        })
                      }
                    />
                  )}
                </div>
              ),
            },
        ])}
      {reversibleAdoption && (
        <Button size="small" loading={working} disabled={!canUseArticle || !props.editable}
                onClick={undoContinuation}>撤销本次续写</Button>
      )}
        {pendingAdoption && !preview && (
          <Button loading={working} onClick={accept}>
            核对原采纳操作
          </Button>
        )}
        {preview && (
          <section
            className={`${props.inlineTasks ? 'article-ai-task-stack' : 'space-y-2'} rounded border p-3`}
            aria-label="提案预览"
          >
            <Typography.Text strong>提案预览</Typography.Text>
            <div className="grid gap-2 sm:grid-cols-2">
              {titleProposal && <div>
                <Typography.Text type="secondary">当前文章标题</Typography.Text>
                <div className="whitespace-pre-wrap rounded border p-2">{props.title}</div>
              </div>}
              {!titleProposal && (formalSummary || preview.originalText) && (
                <div>
                  <Typography.Text type="secondary">{formalSummary ? '当前文章摘要' : '固定原文'}</Typography.Text>
                  <div className="max-h-36 overflow-auto whitespace-pre-wrap rounded border p-2">
                    {formalSummary ? (summaryAction?.currentSummary || props.currentSummary || '暂无摘要') : preview.originalText}
                  </div>
                </div>
              )}
              {titleProposal ? !!preview.titles?.length && (
                <fieldset className="space-y-2">
                  <legend>标题候选</legend>
                  {preview.titles.map((title, index) => <label key={title} className="flex items-start gap-2">
                    <input type="radio" name={`title-${preview.invocationId}`} checked={titleCandidate === index}
                           onChange={() => setTitleCandidate(index)}/>
                    <span className="break-words">{title}</span>
                  </label>)}
                </fieldset>
              ) : <div>
                <Typography.Text type="secondary">
                  {formalSummary ? '摘要候选' : preview.task === 'CONTINUE'
                    ? '在选区末尾插入'
                    : '最终确认片段'}
                </Typography.Text>
                <div className="max-h-36 overflow-auto whitespace-pre-wrap rounded border p-2">
                  {edited === undefined && preview.sections?.length ? (
                    <ol className="list-decimal pl-5" aria-label="提纲候选">
                      {preview.sections.map(section => <li key={section.title}>
                        <strong>{section.title}</strong>
                        {section.points.length > 0 && <ul className="list-disc pl-5">
                          {section.points.map((point, index) => <li key={index}>{point}</li>)}
                        </ul>}
                      </li>)}
                    </ol>
                  ) : edited ?? preview.text}
                </div>
              </div>}
            </div>
            {preview.task === 'OUTLINE' && preview.resultStatus && (
              <Typography.Text type="secondary">
                {preview.selection.material === 'CHAPTER' ? '插入到所选章节之后'
                  : preview.selection.material === 'RANGE' ? '插入到选区所在块之后' : '插入到文章末尾'}
              </Typography.Text>
            )}
            {preview.selection.range && (
              <div>
                目标节点 {preview.selection.range.nodeId} ·{' '}
                {preview.selection.range.from}–{preview.selection.range.to}
              </div>
            )}
            {preview.collectionCoverage && (
              <div>
                本次选入 {preview.collectionCoverage.articlesIncluded}{' '}
                篇文章的资料 · 集合成员版本{' '}
                {preview.collectionCoverage.membershipVersion}
              </div>
            )}
            <ArticleSources scope={target.scope} sources={preview.sources}/>
            {preview.truncations.length > 0 && (
              <Alert
                type="info"
                title={`参考资料省略 ${preview.truncations.reduce((sum, value) => sum + value.omittedCharacters, 0)} 个 UTF-16 单元`}
              />
            )}
            {preview.resultStatus === 'INVALID_OUTPUT' && (
              <Alert type="warning"
                     title={preview.invalidReason ? articleAiResultProblems[preview.invalidReason] : '生成结果无法采纳。'}/>
            )}
            {preview.resultStatus === 'PENDING' && <Alert type="info" title="任务仍在执行。"/>}
            {preview.resultStatus === 'NO_RESULT' && <Alert type="warning" title="这次调用没有生成结果。"/>}
            {preview.rawResult && <details>
              <summary>查看原始输出</summary>
              <pre className="max-h-36 overflow-auto whitespace-pre-wrap">{preview.rawResult}</pre>
            </details>}
            {!titleProposal && (edited === undefined ? (
              (preview.text != null || preview.rawResult) &&
              <Button size="small" onClick={() => setEdited(preview.text ?? '')}>
                {preview.rawResult ? '手动提取正文' : '编辑建议'}
              </Button>
            ) : (
              <Input.TextArea
                aria-label="最终确认片段"
                maxLength={formalSummary ? 1000 : 128000}
                rows={5}
                value={edited}
                onChange={(event) => setEdited(event.target.value)}
              />
            ))}
            {invalidSummary && <Alert type="warning" title="请将摘要调整为 1 至 1000 字后采纳。"/>}
            {staleSummary && <Alert type="warning" title="文章版本已更新，请基于当前版本重新生成摘要。"/>}
            {titleProposal && !sameArticleBase(preview.selection.base, base) &&
              <Alert type="warning" title="文章版本已更新，请基于当前版本重新生成标题。"/>}
            {!formalSummary && !titleProposal && <Select
              aria-label="采纳去向"
              value={destination}
              onChange={setDestination}
              options={[
                {
                  value: 'EDITOR',
                  label: '采用到编辑区并同步',
                  disabled: !props.editable,
                },
                {
                  value: 'PRIVATE_DRAFT',
                  label: '保存到私有草稿分支',
                  disabled: !props.editable,
                },
                {
                  value: 'FORMAL',
                  label: '应用并立即保存正式版本',
                  disabled: !props.editable,
                },
                {value: 'NEW_ARTICLE', label: '另存为私有文章'},
                {
                  value: 'EXISTING_ARTICLE',
                  label: '追加到同空间已有文章',
                  disabled: preview.sources.length > 0,
                },
              ].filter(option => !(actionTask || preview.resultStatus) || option.value === 'EDITOR')}
            />}
            {destination === 'EXISTING_ARTICLE' && (
              <Select
                aria-label="选择已有文章"
                placeholder="选择目标文章"
                value={existingId}
                onChange={setExistingId}
                options={workspaceArticles.map((item) => ({
                  value: item.articleId,
                  label: item.title,
                }))}
              />
            )}
            {destination === 'NEW_ARTICLE' && (
              <Input
                aria-label="成果标题"
                placeholder="AI 写作成果"
                value={newTitle}
                maxLength={500}
                onChange={(event) => setNewTitle(event.target.value)}
              />
            )}
            <Space wrap className="article-ai-task-actions">
              <Button
                type="primary"
                loading={working}
                disabled={
                  !pendingAdoption &&
                  (!preview.resultDigest || (titleProposal && !titleReady) || invalidSummary || staleSummary || (formalSummary && !!base.draftId) ||
                    (preview.resultStatus !== undefined && preview.resultStatus !== 'VALID' && (!preview.rawResult || !edited?.trim())) ||
                    (edited !== undefined && !edited.trim()) ||
                    (destination === 'EXISTING_ARTICLE' && !existingId) ||
                    (!['NEW_ARTICLE', 'EXISTING_ARTICLE'].includes(
                        destination,
                      ) &&
                      (!canUseArticle || !props.editable)))
                }
                onClick={accept}
              >
                {pendingAdoption
                  ? '核对原采纳操作'
                  : titleProposal ? '采纳所选标题' : formalSummary ? '采纳为文章摘要' : edited === undefined
                    ? '直接采纳'
                    : '确认采纳编辑后的内容'}
              </Button>
              <Button disabled={working} onClick={() => setPreview(undefined)}>
                关闭预览
              </Button>
            </Space>
          </section>
        )}
      </div>
      {open && props.automation && automationOpen &&
        <ArticleAutomationPanel target={target} subjectId={subjectId} revisionNo={base.revisionNo}
                                articleVersion={base.articleVersion} editable={props.editable}
                                clean={props.clean && !base.draftId}
                                config={config} model={props.inlineTasks ? props.sharedModel : appliedModel}
                                sources={references} agent={props.automationAgent}
                                close={() => setAutomationOpen(false)}/>}
  </>;
  return props.inlineTasks ? <ConfigProvider theme={articleAiCompactControlsTheme}>{content}</ConfigProvider> : <Drawer
    title={summaryAction ? 'AI 生成摘要' : actionTask ? tasks[actionTask] : '文章 AI'}
    open={open} onClose={props.close} size="large" mask={false} focusable={{trap: false}}
    afterOpenChange={opened => {
      if (opened) focusQuickConfiguration();
    }}
  >{content}</Drawer>;

  function taskRow(className: string, children: React.ReactNode) {
    return props.inlineTasks ? <div className={className}>{children}</div> : children;
  }

  function renderTasksAndChat(items: { key: string; label: string; children: React.ReactNode }[]) {
    if (props.inlineTasks) return items.find(item => item.key === 'tasks')?.children;
    return <Tabs items={items.filter(item => !actionTask || item.key === 'tasks')}/>;
  }
}

function ArticleChat({
                       context,
                       conversation,
                       config,
                       article,
                       ready,
                       maxInputBytes,
                       modelSupportsTools,
                       onUpdated,
                       onProposal,
                     }: {
  context: BrowserContext;
  conversation: ConversationResponse;
  config: ChatTestConfig | null;
  article: ArticleChatContext;
  ready: boolean;
  maxInputBytes?: number;
  modelSupportsTools: boolean;
  onUpdated(value: ConversationResponse): void;
  onProposal(id: string): void;
}) {
  const [assistantAvailable, setAssistantAvailable] = useState(
    !conversation.chatProfile,
  );
  const [assistantExamples, setAssistantExamples] = useState<string[]>([]);
  const [viewed, setViewed] = useState<Record<string, AnswerCandidate>>({});
  const [toolSettings, setToolSettings] = useState(false);
  const [tools, setTools] = useState<ToolChatChoice | null>(null);
  useEffect(() => {
    if (!conversation.chatProfile) return;
    const controller = new AbortController();
    void getConversationAssistant(
      {scope: context.scope, conversationId: conversation.conversationId},
      {signal: controller.signal},
    )
      .then((result) => {
        if (!controller.signal.aborted) {
          setAssistantAvailable(result?.available === true);
          setAssistantExamples(
            result?.available ? result.summary.examplePrompts : [],
          );
        }
      })
      .catch(() => undefined);
    return () => controller.abort();
  }, [conversation.conversationId, conversation.chatProfile, context]);
  const reading = config ?? {
    ...DEFAULT_CHAT_CONFIG,
    ...context.scope,
    temperature: null,
    topP: null,
  };
  const chat = useChatSession(
    reading,
    conversation,
    onUpdated,
    maxInputBytes,
    undefined,
    context,
    !!config && ready && assistantAvailable,
    true,
    undefined,
    article,
  );
  const tool = useToolChatCommand(
    context,
    conversation.conversationId,
    (_id, text) => {
      chat.setDraft((previous) => (previous.trim() === text ? '' : previous));
      chat.refreshAfterExternalExecution();
    },
  );
  const activeRun = chat.executionState?.activeExecution;
  const runId =
    activeRun?.kind === 'RUN'
      ? activeRun.executionId
      : (tool.saved?.acceptedId ?? tool.stop?.runId);
  const materialWithTools =
    article.selection.material !== 'NONE' ||
    !!article.references?.length ||
    !!article.collection ||
    !!article.usePreferences;
  const pendingTool = !!tool.saved && !tool.saved.acceptedId;
  const toolBlocked =
    tool.blocked ||
    tool.storageError ||
    tool.busy ||
    !!tool.saved ||
    !!tool.stop;
  const toolReady =
    !tools ||
    (modelSupportsTools &&
      !materialWithTools &&
      tools.toolBindingIds.length > 0 &&
      tools.budgetLimits.some(
        (limit) => limit.currency === chat.budget?.currency,
      ) &&
      tools.budgetLimits.every((limit) =>
        /^[0-9]{1,18}(\.[0-9]{1,18})?$/.test(limit.amount),
      ));
  const canSend =
    !!config &&
    ready &&
    assistantAvailable &&
    !chat.unresolved &&
    !chat.historyLoading &&
    !chat.historyError &&
    !!chat.budget &&
    hasAvailableBudget(chat.budget.available) &&
    !chat.submitting &&
    !chat.recoveryBlocked &&
    !chat.pendingRegeneration &&
    !toolBlocked &&
    toolReady;

  function send() {
    if (chat.pending || !tools) {
      void chat.send();
      return;
    }
    if (!canSend || !config || !chat.executionState) return;
    void tool.send(
      {
        scope: context.scope,
        conversationId: conversation.conversationId,
        expectedVersion: chat.executionState.version,
        text: chat.draft.trim(),
        binding: {
          type: 'binding',
          id: config.bindingId,
          version: config.bindingVersion,
        },
        capability: {
          type: 'capability',
          id: config.capabilityId,
          version: config.capabilityVersion,
        },
        modelBudgetRef: config.budgetRef,
        maxInputTokens: config.maxInputTokens,
        generationOptions: {
          maxOutputTokens: config.maxOutputTokens,
          temperature: config.temperature,
          topP: config.topP,
          stopSequences: [],
        },
        timeoutSeconds: config.timeoutSeconds,
        toolBindingIds: tools.toolBindingIds,
        toolBudgetRefs: tools.toolBudgetRefs,
        maxModelRounds: tools.maxModelRounds,
        maxToolCalls: tools.maxToolCalls,
        maxConcurrentTools: tools.maxConcurrentTools,
        budgetLimits: tools.budgetLimits,
      },
      !!tools.readOnly,
    );
  }

  function renderRun(id: string, turnId?: string) {
    return (
      <ToolChatRunPanel
        key={id}
        context={context}
        runId={id}
        citationCandidate={turnId ? {
          conversationId: conversation.conversationId, turnId, candidate: {kind: 'TOOL_CHAT_RUN', executionId: id},
        } : undefined}
        allowActions={false}
        onStatus={(status) => {
          if (status) tool.observed(status);
        }}
        onSettled={() => {
          if (id === runId) chat.refreshAfterExternalExecution();
        }}
        onStop={() => void tool.cancel(id)}
        stopPending={tool.stop?.runId === id}
        disabled
        onPrepare={() => undefined}
      />
    );
  }

  const activeRunTurn =
    runId &&
    chat.turns.find((turn) =>
      turn.candidates?.some((candidate) => candidate.executionId === runId),
    );
  const lastPage = Math.max(1, Math.ceil(chat.total / HISTORY_PAGE_SIZE));
  return (
    <div className="space-y-3">
      {!assistantAvailable && (
        <Alert type="info" title="固定助手版本暂不可用于新消息"/>
      )}
      {!!chat.historyError && (
        <Button size="small" onClick={() => chat.resume()}>
          恢复历史读取
        </Button>
      )}
      {!!chat.submitError && (
        <Alert type="warning" title={description(chat.submitError)}/>
      )}
      {!!tool.error && <Alert type="warning" title={description(tool.error)}/>}
      {tool.storageError && (
        <Button onClick={tool.recheckStorage}>检查工具聊天恢复记录</Button>
      )}
      {pendingTool && (
        <Button loading={tool.busy} onClick={() => void tool.send()}>
          核对原工具聊天提交
        </Button>
      )}
      {tool.stop && (
        <Button loading={tool.busy} onClick={() => void tool.cancel()}>
          核对原工具停止请求
        </Button>
      )}
      {chat.pendingRegeneration && (
        <Button
          loading={chat.submitting}
          onClick={() => void chat.regenerate()}
        >
          核对原重新生成请求
        </Button>
      )}
      <section
        className="max-h-80 space-y-3 overflow-auto"
        aria-label="文章会话消息"
      >
        {chat.turns.map((turn) => {
          const candidates: AnswerCandidate[] =
            turn.candidates ??
            turn.invocationIds.map((executionId) => ({
              kind: 'INVOCATION',
              executionId,
            }));
          const active = candidates.find(
            (candidate) =>
              candidate.executionId === runId ||
              chat.activeIds.includes(candidate.executionId),
          );
          const selected =
            active ??
            candidates.find(
              (candidate) =>
                candidate.executionId === viewed[turn.turnId]?.executionId,
            ) ??
            turn.selectedCandidate ??
            candidates.find(
              (candidate) =>
                candidate.executionId === turn.selectedInvocationId,
            ) ??
            candidates.at(-1);
          const id =
            selected?.kind === 'INVOCATION' ? selected.executionId : undefined;
          const view = id ? chat.invocations[id] : undefined;
          const result = view?.result;
          const text =
            result?.kind === 'GENERATION'
              ? result.result.value.outputs
                .flatMap((message) => message.content)
                .map((part) => ('text' in part ? part.text : ''))
                .join('\n')
              : view?.streamText;
          return (
            <div key={turn.turnId} className="space-y-2 rounded border p-2">
              <div className="whitespace-pre-wrap font-medium">
                {turn.userMessage.content
                  .map((part) => ('text' in part ? part.text : ''))
                  .join('\n')}
              </div>
              {candidates.length > 1 && (
                <Select
                  aria-label={`第 ${turn.sequence} 轮回答候选`}
                  size="small"
                  disabled={!!active}
                  value={selected?.executionId}
                  options={candidates.map((candidate, index) => ({
                    value: candidate.executionId,
                    label: `回答 ${index + 1}`,
                  }))}
                  onChange={(candidateId) => {
                    const candidate = candidates.find(
                      (item) => item.executionId === candidateId,
                    );
                    if (!candidate) return;
                    setViewed((previous) => ({
                      ...previous,
                      [turn.turnId]: candidate,
                    }));
                    if (candidate.kind === 'INVOCATION')
                      void chat.inspectCandidate(candidateId);
                  }}
                />
              )}
              {selected?.kind === 'TOOL_CHAT_RUN' &&
                renderRun(selected.executionId, turn.turnId)}
              {text && <ChatMarkdownCitations scope={context.scope}
                                              sources={result?.kind === 'GENERATION' ? result.result.value.sources : undefined}
                                              text={result?.kind === 'GENERATION' ? text : ''}
                                              candidate={result?.kind === 'GENERATION' && selected ? {
                                                conversationId: conversation.conversationId,
                                                turnId: turn.turnId,
                                                candidate: selected,
                                              } : undefined}>
                <MarkdownText text={text} invocationId={id} streaming={!!view?.status && isActive(view.status)}/>
              </ChatMarkdownCitations>}
              {result?.kind === 'GENERATION' && (
                <ArticleSources
                  scope={context.scope}
                  sources={result.result.value.sources ?? []}
                />
              )}
              {view?.status && (
                <Space wrap>
                  <Tag>{view.status.state}</Tag>
                  {view.status.budgetState && (
                    <Tag>
                      {view.status.budgetState === 'PENDING_RECONCILIATION'
                        ? '费用待核对'
                        : view.status.budgetState}
                    </Tag>
                  )}
                  {id && isActive(view.status) && (
                    <Button size="small" onClick={() => void chat.stop(id)}>
                      请求停止
                    </Button>
                  )}
                  {id && view.status.state === 'SUCCEEDED' && (
                    <Button size="small" onClick={() => onProposal(id)}>
                      查看提案
                    </Button>
                  )}
                  {id &&
                    !isActive(view.status) &&
                    turn === chat.turns.at(-1) && (
                      <Button
                        size="small"
                        disabled={
                          !config ||
                          chat.unresolved ||
                          toolBlocked ||
                          chat.page !== lastPage
                        }
                        onClick={() => void chat.regenerate(id)}
                      >
                        重新生成
                      </Button>
                    )}
                </Space>
              )}
            </div>
          );
        })}
      </section>
      {runId && !activeRunTurn && renderRun(runId)}
      {lastPage > 1 && (
        <Space>
          <Button
            size="small"
            disabled={chat.page <= 1 || chat.historyLoading}
            onClick={() => void chat.loadHistory(chat.page - 1)}
          >
            更早消息
          </Button>
          <Button
            size="small"
            disabled={chat.page >= lastPage || chat.historyLoading}
            onClick={() => void chat.loadHistory(chat.page + 1)}
          >
            更新消息
          </Button>
        </Space>
      )}
      {assistantExamples.length > 0 && (
        <Space wrap>
          {assistantExamples.map((example) => (
            <Button
              key={example}
              size="small"
              onClick={() => chat.setDraft(example)}
            >
              {example}
            </Button>
          ))}
        </Space>
      )}
      {!conversation.chatProfile && (
        <>
          <Button
            size="small"
            onClick={() => setToolSettings((value) => !value)}
          >
            {toolSettings ? '收起工具设置' : '工具设置'}
          </Button>
          {toolSettings && (
            <ToolChatSettings
              context={context}
              active
              value={tools}
              onChange={setTools}
              disabled={toolBlocked || chat.unresolved || !!chat.pending}
              currency={chat.budget?.currency}
              modelSupportsTools={modelSupportsTools}
            />
          )}
          {tools && materialWithTools && (
            <Alert
              type="info"
              title="工具聊天需要清除文章资料和个人写作偏好，或关闭工具后发送。"
            />
          )}
        </>
      )}
      <Input.TextArea
        aria-label="文章 AI 问题"
        value={chat.draft}
        onChange={(event) => chat.setDraft(event.target.value)}
        placeholder="输入问题或追问"
        autoSize={{minRows: 2, maxRows: 6}}
      />
      <Space wrap>
        <Button
          type="primary"
          loading={chat.submitting || tool.busy}
          disabled={!chat.pending && (!canSend || !chat.draft.trim())}
          onClick={send}
        >
          {chat.pending
            ? '核对或恢复原发送'
            : tools
              ? '确认并发送工具聊天'
              : '确认并发送'}
        </Button>
        <Button size="small" onClick={() => chat.resume()}>
          刷新执行与预算
        </Button>
        {chat.budget && (
          <Tag>
            可用 {chat.budget.available} {chat.budget.currency}
          </Tag>
        )}
      </Space>
    </div>
  );
}

function waitsForArticleResult(snapshot?: InvocationSnapshotResponse) {
  const status = snapshot?.status;
  return !snapshot?.missing && (!status || isActive(status) || status.state === 'SUCCEEDED' && !snapshot?.result);
}

function useArticleExecution(context: BrowserContext, invocationId: string | undefined, open: boolean) {
  const [view, setView] = useState<{
    invocationId: string;
    snapshot?: InvocationSnapshotResponse;
    error: string;
    unavailable?: boolean;
  }>();
  const [reload, setReload] = useState(0);
  const current = view?.invocationId === invocationId ? view : undefined;
  useEffect(() => {
    if (!open || !invocationId) return;
    const controller = new AbortController();
    let timer: number | undefined;
    const read = () => {
      void getInvocationSnapshot(
        {scope: context.scope, invocationId},
        {signal: controller.signal},
      )
        .then((value) => {
          if (controller.signal.aborted) return;
          setView({invocationId, snapshot: value, error: value.missing ? '当前结果不可读' : ''});
          if (waitsForArticleResult(value) || value.status?.budgetState === 'RESERVED') {
            timer = window.setTimeout(read, 3000);
          }
        })
        .catch((failure) => {
          if (controller.signal.aborted) return;
          const unavailable = failure instanceof AiApiError && [401, 403, 404, 410].includes(failure.httpStatus);
          setView(previous => ({
            invocationId, error: description(failure), unavailable,
            snapshot: previous?.invocationId === invocationId ? previous.snapshot : undefined,
          }));
          if (!unavailable) {
            timer = window.setTimeout(read, 3000);
          }
        });
    };
    read();
    return () => {
      controller.abort();
      window.clearTimeout(timer);
    };
  }, [context, invocationId, open, reload]);
  return {
    snapshot: current?.snapshot,
    error: current?.error,
    waitingForResult: !current?.unavailable && waitsForArticleResult(current?.snapshot),
    refresh: () => setReload(value => value + 1),
  };
}

function ArticleExecution({context, invocationId, open, execution, onProposal, onRepeat, prepared}: {
  context: BrowserContext;
  invocationId: string;
  open: boolean;
  execution?: ReturnType<typeof useArticleExecution>;
  prepared?: boolean;
  onProposal(id: string): void;
  onRepeat(id: string): void;
}) {
  const historicalExecution = useArticleExecution(context, execution ? undefined : invocationId, open);
  const {snapshot, error, refresh} = execution ?? historicalExecution;
  const [stopError, setStopError] = useState('');
  const stopKey = storageKey(context, 'article-ai-stop', invocationId);
  const status = snapshot?.status;
  const result =
    snapshot?.result?.kind === 'GENERATION'
      ? snapshot.result.result.value
      : undefined;
  const text = result?.outputs
    .flatMap((message) => message.content)
    .map((part) => ('text' in part ? part.text : ''))
    .join('\n');
  return (
    <div className="space-y-2 rounded border p-3">
      {(stopError || error) && <Alert type="warning" title={stopError || error}/>}
      <Space wrap className="article-ai-task-result-actions">
        <Tag>{status?.state ?? '读取执行状态'}</Tag>
        {status?.budgetState && (
          <Tag>
            {status.budgetState === 'PENDING_RECONCILIATION'
              ? '费用待核对'
              : status.budgetState}
          </Tag>
        )}
        <Button size="small" onClick={() => {
          setStopError('');
          refresh();
        }}>
          刷新
        </Button>
        {status && isActive(status) && (
          <Button
            size="small"
            onClick={() => {
              const key =
                readValue<string>(stopKey).value ?? crypto.randomUUID();
              if (!writeValue(stopKey, key))
                return setStopError('浏览器无法记录原停止键');
              setStopError('');
              void cancelInvocation({scope: context.scope, invocationId}, key)
                .then(refresh)
                .catch((failure) => setStopError(description(failure)));
            }}
          >
            请求停止
          </Button>
        )}
        {status && !isActive(status) && status.state !== 'UNKNOWN' && (
          <Button size="small" onClick={() => onRepeat(invocationId)}>
            {prepared ? '预览原任务重新执行' : '按原输入重新执行（新调用）'}
          </Button>
        )}
        {status && (prepared ? !isActive(status) : status.state === 'SUCCEEDED' && result?.complete) && (
          <Button
            size="small"
            type="primary"
            onClick={() => onProposal(invocationId)}
          >
            查看提案
          </Button>
        )}
      </Space>
      {!prepared && text && <ChatMarkdownCitations scope={context.scope} sources={result?.sources} text={text}>
        <MarkdownText text={text} invocationId={invocationId}/>
      </ChatMarkdownCitations>}
    </div>
  );
}
