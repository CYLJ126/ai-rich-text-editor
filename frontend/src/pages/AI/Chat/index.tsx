import {useConfigurationDiscovery} from '@/features/ai/useConfigurationSelection';
import type {ModelUsageRequest} from '@/services/platform/modelUsage';
import React, {useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState} from 'react';
import {history, useIntl, useModel} from '@umijs/max';
import {
  Alert,
  Button,
  Card,
  Collapse,
  ConfigProvider,
  Descriptions,
  Empty,
  Flex,
  Modal,
  Result,
  Segmented,
  Spin,
  Tabs,
  Tag,
  Tooltip,
  Typography
} from 'antd';
import {
  AppstoreOutlined,
  FileWordOutlined,
  FunctionOutlined,
  HomeOutlined,
  LockOutlined,
  MessageOutlined,
  RobotOutlined
} from '@ant-design/icons';
import {aiReadAccessIssue} from '@/features/ai/accessFeedback';
import type {AiScope, ChatMediaOption, ChatModelOption} from '@/services/arte-ai';
import {
  AiApiError,
  type ConversationSearchItem,
  getConversationMetadata,
  queryConversationWindow
} from '@/services/arte-ai';
import messages from '@/locales/zh-CN/aiChat';
import WorkspaceDetailForm from '@/features/workspace/WorkspaceDetailForm';
import WorkspaceQuickSelect from '@/features/workspace/WorkspaceQuickSelect';
import WorkspaceAiPreparation from '@/features/workspace/WorkspaceAiPreparation';
import WorkspaceAiUsagePanel from '@/features/ai/WorkspaceAiUsagePanel';
import {tinyScrollbarPopups} from '@/components/tinyScrollbarPopups';
import {aiLocation, useAiLeaveGuard, useAiRoute} from '@/features/ai/aiNavigation';
import {subscribeAiConfiguration} from '@/features/workspace/aiConfigurationEvents';
import {useConfigurationDraft} from '@/features/configuration/ConfigurationBoundary';
import ModelManager from '@/features/ai/ModelManager';
import PreparedModelNotice, {useModelChatHandoff} from '@/features/ai/PreparedModelNotice';
import {clearModelChatHandoff, type ModelChatHandoff, readModelChatHandoff} from '@/features/ai/modelUsageRecovery';
import type {ModelChange} from '@/features/ai/useModelManagement';
import {registerWorkspaceGuard, useWorkspaceDirectory} from '@/features/workspace/useWorkspace';
import {getWorkspace, type WorkspaceView} from '@/services/platform/workspace';
import {getWorkspaceAi} from '@/services/platform/ai';
import {type ArticleAiLink, articleConversationOrigin} from '@/services/arte-article/ai';
import ChatConfigurationForm, {type ConfigurationDraft} from '@/features/ai/ChatConfigurationForm';
import {
  readConversationConfiguration,
  readRecentConversationConfiguration,
  recentConversationConfigurationKey,
  rememberConversationConfiguration,
  saveConversationConfiguration,
  subscribeConversationConfiguration
} from '@/features/ai/conversationConfiguration';
import ChatConversationDefaults from '@/features/ai/ChatConversationDefaults';
import BusinessChatPanel, {type ChatInteractionState} from '@/features/ai/BusinessChatPanel';
import ChatSourcesPanel, {
  CHAT_SOURCES_TAB_LABEL,
  type ChatDraftSources,
  type ChatSourcesView
} from '@/features/ai/ChatSourcesPanel';
import {ChatImageFileTarget, ChatImagePicker, filterChatImageFiles} from '@/features/ai/ChatImageUploads';
import {CHAT_FILE_FORMAT_NOTICE} from '@/services/arte-ai/images';
import ChatArticlePicker from '@/features/ai/ChatArticlePicker';
import AssistantWorkspace from '@/features/ai/AssistantWorkspace';
import {useAssistantRead} from '@/features/ai/assistantState';
import {type AssistantSummary, getConversationAssistant} from '@/services/arte-ai/assistant';
import {
  chatConfigSchema,
  chatScopeSchema,
  type ChatTestConfig,
  matchesModel,
  modelOptionKey,
  selectedChatConfigSchema
} from '@/features/ai/config';
import {useConversationDirectory} from '@/features/ai/useConversationDirectory';
import {
  type SearchInvalidation,
  SearchNavigationCancelled,
  SearchTargetUnavailable,
  useConversationSearch
} from '@/features/ai/useConversationSearch';
import {currentConversation, type LocatedHistory, locateSearchMessage} from '@/features/ai/searchNavigation';
import ConversationDirectorySidebar from '@/features/ai/ConversationDirectorySidebar';
import ConversationDirectoryHeader from '@/features/ai/ConversationDirectoryHeader';
import ChatWorkspaceLayout from '@/features/ai/ChatWorkspaceLayout';
import {type ChatLayout, useChatLayout} from '@/features/ai/useChatLayout';
import ChatWorkspaceSkeleton, {ChatLoadingContent, ChatLoadingRows} from './ChatWorkspaceSkeleton';
import {useComponentHeight} from '@/utils/useDynamicHeight';
import type {ConfigurationRejected} from '@/features/ai/configurationInvalidation';
import {
  type BrowserContext,
  clearAccountSession,
  readValue,
  removeValue,
  sameScope,
  storageKey,
  writeValue
} from '@/features/ai/storage';
import './style.css';

function WorkspaceChat({
                         userId,
                         layout,
                         workspace,
                         t,
                         translate,
                         protectRef,
                         onChooseWorkspace,
                         workspaceManager,
                         workspaceRevision,
                         onConnect,
                         onPlatformConfig,
                         articleConversation, directConversation
                       }: {
  userId: string;
  layout: ChatLayout;
  articleConversation?: string;
  directConversation?: string;
  workspaceManager: React.ReactNode;
  workspaceRevision: number;
  onChooseWorkspace: () => void;
  onConnect: (scope: AiScope) => void; onPlatformConfig: () => void;
  workspace: Pick<WorkspaceView, 'scope' | 'name'> & { state: WorkspaceView['state'] | null };
  t: (key: string) => string;
  translate: (id: string) => string;
  protectRef: React.RefObject<((proceed: () => void) => void) | null>;
}) {
  const {initialState} = useModel('@@initialState');
  const hasWorkspaceMenu = initialState?.currentUser?.menus?.includes('EnvironmentWorkspaces') === true;
  const context = useMemo<BrowserContext>(() => ({userId, scope: workspace.scope}), [userId, workspace.scope]);
  const {saved: preparedModel} = useModelChatHandoff(context);
  const conversations = useConversationDirectory(workspace.scope, context);
  const selectedId = conversations.selectedId ?? '';
  const [draftSources, setDraftSources] = useState<ChatDraftSources>();
  const [resultSources, setResultSources] = useState<ChatSourcesView>();
  const configurationKey = storageKey(context, 'configuration', selectedId);
  const [articleOrigin, setArticleOrigin] = useState<ArticleAiLink | null>(null);
  const linkedConversation = !!selectedId && (articleConversation === selectedId || articleOrigin?.conversationId === selectedId);
  const [configurationChange, setConfigurationChange] = useState<{ key: string; revision: number }>();
  const [configurationRestore, setConfigurationRestore] = useState<typeof configurationChange>();
  const restoreRevision = configurationRestore?.key === configurationKey ? configurationRestore.revision : 0;
  const reloadConversationConfiguration = useCallback(() => setConfigurationChange(previous => ({
    key: configurationKey, revision: (previous?.revision ?? 0) + 1,
  })), [configurationKey]);
  const [newImageFiles, setNewImageFiles] = useState<{conversationId?: string; files: File[]}>({files: []});
  const [newImageNotice, setNewImageNotice] = useState('');
  const imageCreate = useRef(false);
  const publicSend = conversations.selected?.publicChatCommands === true;
  const profile = conversations.selected?.chatProfile;
  const assistantIdentity = useAssistantRead(profile ? JSON.stringify([selectedId, profile]) : null, signal =>
    getConversationAssistant({scope: context.scope, conversationId: selectedId}, {signal}), true);
  const assistantSummary = assistantIdentity.value?.summary;
  const assistantUnavailable = assistantIdentity.value?.available === false;
  const [assistantUnsafe, setAssistantUnsafe] = useState(false);
  const [formDraft, setFormDraft] = useState<{ id: string; values: ConfigurationDraft } | null>(null);
  const [configState, setConfigState] = useState<{ id: string; config: ChatTestConfig } | null>(null);
  const config = configState?.id === selectedId ? configState.config : null;
  const [optionsState, setOptionsState] = useState<{
    id: string;
    options: ChatModelOption[];
    error?: unknown;
    loading?: boolean
  } | null>(null);
  const options = optionsState?.id === selectedId ? optionsState.options : [];
  const [dirtyState, setDirtyState] = useState<{ id: string; dirty: boolean }>({id: '', dirty: false});
  const dirty = dirtyState.id === selectedId && dirtyState.dirty;
  const draftValues = formDraft?.id === selectedId ? formDraft.values : undefined;
  const draftModel = options.find(item => modelOptionKey(item) === draftValues?.modelKey);
  let configurationPendingMessage = '配置已修改，请在右侧栏“会话设置”中应用配置。';
  if (draftValues && !draftModel) {
    configurationPendingMessage = '请选择可用模型，并在右侧栏“会话设置”中应用配置。';
  } else if (draftValues && draftModel) {
    const parsed = selectedChatConfigSchema(draftModel).safeParse(draftValues);
    if (!parsed.success) {
      const fields: Record<string, string> = {
        budgetRef: '预算账户', maxInputTokens: '最大输入 Token', maxOutputTokens: '最大输出 Token',
        timeoutSeconds: '超时时间', temperature: '温度', topP: 'Top P',
        tenantId: '租户', workspaceId: '工作空间', bindingId: '模型', bindingVersion: '模型版本',
        capabilityId: '模型能力', capabilityVersion: '模型能力版本',
      };
      const first = parsed.error.issues[0];
      const field = String(first.path[0] ?? '');
      if (field === 'budgetRef' && !draftValues.budgetRef && draftModel.budgetRefs.length > 1) {
        configurationPendingMessage = '存在多个兼容预算，请在右侧栏“会话设置”中选择预算并应用配置。';
      } else if (field === 'budgetRef' && !draftModel.budgetRefs.length) {
        configurationPendingMessage = '当前模型没有兼容预算，请在右侧栏“模型管理”中准备预算后重新选择模型。';
      } else {
        const detail = (first.message.startsWith('app.aiChat.') ? translate(first.message) : '格式或数值无效').replace(/[。！？]+$/, '');
        configurationPendingMessage = `${fields[field] ?? '配置'}：${detail}。请在右侧栏“会话设置”中修改并应用配置。`;
      }
    }
  } else if (dirty && !config) {
    configurationPendingMessage = '当前模型配置不可用，请在右侧栏“会话设置”中重新选择并应用配置。';
  }
  const [warning, setWarning] = useState<string | null>(null);
  const [aiSettingsUnsafe, setAiSettingsUnsafe] = useState(false);
  const [modelManagementUnsafe, setModelManagementUnsafe] = useState(false);
  const [modelMode, setModelMode] = useState('catalog');
  const [modelManagementVisited, setModelManagementVisited] = useState(false);
  useEffect(() => {
    if (!selectedId) return;
    const unsubscribe = subscribeConversationConfiguration(configurationKey, 'chat', reloadConversationConfiguration);
    const changed = (event: StorageEvent) => {
      if (linkedConversation) {
        if (event.key === configurationKey) reloadConversationConfiguration();
      } else if (event.key === configurationKey || event.key === recentConversationConfigurationKey(context)) {
        setWarning('另一标签页更新了配置偏好，请刷新目录并重新校验；当前选择和原操作保持不变。');
      }
    };
    window.addEventListener('storage', changed);
    return () => {
      unsubscribe();
      window.removeEventListener('storage', changed);
    };
  }, [context, configurationKey, linkedConversation, selectedId, reloadConversationConfiguration]);
  const [invalidation, setInvalidation] = useState(0);
  const [externalModel, setExternalModel] = useState<{
    key: string;
    revision: number;
    resourceId?: string;
    refresh?: boolean;
    applyAfterRefresh?: boolean;
  }>();
  const [automaticBudgetTarget, setAutomaticBudgetTarget] = useState<{
    request: Omit<ModelUsageRequest, 'scope'>;
    mode: 'text' | 'image';
  }>();
  const [mediaSelection, setMediaSelection] = useState<{conversationId: string; key: string}>();
  const selectedMediaKey = mediaSelection?.conversationId === selectedId ? mediaSelection.key : undefined;
  const [editingId, setEditingId] = useState(selectedId);
  const [applyRevision, setApplyRevision] = useState(0);
  const [cancelRevision, setCancelRevision] = useState(0);
  useEffect(() => {
    setEditingId(selectedId);
    setApplyRevision(0);
    setCancelRevision(0);
    setInvalidation(0);
    setExternalModel(undefined);
    setAutomaticBudgetTarget(undefined);
  }, [selectedId]);
  // 右侧辅助栏显示哪个标签页
  const [tab, setTab] = useState('settings');
  const [workspaceSelectOpen, setWorkspaceSelectOpen] = useState(false);
  const seenWorkspaceRevision = useRef(workspaceRevision);
  const [toolSettingsContainer, setToolSettingsContainer] = useState<HTMLDivElement | null>(null);
  useEffect(() => {
    if (workspaceRevision !== seenWorkspaceRevision.current) {
      seenWorkspaceRevision.current = workspaceRevision;
      layout.open('list');
      setWorkspaceSelectOpen(true);
    }
  }, [workspaceRevision, layout.open]);
  const [accessHelpOpen, setAccessHelpOpen] = useState(false);
  const [discoveryRefresh, setDiscoveryRefresh] = useState({id: '', revision: 0});
  useEffect(() => subscribeAiConfiguration(userId, workspace.scope, () => {
    setWarning('空间 AI 配置已变化，正在重读可用目录；请核对后手动应用，当前会话和模型选择保持不变。');
    setDiscoveryRefresh(value => ({id: selectedId, revision: value.id === selectedId ? value.revision + 1 : 1}));
  }), [userId, workspace.scope, selectedId]);
  const [interaction, setInteraction] = useState<ChatInteractionState>({pending: false, active: false});
  const [switchAction, setSwitchAction] = useState<(() => void) | null>(null);
  const cancelSwitch = useRef<(() => void) | null>(null);
  const [location, setLocation] = useState<LocatedHistory | null>(null);
  const afterApply = useRef<(() => void) | null>(null);
  const cache = useMemo(() => {
    const saved = readConversationConfiguration(configurationKey);
    if (saved.value === 'cleared') return {value: null, recent: null, warning: null, cleared: true};
    const parsed = chatConfigSchema.safeParse(saved.value);
    return {
      value: parsed.success && sameScope(parsed.data, workspace.scope) ? parsed.data : null,
      recent: !saved.value && !saved.warning ? readRecentConversationConfiguration(context) : null,
      warning: saved.warning ?? (saved.value && !parsed.success ? '已保存配置失效，请重新选择。' : null)
    };
  }, [configurationKey, context, restoreRevision]);
  const discovery = useConfigurationDiscovery(true);
  const mediaOptions = sameScope(discovery.scope, context.scope) ? discovery.mediaOptions : [];
  const configuredModel = config ?? cache.value;
  const missingModel = selectedId && configuredModel && sameScope(discovery.scope, workspace.scope) &&
  !discovery.loading && !discovery.error && !discovery.options.some(option => matchesModel(configuredModel, option))
    ? configuredModel : null;
  const missingModelStatus = useAssistantRead(missingModel ? JSON.stringify([
    selectedId, missingModel.bindingId, missingModel.bindingVersion, discoveryRefresh.revision
  ]) : null, async signal => {
    if (!missingModel) return false;
    const {body} = await getWorkspaceAi(workspace.scope, {signal});
    return body.data.models.some(item => item.versionDisabled && item.binding.id === missingModel.bindingId
      && item.binding.version === missingModel.bindingVersion);
  });
  const configurationUnavailableMessage = missingModel
    ? missingModelStatus.value ? '当前模型版本已停用，请切换模型。' : '当前模型版本已不在可用目录中，请重新选择模型。'
    : undefined;

  function reloadChatOptions() {
    setDiscoveryRefresh(value => ({id: selectedId, revision: value.id === selectedId ? value.revision + 1 : 1}));
  }

  function activate(value: ChatTestConfig, option: ChatModelOption, requireStorage = false, remember = false) {
    if (interaction.unsafeToLeave) {
      setWarning('未确认操作未能保存，请先确认原操作后再应用其他配置。');
      return false;
    }
    const saved = saveConversationConfiguration(configurationKey, value, 'chat');
    if (!saved && (requireStorage || linkedConversation)) {
      setWarning('会话配置未应用。请检查浏览器存储后重试。');
      return false;
    }
    setFormDraft(null);
    setConfigState({id: selectedId, config: value});
    setOptionsState(previous => ({
      id: selectedId,
      options: previous?.id === selectedId && previous.options.length ? previous.options : [option]
    }));
    setDirtyState({id: selectedId, dirty: false});
    if (!saved) setWarning('已应用，本地保存失败，刷新后可能需要重设。');
    else if (remember) rememberConversationConfiguration(context, value);
    const next = afterApply.current;
    afterApply.current = null;
    cancelSwitch.current = null;
    if (next) window.setTimeout(next, 0);
    return true;
  }

  function restoreConfiguration(value: ChatTestConfig, option: ChatModelOption) {
    const current = selectedId ? readConversationConfiguration(configurationKey).value : null;
    const parsed = chatConfigSchema.safeParse(current).data;
    if (current === 'cleared' || (parsed && sameScope(parsed, workspace.scope) && JSON.stringify(parsed) !== JSON.stringify(value))) {
      reloadConversationConfiguration();
      return;
    }
    activate(value, option);
  }

  const unsafeOperation = assistantUnsafe || modelManagementUnsafe || aiSettingsUnsafe || !!interaction.unsafeToLeave || !!conversations.unsafeToLeave;
  useEffect(() => {
    if (configurationChange?.key !== configurationKey || configurationChange.revision === restoreRevision) return;
    if (dirty || unsafeOperation) {
      setWarning('另一入口已更新会话配置。请先处理当前修改或待确认操作。');
      return;
    }
    setWarning(previous => previous === '另一入口已更新会话配置。请先处理当前修改或待确认操作。' ? null : previous);
    setConfigState(null);
    setFormDraft(null);
    setExternalModel(undefined);
    setAutomaticBudgetTarget(undefined);
    setDiscoveryRefresh({id: '', revision: 0});
    setConfigurationRestore(configurationChange);
  }, [configurationChange, configurationKey, restoreRevision, dirty, unsafeOperation]);
  const draftValidation = draftModel && draftValues ? selectedChatConfigSchema(draftModel).safeParse(draftValues) : null;
  const canApplyDraft = !!draftModel && !!draftValidation?.success && !discovery.loading && !discovery.error && !!discovery.scope &&
    discovery.options.some(item => modelOptionKey(item) === modelOptionKey(draftModel)) &&
    sameScope(draftValidation.data, discovery.scope) && !unsafeOperation;
  useConfigurationDraft({
    group: 'legacy-ai', label: '会话模型配置', status: dirty ? 'dirty' : 'clean',
    save: canApplyDraft ? async () => applyConfiguration(draftValidation.data, draftModel, true) : undefined,
    discard: () => {
      cancel();
      return true;
    },
  });
  useConfigurationDraft({
    group: 'legacy-ai', label: '聊天页待处理操作', status: unsafeOperation ? 'blocked' : 'clean',
  });
  useAiLeaveGuard(dirty || unsafeOperation,
    React.useCallback(() => setWarning('请先处理未保存的设置或草稿，并确认正在提交的操作。'), []));

  const guardState = useRef({
    dirty,
    unsafe: assistantUnsafe || modelManagementUnsafe || aiSettingsUnsafe || interaction.unsafeToLeave || conversations.unsafeToLeave
  });
  guardState.current = {
    dirty,
    unsafe: assistantUnsafe || modelManagementUnsafe || aiSettingsUnsafe || interaction.unsafeToLeave || conversations.unsafeToLeave
  };

  function guard(proceed: () => void, onCancel?: () => void, isCurrent = () => true) {
    void conversations.finishEdit().then(ready => {
      if (!ready || !isCurrent()) {
        onCancel?.();
        return;
      }
      if (guardState.current.unsafe) {
        setWarning(assistantUnsafe ? '请先在助手管理中保存或放弃草稿，并等待提交完成。' : modelManagementUnsafe ? '模型管理中还有未保存内容或临时密钥，请先保存、放弃或清除输入后再切换。' : '未确认操作未能保存，请保留当前会话并确认原操作后再切换。');
        onCancel?.();
        return;
      }
      if (guardState.current.dirty) {
        cancelSwitch.current = onCancel ?? null;
        setSwitchAction(() => proceed);
        return;
      }
      proceed();
    });
  }

  const latestGuard = useRef(guard);
  latestGuard.current = guard;

  useEffect(() => {
    protectRef.current = guard;
    return () => {
      if (protectRef.current === guard) protectRef.current = null;
    };
  }, [guard]);
  const rejectConfiguration: ConfigurationRejected = (request, error) => {
    if (!sameScope(request.scope, workspace.scope)) return;
    if (profile && error.code === '205001') {
      assistantIdentity.reload();
      setDiscoveryRefresh(value => ({id: selectedId, revision: value.id === selectedId ? value.revision + 1 : 1}));
      setWarning('请核对助手版本的使用资格、当前模型及预算。');
      return;
    }
    if (error.code === '205001' && config && request.binding.id === config.bindingId && request.binding.version === config.bindingVersion) {
      reloadChatOptions();
      return;
    }
    if (config && (error.httpStatus === 401 || error.httpStatus === 403 || (request.binding.id === config.bindingId && request.binding.version === config.bindingVersion && request.budgetRef === config.budgetRef))) {
      setConfigState(null);
      setDirtyState({id: selectedId, dirty: true});
      setInvalidation(value => value + 1);
      if (selectedId) saveConversationConfiguration(configurationKey, 'cleared', 'chat');
      else removeValue(configurationKey, true);
      removeValue(recentConversationConfigurationKey(context), true);
      setWarning('原配置已失效，请刷新目录并明确应用配置。');
    }
  };

  function prepareSelectedBudget(option?: ChatModelOption) {
    setAutomaticBudgetTarget(option?.resourceId && !option.budgetRefs.length
      ? {request: {resourceId: option.resourceId, binding: option.binding}, mode: 'text'} : undefined);
  }

  function chooseModel(key: string) {
    const option = options.find(item => modelOptionKey(item) === key);
    if (!option || discovery.loading || aiSettingsUnsafe || modelManagementUnsafe || interaction.unsafeToLeave || conversations.unsafeToLeave) return;
    setMediaSelection(undefined);
    if (config && option.binding.id === config.bindingId && option.binding.version === config.bindingVersion) {
      setAutomaticBudgetTarget(undefined);
      setTab('settings');
      layout.open('settings');
      return;
    }
    prepareSelectedBudget(option);
    setExternalModel(previous => ({key, revision: (previous?.revision ?? 0) + 1}));
    setTab('models');
    setModelMode('catalog');
    layout.open('settings');
  }

  function chooseMedia(option?: ChatMediaOption) {
    if (!option) {
      setMediaSelection(undefined);
      return;
    }
    if (!publicSend || !selectedId || discovery.loading || aiSettingsUnsafe || modelManagementUnsafe
      || interaction.unsafeToLeave || conversations.unsafeToLeave) {
      return;
    }
    setMediaSelection({conversationId: selectedId, key: modelOptionKey(option)});
    const resourceId = option.budgetRefs.length ? undefined : option.resourceId;
    setAutomaticBudgetTarget(resourceId ? {request: {resourceId, binding: option.binding}, mode: 'image'} : undefined);
    if (resourceId) {
      setTab('models');
      setModelMode('catalog');
      layout.open('settings');
    }
  }

  function choosePreparedModel(handoff: ModelChatHandoff) {
    if (!sameScope(handoff.request.scope, workspace.scope)) return;
    guard(() => {
      const key = modelOptionKey(handoff.request);
      const media = mediaOptions.find(option => modelOptionKey(option) === key && option.resourceId === handoff.request.resourceId);
      if (publicSend && media) {
        chooseMedia(media);
        if (!clearModelChatHandoff(context, handoff.id)) {
          setWarning('待选择记录暂无法清除，请检查浏览器存储。');
        }
        return;
      }
      setMediaSelection(undefined);
      const text = options.find(option => modelOptionKey(option) === key && option.resourceId === handoff.request.resourceId);
      prepareSelectedBudget(text);
      setExternalModel(previous => ({
        key,
        resourceId: handoff.request.resourceId, refresh: true, revision: (previous?.revision ?? 0) + 1
      }));
      setDirtyState({id: selectedId, dirty: true});
      setTab(text && !text.budgetRefs.length ? 'models' : 'settings');
      setModelMode('catalog');
      layout.open('settings');
    });
  }

  function applyConfiguration(value: ChatTestConfig, option: ChatModelOption, requireStorage = false) {
    if (!activate(value, option, requireStorage, true)) return false;
    setExternalModel(undefined);
    setAutomaticBudgetTarget(undefined);
    const pending = readModelChatHandoff(context).handoff;
    if (pending && option.resourceId === pending.request.resourceId
      && option.binding.id === pending.request.binding.id && option.binding.version === pending.request.binding.version
      && !clearModelChatHandoff(context, pending.id)) setWarning('配置已应用，但待选择记录暂无法清除。请检查浏览器存储。');
    return true;
  }

  function cancel() {
    setExternalModel(undefined);
    setAutomaticBudgetTarget(undefined);
    if (afterApply.current) {
      cancelSwitch.current?.();
      cancelSwitch.current = null;
    }
    setFormDraft(null);
    setDirtyState({id: selectedId, dirty: false});
    setCancelRevision(value => value + 1);
    afterApply.current = null;
  }

  const listAccessIssue = aiReadAccessIssue(conversations.listError);
  const modelsAccessIssue = aiReadAccessIssue(optionsState?.id === selectedId ? optionsState.error : null);
  const readBlocked = listAccessIssue != null;

  function recheckAccess() {
    void conversations.refreshFirst();
    setDiscoveryRefresh(value => ({id: selectedId, revision: value.id === selectedId ? value.revision + 1 : 1}));
  }

  function refreshPreparedBudget() {
    if (automaticBudgetTarget?.mode !== 'text') {
      setAutomaticBudgetTarget(undefined);
      recheckAccess();
      return;
    }
    const {request} = automaticBudgetTarget;
    setExternalModel(previous => ({
      key: modelOptionKey(request), resourceId: request.resourceId,
      revision: (previous?.revision ?? 0) + 1, refresh: true, applyAfterRefresh: true,
    }));
    setTab('settings');
    layout.open('settings');
  }

  function modelsUpdated(change: ModelChange) {
    if (config && ['credential', 'revoke', 'publish', 'disable'].includes(change.kind)
      && options.some(item => item.resourceId === change.resourceId && item.binding.id === config.bindingId)) {
      setDirtyState({id: selectedId, dirty: true});
      setInvalidation(value => value + 1);
      if (selectedId) saveConversationConfiguration(configurationKey, 'cleared', 'chat');
      else removeValue(configurationKey, true);
      removeValue(recentConversationConfigurationKey(context), true);
      setWarning('当前模型的凭据或发布状态已变化，请重新检查可用目录并明确应用配置。');
    }
    setDiscoveryRefresh(value => ({id: selectedId, revision: value.id === selectedId ? value.revision + 1 : 1}));
  }

  const accessActions = listAccessIssue === 'login'
    ? <Button type="primary" href="/user/login">重新登录</Button>
    : <Flex justify="center" gap={8} wrap>
      <Button type="primary" onClick={onChooseWorkspace}>切换工作空间</Button>
      <Button onClick={() => setAccessHelpOpen(true)}>查看开通说明</Button>
      <Button loading={conversations.listLoading} onClick={recheckAccess}>重新检查</Button>
    </Flex>;

  function createChat(assistant?: AssistantSummary, reloadAssistants?: () => void) {
    guard(() => {
      void conversations.create(assistant ? {
        title: assistant.displayName,
        chatProfile: assistant.chatProfile
      } : undefined).then(created => {
        if (created) {
          void search.exit(search.active);
          setLocation(null);
          layout.open('chat');
        } else {
          reloadAssistants?.();
        }
      });
    });
  }

  const createConversation = () => createChat();

  function createImageChat(files: File[]) {
    const {accepted, rejected} = filterChatImageFiles(files);
    if (files.length && !accepted.length) {
      setNewImageNotice(CHAT_FILE_FORMAT_NOTICE);
      return;
    }
    if (accepted.length) {
      setNewImageFiles(current => ({...current, files: [...current.files, ...accepted].slice(0, 4)}));
    }
    if (imageCreate.current) {
      return;
    }
    setNewImageNotice(rejected ? '部分附件超出格式或大小限制。' : '');
    guard(() => {
      imageCreate.current = true;
      void conversations.createWithId().then(id => {
        if (!id) {
          setNewImageNotice('会话创建待确认，选中的附件仍在此页面。');
          return;
        }
        setNewImageFiles(current => ({...current, conversationId: id}));
        void search.exit(search.active);
        setLocation(null);
        layout.open('chat');
      }).finally(() => { imageCreate.current = false; });
    });
  }


  function invalidated(value: SearchInvalidation) {
    if (value.kind === 'scope' || value.kind === 'conversation' && value.conversationId === selectedId
      || value.kind === 'entry' && location?.entryKey === value.entryKey) {
      setLocation(null);
      conversations.invalidateSelection();
    }
  }

  const search = useConversationSearch(context, {
    beforeEnter: async () => !conversations.creating && !conversations.pendingCommand && await conversations.finishEdit(),
    onEnter: conversations.releaseRows, onExit: conversations.refreshFirst, onInvalidated: invalidated,
  });

  function guardedSearch(signal: AbortSignal) {
    return new Promise<void>((resolve, reject) => {
      const abort = () => {
        signal.removeEventListener('abort', abort);
        if (cancelSwitch.current === abort) {
          setSwitchAction(null);
          afterApply.current = null;
          cancelSwitch.current = null;
        }
        reject(new SearchNavigationCancelled());
      };
      if (signal.aborted) {
        abort();
        return;
      }
      signal.addEventListener('abort', abort, {once: true});
      latestGuard.current(() => {
        signal.removeEventListener('abort', abort);
        signal.aborted ? abort() : resolve();
      }, abort, () => !signal.aborted);
    });
  }

  function openSearch(item: ConversationSearchItem, mode: 'message' | 'conversation') {
    void search.open(item, mode, async signal => {
      await guardedSearch(signal);
      if (mode === 'message') {
        const prepared = await locateSearchMessage(workspace.scope, item, signal);
        await guardedSearch(signal);
        return () => {
          conversations.openPrepared(prepared.conversation);
          setLocation(prepared);
          layout.open('chat');
        };
      }
      const detail = await currentConversation(workspace.scope, item.conversationId, signal);
      const [window, metadata] = await Promise.all([
        queryConversationWindow({scope: workspace.scope, normalSize: 20}, {signal}),
        getConversationMetadata({
          scope: workspace.scope,
          conversationId: item.conversationId
        }, {signal}).catch(error => {
          if (error instanceof AiApiError && [403, 404].includes(error.httpStatus)) throw new SearchTargetUnavailable('conversation');
          throw error;
        }),
      ]);
      const confirmed = await currentConversation(workspace.scope, detail.conversationId, signal);
      await guardedSearch(signal);
      return () => {
        conversations.openPrepared(confirmed, window.body.data, metadata.body.data);
        setLocation(null);
        layout.open('chat');
      };
    });
  }

  const openedArticleConversation = useRef<string | undefined>(undefined);
  useEffect(() => {
    const requested = directConversation ?? articleConversation;
    if (!requested || openedArticleConversation.current === requested) return;
    openedArticleConversation.current = requested;
    void conversations.select(requested).then(opened => {
      if (opened) {
        setLocation(null);
        layout.open('chat');
      }
    });
  }, [articleConversation, directConversation, conversations.select, layout]);

  useEffect(() => {
    setArticleOrigin(null);
    if (!selectedId) return;
    const controller = new AbortController();
    const check = () => {
      void articleConversationOrigin(context.scope, selectedId, {signal: controller.signal})
        .then(({body}) => {
          if (!controller.signal.aborted) setArticleOrigin(body.data.link);
        })
        .catch(() => {
          if (!controller.signal.aborted) setArticleOrigin(null);
        });
    };
    check();
    window.addEventListener('focus', check);
    const timer = window.setInterval(() => {
      if (document.visibilityState === 'visible') check();
    }, 15_000);
    return () => {
      controller.abort();
      window.clearInterval(timer);
      window.removeEventListener('focus', check);
    };
  }, [context, selectedId]);

  function returnToArticle(link: ArticleAiLink) {
    guard(() => {
      void articleConversationOrigin(context.scope, link.conversationId).then(({body}) => {
        if (body.data.link?.target.articleId !== link.target.articleId) {
          setArticleOrigin(null);
          return;
        }
        history.push(`/Article?${new URLSearchParams({
          articleId: link.target.articleId, aiConversation: link.conversationId,
        })}`);
      }).catch(() => setArticleOrigin(null));
    });
  }

  // 左侧会话列表
  const list = <ConversationDirectorySidebar
    directory={conversations} readBlocked={readBlocked}
    initialLoading={<ChatLoadingRows/>}
    search={search} onSearchOpen={openSearch}
    writable={workspace.state === 0 || workspace.state === null}
    onCreate={createConversation}
    header={<ConversationDirectoryHeader
      userId={userId}
      scope={workspace.scope}
      name={workspace.name}
      writable={!readBlocked && (workspace.state === 0 || workspace.state === null)}
      creating={conversations.creating}
      pendingCreate={conversations.hasPendingCreate}
      onCreate={createConversation}
      refreshing={conversations.listLoading}
      searching={search.active}
      onRefresh={() => void conversations.refreshFirst()}
      onConnect={onConnect}
      onPlatformConfig={onPlatformConfig}
      onCollapse={() => layout.close('list')}
      workspaceSelectOpen={workspaceSelectOpen}
      onWorkspaceSelectOpenChange={setWorkspaceSelectOpen}/>}
    onOpen={id => guard(() => {
      void conversations.select(id).then(opened => {
        if (opened) {
          setLocation(null);
          layout.open('chat');
        }
      });
    })}/>;

  // 右侧辅助栏
  const editor = <Flex component="aside" vertical className="ai-settings" aria-label="辅助设置">
    {/* 右侧辅助栏 */}
    <Tabs className={`ai-settings-tabs${tab === 'workspace' ? ' is-workspace' : ''}`} size="small" tabBarGutter={0}
          activeKey={tab} onChange={setTab} destroyOnHidden={false} items={[
      {
        key: 'settings',
        className: 'ai-session-pane',
        label: '',
        icon: <Tooltip title='会话设置'><MessageOutlined aria-label="会话设置"/></Tooltip>,
        forceRender: true,
        children: <>
          <Flex vertical className="ai-configuration">
            {dirty && <Tag color="orange">有未应用更改</Tag>}
            {cache.warning && <Alert type="warning" title={cache.warning}/>}
            <ChatConfigurationForm
              sharedDiscovery={discovery} key={JSON.stringify([selectedId, restoreRevision])}
              refreshOnMount={!!restoreRevision}
              autoRestoreEmpty={!cache.cleared && !cache.warning}
              autoApplyModelSelection
              onModelNeedsConfiguration={() => {
                setTab('settings');
                layout.open('settings');
              }}
              requireExplicitApply={!!preparedModel.handoff || !!preparedModel.warning}
              draftValues={formDraft?.id === selectedId ? formDraft.values : undefined}
              initialDirty={dirty} onDraftChange={values => setFormDraft({id: selectedId, values})}
              modelSelectionDisabled={aiSettingsUnsafe || modelManagementUnsafe || !!interaction.unsafeToLeave || !!conversations.unsafeToLeave}
              onModelSelect={option => {
                setMediaSelection(undefined);
                setExternalModel(undefined);
                prepareSelectedBudget(option);
              }}
              fixedScope={workspace.scope} restored={cache.value} recent={cache.recent} applied={config}
              invalidationRevision={editingId === selectedId ? invalidation : 0}
              externalModel={editingId === selectedId ? externalModel : undefined}
              applyRevision={editingId === selectedId ? applyRevision : 0}
              cancelRevision={editingId === selectedId ? cancelRevision : 0}
              refreshRevision={discoveryRefresh.id === selectedId ? discoveryRefresh.revision : 0}
              onOptions={(items, error, loading) => setOptionsState({
                id: selectedId,
                options: items,
                error,
                loading
              })}
              onDirty={() => setDirtyState({id: selectedId, dirty: true})} onApply={applyConfiguration}
              onRestore={restoreConfiguration}
              onCancel={cancel} onReset={() => {
              setAutomaticBudgetTarget(undefined);
              setFormDraft(null);
              setConfigState(null);
              setDirtyState({id: selectedId, dirty: false});
              if (selectedId) saveConversationConfiguration(configurationKey, 'cleared', 'chat');
              else removeValue(configurationKey, true);
            }}
              t={t} translate={translate}/>
          </Flex>
          <Descriptions column={1} size="small" className="ai-info" items={[
            {
              key: 'model',
              label: '当前',
              children: options.find(item => config && item.binding.id === config.bindingId && item.binding.version === config.bindingVersion)?.displayName ?? '尚未应用模型'
            },
            {key: 'budget', label: '预算', children: config?.budgetRef ?? '尚未选择'},
          ]}/>
          {publicSend && conversations.selected && <ChatConversationDefaults
            key={JSON.stringify([context.userId, context.scope, conversations.selected.conversationId])} context={context}
            conversationId={conversations.selected.conversationId}
            writable={workspace.state === 0 || workspace.state === null}
            active={layout.visible.settings && tab === 'settings'}/>}
          {conversations.selected && <Collapse ghost size="small" className="ai-info-collapse"
                                               styles={{header: {padding: '8px 0'}, body: {padding: '0 0 8px'}}}
                                               items={[{
                                                 key: 'conversation', label: '会话信息', children:
                                                   <Descriptions column={1} size="small" className="ai-info" items={[
                                                     {
                                                       key: 'id',
                                                       label: '会话',
                                                       children: conversations.selected.conversationId
                                                     },
                                                     {
                                                       key: 'version',
                                                       label: '版本',
                                                       children: conversations.selected.version
                                                     },
                                                     {
                                                       key: 'created',
                                                       label: '创建',
                                                       children: conversations.selected.createdAt
                                                     },
                                                     {
                                                       key: 'updated',
                                                       label: '更新',
                                                       children: conversations.selected.updatedAt
                                                     },
                                                   ]}/>
                                               }]}/>}</>
      },
      {
        key: 'workspace',
        className: 'ai-workspace-pane',
        label: '',
        icon: <Tooltip title='工作空间'><HomeOutlined aria-label="工作空间"/></Tooltip>,
        forceRender: true,
        children: workspaceManager
      },
      {
        key: 'models',
        label: '',
        className: 'ai-models-pane',
        icon: <Tooltip title='模型管理'><AppstoreOutlined aria-label="模型管理"/></Tooltip>,
        forceRender: true,
        children: <>
          <Segmented block aria-label="模型视图" value={modelMode} disabled={aiSettingsUnsafe || modelManagementUnsafe}
                     options={[{label: '可用模型', value: 'catalog'}, {label: '我可管理', value: 'manage'}]}
                     onChange={value => {
                       setModelMode(String(value));
                       if (value === 'manage') setModelManagementVisited(true);
                     }}/>
          {/* 可用模型 Tab页 */}
          <div hidden={modelMode !== 'catalog'} className="ai-model-catalog">
            <Typography.Paragraph>当前可用目录；可在“我可管理”中维护个人／租户模型。</Typography.Paragraph>
            <WorkspaceAiUsagePanel context={context}
                                   automaticTarget={automaticBudgetTarget?.request}
                                   onClearAutomaticTarget={() => setAutomaticBudgetTarget(undefined)}
                                   disabled={(dirty && !automaticBudgetTarget) || (workspace.state !== 0 && workspace.state !== null)
                                     || modelManagementUnsafe || !!interaction.unsafeToLeave || !!conversations.unsafeToLeave}
                                   onUnsafeChange={setAiSettingsUnsafe} onPrepared={refreshPreparedBudget}
                                   onNavigate={proceed => guard(proceed)}/>

            {!options.length && !mediaOptions.length && (optionsState?.loading
              ? <Flex align="center" gap={8} role="status" className="ai-loading">
                <Spin size="small"/>
                <Typography.Text>正在加载可用模型…</Typography.Text>
              </Flex>
              : <Typography.Paragraph>{modelsAccessIssue === 'forbidden' ? '请联系管理员确认此空间的 AI 使用权限。'
                : modelsAccessIssue === 'login' ? '请重新登录后查看可用模型。' : optionsState?.error ? '可用模型暂时无法读取，请重新加载。'
                  : '此空间尚无可用 AI 配置，请联系管理员确认模型和预算配置。'}
              </Typography.Paragraph>)}

            {options.map(item =>
              <Card
                size="small" className="ai-model-card" key={modelOptionKey(item)} styles={{body: {padding: 12}}}>
                <Flex vertical gap={8} align="flex-start">
                  <Tag>{item.source === 'PERSONAL' ? '个人凭据发布' : item.source ? '平台目录发布' : '既有目录'}</Tag>
                  <Typography.Text strong>{item.displayName}</Typography.Text>
                  <Typography.Paragraph type="secondary" className="ai-muted">文本／流式
                    · {item.binding.id}@{item.binding.version}
                  </Typography.Paragraph>
                  <Typography.Paragraph type="secondary" className="ai-muted">
                    窗口 {item.contextWindowTokens} Token ·
                    输出上限 {item.limits.maxOutputTokens} ·
                    {item.budgetRefs.length ? `兼容预算 ${item.budgetRefs.length} 个` : '预算待准备'}
                  </Typography.Paragraph>

                  <Button size="small"
                          disabled={aiSettingsUnsafe || modelManagementUnsafe || !!interaction.unsafeToLeave || !!conversations.unsafeToLeave}
                          onClick={() => chooseModel(modelOptionKey(item))}>
                    {config && item.binding.id === config.bindingId && item.binding.version === config.bindingVersion ? '已应用 · 调整参数' : '用于此会话'}
                  </Button>
                </Flex>
              </Card>)}
            {publicSend && mediaOptions.map(item =>
              <Card size="small" className="ai-model-card" key={modelOptionKey(item)} styles={{body: {padding: 12}}}>
                <Flex vertical gap={8} align="flex-start">
                  <Typography.Text strong>{item.displayName}</Typography.Text>
                  <Typography.Text type="secondary">生图 · {item.budgetRefs.length ? '兼容预算已具备' : '首次选用时准备预算'}</Typography.Text>
                  <Button size="small"
                          disabled={!selectedId || discovery.loading || aiSettingsUnsafe || modelManagementUnsafe
                            || !!interaction.unsafeToLeave || !!conversations.unsafeToLeave}
                          onClick={() => chooseMedia(item)}>用于此会话</Button>
                </Flex>
              </Card>)}

          </div>
          {/* 个人模型管理，即“我可管理” Tab页 */}
          {modelManagementVisited && <div hidden={modelMode !== 'manage'}>
            <ModelManager
              context={context}
              disabled={aiSettingsUnsafe || !!interaction.unsafeToLeave || !!conversations.unsafeToLeave}
              onUnsafeChange={setModelManagementUnsafe}
              onUpdated={modelsUpdated}
              onConfigureWorkspace={model => {
                if (!hasWorkspaceMenu) {
                  setWarning('当前账号缺少工作空间配置菜单，请联系菜单管理员；模型管理和现有聊天仍可使用。');
                  return;
                }
                guard(() => history.push(aiLocation('workspaces', userId, {
                  scope: workspace.scope, management: workspace.scope, chat: workspace.scope, model, returnTo: 'models'
                })));
              }}
              onUseInChat={() => {
                setModelMode('catalog');
                setTab('models');
                layout.open('settings');
              }}
              useInChatDisabled={aiSettingsUnsafe || !!interaction.unsafeToLeave || !!conversations.unsafeToLeave}
              onBrowse={() => {
                setModelMode('catalog');
                recheckAccess();
              }}/>
          </div>}
        </>
      },
      {
        key: 'assistants',
        label: '',
        icon: <Tooltip title='助手管理'><RobotOutlined aria-label="助手管理"/></Tooltip>,
        children: <AssistantWorkspace context={context} writable={workspace.state === 0 || workspace.state === null}
                                      selectionDisabled={readBlocked || conversations.creating || conversations.hasPendingCreate}
                                      onUse={createChat} onUnsafeChange={setAssistantUnsafe}
                                      onUpdated={assistantIdentity.reload}/>
      },
      {
        key: 'ai-tool',
        label: '',
        icon: <Tooltip title='工具配置'><FunctionOutlined aria-label="工具配置"/></Tooltip>,
        children: <div ref={setToolSettingsContainer}>
          {profile && !publicSend &&
            <Typography.Paragraph>助手会话使用纯文本模式。工具配置可在通用会话中使用。</Typography.Paragraph>}
          {(!conversations.selected || conversations.detailLoading || !!conversations.detailError) &&
            <Typography.Paragraph>请选择并加载一个会话后设置本次聊天的工具。</Typography.Paragraph>}
        </div>
      },
      {
        key: 'knowledge',
        label: '',
        icon: <Tooltip title={CHAT_SOURCES_TAB_LABEL}><FileWordOutlined aria-label={CHAT_SOURCES_TAB_LABEL}/></Tooltip>,
        children: layout.visible.settings && tab === 'knowledge' &&
          <ChatSourcesPanel context={context} conversationId={conversations.selected?.conversationId}
                            draft={draftSources} result={resultSources} onReturnToDraft={() => setResultSources(undefined)}/>
      },
    ]}/>
  </Flex>;

  // 中间栏：消息列表 + 输入框
  const content = <Flex component="section" vertical className="ai-main">
    {assistantUnavailable && <Alert type="warning"
                                    title={assistantIdentity.value?.disabled ? '此助手已停用。' : '当前账号已失去此助手的使用资格。'}
                                    description={publicSend
                                      ? '可在输入区重新选择助手，或设为仅本轮不使用。'
                                      : '可以查看旧会话，也可以从助手目录开启其他会话。'}
                                    action={<Button onClick={() => {
                                      setTab('assistants');
                                      layout.open('settings');
                                    }}>查看助手目录</Button>}/>}
    {profile && !!assistantIdentity.error && <Alert type="warning" title="助手详情暂时无法读取。"
                                                    action={<Button
                                                      onClick={assistantIdentity.reload}>重读助手详情</Button>}/>}
    <PreparedModelNotice context={context}
                         disabled={discovery.loading || modelManagementUnsafe || aiSettingsUnsafe
                           || !!interaction.unsafeToLeave || !!conversations.unsafeToLeave}
                         onSelect={choosePreparedModel}/>
    {(warning || conversations.storageWarning || conversations.selectionNotice) &&
      <Alert type="warning" title={warning ?? conversations.storageWarning ?? conversations.selectionNotice}/>}
    {!readBlocked && optionsState?.id === selectedId && !optionsState.loading && !options.length && (!publicSend || !mediaOptions.length) &&
      <Alert type="info" showIcon
             title={modelsAccessIssue === 'login' ? '登录已失效，请重新登录。'
               : modelsAccessIssue === 'forbidden' ? '当前账号暂无此空间的 AI 使用权限'
                 : optionsState.error && !(optionsState.error instanceof AiApiError && optionsState.error.code === '205001')
                   ? '可用模型暂时加载失败，请重试。' : '此空间尚无可用 AI 模型或兼容预算。'}
             description={modelsAccessIssue === 'login' ? '重新登录后再检查可用模型和会话。'
               : modelsAccessIssue === 'forbidden' ? '你仍可阅读已获授权的会话。请联系管理员确认 AI 使用权限，或切换到可用的工作空间。'
                 : optionsState.error && !(optionsState.error instanceof AiApiError && optionsState.error.code === '205001')
                   ? '请检查网络连接后重新加载；已获授权的会话仍可阅读。' : '请联系管理员确认当前空间的模型和预算配置。已获授权的会话仍可阅读。'}
             action={modelsAccessIssue === 'login' ? <Button href="/user/login">重新登录</Button>
               : modelsAccessIssue === 'forbidden' ?
                 <Button onClick={() => setAccessHelpOpen(true)}>查看开通说明</Button>
                 : <Button onClick={() => {
                   layout.open('settings');
                   setTab('models');
                 }}>查看模型设置</Button>}/>}
    {(workspace.state !== 0 && workspace.state !== null) && <Alert type="info" title="当前空间只读，历史仍按授权读取。"/>}
    {readBlocked && !conversations.selected ?
      <Flex vertical align="center" justify="center" gap={16} className="ai-empty" aria-label="AI 访问提示">
        <Result className="ai-access-state" icon={<LockOutlined/>}
                title={listAccessIssue === 'login' ? '登录已失效，请重新登录' : '此空间的 AI 功能暂不可用'}
                subTitle={listAccessIssue === 'login' ? '重新登录后，可以继续检查当前空间的会话和 AI 使用权限。'
                  : `当前账号暂时无法访问「${workspace.name}」的 AI 功能。创建工作空间不会自动开通 AI 权限，请联系管理员确认。`}
                extra={accessActions}/>
      </Flex> : conversations.detailLoading ?
        <Flex vertical align="center" justify="center" gap={16} className="ai-empty" role="status">
          <Spin size="small"/><Typography.Text>正在读取会话…</Typography.Text>
        </Flex> : conversations.detailError ?
          <Alert type="error" title="会话详情读取失败" action={<Button
            onClick={() => conversations.selectedId && void conversations.select(conversations.selectedId)}>重试</Button>}/> : conversations.selected ?
            <BusinessChatPanel
              key={conversations.selected.conversationId} context={context} config={config}
              initialImageFiles={newImageFiles.conversationId === selectedId ? newImageFiles.files : undefined}
              onInitialImagesConsumed={() => setNewImageFiles({files: []})}
              presentation={{
                workArea: 'chat', publicSend,
                onDraftSources: setDraftSources,
                onOpenSources: view => {
                  setResultSources(view);
                  setTab('knowledge');
                  layout.open('settings');
                },
                configurationPendingMessage,
                configurationUnavailableMessage,
                onConfigurationUnavailable: reloadChatOptions,
                onOpenConfiguration: () => {
                  setTab('settings');
                  layout.open('settings');
                },
                renderMaterialPicker: controls => <ChatArticlePicker {...controls} scope={context.scope}/>,
              }}
              toolbarEnd={articleOrigin?.conversationId === selectedId &&
                <Button type="link" title={articleOrigin.title} onClick={() => returnToArticle(articleOrigin)}>
                  <span className="truncate">返回文章 · {articleOrigin.title}</span>
                </Button>}
              location={location?.conversationId === selectedId ? location : null}
              onReturnLatest={() => setLocation(null)}
              onLocationInvalidated={(error, target) => search.invalidate({
                kind: error instanceof SearchTargetUnavailable ? error.kind : error instanceof AiApiError && [401, 403].includes(error.httpStatus) ? 'scope' : 'entry',
                conversationId: target.conversationId,
                entryKey: target.entryKey
              })}
              options={options} mediaOptions={mediaOptions} dirty={dirty}
              selectedMediaKey={selectedMediaKey} onChooseMedia={chooseMedia}
              modelSelectionDisabled={discovery.loading || aiSettingsUnsafe || modelManagementUnsafe
                || !!interaction.unsafeToLeave || !!conversations.unsafeToLeave}
              conversation={conversations.selected}
              onUpdated={conversations.updateConversation}
              onTitleUpdated={conversations.onTitleUpdated}
              t={t}
              onConfigurationRejected={rejectConfiguration} onChooseModel={chooseModel}
              onInteraction={setInteraction}
              onOpenToolSettings={() => {
                setTab('ai-tool');
                layout.open('settings');
              }}
              assistantExamples={assistantSummary?.examplePrompts}
              assistantUnavailable={assistantUnavailable}
              toolSettingsContainer={toolSettingsContainer}
              toolSettingsActive={layout.visible.settings && tab === 'ai-tool'}
              writable={workspace.state === 0 || workspace.state === null}/>
            : conversations.listLoading ? <ChatLoadingContent/>
              : conversations.listError ?
                <Flex vertical align="center" justify="center" gap={16} className="ai-empty">
                  <Empty description="暂时无法加载会话，请稍后重试。"/>
                </Flex>
                : <ChatImageFileTarget onFiles={!search.active && (workspace.state === 0 || workspace.state === null) ? createImageChat : undefined}>
                <Flex vertical align="center" justify="center" gap={16} className="ai-empty" tabIndex={0}>
                  <Empty description={search.active ? '从搜索结果打开会话或查看命中消息。' : conversations.total === 0
                    ? '此空间还没有会话，可以新建一个会话开始。' : '选择一个会话继续聊天。'}/>
                  <Button
                    onClick={() => {
                      layout.open('settings');
                      setTab('models');
                    }}>查看可用模型</Button>
                  {!search.active && (workspace.state === 0 || workspace.state === null) &&
                    <ChatImagePicker onFiles={createImageChat} text="添加附件并开始会话"/>}
                  {newImageNotice && <span role="status">{newImageNotice}</span>}
                  {newImageFiles.files.length > 0 && !newImageFiles.conversationId && !conversations.creating &&
                    <Button onClick={() => createImageChat([])}>重试创建会话</Button>}
                </Flex></ChatImageFileTarget>}
  </Flex>;

  return <Flex vertical className="ai-workspace">
    {/* 页面完整布局 */}
    <ChatWorkspaceLayout layout={layout} list={list} settings={editor}>
      {content}
    </ChatWorkspaceLayout>
    <Modal title="如何开通此空间的 AI 功能" open={accessHelpOpen}
           onCancel={() => setAccessHelpOpen(false)}
           footer={<Button onClick={() => setAccessHelpOpen(false)}>知道了</Button>}>
      <Typography.Paragraph>创建工作空间后，AI 使用权限需要单独开通。空间负责人身份也不代表已获得 AI
        使用权限。</Typography.Paragraph>
      <Typography className="ai-access-instructions">
        <ol>
          <li>联系管理员，确认当前账号在此空间的 AI 使用权限与会话访问权限。</li>
          <li>由管理员检查此空间是否已配置可用模型和预算。</li>
          <li>开通后点击“重新检查”；也可从顶部选择已有 AI 权限的工作空间。</li>
        </ol>
      </Typography>
      <Collapse ghost size="small" className="ai-info-collapse"
                styles={{header: {padding: '8px 0'}, body: {padding: '0 0 8px'}}}
                items={[{
                  key: 'support', label: '提供给管理员的空间信息', children:
                    <Descriptions column={1} size="small" className="ai-info" items={[
                      {key: 'name', label: '空间', children: workspace.name},
                      {key: 'tenant', label: '租户标识', children: workspace.scope.tenantId},
                      {key: 'workspace', label: '空间标识', children: workspace.scope.workspaceId},
                    ]}/>
                }]}/>
    </Modal>
    <Modal
      title="有未应用配置"
      open={!!switchAction}
      footer={
        <Flex justify="flex-end" gap={8} wrap>
          <Button
            onClick={() => {
              cancelSwitch.current?.();
              cancelSwitch.current = null;
              setSwitchAction(null);
              afterApply.current = null;
            }}>留在当前会话</Button>
          <Button
            onClick={() => {
              const next = switchAction;
              cancelSwitch.current = null;
              cancel();
              setSwitchAction(null);
              next?.();
            }}>放弃修改并切换</Button>
          <Button
            type="primary"
            onClick={() => {
              afterApply.current = switchAction;
              setSwitchAction(null);
              layout.open('settings');
              setTab('settings');
              setApplyRevision(value => value + 1);
            }}>应用并切换</Button>
        </Flex>}
      onCancel={() => {
        cancelSwitch.current?.();
        cancelSwitch.current = null;
        setSwitchAction(null);
        afterApply.current = null;
      }}>
      <Typography.Paragraph>配置草稿需要先应用或放弃。{interaction.pending ? '未确认写操作已按原会话保存，返回后确认原操作。' : ''}切换不会停止后端执行。</Typography.Paragraph>
    </Modal>
  </Flex>;
}

/** 聊天页面主组件 */
export default function ChatPage() {
  const {initialState} = useModel('@@initialState');
  const userId = String(initialState?.currentUser?.id ?? initialState?.currentUser?.userid ?? '');
  const pageRef = useRef<HTMLElement>(null);
  const [pageTop, setPageTop] = useState(0);
  const pageHeight = useComponentHeight(pageTop, 0);
  useLayoutEffect(() => {
    const page = pageRef.current;
    if (!page) return;
    const measureTop = () => {
      // 缓存页隐藏时不采用零坐标；全局标签栏变化后重新测量实际占用。
      if (page.getClientRects().length) setPageTop(Math.max(0, page.getBoundingClientRect().top));
    };
    measureTop();
    const observer = new ResizeObserver(measureTop);
    observer.observe(page);
    if (page.parentElement) observer.observe(page.parentElement);
    window.addEventListener('resize', measureTop);
    return () => {
      observer.disconnect();
      window.removeEventListener('resize', measureTop);
    };
  }, [userId]);
  const intl = useIntl();
  const translate = (id: string) => intl.formatMessage({
    id,
    defaultMessage: messages[id as keyof typeof messages] ?? id
  });
  const t = (key: string) => translate(`app.aiChat.${key}`);
  const directory = useWorkspaceDirectory(userId);
  const current = directory.current;
  const layout = useChatLayout();
  const protect = useRef<((proceed: () => void) => void) | null>(null);
  const [workspaceRevision, setWorkspaceRevision] = useState(0);
  const [workspaceDetailsUnsafe, setWorkspaceDetailsUnsafe] = useState(false);
  const [workspaceDetailsWarning, setWorkspaceDetailsWarning] = useState('');
  useAiLeaveGuard(workspaceDetailsUnsafe, () => setWorkspaceDetailsWarning('请先保存或放弃空间详情修改，再离开或切换空间。'));
  useEffect(() => {
    if (!workspaceDetailsUnsafe) setWorkspaceDetailsWarning('');
  }, [workspaceDetailsUnsafe]);
  const fixedScopeKey = `arte.ai.fixedScope.v1.${encodeURIComponent(JSON.stringify([userId]))}`;
  const [legacy, setLegacy] = useState<{ userId: string; scope: AiScope } | null>(() => {
    const candidate = readValue<AiScope>(fixedScopeKey).value;
    const parsed = chatScopeSchema.safeParse(candidate);
    return parsed.success ? {userId, scope: parsed.data} : null;
  });
  const articleRoute = useAiRoute();
  const articleIntent = useMemo(() => {
    const params = new URLSearchParams(articleRoute);
    const linkedId = params.get('articleConversation');
    const conversationId = params.get('conversationId') ?? linkedId;
    const parsed = chatScopeSchema.safeParse({
      tenantId: params.get('tenantId'),
      workspaceId: params.get('workspaceId')
    });
    if (!conversationId || conversationId.length > 256 || !parsed.success) return null;
    return {conversationId, scope: parsed.data, linked: conversationId === linkedId};
  }, [articleRoute]);
  const [articleWorkspace, setArticleWorkspace] = useState<{
    id: string;
    user: string;
    workspace: WorkspaceView
  } | null>(null);
  const [articleLinkError, setArticleLinkError] = useState('');
  useEffect(() => {
    setArticleWorkspace(null);
    setArticleLinkError('');
    if (!articleIntent || !userId) return;
    const controller = new AbortController();
    void getWorkspace(articleIntent.scope, {signal: controller.signal}).then(({body}) => {
      if (controller.signal.aborted) return;
      if (!sameScope(body.data.scope, articleIntent.scope)) throw new Error('会话空间与链接不一致');
      setArticleWorkspace({id: articleIntent.conversationId, user: userId, workspace: body.data});
    }).catch(() => {
      if (!controller.signal.aborted) setArticleLinkError('无法读取关联会话的工作空间');
    });
    return () => controller.abort();
  }, [articleIntent, userId]);
  const articleView = articleWorkspace && articleWorkspace.user === userId && articleWorkspace.id === articleIntent?.conversationId
  && sameScope(articleWorkspace.workspace.scope, articleIntent.scope)
    ? articleWorkspace : null;
  const articlePending = !!articleIntent && !articleView && !articleLinkError;
  const workspace = articlePending ? null : articleView?.workspace ?? (legacy?.userId === userId ? {
    scope: legacy.scope,
    name: '手动连接的 AI 工作空间',
    state: null
  } : current);
  const previousAccount = useRef(userId);
  useEffect(() => registerWorkspaceGuard(userId, (_scope, proceed) => {
    if (workspaceDetailsUnsafe) {
      setWorkspaceDetailsWarning('请先保存或放弃空间详情修改，再离开或切换空间。');
      return;
    }
    if (protect.current) protect.current(proceed); else proceed();
  }), [userId, workspaceDetailsUnsafe]);
  useEffect(() => {
    const selected = (event: Event) => {
      if ((event as CustomEvent).detail.userId !== userId) return;
      removeValue(fixedScopeKey);
      setLegacy(null);
      const params = new URLSearchParams(history.location?.search ?? '');
      if (params.has('articleConversation') || params.has('conversationId')) history.replace('/AI/Chat');
    };
    window.addEventListener('arte-workspace-selected', selected);
    return () => window.removeEventListener('arte-workspace-selected', selected);
  }, [userId, fixedScopeKey]);
  useEffect(() => {
    if (previousAccount.current && previousAccount.current !== userId) {
      clearAccountSession(previousAccount.current);
      setWorkspaceDetailsUnsafe(false);
      setWorkspaceDetailsWarning('');
    }
    previousAccount.current = userId;
  }, [userId]);
  if (!userId) return <Alert type="info" title="请登录后使用 AI 聊天。"/>;
  const connectWorkspace = (scope: AiScope) => {
    writeValue(fixedScopeKey, scope);
    setLegacy({userId, scope});
  };
  const openModelConfiguration = () => {
    const source = workspace?.state !== null ? workspace?.scope : undefined;
    const proceed = () => history.push(aiLocation('models', userId, source ? {chat: source, returnTo: 'chat'} : {}));
    if (protect.current) protect.current(proceed); else proceed();
  };
  const openPlatformConfiguration = () => {
    const proceed = () => history.push('/AI/ModelPlans');
    if (protect.current) protect.current(proceed); else proceed();
  };
  const workspaceDetails = workspace && workspace.state !== null
    ? <WorkspaceDetailForm userId={userId} scope={workspace.scope} onUnsafeChange={setWorkspaceDetailsUnsafe}/>
    : <Alert type="info" title="请选择公共工作空间后查看和编辑详情。"/>;
  const renderPending = (status?: React.ReactNode) => <ChatWorkspaceSkeleton
    layout={layout} status={status}
    message={articlePending ? '正在加载关联会话…' : workspace ? undefined : '正在打开聊天…'}
    picker={<WorkspaceQuickSelect userId={userId} scope={workspace?.scope}
                                  name={workspace?.name ?? (status ? undefined : '正在恢复空间…')}
                                  disabled={!workspace && !status}
                                  onConnect={connectWorkspace} onPlatformConfig={openPlatformConfiguration}/>}/>;
  const workspaceUnavailable = !workspace && !articlePending && directory.loaded && !directory.loading && !directory.saving;
  const loginExpired = directory.error instanceof AiApiError && directory.error.httpStatus === 401;
  const recoverPending = !!directory.pending && !directory.recoveryBlocked;
  return <ConfigProvider {...tinyScrollbarPopups}><Flex component="main" vertical gap={12} ref={pageRef}
                                                        className="ai-page tiny-scrollbar-scope"
                                                        style={{height: pageHeight}} aria-label="AI 聊天">
    {articleLinkError && <Alert type="warning" title={articleLinkError}/>}
    {articleView && !sameScope(current?.scope, articleView.workspace.scope) &&
      <Alert type="info" title={`正在查看关联会话所在空间 · ${articleView.workspace.name}`}
             action={<Button size="small" onClick={() => {
               const proceed = () => history.replace('/AI/Chat');
               if (protect.current) protect.current(proceed); else proceed();
             }}>返回当前空间</Button>}/>}
    {workspaceDetailsWarning && workspaceDetailsUnsafe && <Alert type="info" title={workspaceDetailsWarning}/>}
    {legacy?.userId === userId && <Alert type="info" title="当前使用手动指定的已有 AI scope" description={<>
      <Descriptions column={1} size="small" className="ai-info" items={[
        {key: 'tenant', label: '租户', children: legacy.scope.tenantId},
        {key: 'workspace', label: '空间', children: legacy.scope.workspaceId},
      ]}/>
      用于固定授权过渡。公共默认空间不会自动继承此处模型、预算和历史；后端仍检查当前账号授权。</>}/>}
    {workspace ?
      <WorkspaceAiPreparation
        key={JSON.stringify([userId, workspace.scope])} scope={workspace.scope}
        context={{userId, scope: workspace.scope}} legacy={workspace.state === null}
        renderPending={renderPending} onOpenModels={openModelConfiguration}>
        {/* 页面主体内容：会话列表、聊天内容、右侧辅助栏 */}
        <WorkspaceChat
          userId={userId} layout={layout} workspace={workspace}
          articleConversation={articleIntent?.linked ? articleView?.id : undefined}
          directConversation={articleIntent?.linked ? undefined : articleView?.id} t={t}
          translate={translate}
          protectRef={protect}
          onChooseWorkspace={() => setWorkspaceRevision(value => value + 1)}
          workspaceRevision={workspaceRevision}
          onConnect={connectWorkspace} onPlatformConfig={openPlatformConfiguration}
          workspaceManager={workspaceDetails}/>
      </WorkspaceAiPreparation>
      : renderPending(workspaceUnavailable && <Alert type="warning"
                                                     title={loginExpired ? '登录已失效，请重新登录。' : '暂时无法恢复工作空间'}
                                                     action={loginExpired ? <Button href="/user/login">重新登录</Button>
                                                       : <Flex gap={8} wrap>
                                                         <Button
                                                           onClick={() => void (recoverPending ? directory.retry() : directory.load())}>
                                                           {recoverPending ? '确认原操作' : '重试'}
                                                         </Button>
                                                         <Button
                                                           onClick={() => layout.open('list')}>查看空间列表</Button>
                                                       </Flex>}/>)}
  </Flex></ConfigProvider>;
}
