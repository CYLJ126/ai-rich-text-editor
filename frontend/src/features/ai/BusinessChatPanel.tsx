import {mediaFailureText, mediaProgressText} from './mediaProgress';
import './chatPanels.css';
import React, {useEffect, useLayoutEffect, useMemo, useRef, useState} from 'react';
import {createPortal} from 'react-dom';
import {
  Alert,
  Button,
  Descriptions,
  Drawer,
  Empty,
  Flex,
  Input,
  Modal,
  Select,
  Spin,
  Tag,
  Tooltip,
  Typography
} from 'antd';
import {
  ArrowDownOutlined,
  CopyOutlined,
  DownOutlined,
  FileAddOutlined,
  FileSearchOutlined,
  FormOutlined,
  InfoCircleOutlined,
  MenuFoldOutlined,
  MenuUnfoldOutlined,
  ReloadOutlined,
  RobotOutlined,
  UserOutlined
} from '@ant-design/icons';
import dayjs from 'dayjs';
import {
  AiApiError,
  cancelInvocation,
  type ChatMediaOption,
  type ChatMessage,
  type ChatModelOption,
  type ConversationResponse,
  type ConversationTitleMetadata
} from '@/services/arte-ai';
import {type ChatTestConfig, DEFAULT_CHAT_CONFIG, matchesModel, modelOptionKey} from './config';
import {type BrowserContext, readValue, storageKey, writeValue} from './storage';
import {type ConfigurationRejected} from './configurationInvalidation';
import {
  hasAvailableBudget,
  type InvocationView,
  isActive,
  isUserStoppedGeneration,
  useChatSession
} from './useChatSession';
import {StreamingMarkdownText} from './MarkdownText';
import {type ReplyStreamPhase, ReplyStreamStatus} from './ReplyStreamStatus';
import ChatMarkdownCitations from './ChatMarkdownCitations';
import ChatCopyButton from './ChatCopyButton';
import {ACTION_SUCCESS_NOTICE_MS, useActionNotice} from './useActionNotice';
import ReconciliationPanel from './ReconciliationPanel';
import BudgetReconciliationManager from './BudgetReconciliationManager';
import {useLocatedHistory} from './useLocatedHistory';
import type {LocatedHistory} from './searchNavigation';
import {
  candidateKey,
  runTerminal,
  type ToolChatChoice,
  type ToolChatStatus,
  turnCandidates
} from '@/services/arte-ai/toolChat';
import ToolChatRunPanel, {type RunPreparation} from './ToolChatRunPanel';
import ToolChatSettings from './ToolChatSettings';
import {getToolBinding} from '@/services/arte-ai/tool';
import {useToolChatCommand} from './useToolChatCommand';
import {
  ChatCommandFeedback,
  ChatComposer,
  ChatHistorySelector,
  type ChatPanelOptions,
  ChatPreflightDetails,
  toolBindingReference,
  TurnSelectors,
  useChatSelectionDirectory
} from './ChatComposer';
import {useChatCommands} from './useChatCommands';
import {type ChatResultEvidence, type VisionChatPart} from '@/services/arte-ai/chatCommands';
import {ARTICLE_MARKDOWN_WHOLE, type ComposerMaterial, useChatComposerDraft} from './chatComposerDraft';
import {ChatComposerAttachments} from './ChatComposerAttachments';
import {
  ChatAttachmentMenu,
  chatFileState,
  DocumentDownload,
  HistoricalChatImage,
  useChatImages,
  useHistoryDocuments
} from './ChatImageUploads';
import {isChatDocument} from '@/services/arte-ai/images';
import ChatResultActions from './ChatResultActions';
import {ThinkingControl} from './ThinkingControls';
import ChatExamples from './ChatExamples';
import {ThinkingPanel} from './ThinkingPanel';
import {ComposerChoiceLabel, modelIconName, ModelPickerLabel} from './ComposerChoiceLabel';
import {generationFailure} from './generationFailure';
import {type ChatImageArtifact, successfulImageVersions} from './chatMediaHistory';
import ChatImagePreview, {type ChatImageGroup, type ChatImageSelection, selectChatImage} from './ChatImagePreview';
import {createChatImageCache, useChatImageContent} from './chatImageCache';

const messageText = (message: ChatMessage) => message.content.map(part => 'text' in part ? part.text : `[${part.modality}]`).join('\n');

function MessageRow({role, children}: { role: 'user' | 'assistant'; children: React.ReactNode }) {
  const avatar = <span className={`ai-message-avatar is-${role}`} role="img"
                       aria-label={role === 'user' ? '用户头像' : '助手头像'}>
    {role === 'user' ? <UserOutlined aria-hidden/> : <RobotOutlined aria-hidden/>}
  </span>;
  return <Flex align="flex-end" gap={8} className={`ai-message-row is-${role}`}>
    {role === 'assistant' && avatar}
    {children}
    {role === 'user' && avatar}
  </Flex>;
}

export interface ChatInteractionState {
  pending: boolean;
  active: boolean;
  unsafeToLeave?: boolean
}

/** 聊天记录组件 */
export default function BusinessChatPanel({
                                            config,
                                            conversation,
                                            dirty,
                                            context,
                                            options,
                                            mediaOptions = [],
                                            selectedMediaKey,
                                            onChooseMedia,
                                            modelSelectionDisabled = false,
                                            t,
                                            onUpdated,
                                            onTitleUpdated,
                                            onConfigurationRejected,
                                            onChooseModel,
                                            onInteraction,
                                            onOpenToolSettings,
                                            assistantExamples,
                                            assistantUnavailable = false,
                                            toolSettingsContainer,
                                            toolSettingsActive = false,
                                            writable = true,
                                            location,
                                            onReturnLatest,
                                            onLocationInvalidated,
                                            toolbarEnd,
                                            presentation,
                                            initialImageFiles,
                                            onInitialImagesConsumed,
                                          }: {
  config: ChatTestConfig | null; conversation: ConversationResponse; dirty: boolean; context: BrowserContext;
  options: ChatModelOption[];
  mediaOptions?: ChatMediaOption[];
  selectedMediaKey?: string;
  onChooseMedia?: (option?: ChatMediaOption) => void;
  modelSelectionDisabled?: boolean;
  t: (key: string) => string;
  onUpdated: (value: ConversationResponse) => void;
  onTitleUpdated?: (conversationId: string, value: ConversationTitleMetadata) => void;
  onConfigurationRejected: ConfigurationRejected; onChooseModel: (key: string) => void;
  onInteraction: (state: ChatInteractionState) => void; writable?: boolean;
  onOpenToolSettings: () => void;
  assistantExamples?: string[];
  assistantUnavailable?: boolean;
  toolSettingsContainer?: HTMLElement | null;
  toolSettingsActive?: boolean;
  location?: LocatedHistory | null; onReturnLatest?: () => void;
  onLocationInvalidated?: (error: unknown, target: LocatedHistory) => void;
  toolbarEnd?: React.ReactNode;
  presentation?: ChatPanelOptions;
  initialImageFiles?: File[];
  onInitialImagesConsumed?: () => void;
}) {
  const assistantChat = !!conversation.chatProfile;
  const publicSend = presentation?.publicSend === true;
  const conversationId = conversation.conversationId;
  const [selectedImage, setSelectedImage] = useState<{
    artifactId: string;
    version: number;
    allowConversion: boolean;
    mediaType: string;
    selection: ChatImageSelection;
  }>();
  const images = useChatImages(context, conversationId, selectedImage ? 1 : 0);
  const {tenantId, workspaceId} = context.scope;
  const chatImages = useMemo(() => createChatImageCache({scope: {tenantId, workspaceId}, conversationId}),
    [context.userId, tenantId, workspaceId, conversationId]);
  useEffect(() => () => chatImages.clear(), [chatImages]);
  const consumedImages = useRef<File[] | undefined>(undefined);
  useEffect(() => {
    if (!writable || !initialImageFiles?.length || consumedImages.current === initialImageFiles) {
      return;
    }
    const timer = setTimeout(() => {
      consumedImages.current = initialImageFiles;
      images.add(initialImageFiles);
      onInitialImagesConsumed?.();
    }, 0);
    return () => clearTimeout(timer);
  }, [initialImageFiles, writable]);
  const workArea = presentation?.workArea ?? 'chat';
  const [articleContextDismissed, setArticleContextDismissed] = useState(false);
  const [toolSettingsOpen, setToolSettingsOpen] = useState(false);
  const showToolSettings = () => toolSettingsContainer ? onOpenToolSettings() : setToolSettingsOpen(true);
  const [confirmation, confirmationContext] = Modal.useModal();
  const configurationUnavailable = presentation?.configurationUnavailableMessage;
  const readingConfig = config ?? {...DEFAULT_CHAT_CONFIG, ...context.scope, temperature: null, topP: null};
  const option = options.find(item => config && matchesModel(config, item));
  const chat = useChatSession(readingConfig, conversation, onUpdated, option?.limits.maxInputBytes, onConfigurationRejected, context,
    !!config && !configurationUnavailable && writable && (publicSend || !assistantUnavailable), writable, onTitleUpdated, undefined, !publicSend);
  const draftState = useChatComposerDraft(context, conversationId, workArea, presentation?.initialMaterials ?? [], presentation?.initialQuestion);
  const currentChoices = draftState.draft;
  const defaultArticle = presentation?.defaultArticle;
  const articlePreferenceKey = storageKey(context, 'chat-omit-default-article', JSON.stringify([workArea, conversationId]));
  const [omitDefaultArticle, setOmitDefaultArticle] = useState(() => {
    if (!defaultArticle) return false;
    const saved = readValue<boolean>(articlePreferenceKey, true);
    return !!saved.warning || saved.value === true;
  });
  const draft = publicSend ? draftState.draft.text : chat.draft;
  const appliedClassification = useRef<{ original: ComposerMaterial; credential: string; question: string }>(undefined);
  const changeDraft = publicSend ? (text: string) => {
    const applied = appliedClassification.current;
    if (applied && text.trim() !== applied.question &&
      materials.some(({selection}) => selection.credential === applied.credential)) {
      if (updateMaterials(materials.map(item => item.selection.credential === applied.credential ? applied.original : item))) {
        appliedClassification.current = undefined;
      }
    }
    draftState.patch({text});
    if (presentation?.initialQuestion) presentation.onInitialQuestionUsed?.();
  } : chat.setDraft;
  const [acceptedRun, setAcceptedRun] = useState<string | null>(null);
  const [mediaBudgetChoice, setMediaBudgetChoice] = useState<{modelKey: string; budget: string}>();
  const [attachmentReview, setAttachmentReview] = useState<{ clientId: string }>();
  const [imagePreview, setImagePreview] = useState<{id: number; initial: ChatImageSelection; docked: boolean}>();
  const imagePreviewSequence = useRef(0);
  const {content: selectedImageContent} = useChatImageContent(chatImages, selectedImage && {
    artifactId: selectedImage.artifactId, version: String(selectedImage.version), mediaType: selectedImage.mediaType,
  });
  function openChatImage(initial: ChatImageSelection, docked = false) {
    setImagePreview({id: ++imagePreviewSequence.current, initial, docked});
  }
  useEffect(() => {
    setImagePreview(undefined);
    setSelectedImage(undefined);
  }, [chatImages]);
  const imageMode = publicSend && !!selectedMediaKey;
  const articleInTurn = publicSend && writable && !imageMode && !omitDefaultArticle && !currentChoices.rewriteSource &&
  currentChoices.articleToolResolution !== 'skip-article' ? defaultArticle : undefined;
  const materials = articleInTurn ? [articleInTurn, ...currentChoices.materials] : currentChoices.materials;
  const turnTools = articleInTurn && currentChoices.articleToolResolution === 'skip-tools'
    ? {mode: 'NONE' as const, values: []} : currentChoices.tools;
  const selectedMedia = imageMode ? mediaOptions.find(model => modelOptionKey(model) === selectedMediaKey) : undefined;
  const chosenMediaBudget = mediaBudgetChoice?.modelKey === selectedMediaKey ? mediaBudgetChoice?.budget : undefined;
  const mediaBudget = selectedMedia?.budgetRefs.find(value => value === chosenMediaBudget) ?? selectedMedia?.budgetRefs[0];
  const activeTextKey = config ? modelOptionKey({binding: {type: 'binding', id: config.bindingId, version: config.bindingVersion}}) : undefined;
  const pickerOptions = [
    ...options.map(model => ({
      value: modelOptionKey(model), label: model.displayName, media: undefined,
      capabilities: [model.imageInputSupported && '读图', model.thinking && '思考', model.toolCallsSupported && '工具']
        .filter((feature): feature is string => typeof feature === 'string'),
    })),
    ...(publicSend && onChooseMedia ? mediaOptions.map(media => ({
      value: `media:${modelOptionKey(media)}`, label: media.displayName, media, capabilities: ['生图'],
    })) : []),
  ];
  const mediaId = chat.executionState?.activeMediaInvocationId;
  const lastMediaId = useRef<string | null>(null);
  const mediaRefresh = useRef(chat.refreshExecutionState);
  mediaRefresh.current = chat.refreshExecutionState;
  useEffect(() => {
    if (!chat.executionState) {
      return;
    }
    if (lastMediaId.current && !mediaId) {
      chat.refreshAfterExternalExecution();
    }
    lastMediaId.current = mediaId ?? null;
    if (!mediaId) {
      return;
    }
    const timer = window.setInterval(() => {
      void mediaRefresh.current(true).catch(() => undefined);
    }, 4_000);
    return () => window.clearInterval(timer);
  }, [mediaId]);
  const thinkingModel = config ? JSON.stringify([config.bindingId, config.bindingVersion, config.capabilityId, config.capabilityVersion]) : '';
  const previousThinkingModel = useRef('');
  const thinkingCapability = publicSend ? option?.thinking : undefined;
  const thinkingChoice = draftState.draft.thinking;
  const thinkingValue = thinkingChoice?.model === thinkingModel ? thinkingChoice.value : thinkingCapability?.defaultValue;
  const thinkingEffort = thinkingValue === 'off' ? undefined : thinkingValue;
  const command = useChatCommands(context, conversationId, workArea, publicSend, draftState.draft.revision,
    JSON.stringify([config, dirty, writable, conversation.state, !!location, thinkingCapability, thinkingValue, configurationUnavailable,
      articleInTurn?.selection, selectedMediaKey, mediaBudget, selectedImage,
      images.items.map(item => [item.clientId, item.draft?.contentVersion, item.removal?.key])]), (receipt, revision, observeImmediately, media) => {
      if (revision) {
        draftState.syncAccepted(revision);
      }
      images.refreshSent();
      if (revision && !media) {
        setSelectedImage(undefined);
        setImagePreview(current => current?.docked ? undefined : current);
      }
      if (media) {
        chat.refreshAfterExternalExecution();
      } else if (receipt.kind === 'INVOCATION') chat.observePublicInvocation(receipt.executionId, observeImmediately);
      else {
        if (observeImmediately) setAcceptedRun(receipt.executionId);
        chat.refreshAfterExternalExecution();
      }
    }, chat.refreshAfterExternalExecution, presentation?.onConfigurationUnavailable);
  const directory = useChatSelectionDirectory(context, publicSend);
  const [settingsNotice, setSettingsNotice] = useState('');
  const originalPublicSend = !!command.pending || command.unregistered;
  const sendAwaitingConfirmation = originalPublicSend && !command.sending;
  const effectiveTools = turnTools.mode === 'INHERIT' ? command.defaults?.settings.tools ?? [] : turnTools.values;

  function updateMaterials(items: ComposerMaterial[]) {
    if (!defaultArticle) {
      draftState.patch({materials: items, rewriteSource: undefined});
      return true;
    }
    const isFormalArticle = ({selection}: ComposerMaterial) => selection.resourceType === 'article' &&
      selection.resourceId === defaultArticle.selection.resourceId && selection.version === defaultArticle.selection.version &&
      !selection.draftId && (!selection.rangeRef || selection.rangeRef === ARTICLE_MARKDOWN_WHOLE);
    const includesArticle = items.some(isFormalArticle);
    const changed = includesArticle !== !!articleInTurn;
    if (changed) {
      const omit = !includesArticle;
      if (!writeValue(articlePreferenceKey, omit, true)) {
        setSettingsNotice('未能保存文章引用偏好。请检查浏览器存储后再试。');
        return false;
      }
      setSettingsNotice('');
      setOmitDefaultArticle(omit);
    }
    draftState.patch({
      materials: items.filter(item => !isFormalArticle(item)), rewriteSource: undefined,
      articleToolResolution: changed ? undefined : currentChoices.articleToolResolution
    });
    return true;
  }
  const thinkingProblem = !publicSend || !config ? ''
    : !option && thinkingChoice ? '正在核对已应用模型的思考能力，请刷新模型配置后重试。'
      : thinkingChoice && thinkingChoice.model !== thinkingModel ? '正在更新本轮思考设置。'
        : (thinkingCapability || thinkingChoice) && !thinkingCapability?.options.some(item => item.value === thinkingValue)
          ? '当前思考设置不可用，请重新选择。'
          : thinkingEffort && effectiveTools.length && !thinkingCapability?.tools
            ? '当前模型的思考模式不支持工具，请切换支持该能力的模型。'
            : thinkingEffort && (config.temperature != null || config.topP != null)
              ? '开启思考时，请将温度和 Top P 恢复为模型默认，或关闭思考。'
              : thinkingEffort && thinkingCapability && config.maxOutputTokens > thinkingCapability.maxOutputTokens
                ? `思考模式的输出上限为 ${thinkingCapability.maxOutputTokens} tokens，请调整配置或关闭思考。` : '';
  useEffect(() => {
    if (!publicSend || dirty || !option) return;
    const staleChoice = thinkingChoice && thinkingChoice.model !== thinkingModel;
    const switched = previousThinkingModel.current && previousThinkingModel.current !== thinkingModel;
    previousThinkingModel.current = thinkingModel;
    if (!staleChoice && !switched) return;
    if (staleChoice) draftState.patch({thinking: undefined});
  }, [publicSend, dirty, option, thinkingChoice, thinkingModel, thinkingCapability]);
  const toolChoices = effectiveTools.length ? {
    maxModelRounds: 8,
    maxToolCalls: 16,
    maxConcurrentTools: 2,
    budgetLimits: [{currency: chat.budget?.currency ?? 'CNY', amount: ''}],
    ...currentChoices.toolSettings,
    toolBindingIds: effectiveTools.map(ref => ref.id),
  } : null;
  const located = useLocatedHistory(location, conversation, context.scope, (error, target) => onLocationInvalidated?.(error, target));
  const [toolChoice, setToolChoice] = useState<ToolChatChoice | null>(null);
  const [runContentRevision, setRunContentRevision] = useState(0);
  const [runStates, setRunStates] = useState<Record<string, { status: ToolChatStatus | null; error?: unknown }>>({});
  const toolCommand = useToolChatCommand(context, conversation.conversationId, (_id, text) => {
    chat.setDraft(previous => previous.trim() === text ? '' : previous);
    chat.refreshAfterExternalExecution();
  });
  const runGateIds = [...new Set([...chat.turns.flatMap(turn => {
    const latest = turnCandidates(turn).at(-1);
    return latest?.kind === 'TOOL_CHAT_RUN' ? [latest.executionId] : [];
  }), ...Object.entries(runStates).flatMap(([id, value]) => value.status && !runTerminal(value.status.state) ? [id] : []),
    ...(acceptedRun ? [acceptedRun] : []),
    ...(chat.executionState?.activeExecution?.kind === 'RUN' ? [chat.executionState.activeExecution.executionId] : []),
    ...(toolCommand.stop ? [toolCommand.stop.runId] : []), ...(toolCommand.saved?.acceptedId ? [toolCommand.saved.acceptedId] : [])])];
  const runBusy = runGateIds.some(id => !runStates[id]?.status || !!runStates[id].error || !runTerminal(runStates[id].status?.state ?? 'ACCEPTED'));
  const toolPending = !!toolCommand.saved && !toolCommand.saved.acceptedId;
  const toolBlocked = toolCommand.blocked || toolCommand.storageError || toolCommand.busy || toolPending || runBusy || !!toolCommand.stop;
  const toolModelUnsupported = publicSend
    ? effectiveTools.length > 0 && option?.toolCallsSupported === false
    : !!toolChoice && option?.toolCallsSupported !== true;
  const currentToolChoice = publicSend ? toolChoices : toolChoice;
  const toolChoiceInvalid = !!currentToolChoice && (!currentToolChoice.toolBindingIds.length || !chat.budget ||
    !currentToolChoice.budgetLimits.some(b => b.currency === chat.budget?.currency) ||
    currentToolChoice.budgetLimits.some(b => !/^[0-9]{1,18}(\.[0-9]{1,18})?$/.test(b.amount)));
  const incompleteSelection = publicSend && [currentChoices.assistant, turnTools].some(value => value.mode === 'OVERRIDE' && !value.values.length);
  const incompatibleMaterials = publicSend && effectiveTools.length > 0 && (materials.length > 0 || !!currentChoices.rewriteSource);
  const articleToolConflict = !!articleInTurn && incompatibleMaterials;

  const documentItems = images.items.filter(item => isChatDocument(item.mediaType));
  const imageItems = images.items.filter(item => !isChatDocument(item.mediaType));
  const documentSelections = documentItems.flatMap(({draft: document, removal}) =>
    document?.state === 'READY' && document.contentVersion && !removal
      ? [{resourceType: 'chat-document', resourceId: document.draftId, version: String(document.contentVersion), rangeRef: conversationId}] : []);
  const hasDocuments = documentItems.length > 0;
  const imageParts = imageItems.flatMap(({draft: image, removal}): VisionChatPart[] =>
    image?.state === 'READY' && image.contentVersion && !removal
      ? [{type: 'IMAGE', source: {kind: 'DRAFT', draftId: image.draftId, version: image.contentVersion}}] : []);
  if (selectedImage) {
    const {artifactId, version, allowConversion} = selectedImage;
    imageParts.push({type: 'IMAGE', source: {kind: 'GENERATED', artifactId, version, allowConversion}});
  }
  const imageCount = imageItems.length + (selectedImage ? 1 : 0);
  const hasImages = imageCount > 0;
  const canSkipArticleForTools = !currentChoices.materials.length && !hasImages && !hasDocuments;
  const materialsConflictReason = articleToolConflict
    ? canSkipArticleForTools ? '文章与工具不能同时用于本轮，请选择发送方式。' : '本轮还有其他资料或附件。使用工具前请先移除它们。'
    : '本轮包含固定资料，请将工具设为仅本轮不使用。';
  const materialsUnavailable = !writable ? '当前空间只读。' : location ? '请返回最新聊天后再添加。'
    : imageMode ? '当前生图模式只接收文字描述。' : undefined;
  const attachmentsUnavailable = materialsUnavailable ?? (!config ? '请先选择聊天模型。' : undefined);
  const imageIncompatibleSettings = [effectiveTools.length > 0 && '工具', !!thinkingEffort && '思考'].filter(Boolean).join('和');
  const imageUnavailable = attachmentsUnavailable ?? (!option?.imageInputSupported ? '请选择带「读图」标签的模型。'
    : imageIncompatibleSettings ? `本轮请关闭${imageIncompatibleSettings}后再添加图片。` : undefined);
  const documentUnavailable = attachmentsUnavailable ?? (effectiveTools.length ? '本轮请关闭工具后再添加文档。' : undefined);
  const {clearNotice: clearAttachmentNotice} = images;
  useEffect(clearAttachmentNotice, [clearAttachmentNotice, imageUnavailable, documentUnavailable]);
  const attachmentRestrictions = {image: imageUnavailable, document: documentUnavailable};
  const imageBlocked = hasImages && (!publicSend || !!imageUnavailable || imageParts.length !== imageCount || imageCount > 4);
  const documentBlocked = hasDocuments && (!publicSend || !!documentUnavailable || documentSelections.length !== documentItems.length);
  const materialPicker = presentation?.renderMaterialPicker;
  const imagePrompt = draft.trim();
  const mediaBlocked = !selectedMedia || !mediaBudget || !writable || !!location || !!mediaId || command.busy || !command.ready || originalPublicSend
    || conversation.state !== 'ACTIVE' || draftState.storageError || !chat.executionState
    || imagePrompt.length > 800 || hasImages || hasDocuments || !!currentChoices.materials.length || !!currentChoices.rewriteSource;

  function sendMessage() {
    if (imageMode) {
      if (mediaBlocked || !selectedMedia || !mediaBudget || !imagePrompt || !chat.executionState || !draftState.persist()) {
        return;
      }
      followLatest();
      // 点击发送即确认本轮生图，仍使用预检返回的一次性费用票据。
      void command.start({
        mode: 'IMAGE_GENERATION', conversationId, conversationVersion: chat.executionState.version,
        prompt: imagePrompt, binding: selectedMedia.binding, capability: selectedMedia.capability,
        modelBudgetRef: mediaBudget, ...selectedMedia.image,
      }, currentChoices.revision, async plan => !plan.requiresDocumentConfirmation);
      return;
    }
    if (configurationUnavailable || imageBlocked || documentBlocked) {
      return;
    }
    if (publicSend) {
      if (!config || !chat.executionState || thinkingProblem || incompatibleMaterials || !draftState.persist()) return;
      if (presentation?.initialQuestion) presentation.onInitialQuestionUsed?.();
      followLatest();
      void command.start({
        conversationId,
        conversationVersion: chat.executionState.version,
        ...(hasImages ? {
            content: [...(draft.trim() ? [{
              type: 'TEXT' as const,
              text: draft.trim()
            }] : []), ...imageParts]
          }
          : {text: draft.trim()}),
        binding: {type: 'binding', id: config.bindingId, version: config.bindingVersion},
        capability: {type: 'capability', id: config.capabilityId, version: config.capabilityVersion},
        modelBudgetRef: config.budgetRef,
        maxInputTokens: config.maxInputTokens,
        generation: {
          maxOutputTokens: config.maxOutputTokens,
          temperature: config.temperature,
          topP: config.topP,
          stopSequences: [],
          ...(thinkingEffort ? {thinkingEffort} : {}),
        },
        timeoutSeconds: config.timeoutSeconds,
        assistant: currentChoices.assistant,
        tools: turnTools,
        resources: [...materials.map(material => material.selection), ...documentSelections],
        historyMode: currentChoices.historyMode,
        ...(currentChoices.rewriteSource ? {rewriteSource: currentChoices.rewriteSource} : {}),
        ...(toolChoices ? {
          toolLimits: {
            timeout: `PT${config.timeoutSeconds}S`, maxModelRounds: toolChoices.maxModelRounds,
            maxToolCalls: toolChoices.maxToolCalls, maxConcurrentTools: toolChoices.maxConcurrentTools
          },
          runBudgets: toolChoices.budgetLimits,
          ...(toolChoices.readOnly ? {readOnlyTools: true} : {}),
          toolBudgetRefs: Object.fromEntries(Object.entries(toolChoices.toolBudgetRefs ?? {}).filter(([id]) => toolChoices.toolBindingIds.includes(id))),
        } : {}),
      }, currentChoices.revision, async plan => {
        if (!plan.requiresDocumentConfirmation) {
          return true;
        }
        return confirmation.confirm({
          title: '确认发送文档摘录',
          content: <><p>本轮费用上限 {plan.fees.map(fee => `${fee.amount} ${fee.currency}`).join('、')}。</p>
            {imageItems.filter(item => (item.draft?.frames ?? 0) > 1).map(item => item.draft &&
              <p key={item.clientId}>
                {item.name} · {(item.draft.visionFrames ?? 1) > 1
                  ? `模型按先后顺序分析 ${item.draft.visionFrames} / ${item.draft.frames} 帧。` : '模型分析首帧。'}
              </p>)}
            <p>模型将收到以下文档提取的文字。原文件留在 Arte。</p>
            {plan.materials?.coverage.filter(item => item.reference.resourceType === 'chat-document').map(item =>
              <div key={item.reference.resourceId}>
                <strong>{documentItems.find(file => file.draft?.draftId === item.reference.resourceId)?.name ?? '文档'}</strong>
                <p>选入 {item.includedCharacters} 字符，省略 {item.omittedCharacters} 字符。</p>
                {item.previewText && <p>{item.previewText}</p>}
              </div>)}
            <p>发送后按当时可用额度预留并按实际用量结算。</p></>,
          okText: '确认发送',
          cancelText: '返回编辑',
          focusable: {autoFocusButton: 'cancel'},
        });
      });
      return;
    }
    if (assistantChat || !toolChoice) {
      followLatest();
      void chat.send();
      return;
    }
    if (!chat.executionState || chat.unresolved || chat.recoveryBlocked || chat.historyLoading || chat.historyError) return;
    if (!config || !chat.budget || toolBlocked || toolChoiceInvalid || toolModelUnsupported) return;
    followLatest();
    void toolCommand.send({
      scope: context.scope,
      conversationId: conversation.conversationId,
      expectedVersion: chat.executionState.version,
      text: chat.draft.trim(),
      binding: {type: 'binding', id: config.bindingId, version: config.bindingVersion},
      capability: {type: 'capability', id: config.capabilityId, version: config.capabilityVersion},
      modelBudgetRef: config.budgetRef,
      maxInputTokens: config.maxInputTokens,
      generationOptions: {
        maxOutputTokens: config.maxOutputTokens,
        temperature: config.temperature,
        topP: config.topP,
        stopSequences: []
      },
      timeoutSeconds: config.timeoutSeconds,
      toolBindingIds: toolChoice.toolBindingIds,
      ...(toolChoice.toolBudgetRefs ? {toolBudgetRefs: toolChoice.toolBudgetRefs} : {}),
      maxModelRounds: toolChoice.maxModelRounds,
      maxToolCalls: toolChoice.maxToolCalls,
      maxConcurrentTools: toolChoice.maxConcurrentTools,
      budgetLimits: toolChoice.budgetLimits
    }, !!toolChoice.readOnly);
  }

  function useGeneratedImage(artifact: ChatImageArtifact, selection: ChatImageSelection) {
    const converted = artifact.byteSize > 8 * 1024 * 1024;
    const use = () => {
      setSelectedImage({
        artifactId: artifact.artifactId, version: Number(artifact.version), allowConversion: converted,
        mediaType: artifact.mediaType, selection,
      });
      onChooseMedia?.();
      openChatImage(selection, true);
    };
    if (converted) {
      confirmation.confirm({
        title: '转换这张图片用于下一轮？',
        content: '原图超过单张上传上限。下一轮使用受限的规范化版本。',
        okText: '使用规范化图片',
        cancelText: '取消',
        onOk: use,
        focusable: {autoFocusButton: 'cancel'},
      });
    } else {
      use();
    }
  }

  function prepareRun(value: RunPreparation) {
    if (value.kind === 'rewrite') {
      setToolChoice(null);
      chat.setDraft(`请只改写以下历史回答，保留事实并改善表达。不调用工具、不读取最新数据。旧回答生成于 ${value.actions.answeredAt}，本次未核实来源时效。\n原问题：${value.actions.text}\n历史回答：\n${value.answer}`);
    } else if (publicSend) {
      // A refresh starts a new draft. Binding revisions and the read-only guarantee are checked again at admission.
      const startRevision = currentChoices.revision;
      void Promise.all(value.actions.readOnlyBindingIds.map(async id => {
        const response = await getToolBinding(context.scope, id);
        const binding = response.body.data.binding;
        if (!binding.enabled || binding.bindingId !== id) throw new Error('Tool no longer available');
        return toolBindingReference(binding);
      })).then(refs => {
        if (!draftState.isCurrent(startRevision)) return;
        draftState.patch({
          text: value.actions.text,
          tools: {mode: 'OVERRIDE', values: refs},
          materials: [], rewriteSource: undefined, historyMode: 'EXCLUDE_MANAGED',
          articleToolResolution: defaultArticle ? 'skip-article' : undefined,
          toolSettings: {
            toolBindingIds: refs.map(ref => ref.id),
            readOnly: true,
            maxModelRounds: 8,
            maxToolCalls: 16,
            maxConcurrentTools: 2,
            budgetLimits: [{currency: chat.budget?.currency ?? 'CNY', amount: ''}],
          },
        });
        requestAnimationFrame(() => composer.current?.focus({cursor: 'end'}));
      }).catch(() => {
        if (draftState.isCurrent(startRevision)) setSettingsNotice('旧回答中的部分只读工具已失效，请调整工具后准备新消息。');
      });
    } else {
      setToolChoice({
        toolBindingIds: value.actions.readOnlyBindingIds,
        readOnly: true,
        maxModelRounds: 8,
        maxToolCalls: 16,
        maxConcurrentTools: 2,
        budgetLimits: [{currency: chat.budget?.currency ?? 'CNY', amount: '1.00'}]
      });
      chat.setDraft(value.actions.text);
    }
  }

  function prepareRewrite(evidence: ChatResultEvidence) {
    const fill = () => {
      draftState.patch({
        text: '请仅改写所选历史回答，保留事实并改善表达。',
        rewriteSource: {query: evidence.query, expectedResult: evidence.result},
        historyMode: 'NONE',
        materials: [],
        assistant: {mode: 'NONE', values: []},
        tools: {mode: 'NONE', values: []},
        articleToolResolution: undefined,
        toolSettings: undefined,
      });
      requestAnimationFrame(() => composer.current?.focus({cursor: 'end'}));
    };
    if (draft.trim() || currentChoices.materials.length || currentChoices.rewriteSource) confirmation.confirm({
      title: '使用所选历史回答准备改写？', content: '将替换当前草稿和资料选择。发送后按原回答快照改写。',
      okText: '替换草稿', cancelText: '保留草稿', focusable: {autoFocusButton: 'cancel'}, onOk: fill,
    });
    else fill();
  }

  function renderEvidence(turnId: string, candidate: import('@/services/arte-ai').AnswerCandidate, canRewrite: boolean, answerAvailable: boolean) {
    if (!publicSend && !presentation?.historicalArticleMaterials) return null;
    const query = {conversationId, turnId, candidate};
    return <ChatResultActions key={candidateKey(candidate)} context={context} candidate={query}
                              articleMaterials={presentation?.historicalArticleMaterials}
                              answerAvailable={answerAvailable}
                              toolName={directory.toolName}
                              onRewrite={canRewrite ? prepareRewrite : undefined}
                              rewriteDisabled={!writable || located.active || originalPublicSend}/>;
  }

  function renderRun(id: string, allowActions = true, turnId?: string) {
    return <ToolChatRunPanel key={id} context={context} runId={id} allowActions={allowActions}
                             citationCandidate={turnId ? {
                               conversationId,
                               turnId,
                               candidate: {kind: 'TOOL_CHAT_RUN', executionId: id}
                             } : undefined}
                             onContent={() => setRunContentRevision(n => n + 1)}
                             onStatus={(status, error) => {
                               if (status) toolCommand.observed(status);
                               setRunStates(previous => {
                                 const old = previous[id];
                                 if (old?.status?.version === status?.version && old?.status?.cancellationRequested === status?.cancellationRequested && old?.error === error) return previous;
                                 return {...previous, [id]: {status, error}};
                               });
                             }} onSettled={() => {
      if (acceptedRun === id) setAcceptedRun(null);
      if (allowActions || acceptedRun === id || toolCommand.saved?.acceptedId === id) chat.refreshAfterExternalExecution();
    }}
                             onStop={() => void toolCommand.cancel(id)} stopPending={toolCommand.stop?.runId === id}
                             disabled={!writable || dirty || toolBlocked || chat.activeIds.length > 0 || !!chat.pending || !!chat.pendingRegeneration}
                             onPrepare={prepareRun} sharedEvidenceActions={publicSend}/>;
  }
  const [viewed, setViewed] = useState<Record<string, string>>({});
  const [expandedThinking, setExpandedThinking] = useState<Record<string, boolean>>({});

  function renderThinking(id: string, active: boolean, answerStarted: boolean) {
    const key = JSON.stringify([context.userId, context.scope.tenantId, context.scope.workspaceId, id]);
    return <ThinkingPanel key={key} id={id} scope={context.scope} active={active} answerStarted={answerStarted}
                          opened={expandedThinking[key]}
                          onToggle={open => setExpandedThinking(previous => ({...previous, [key]: open}))}/>;
  }
  const [expandedEvidence, setExpandedEvidence] = useState<Record<string, boolean>>({});
  const [expandedPreviews, setExpandedPreviews] = useState<Record<string, boolean>>({});
  const [expandedDetails, setExpandedDetails] = useState<Record<string, boolean>>({});
  const [olderCache, setOlderCache] = useState<{
    version: number;
    turns: typeof chat.turns
  }>({version: conversation.version, turns: []});
  const olderTurns = olderCache.version === conversation.version ? olderCache.turns : [];
  const [notice, setNotice] = useActionNotice();
  const [fees, setFees] = useState(false);
  const [toolsExpanded, setToolsExpanded] = useState(true);
  const [unsafeReconciliation, setUnsafeReconciliation] = useState(false);
  const [unsafeManagedReconciliation, setUnsafeManagedReconciliation] = useState(false);
  const scroll = useRef<HTMLDivElement>(null);
  const messageContent = useRef<HTMLDivElement>(null);
  const displayedCurrentReply = useRef<{ id: string; text: string } | null>(null);
  const following = useRef(true);
  const lastScrollTop = useRef(0);
  const anchor = useRef<{ height: number; top: number } | null>(null);
  const [showBottomButton, setShowBottomButton] = useState(false);
  const lastVersion = useRef(conversation.version);
  const composer = useRef<React.ComponentRef<typeof Input.TextArea>>(null);
  const [pendingFees, setPendingFees] = useState({budgetRef: '', count: 0});

  function copyQuestion(text: string) {
    const fill = () => {
      changeDraft(text);
      setNotice(t('recovery.copyPrepared'), ACTION_SUCCESS_NOTICE_MS);
      requestAnimationFrame(() => composer.current?.focus({cursor: 'end'}));
    };
    if (draft.trim()) confirmation.confirm({
      title: t('recovery.replaceDraft'),
      content: t('recovery.copyHelp'),
      okText: t('recovery.replace'),
      cancelText: t('recovery.keepDraft'),
      focusable: {autoFocusButton: 'cancel'},
      onOk: fill
    });
    else fill();
  }
  const available = !!chat.budget && hasAvailableBudget(chat.budget.available);
  const pending = !!chat.pending || !!chat.pendingRegeneration;
  const sendConfigurationReady = writable && !dirty && !!config && !located.active && conversation.state === 'ACTIVE';
  const executionBusy = chat.submitting || pending || chat.activeIds.length > 0 || chat.unresolved || toolBlocked;
  const historyUnavailable = chat.recoveryBlocked || chat.historyLoading || !!chat.historyError;
  const publicBlocked = command.available && (originalPublicSend || command.busy || command.storageError);
  const draftBlocked = publicSend && (!command.ready || draftState.storageError || incompatibleMaterials || incompleteSelection || !!thinkingProblem);
  const blocked = (!publicSend && assistantUnavailable) || executionBusy || historyUnavailable || publicBlocked || draftBlocked ||
    toolChoiceInvalid || toolModelUnsupported || !config || !!configurationUnavailable || !writable || dirty || conversation.state !== 'ACTIVE' ||
    chat.budgetLoading || !!chat.budgetError || !available;
  const regenerationBlocked = publicBlocked || (!publicSend && assistantUnavailable) || executionBusy ||
    historyUnavailable || !!configurationUnavailable || !writable || dirty || conversation.state !== 'ACTIVE';
  const tooLarge = !!option && new TextEncoder().encode(draft.trim()).length > option.limits.maxInputBytes;
  const materialsSnapshot = JSON.stringify(materials);
  const modelSnapshot = JSON.stringify(config);
  const autoSelected = materials.some(item => item.selection.rangeRef === '@auto-classified-v1');
  const onDraftSources = presentation?.onDraftSources;
  const canApplyTrial = publicSend && !materialsUnavailable && !originalPublicSend && !command.busy && !executionBusy;
  const syncQuestion = useRef<(text: string, expected: string) => boolean>(() => false);
  syncQuestion.current = (text, expected) => {
    if (!canApplyTrial || draft !== expected || !draftState.isCurrent(currentChoices.revision)) return false;
    changeDraft(text);
    return true;
  };
  const applyTrial = useRef<(original: ComposerMaterial, selection: ComposerMaterial['selection']) => boolean>(() => false);
  applyTrial.current = (original, selection) => {
    const key = JSON.stringify(original.selection);
    if (!canApplyTrial || !materials.some(item => JSON.stringify(item.selection) === key)) return false;
    if (!updateMaterials(materials.map(item => JSON.stringify(item.selection) === key ? {
      ...item,
      selection
    } : item))) return false;
    if (selection.rangeRef === '@auto-classified-v1' && selection.credential) {
      appliedClassification.current = {original, credential: selection.credential, question: draft.trim()};
    }
    return true;
  };

  useEffect(() => {
    onDraftSources?.({
      conversationId, items: JSON.parse(materialsSnapshot), preparing: command.sending && !command.draftPreview,
      awaitingReceipt: originalPublicSend && !command.sending, preview: command.draftPreview,
      question: draft, canApplyTrial, onApplyTrial: (original, selection) => applyTrial.current(original, selection),
      onSyncQuestion: canApplyTrial ? (text, expected) => syncQuestion.current(text, expected) : undefined,
      draftRevision: currentChoices.revision, model: JSON.parse(modelSnapshot) ?? undefined, autoSelected,
    });
  }, [onDraftSources, conversationId, materialsSnapshot, command.sending, command.draftPreview, originalPublicSend, draft, canApplyTrial,
    currentChoices.revision, modelSnapshot, autoSelected]);

  useEffect(() => {
    onInteraction({
      pending: originalPublicSend || toolPending || toolCommand.busy || !!toolCommand.stop || pending || !!chat.pendingStop || chat.submitting || chat.stopping,
      active: runBusy || chat.activeIds.length > 0,
      unsafeToLeave: command.storageError || (chat.recoveryBlocked && !chat.recoveryIsolated) || toolCommand.storageError || unsafeReconciliation || unsafeManagedReconciliation || (!!chat.storageWarning && (pending || !!chat.pendingStop))
    });
  }, [originalPublicSend, command.storageError, pending, chat.pendingStop, chat.submitting, chat.stopping, chat.activeIds.length, chat.storageWarning, unsafeReconciliation, unsafeManagedReconciliation, toolPending, toolCommand.busy, toolCommand.stop, toolCommand.storageError, runBusy, chat.recoveryBlocked, chat.recoveryIsolated]);

  const allTurns = useMemo(() => located.active ? located.turns
    : [...new Map([...olderTurns, ...chat.turns].map(turn => [turn.turnId, turn])).values()].sort((a, b) => a.sequence - b.sequence),
    [located.active, located.turns, olderTurns, chat.turns]);
  const historyDocuments = useHistoryDocuments(context, conversationId, publicSend, allTurns.map(turn => turn.turnId));
  const showExamples = writable && chat.historyLoaded && !chat.historyError && !located.active &&
    chat.total === 0 && allTurns.length === 0 && !pending && !originalPublicSend && !toolPending &&
    !chat.submitting && !chat.recoveryBlocked && !chat.invocationId && !chat.executionState?.activeExecution &&
    !chat.activeIds.length && !acceptedRun && !toolCommand.saved?.acceptedId;
  const visibleViews = located.active ? located.views : chat.invocations;
  const imagePreviewOpen = !!imagePreview;
  const previewGroups = useMemo(() => imagePreviewOpen ? allTurns.flatMap(turn => {
    const groups: ChatImageGroup[] = [];
    const artifacts = turn.userMessage.content.flatMap(part =>
      'modality' in part && part.modality === 'IMAGE' ? [part.reference] : []);
    if (artifacts.length) groups.push({
      turnId: turn.turnId, source: 'message', versions: [{id: turn.userMessage.messageId, artifacts}],
    });
    const versions = successfulImageVersions(turn, visibleViews);
    if (versions.length) groups.push({turnId: turn.turnId, source: 'generated', versions});
    return groups;
  }) : [], [allTurns, imagePreviewOpen, visibleViews]);

  function replyMode(id: string | undefined, active: boolean) {
    if (!active || located.active) return 'complete';
    if (id && (chat.pendingStop === id || chat.stopRequested === id)) return 'paused';
    return 'streaming';
  }

  function replyPhase(id: string | undefined, view: InvocationView | undefined, hasResult: boolean): ReplyStreamPhase | undefined {
    const status = view?.status;
    if (status && !isActive(status)) {
      if (status.state === 'SUCCEEDED') {
        if (hasResult) return undefined;
        return !located.active && status.resultAvailable && !view?.error ? 'reading' : 'resultUnavailable';
      }
      if (status.state === 'CANCELLED' || isUserStoppedGeneration(status)) return 'stopped';
      return hasResult ? 'interrupted' : 'previewInterrupted';
    }
    if (located.active) return undefined;
    if (replyMode(id, true) === 'paused') return 'stopping';
    if (chat.pollPaused) return 'paused';
    return view?.streamRecovery ?? 'generating';
  }
  const locatedAnchor = useRef<{ id: string; offset: number } | null>(null);
  const positioned = useRef<string | null>(null);
  const [highlight, setHighlight] = useState<string | null>(null);

  function alignBottom(node: HTMLDivElement) {
    node.scrollTop = node.scrollHeight;
    lastScrollTop.current = node.scrollTop;
  }

  function followLatest() {
    following.current = true;
    anchor.current = null;
    if (scroll.current) alignBottom(scroll.current);
    setShowBottomButton(false);
  }

  function updateBottomButton(node: HTMLDivElement) {
    setShowBottomButton(node.scrollHeight - node.scrollTop - node.clientHeight > 8);
  }

  useEffect(() => {
    const node = scroll.current;
    if (!node) return;
    const owner = node.ownerDocument;
    const onSelection = () => {
      const selection = owner.getSelection();
      if (selection && !selection.isCollapsed && selection.anchorNode && node.contains(selection.anchorNode)) {
        following.current = false;
      }
    };
    owner.addEventListener('selectionchange', onSelection);
    return () => owner.removeEventListener('selectionchange', onSelection);
  }, []);

  function captureLocatedAnchor() {
    const node = scroll.current;
    if (!node) return;
    const top = node.getBoundingClientRect().top;
    const turn = [...node.querySelectorAll<HTMLElement>('[data-turn-id]')].find(value => value.getBoundingClientRect().bottom > top);
    if (turn) {
      locatedAnchor.current = {id: turn.dataset.turnId!, offset: turn.getBoundingClientRect().top - top};
      located.anchor(turn.dataset.turnId!);
    }
  }

  useLayoutEffect(() => {
    const node = scroll.current;
    if (!node || !located.active || !location) return;
    following.current = false;
    if (positioned.current !== location.id) {
      const target = [...node.querySelectorAll<HTMLElement>('[data-message-id]')].find(value => value.dataset.messageId === location.messageId);
      if (target) {
        node.scrollTop += target.getBoundingClientRect().top - node.getBoundingClientRect().top - 20;
        positioned.current = location.id;
        setHighlight(location.messageId);
        captureLocatedAnchor();
      }
    } else if (locatedAnchor.current) {
      const saved = locatedAnchor.current;
      const turn = [...node.querySelectorAll<HTMLElement>('[data-turn-id]')].find(value => value.dataset.turnId === saved.id);
      if (turn) node.scrollTop += turn.getBoundingClientRect().top - node.getBoundingClientRect().top - saved.offset;
    }
  }, [location?.id, located.revision, located.active, runContentRevision]);

  useEffect(() => {
    if (!highlight) return;
    const timer = setTimeout(() => setHighlight(null), 2400);
    return () => clearTimeout(timer);
  }, [highlight, location?.id]);
  const wasLocated = useRef(located.active);

  useEffect(() => {
    if (wasLocated.current && !located.active) {
      following.current = true;
      positioned.current = null;
      setHighlight(null);
      void chat.loadHistory();
    }
    wasLocated.current = located.active;
  }, [located.active]);

  useEffect(() => {
    if (lastVersion.current !== conversation.version) {
      lastVersion.current = conversation.version;
      setOlderCache({version: conversation.version, turns: []});
      anchor.current = null;
    }
  }, [conversation.version]);

  useLayoutEffect(() => {
    const node = scroll.current;
    if (!node) return;
    if (located.active) {
      setShowBottomButton(false);
      return;
    }
    if (anchor.current && !chat.historyLoading) {
      node.scrollTop = anchor.current.top + node.scrollHeight - anchor.current.height;
      lastScrollTop.current = node.scrollTop;
      anchor.current = null;
    } else if (following.current) {
      alignBottom(node);
    }
    updateBottomButton(node);
  }, [chat.turns, chat.invocations, chat.historyLoading, runStates, runContentRevision, located.active]);

  // Markdown 后续排版、图片加载及可视区域伸缩也会改变底部，合并到下一帧校准。
  useLayoutEffect(() => {
    const node = scroll.current, content = messageContent.current;
    if (!node || !content || located.active) return;
    let frame: number | null = null;
    const observer = new ResizeObserver(() => {
      if (frame !== null) return;
      frame = requestAnimationFrame(() => {
        frame = null;
        if (node.clientHeight <= 0 || anchor.current) return;
        if (following.current) alignBottom(node);
        updateBottomButton(node);
      });
    });
    observer.observe(node);
    observer.observe(content);
    return () => {
      observer.disconnect();
      if (frame !== null) cancelAnimationFrame(frame);
    };
  }, [located.active]);

  const error = (failure: unknown, retry?: () => void) => failure ?
    <Alert type="error" title={failure instanceof AiApiError ? failure.message : '读取失败，请重试。'}
           action={retry && <Button onClick={retry}>重试</Button>}/> : null;
  const hasPendingFees = pendingFees.budgetRef === config?.budgetRef && pendingFees.count > 0;
  const recoveryStatus = '上一条消息的发送结果待确认。';
  const toolBudgetStatus = '请选择工具并填写模型及工具所需币种的本次费用上限。';
  const configurationStatus = dirty ? presentation?.configurationPendingMessage || '请完成配置后再发送。'
    : !config ? '请选择模型和兼容预算。' : '';
  const reason = !writable ? '此空间当前只读，不能创建新调用。' : chat.recoveryBlocked ? t('recovery.damaged')
    : sendAwaitingConfirmation ? recoveryStatus
      : configurationUnavailable ? configurationUnavailable
      : draftState.storageError && publicSend ? '草稿保存失败，请检查浏览器存储。'
        : incompleteSelection ? '请选择本轮指定的助手或工具。'
          : publicSend && !command.ready ? '正在核对会话配置与原发送。'
            : publicSend && located.active ? '返回最新聊天后可发送新消息。'
                : incompatibleMaterials ? materialsConflictReason
    : pending || toolPending ? t('recovery.confirmOriginal')
      : chat.executionLoading || chat.executionError || !chat.executionState ? t('recovery.occupancyUnknown')
        : chat.executionState.activeExecution || chat.activeIds.length || runBusy ? t('recovery.busy')
                        : configurationStatus ? configurationStatus
                          : toolModelUnsupported ? '当前模型不支持工具调用，请选择支持工具调用的模型，或关闭工具。'
                            : toolChoiceInvalid ? toolBudgetStatus
                              : thinkingProblem ? thinkingProblem
                : chat.historyLoading ? '正在恢复历史…' : chat.historyError ? '历史读取失败，请刷新状态。'
                  : chat.budgetLoading ? '正在刷新预算…' : chat.budgetError ? '预算读取失败，请刷新状态。'
                    : !available ? hasPendingFees ? t('recovery.insufficientWithPending')
                      : chat.budget && hasAvailableBudget(chat.budget.held) ? `${t('recovery.insufficientHeld')} (${chat.budget.held} ${chat.budget.currency})`
                        : '预算余额未知或不足，请刷新预算。' : '';

  // Normal refresh progress is already shown in the history toolbar/list. Do not
  // display it in the composer on every polling cycle.
  const transientReason = reason === '正在恢复历史…' || reason === '正在刷新预算…' ||
    reason === t('recovery.busy') ||
    (reason === t('recovery.occupancyUnknown') && !chat.executionError && (chat.executionLoading || !chat.executionState)) ||
    (reason === '正在核对会话配置与原发送。' && !command.problem && !command.storageError);
  const statusReason = tooLarge ? '本轮文本超过模型输入字节上限。' : transientReason ? '' : reason;
  const primaryStatus = chat.recoveryBlocked ? t('recovery.damaged') : sendAwaitingConfirmation ? recoveryStatus :
    command.available && command.storageError ? '原发送记录无法安全读写。请检查浏览器存储。' : statusReason;
  const mediaStatus = chat.recoveryBlocked || sendAwaitingConfirmation || command.storageError ? primaryStatus
    : !mediaBudget ? '生图模型尚未就绪，请核对使用条件。' : '';
  const failedAttachment = images.items.find(item => (item.removal || item.draft?.state !== 'READY') && chatFileState(item)?.tone === 'error');
  const attachmentFailure = failedAttachment && `${failedAttachment.name} · ${chatFileState(failedAttachment)?.label}。`;
  const attachmentStatus = attachmentFailure || (imageBlocked ? !option?.imageInputSupported && config ? '请切回带「读图」标签的模型，或移除图片。'
      : imageUnavailable ?? (imageCount > 4 ? '本轮最多使用 4 张图片。' : '等待图片就绪。')
    : documentBlocked ? documentUnavailable ?? '等待文档就绪。' : '');
  const composerStatus = imageMode ? mediaStatus : primaryStatus || attachmentStatus;
  const statusItems = [
    imageMode ? mediaStatus : statusReason,
    attachmentFailure,
    command.available && command.storageError && '原发送记录无法安全读写。请检查浏览器存储。',
    command.available && command.problem,
    command.available && command.lastReceipt?.state === 'NOT_ACCEPTED' && '已确认原消息未受理，草稿仍可编辑。',
    command.available && sendAwaitingConfirmation && recoveryStatus,
    publicSend && draftState.storageError && '草稿暂时无法保存，请检查浏览器存储。',
    toolCommand.storageError && '工具聊天恢复记录无法安全保存或读取。',
    toolCommand.error != null && '工具聊天请求未能确认。',
    toolPending && '工具聊天提交待确认。',
    !!toolCommand.stop && '工具聊天停止请求待确认。',
    notice,
    settingsNotice,
    chat.recoveryBlocked && t('recovery.damaged'),
    chat.storageWarning,
    !!chat.submitError && '提交请求失败，请查看详情。',
    !!chat.stopError && '停止请求失败，请查看详情。',
    !!chat.pendingStop && '原停止请求待确认。',
    !!chat.pollError && '执行状态读取失败，请查看详情。',
    chat.pollPaused && '执行观察已暂停。',
    pending && t('recovery.confirmOriginal'),
    chat.historyError && '历史读取失败，请刷新状态。',
    !imageMode && chat.budgetError && '预算读取失败，请刷新状态。',
    !imageMode && incompleteSelection && '请选择本轮指定的助手或工具。',
    !imageMode && incompatibleMaterials && materialsConflictReason,
    !imageMode && toolModelUnsupported && '当前模型不支持工具调用，请选择支持工具调用的模型，或关闭工具。',
    !imageMode && toolChoiceInvalid && toolBudgetStatus,
    !imageMode && thinkingProblem,
    !imageMode && tooLarge && '本轮文本超过模型输入字节上限。',
  ].filter((value): value is string => typeof value === 'string' && !!value);
  const displayedStatus = composerStatus || statusItems[0] || '';
  const openConfiguration = presentation?.onOpenConfiguration;
  const showConfigurationAction = writable && !!displayedStatus && openConfiguration &&
    (displayedStatus === configurationStatus || displayedStatus === configurationUnavailable);
  const hasStatusDetails = Boolean(
    command.available && (command.storageError ||
      (command.problem && (!command.ready || (writable && effectiveTools.length > 0 && command.correction))) ||
      command.lastReceipt?.state === 'NOT_ACCEPTED' || ((command.pending || command.unregistered) && !command.busy)) ||
    publicSend && draftState.storageError || toolCommand.storageError || toolCommand.error != null ||
    toolPending || toolCommand.stop || settingsNotice || chat.recoveryBlocked || chat.submitError || chat.stopError ||
    chat.pendingStop || chat.pollError || chat.pollPaused || pending
  );

  const currentId = chat.invocationId;
  const current = currentId ? chat.invocations[currentId] : undefined;
  const currentResult = current?.result?.kind === 'GENERATION' ? current.result.result.value : undefined;
  const currentText = currentResult ? currentResult.outputs.map(messageText).join('\n\n') : current?.streamText ?? '';
  const showUnlistedReply = !located.active && !!currentId && (!!currentText || current?.status?.thinkingEnabled === true) &&
    !allTurns.some(turn => turn.invocationIds.includes(currentId));
  const showEmptyHistory = !presentation?.hasHistoryPrefix && !located.active && chat.historyLoaded && !chat.historyLoading && !chat.historyError &&
    !allTurns.length && !showUnlistedReply && !acceptedRun && !toolCommand.saved?.acceptedId;

  return <Flex component="section" vertical className="ai-chat tiny-scrollbar-scope" aria-label="聊天内容">
    {confirmationContext}
    {located.active && <Alert type="info" title="正在浏览定位的历史消息" action={<Button onClick={() => {
      located.dismiss();
      onReturnLatest?.();
    }}>返回最新聊天</Button>}/>}

    <Flex vertical className="ai-history-panel">
      <Flex align="flex-start" gap={8} className={`ai-chat-tools${toolsExpanded ? '' : ' is-collapsed'}`}
            role="toolbar" aria-label="聊天操作">
        <Button type="text" aria-label={toolsExpanded ? '收起聊天操作' : '展开聊天操作'}
                title={toolsExpanded ? '收起聊天操作' : '展开聊天操作'} aria-expanded={toolsExpanded}
                icon={toolsExpanded ? <MenuFoldOutlined/> : <MenuUnfoldOutlined/>}
                onClick={() => setToolsExpanded(value => !value)}/>
        {toolsExpanded && <Flex align="center" gap={8} wrap className="ai-chat-tools-actions">
          <Button disabled={located.active ? located.loading : chat.historyLoading} onClick={() => {
        if (located.active) {
          captureLocatedAnchor();
          void located.rebuild();
          return;
        }
        setOlderCache({version: conversation.version, turns: []});
        void chat.loadHistory();
      }}>刷新历史</Button>
          <Button disabled={chat.executionLoading} onClick={chat.resume}>{t('recovery.refresh')}</Button>
      <Button onClick={() => setFees(true)}>查看费用</Button>
      <Typography.Text>{chat.budget ? `可用余额 ${chat.budget.available} ${chat.budget.currency}` : '可用余额待查询'}</Typography.Text>
        </Flex>}
        {toolsExpanded && toolbarEnd && <div className="ai-chat-tools-end">{toolbarEnd}</div>}
    </Flex>

    {/* 消息记录列表 */}
    <Flex vertical ref={scroll} className="ai-messages" aria-label="消息历史" onScroll={() => {
      const node = scroll.current!;
      if (node.clientHeight <= 0) return;
      const bottom = Math.max(0, node.scrollHeight - node.clientHeight);
      const movement = node.scrollTop - Math.min(lastScrollTop.current, bottom);
      lastScrollTop.current = node.scrollTop;
      if (located.active) {
        following.current = false;
        setShowBottomButton(false);
        captureLocatedAnchor();
        return;
      }
      const atBottom = bottom - node.scrollTop <= 8;
      // 浏览器可能随内容高度变化将滚动位置向下挪动，自动跟随应继续生效。
      if (movement < -1) following.current = atBottom;
      else if (movement > 1 && atBottom) following.current = true;
      updateBottomButton(node);
    }}>
      <Flex vertical ref={messageContent} className={`ai-message-content${showEmptyHistory ? ' is-empty' : ''}`}>
      {located.active && located.before && <Button loading={located.loading} onClick={() => {
        captureLocatedAnchor();
        void located.load('before');
      }}>加载定位历史的较早消息</Button>}
      {located.active && error(located.error, () => {
        captureLocatedAnchor();
        void located.rebuild();
      })}
      {!located.active && chat.page > 1 && <Button disabled={chat.historyLoading} onClick={() => {
        setOlderCache({version: conversation.version, turns: allTurns.slice(0, 90)});
        if (scroll.current) anchor.current = {height: scroll.current.scrollHeight, top: scroll.current.scrollTop};
        following.current = false;
        void chat.loadHistory(chat.page - 1);
      }}>加载较早消息</Button>}
      {!located.active && error(chat.historyError, () => void chat.loadHistory())}
      {(located.active ? located.loading : chat.historyLoading) &&
        <Flex align="center" gap={8} role="status" className="ai-loading">
          <Spin size="small"/><Typography.Text>正在读取历史…</Typography.Text>
        </Flex>}
        {presentation?.historyPrefix}
        {showEmptyHistory && <Empty description="开始你的第一个问题"/>}
      {allTurns.map(turn => {
        const candidates = turnCandidates(turn);
        const latestCandidate = candidates.at(-1);
        const latestRun = latestCandidate?.kind === 'TOOL_CHAT_RUN' ? latestCandidate : null;
        const selected = turn.selectedCandidate ?? candidates.find(c => c.executionId === turn.selectedInvocationId) ?? latestCandidate;
        const viewedKey = viewed[turn.turnId] ?? (located.active && located.viewed[turn.turnId] ? `INVOCATION:${located.viewed[turn.turnId]}` : undefined);
        const latestStatus = latestCandidate?.kind === 'INVOCATION' ? visibleViews[latestCandidate.executionId]?.status : undefined;
        const mediaVersions = successfulImageVersions(turn, visibleViews);
        const latestImageVersion = mediaVersions.at(-1);
        const mediaTurn = latestStatus?.kind === 'MEDIA' || !!latestImageVersion
          || (selected?.kind === 'INVOCATION' && visibleViews[selected.executionId]?.status?.kind === 'MEDIA');
        const activeCandidate = latestRun && !runTerminal(runStates[latestRun.executionId]?.status?.state ?? 'ACCEPTED')
          ? latestRun : latestStatus && (isActive(latestStatus) || mediaTurn) ? latestCandidate : selected;
        const candidate = candidates.find(c => candidateKey(c) === viewedKey || c.executionId === viewedKey)
          ?? (located.active && location?.turnId === turn.turnId && location.candidate ? location.candidate : activeCandidate);
        const runCandidate = candidate?.kind === 'TOOL_CHAT_RUN' ? candidate : null;
        const latestId = turn.invocationIds.at(-1);
        const latest = latestId ? visibleViews[latestId]?.status : undefined;
        const id = (located.active ? located.viewed[turn.turnId] : candidate?.kind === 'INVOCATION' ? candidate.executionId : undefined) ?? (latest && isActive(latest) ? latestId : turn.selectedInvocationId ?? latestId);
        const invocation = id ? visibleViews[id] : undefined;
        const result = invocation?.result?.kind === 'GENERATION' ? invocation.result.result.value : null;
        const mediaArtifacts = latestImageVersion?.artifacts ?? [];
        const mediaTerminal = invocation?.status?.kind === 'MEDIA' && !isActive(invocation.status);
        const text = result ? result.outputs.map(messageText).join('\n\n') : invocation?.streamText ?? '';
        const thinkingUsedOutputLimit = invocation?.status?.thinkingEnabled === true && result?.finishReason === 'LENGTH'
          && result.model.providerId === 'qwen' && result.model.modelId === 'qwen4-max' && !text.trim();
        const failureMessage = thinkingUsedOutputLimit ? null : generationFailure(invocation?.status, result);
        const answeredAt = invocation?.status?.acceptedAt;
        const detailsExpanded = !!expandedDetails[turn.turnId];
        const detailsLabel = detailsExpanded ? '收起执行详情' : '展开执行详情';
        const detailsId = `ai-execution-${turn.turnId}`;
        const previewKey = candidate ? `${candidate.kind}:${candidate.executionId}` : '';
        const materialsKey = presentation?.historicalArticleMaterials ? turn.turnId : previewKey;
        const materialsLabel = presentation?.historicalArticleMaterials ? '查看资料' : '查看回答来源与可用操作';
        const runComplete = !!runCandidate && runStates[runCandidate.executionId]?.status?.state === 'SUCCEEDED';
        const answerComplete = candidate?.kind === 'INVOCATION' && candidate.executionId === id
          && result?.complete && invocation?.status?.state === 'SUCCEEDED';
        const preview = command.previews[previewKey];
        const regenerate = turn.userMessage.content.every(part => 'text' in part) && !located.active && turn.sequence === chat.total && latest?.kind === 'GENERATION' && !isActive(latest) && latest.blocksConversation === false;
        const selectedView = selected?.kind === 'INVOCATION' ? visibleViews[selected.executionId] : undefined;
        const adopted = selectedView?.status?.state === 'SUCCEEDED' && selectedView.result?.kind === 'GENERATION' && selectedView.result.result.value.complete;
        const skippedTurn = selectedView?.status && !isActive(selectedView.status) && selectedView.status.state !== 'SUCCEEDED' && selectedView.status.blocksConversation === false;
        const skippedCandidate = invocation?.status && !isActive(invocation.status) && invocation.status.state !== 'SUCCEEDED' && invocation.status.blocksConversation === false;
        const plainQuestion = candidates.every(candidate => candidate.kind === 'INVOCATION') && turn.userMessage.content.every(part => 'text' in part)
          && turn.userMessage.toolCalls.length === 0 && !turn.userMessage.toolCallId
          && !!invocation?.status && invocation.status.kind === 'GENERATION';
        const waitingForReply = !invocation?.status ? chat.historyLoading : isActive(invocation.status);
        const canUseGeneratedImage = publicSend && writable && !located.active;
        function openImageVersion(artifact: ChatImageArtifact, use = false) {
          if (!latestImageVersion) return;
          const selection = selectChatImage({turnId: turn.turnId, source: 'generated', versions: mediaVersions}, latestImageVersion, artifact);
          if (use) useGeneratedImage(artifact, selection);
          else openChatImage(selection);
        }
        const regenerateImageAction = publicSend && mediaTerminal && id && turn.sequence === chat.total && !located.active &&
          <Button type="link" size="small"
                  disabled={!writable || !!mediaId || command.busy || !command.ready || originalPublicSend}
                  onClick={() => {
                    const version = chat.executionState?.version;
                    if (version === undefined) {
                      return;
                    }
                    void command.start({
                        mode: 'REGENERATE',
                        conversationId,
                        conversationVersion: version,
                        originalInvocationId: id
                      },
                      currentChoices.revision, async plan => await confirmation.confirm({
                        title: '确认重新生图',
                        content: <>
                          <p>原提示词和模型保持一致，新生成费用上限 {plan.fees.map(fee => `${fee.amount} ${fee.currency}`).join('、')}。</p>
                          {invocation?.status?.state === 'UNKNOWN' &&
                            <p>原调用结果和费用尚待核对，新生成可能再次收费。</p>}</>,
                        okText: '确认重新生图', cancelText: '返回', focusable: {autoFocusButton: 'cancel'},
                      }));
                  }}>重新生图</Button>;

        return <Flex component="article" vertical className="ai-turn" key={turn.turnId} data-turn-id={turn.turnId}>
          <MessageRow role="user">
            <Flex vertical
                  className={`ai-user${highlight === turn.userMessage.messageId ? ' is-search-target' : ''}`}
                  data-message-id={turn.userMessage.messageId}>
              {turn.userMessage.content.map((part, index) => 'text' in part
                ? <Typography.Paragraph key={`text-${index}`}>{part.text}</Typography.Paragraph>
                : part.modality === 'IMAGE' ?
                  <HistoricalChatImage key={`${part.reference.artifactId}:${part.reference.version}`}
                                       target={{scope: context.scope, conversationId}} id={part.reference.artifactId}
                                       version={part.reference.version}
                                       mediaType={part.reference.mediaType} cache={chatImages}
                                       onPreview={() => openChatImage({
                                         turnId: turn.turnId, source: 'message', versionId: turn.userMessage.messageId,
                                         artifactId: part.reference.artifactId, artifactVersion: part.reference.version,
                                       })}/> : null)}
              {historyDocuments.filter(link => link.turnId === turn.turnId).map(link =>
                <DocumentDownload key={link.artifactId} context={context} conversationId={conversationId} link={link}/>)}
            </Flex>
          </MessageRow>
          <MessageRow role="assistant">
          <Flex vertical className="ai-answer">
            <Flex align="center" gap={8} wrap className="ai-answer-heading"><Typography.Text
              strong>助手</Typography.Text>
              {invocation?.status &&
                <Tag>{t(isUserStoppedGeneration(invocation.status) ? 'stoppedGeneration' : `execution.${invocation.status.state}`)}</Tag>}
              {result && !result.complete && <Tag color="orange">部分回复</Tag>}
              {!mediaTurn && candidates.length > 1 && <Select aria-label={`浏览第 ${turn.sequence} 轮候选回复`}
                                                value={candidate ? candidateKey(candidate) : id}
                                                options={candidates.map((candidate, index) => ({
                                                  value: candidateKey(candidate),
                                                  label: `回复 ${index + 1}${candidate.executionId === selected?.executionId && adopted ? ' · 后续上下文采用' : ''}`
                                                        }))} onChange={candidate => {
                if (located.active) {
                  const chosen = candidates.find(c => candidateKey(c) === candidate);
                  if (chosen?.kind === 'INVOCATION') void located.choose(turn.turnId, chosen.executionId);
                  else setViewed(previous => ({...previous, [turn.turnId]: candidate}));
                  return;
                }
                setViewed(previous => ({...previous, [turn.turnId]: candidate}));
                const chosen = candidates.find(c => candidateKey(c) === candidate);
                if (chosen?.kind === 'INVOCATION') void chat.inspectCandidate(chosen.executionId);
              }}/>}
            </Flex>
            {runCandidate ? <>
              {renderRun(runCandidate.executionId, !located.active && turn.sequence === chat.total, turn.turnId)}
              <Flex align="center" gap={4}>
                {preview && <Tooltip title="预检详情"><Button type="text" size="small" aria-label="预检详情"
                                                              aria-expanded={!!expandedPreviews[previewKey]}
                                                              icon={<InfoCircleOutlined/>}
                                                              onClick={() => setExpandedPreviews(previous => ({
                                                                ...previous,
                                                                [previewKey]: !previous[previewKey]
                                                              }))}/></Tooltip>}
                {(presentation?.historicalArticleMaterials || publicSend && runComplete) &&
                  <Tooltip title={materialsLabel}>
                    <Button type="text" size="small" aria-label={materialsLabel}
                            aria-expanded={!!expandedEvidence[materialsKey]} icon={<FileSearchOutlined/>}
                            onClick={() => setExpandedEvidence(previous => ({
                              ...previous,
                              [materialsKey]: !previous[materialsKey]
                            }))}/>
                  </Tooltip>}
                {presentation?.onOpenSources && runComplete &&
                  <Button type="link" size="small" onClick={() => presentation.onOpenSources?.({
                    candidate: {conversationId, turnId: turn.turnId, candidate: runCandidate}, preview,
                  })}>在资料侧栏查看</Button>}
              </Flex>
              {preview && expandedPreviews[previewKey] &&
                <ChatPreflightDetails effective={preview} directory={directory}/>}
              {expandedEvidence[materialsKey] && renderEvidence(turn.turnId, runCandidate, true, runComplete)}
            </> : <>
              {failureMessage && invocation?.status?.kind !== 'MEDIA' &&
                <Alert type="warning" showIcon title={failureMessage}/>}
              {id && invocation?.status?.thinkingEnabled && renderThinking(id, isActive(invocation.status), !!text)}
              {mediaArtifacts.length ? mediaArtifacts.map((artifact, index) => <div key={`${artifact.artifactId}:${artifact.version}`}>
                  <HistoricalChatImage target={{scope: context.scope, conversationId}} id={artifact.artifactId}
                                       version={artifact.version} mediaType={artifact.mediaType} cache={chatImages}
                                       onPreview={() => openImageVersion(artifact)}/>
                  {(canUseGeneratedImage || index === 0 && (regenerateImageAction || mediaVersions.length > 1)) &&
                    <Flex align="center" gap={4} wrap>
                    {canUseGeneratedImage && <Button type="link" size="small" disabled={images.items.length >= 4}
                            onClick={() => openImageVersion(artifact, true)}>
                      {artifact.byteSize > 8 * 1024 * 1024 ? '转换后用于下一轮' : '用于下一轮提问'}
                    </Button>}
                    {index === 0 && regenerateImageAction}
                    {index === 0 && mediaVersions.length > 1 &&
                      <Button type="link" size="small" onClick={() => openImageVersion(artifact)}>
                        查看 {mediaVersions.length} 个版本
                      </Button>}
                  </Flex>}
                </div>)
                : invocation?.status?.kind === 'MEDIA' ?
                  <Flex align="center" gap={8} className="ai-reply-placeholder" role="status">
                    {!mediaTerminal && !(id === mediaId && chat.executionState?.activeMediaStage === 'WAITING_DOWNLOAD_POLICY') && <Spin size="small" aria-hidden="true"/>}
                    <Typography.Text>{invocation.status.state === 'UNKNOWN'
                      ? '生成结果和费用待核对' : mediaFailureText(invocation.status.error?.code)
                        ?? (invocation.status.state === 'TIMED_OUT' ? '排队超时，未发送至供应商'
                          : mediaTerminal ? '图片暂不可用' : id === mediaId ? mediaProgressText(chat.executionState) : '图片生成中')}
                    </Typography.Text>
                  </Flex>
                  : result || text ? <ChatMarkdownCitations
                      scope={context.scope} sources={result?.sources} text={result ? text : ''}
                      candidate={result && candidate?.kind === 'INVOCATION' && candidate.executionId === id
                        ? {conversationId, turnId: turn.turnId, candidate} : undefined}>
                      {result ? result.outputs.map((message, index) => <div key={index === 0 ? id : message.messageId}
                                                                            data-message-id={message.messageId}
                                                                            className={highlight === message.messageId ? 'is-search-target' : undefined}>
                        <StreamingMarkdownText text={messageText(message)} mode="complete" invocationId={id}/>
                      </div>) : <div key={id}><StreamingMarkdownText text={text}
                                                                     mode={replyMode(id, !invocation?.status || isActive(invocation.status))}
                                                                     invocationId={id}
                                                                     displayed={id === chat.invocationId ? displayedCurrentReply : undefined}/>
                      </div>}
                    </ChatMarkdownCitations> :
              <Flex align="center" gap={8} className="ai-reply-placeholder"
                    role={waitingForReply ? 'status' : undefined}>
                {waitingForReply && <Spin size="small"/>}
                <Typography.Text>{!invocation?.status && chat.historyLoading ? '正在读取回复…' : waitingForReply ? '等待模型回复…' : '暂无可用回复'}</Typography.Text>
              </Flex>}
              {thinkingUsedOutputLimit && <Typography.Paragraph type="warning" role="status">
                {t('recovery.qwenThinkingOutputLimit')}
              </Typography.Paragraph>}
              {!mediaArtifacts.length && regenerateImageAction}
              {!!mediaArtifacts.length && latestStatus?.kind === 'MEDIA' && latestImageVersion?.id !== latestStatus.invocationId &&
                (isActive(latestStatus)
                  ? <Flex align="center" gap={8} role="status"><Spin size="small" aria-hidden="true"/>正在生成新版本</Flex>
                  : latestStatus.state === 'UNKNOWN'
                    ? <Typography.Text role="status">新版本结果和费用待核对</Typography.Text>
                    : latestStatus.state !== 'SUCCEEDED' &&
                      <Typography.Text role="status">新版本生成未完成，仍显示上一张成功图片</Typography.Text>)}
              {text && invocation?.status?.kind !== 'MEDIA' &&
                <ReplyStreamStatus key={id} phase={replyPhase(id, invocation, !!result)} text={text}
                                   receivedAt={invocation?.streamReceivedAt}/>}
              {!failureMessage && invocation?.status?.state === 'UNKNOWN' && invocation.status.blocksConversation === false &&
                <Typography.Paragraph role="status">
                  {t('recovery.unknown')}{!blocked && ` ${t('recovery.canContinue')}`}
                </Typography.Paragraph>}
              {skippedTurn ? <Typography.Paragraph>{t('recovery.turnSkipped')}</Typography.Paragraph>
                : skippedCandidate && <Typography.Paragraph>{t('recovery.candidateSkipped')}</Typography.Paragraph>}
            {error(invocation?.error, () => id && void chat.inspectCandidate(id))}
              <Flex align="center" gap={12} className="ai-answer-actions">
                <Flex align="center" gap={4} className="ai-answer-action-icons">
                  {presentation?.answerAction && candidate?.kind === 'INVOCATION' && candidate.executionId === id
                    && result?.complete && invocation?.status?.state === 'SUCCEEDED' && writable && !located.active &&
                    <Tooltip title={presentation.answerAction.label}>
                      <Button type="text" size="small" aria-label={presentation.answerAction.label}
                              icon={<FileAddOutlined/>}
                              disabled={originalPublicSend || chat.submitting}
                              onClick={() => presentation.answerAction?.onClick({
                                  conversationId,
                                  turnId: turn.turnId,
                                  candidate
                                },
                                messageText(turn.userMessage))}/>
                    </Tooltip>}
                  {text && <ChatCopyButton text={text} label="复制回答" icon={<CopyOutlined/>}/>}
                  {plainQuestion && <Tooltip title={t('recovery.copyQuestion')}>
                    <Button type="text" size="small" aria-label={t('recovery.copyQuestion')} icon={<FormOutlined/>}
                            onClick={() => copyQuestion(messageText(turn.userMessage))}/></Tooltip>}
                  {regenerate && <Tooltip title="重新生成">
                    <Button type="text" size="small" aria-label="重新生成" icon={<ReloadOutlined/>}
                            disabled={regenerationBlocked}
                            onClick={() => {
                              followLatest();
                setViewed(previous => {
                  const next = {...previous};
                  delete next[turn.turnId];
                  return next;
                });
                void chat.regenerate(latestId);
                            }}/></Tooltip>}
                  {preview && candidate?.executionId === id &&
                    <Tooltip title="预检详情"><Button type="text" size="small" aria-label="预检详情"
                                                      aria-expanded={!!expandedPreviews[previewKey]}
                                                      icon={<InfoCircleOutlined/>}
                                                      onClick={() => setExpandedPreviews(previous => ({
                                                        ...previous,
                                                        [previewKey]: !previous[previewKey]
                                                      }))}/></Tooltip>}
                  {candidate && (presentation?.historicalArticleMaterials || publicSend && answerComplete) &&
                    <Tooltip title={materialsLabel}><Button type="text" size="small" aria-label={materialsLabel}
                                                            aria-expanded={!!expandedEvidence[materialsKey]}
                                                                    icon={<FileSearchOutlined/>}
                                                                    onClick={() => setExpandedEvidence(previous => ({
                                                                      ...previous,
                                                                      [materialsKey]: !previous[materialsKey]
                                                                    }))}/></Tooltip>}
                  {presentation?.onOpenSources && candidate && answerComplete &&
                    <Button type="link" size="small" onClick={() => presentation.onOpenSources?.({
                      candidate: {conversationId, turnId: turn.turnId, candidate}, preview,
                    })}>在资料侧栏查看</Button>}
                  <Tooltip title={detailsLabel}>
                    <Button type="text" size="small" aria-label={detailsLabel} aria-expanded={detailsExpanded}
                            aria-controls={detailsId} icon={<DownOutlined rotate={detailsExpanded ? 180 : 0}/>}
                            onClick={() => setExpandedDetails(previous => ({
                              ...previous,
                              [turn.turnId]: !previous[turn.turnId]
                            }))}/>
                  </Tooltip>
                </Flex>
                <div className="ai-answer-metadata" aria-label="消息生成信息">
                  <span>输入 {result?.usage.inputTokens ?? '—'} tokens</span>
                  <span>输出 {result?.usage.outputTokens ?? '—'} tokens</span>
                  <span className="ai-answer-model"
                        title={result ? `${result.model.providerId} / ${result.model.modelId}${result.model.revision ? `@${result.model.revision}` : ''}` : '远端模型待返回'}>
                  {result?.model.modelId ?? '模型待返回'}
                </span>
                  {answeredAt && <time dateTime={answeredAt} title={dayjs(answeredAt).format('YYYY-MM-DD HH:mm:ss')}>
                    {dayjs(answeredAt).format('HH:mm')}
                  </time>}
                </div>
              </Flex>
              {preview && candidate?.executionId === id && expandedPreviews[previewKey] &&
                <ChatPreflightDetails effective={preview} directory={directory}/>}
              {expandedEvidence[materialsKey] && candidate && renderEvidence(turn.turnId, candidate, true, !!answerComplete)}
              <div id={detailsId} className="ai-execution-details" hidden={!detailsExpanded}>
                {detailsExpanded && <>
                            <Typography.Paragraph>{t('recovery.copyHelp')}</Typography.Paragraph>
                            <Descriptions column={1} size="small" className="ai-info" items={[
                              {key: 'invocation', label: '调用', children: id ?? '未知'},
                              ...(result ? [
                                {
                                  key: 'tokens',
                                  label: 'Token',
                                  children: `${result.usage.inputTokens ?? '未知'} / ${result.usage.outputTokens ?? '未知'}`
                                },
                                {key: 'finish', label: '结束原因', children: result.finishReason},
                                {
                                  key: 'model',
                                  label: '实际模型',
                                  children: `${result.model.providerId} / ${result.model.modelId}${result.model.revision ? `@${result.model.revision}` : ''}`
                                },
                              ] : []),
                              ...(invocation?.status?.error ? [{
                                key: 'error',
                                label: '错误',
                                children: `${invocation.status.error.code} · ${invocation.status.error.phase} · ${invocation.status.error.correlationId}`
                              }] : []),
                            ]}/></>}
              </div>
            </>}
            {latestRun && latestRun.executionId !== runCandidate?.executionId &&
              <div hidden>{renderRun(latestRun.executionId, false)}</div>}
          </Flex>
          </MessageRow>
        </Flex>;
      })}
      {toolCommand.saved?.acceptedId && !allTurns.some(turn => turnCandidates(turn).some(c => c.kind === 'TOOL_CHAT_RUN' && c.executionId === toolCommand.saved?.acceptedId)) &&
        <MessageRow role="assistant">
          <div className="ai-answer">{renderRun(toolCommand.saved.acceptedId, false)}</div>
        </MessageRow>}
      {runGateIds.filter(id => id !== toolCommand.saved?.acceptedId && !allTurns.some(turn => turnCandidates(turn).some(c => c.kind === 'TOOL_CHAT_RUN' && c.executionId === id))).map(id =>
        <div hidden key={id}>{renderRun(id, false)}</div>)}
      {located.active && located.after && <Button loading={located.loading} onClick={() => {
        captureLocatedAnchor();
        void located.load('after');
      }}>加载定位历史的较晚消息</Button>}
        {showUnlistedReply && currentId &&
        <MessageRow role="assistant"><Flex component="article" vertical className="ai-answer"><Typography.Text
          strong>助手</Typography.Text>
          {current?.status?.thinkingEnabled && renderThinking(currentId, isActive(current.status), !!currentText)}
          {currentText ? <><StreamingMarkdownText key={currentId} text={currentText}
                                                  mode={currentResult ? 'complete' : replyMode(currentId, !current?.status || isActive(current.status))}
                                                       displayed={displayedCurrentReply}
                                                  invocationId={currentId}/>
              <ReplyStreamStatus key={`${currentId}-status`} text={currentText} receivedAt={current?.streamReceivedAt}
                                 phase={replyPhase(currentId, current, !!currentResult)}/>
            </> :
            <Typography.Text role="status" type="secondary">等待模型回复…</Typography.Text>}
        </Flex></MessageRow>}
    </Flex>
    </Flex>
      {!located.active && showBottomButton && <Tooltip title="回到底部">
        <Button className="ai-follow ai-scroll-button" shape="circle" aria-label="回到底部"
                icon={<ArrowDownOutlined style={{fontSize: 14}}/>} onClick={followLatest}/>
      </Tooltip>}
    </Flex>
    {imagePreview && <ChatImagePreview key={imagePreview.id} cache={chatImages} groups={previewGroups}
      initial={imagePreview.initial} docked={imagePreview.docked} selectedImage={selectedImage}
      onClose={() => setImagePreview(undefined)}
      onUse={publicSend && writable && !located.active ? ({artifact, selection}) => useGeneratedImage(artifact, selection) : undefined}
      useDisabled={images.items.length >= 4}/>}
    <ChatComposer inputRef={composer} focusRevision={imagePreview?.docked ? imagePreview.id : undefined} value={draft} onChange={changeDraft} onSend={sendMessage}
                  sendLabel={autoSelected && !command.draftPreview ? '准备资料' : '发送'}
                  placeholder={imageMode ? '描述你想生成的图片' : undefined}
                  initiallyCompact={presentation?.initiallyCompact}
                  blocked={imageMode ? mediaBlocked : blocked || tooLarge || imageBlocked || documentBlocked || (publicSend && !sendConfigurationReady)}
                  hasImageInput={!imageMode && (hasImages || hasDocuments) && !imageBlocked && !documentBlocked}
                  onFiles={publicSend ? files => images.add(files, attachmentRestrictions) : undefined}
                  addAction={publicSend && <ChatAttachmentMenu
                    unavailable={{
                      image: imageUnavailable ?? (images.full ? '本轮最多添加 4 个附件。' : undefined),
                      document: documentUnavailable ?? (images.full ? '本轮最多添加 4 个附件。'
                        : images.documentsFull ? '本轮最多添加 2 个文档。' : undefined),
                    }}
                    onFiles={(files, kind) => images.add(files, attachmentRestrictions, kind)}
                    materialsUnavailable={materialsUnavailable}
                    currentArticle={defaultArticle && {
                      selected: !!articleInTurn,
                      unavailable: materialsUnavailable ?? (materials.length >= 16 ? '最多添加 16 项资料。' : undefined),
                      onAdd: () => updateMaterials([...materials, defaultArticle]),
                    }}
                    renderMaterials={materialPicker && (onClose => materialPicker({
                      materials,
                      onChange: updateMaterials,
                      disabled: !!materialsUnavailable,
                      onClose,
                    }))}/>}
                  busy={chat.submitting || toolCommand.busy || command.busy}
                  reason={composerStatus}
                  statusItems={statusItems} hasStatusDetails={hasStatusDetails}
                  articleContextNotice={!articleContextDismissed && presentation?.articleContextLabel && articleInTurn ? {
                    message: `${presentation.articleContextLabel} · 本轮引用《${articleInTurn.label}》`,
                    onDismiss: () => setArticleContextDismissed(true),
                  } : undefined}
                  statusAction={showConfigurationAction ?
                    <Button type="link" size="small" onClick={openConfiguration}>查看配置</Button> :
                    writable && currentChoices.articleToolResolution === 'skip-article' && displayedStatus === toolBudgetStatus ?
                      <Button type="link" size="small" onClick={showToolSettings}>设置工具预算</Button> :
                    failedAttachment && displayedStatus === attachmentFailure ?
                      <Button type="link" size="small"
                              onClick={() => setAttachmentReview({clientId: failedAttachment.clientId})}>查看附件</Button> :
                    displayedStatus === '历史读取失败，请刷新状态。' ?
                    <Button type="link" size="small" onClick={() => void chat.loadHistory()}>重试</Button> :
                    displayedStatus === '预算读取失败，请刷新状态。' ?
                      <Button type="link" size="small" onClick={() => void chat.loadBudget()}>重试</Button> : undefined}
                  recovery={sendAwaitingConfirmation && <Button type="primary" className="ai-composer-recovery"
                                                                loading={command.checking} disabled={command.busy}
                                                                onClick={() => void command.recover('check')}>
                    {command.checking ? '正在核对…' : '核对发送结果'}</Button>}
                  stop={chat.activeIds.length > 0 &&
                    <Button loading={chat.stopping} disabled={chat.stopping || chat.stopRequested === chat.activeIds[0]}
                            onClick={() => void chat.stop(chat.activeIds[0])}>{chat.stopping || chat.stopRequested === chat.activeIds[0] ? '正在停止…' : '停止生成'}</Button>}
                  beforeInput={<>
                    {(mediaId || imageMode) && <Flex align="center" gap={8} wrap>
                      {selectedMedia && selectedMedia.budgetRefs.length > 1 &&
                        <Select aria-label="生图预算" size="small" value={mediaBudget}
                                onChange={budget => setMediaBudgetChoice({modelKey: modelOptionKey(selectedMedia), budget})}
                                disabled={command.busy || !writable}
                                options={selectedMedia.budgetRefs.map(value => ({value, label: value}))}/>}
                      {mediaId && <Flex align="center" gap={8} role="status">
                        {chat.executionState?.activeMediaStage !== 'REMOTE_RECONCILING'
                          && chat.executionState?.activeMediaStage !== 'WAITING_DOWNLOAD_POLICY' && <Spin size="small" aria-hidden="true"/>}
                        <Typography.Text type="secondary">{chat.executionState?.activeMediaStage === 'WAITING_DOWNLOAD_POLICY'
                          ? '图片已生成，等待平台放行下载' : mediaProgressText(chat.executionState)}</Typography.Text>
                      </Flex>}
                      {mediaId && writable && chat.executionState?.activeMediaStage === 'QUEUED' &&
                        <Button type="link" size="small" onClick={() => {
                          void cancelInvocation({scope: context.scope, invocationId: mediaId}, crypto.randomUUID())
                            .then(() => chat.refreshAfterExternalExecution())
                            .catch(() => setNotice('未能确认取消，请刷新生图状态。'));
                        }}>取消排队</Button>}
                      {imageMode && (hasImages || hasDocuments || currentChoices.materials.length > 0 || currentChoices.rewriteSource)
                        && <Typography.Text type="secondary">清除本轮附件和资料后可生成图片。</Typography.Text>}
                      {imageMode && imagePrompt.length > 800 &&
                        <Typography.Text type="warning">生图提示词最多 800 个字符。</Typography.Text>}
                    </Flex>}
                    {presentation?.composerNotice}
                    <ChatComposerAttachments state={publicSend ? draftState : undefined} images={images}
                                             onOpenDraftSources={presentation?.onOpenSources}
                                             materials={publicSend && defaultArticle ? {
                                               items: materials,
                                               onChange: updateMaterials
                                             } : undefined}
                                             materialsDisabled={!writable} filesDisabled={!writable || !!location}
                                             reviewFile={attachmentReview}
                                             generated={selectedImage && {
                                               id: selectedImage.artifactId,
                                               version: selectedImage.version,
                                               thumbnail: selectedImageContent?.url,
                                               onPreview: () => openChatImage(selectedImage.selection, true),
                                               remove: () => setSelectedImage(undefined)
                                             }}/>
                    {articleInTurn?.hasUnsavedChanges && <Typography.Text type="secondary">
                      本轮引用已保存的正式正文。
                    </Typography.Text>}
                    {articleToolConflict && <Flex wrap gap={6}>
                      <Button size="small" type="link" disabled={!writable || command.busy || sendAwaitingConfirmation}
                              onClick={() => draftState.patch({articleToolResolution: 'skip-tools'})}>带文章，本轮停用工具</Button>
                      <Button size="small" type="link"
                              disabled={!writable || command.busy || sendAwaitingConfirmation || !canSkipArticleForTools}
                              onClick={() => draftState.patch({articleToolResolution: 'skip-article'})}>使用工具，本轮跳过文章</Button>
                    </Flex>}
                    {!imageMode && defaultArticle && !omitDefaultArticle && currentChoices.articleToolResolution === 'skip-article' &&
                      <Typography.Text type="secondary" role="status">本轮跳过文章
                        · {defaultArticle.label}</Typography.Text>}
                  </>}
                  historyControl={publicSend && !imageMode && <ChatHistorySelector state={draftState} disabled={!writable}/>}
                  exampleAction={!imageMode && showExamples &&
                    <ChatExamples assistantExamples={assistantUnavailable ? undefined : assistantExamples}
                                  disabled={!!draft.trim() || pending || chat.activeIds.length > 0}
                                  onSelect={value => {
                                    changeDraft(value);
                                    requestAnimationFrame(() => composer.current?.focus({cursor: 'end'}));
                                  }}/>}
                  statusDetails={<>
                    {command.available && <ChatCommandFeedback command={command} writable={writable}
                                                               eligibleToContinue={publicSend || originalPublicSend}
                                                               correction={writable && effectiveTools.length > 0 && (command.correction === 'tool-history'
                                                                 ? <Flex wrap gap={6}>
                                                                   <Button size="small"
                                                                           onClick={() => draftState.patch({
                                                                             tools: {
                                                                               mode: 'NONE',
                                                                               values: []
                                                                             }
                                                                           })}>本轮停用工具</Button>
                                                                   {currentChoices.historyMode === 'DEFAULT' &&
                                                                     <Button size="small"
                                                                             onClick={() => draftState.patch({historyMode: 'EXCLUDE_MANAGED'})}>排除含受管资料的历史</Button>}
                                                                   {currentChoices.historyMode !== 'NONE' &&
                                                                     <Button size="small"
                                                                             onClick={() => draftState.patch({historyMode: 'NONE'})}>本轮不使用历史</Button>}
                                                                 </Flex>
                                                                 : command.correction === 'tool-settings' ?
                                                                   <Button size="small"
                                                                           onClick={showToolSettings}>查看工具费用与限制</Button> : null)}/>}
                    {publicSend && draftState.storageError &&
                      <Alert type="warning" title="草稿暂时无法保存，请检查浏览器存储。"
                             action={<Button size="small" onClick={draftState.persist}>重新保存</Button>}/>}
      {toolCommand.storageError &&
        <Alert type="warning" title="工具聊天恢复记录无法安全保存或读取，请保留页面并检查浏览器存储。"
               action={!toolCommand.blocked &&
                 <Button onClick={toolCommand.recheckStorage}>重新检查恢复存储</Button>}/>}
      {toolCommand.error != null && <Alert type="warning" title="工具聊天请求未能确认"
                                           description={toolCommand.error instanceof AiApiError && toolCommand.error.code === '205003'
                                             ? '当前模型或网关不支持工具调用，请选择支持工具调用的模型后重新发送。'
                                             : toolCommand.error instanceof Error ? toolCommand.error.message : '请确认原请求。'}/>}
      {toolPending && <Button loading={toolCommand.busy} disabled={toolCommand.blocked || !writable}
                              onClick={() => void toolCommand.send()}>继续确认原工具聊天提交</Button>}
      {toolCommand.stop &&
        <Button loading={toolCommand.busy} disabled={toolCommand.blocked} onClick={() => void toolCommand.cancel()}>继续确认原
          Run 停止请求</Button>}
                    {settingsNotice &&
                      <Alert type="warning" title={settingsNotice} closable={{onClose: () => setSettingsNotice('')}}/>}
      {chat.recoveryBlocked && <Alert type="warning" title={t('recovery.damaged')}
                                      description={<>
                                        <Typography.Paragraph>{chat.recoveryIds.length ? t('recovery.knownId') : t('recovery.unrecoverable')}</Typography.Paragraph>
                                        <Typography.Paragraph>{chat.recoveryDiagnostic}</Typography.Paragraph>
                                        {chat.recoveryIsolated &&
                                          <Typography.Paragraph>{t('recovery.isolated')}</Typography.Paragraph>}
                                        <ChatCopyButton text={draft} label={t('recovery.saveDraft')}/>
                                        <Button onClick={() => confirmation.confirm({
                                          title: t('recovery.leave'),
                                          content: t('recovery.leaveWarning'),
                                          okText: t('recovery.isolate'),
                                          cancelText: t('recovery.stay'),
                                          focusable: {autoFocusButton: 'cancel'},
                                          onOk: chat.isolateRecovery
                                        })}>{t('recovery.leave')}</Button></>}/>}
      {chat.storageWarning && <Alert type="warning" title={chat.storageWarning}/>}
      {error(chat.submitError)}{error(chat.stopError, chat.retryStop)}
      {chat.pendingStop && !chat.stopError && <Button loading={chat.stopping}
                                                      onClick={chat.retryStop}>重试确认原停止请求</Button>}{error(chat.pollError, chat.resume)}
      {chat.pollPaused && <Button onClick={chat.resume}>恢复执行观察</Button>}
      {pending && <Alert type="warning" title={t('recovery.confirmOriginal')}
                         description="确认时保持原请求和幂等键；当前模型选择不会改写原请求。"/>}
      {chat.pending && <Button loading={chat.submitting} disabled={chat.recoveryBlocked || !writable}
                               onClick={() => void chat.send()}>重试确认原提交</Button>}
      {chat.pendingRegeneration && <Button loading={chat.submitting} disabled={chat.recoveryBlocked || !writable}
                                           onClick={() => void chat.regenerate()}>重试确认原重新生成</Button>}
                  </>} controls={!imageMode && <>
      {publicSend ? <TurnSelectors state={draftState} defaults={command.defaults?.settings} directory={directory}
                                   toolSelection={turnTools}
                                   disabled={!writable || !!currentChoices.rewriteSource}
                                   onToolsSettings={showToolSettings}/> :
        !assistantChat && <Button className="ai-composer-control" size="small" color="default" variant="outlined"
                                  disabled={toolBlocked || pending || chat.activeIds.length > 0 || !writable}
                                  onClick={onOpenToolSettings}>{toolChoice ? `工具已开启 · ${toolChoice.toolBindingIds.length} 项` : '工具设置'}</Button>}
    </>} compactPrimary={publicSend && !imageMode &&
      <TurnSelectors part="assistant" state={draftState} defaults={command.defaults?.settings} directory={directory}
                     disabled={!writable || !!currentChoices.rewriteSource} onToolsSettings={showToolSettings}/>}
                  compactControls={publicSend && !imageMode ?
                    <TurnSelectors part="tools"
                                   state={draftState} defaults={command.defaults?.settings} directory={directory}
                                   toolSelection={turnTools}
                                   disabled={!writable || !!currentChoices.rewriteSource}
                                   onToolsSettings={showToolSettings}/> : undefined}
                  overflowActive={!imageMode && (effectiveTools.length > 0 || !!thinkingEffort)}
                  modelControl={<Select className={`ai-composer-select${imageMode || config ? ' ai-composer-choice' : ''}`}
                                        size="small" variant="outlined" suffixIcon={null} aria-label="当前发送模型"
                                        placeholder="选择模型"
                                        popupMatchSelectWidth={false}
                                        virtual={false}
                                        disabled={!writable || modelSelectionDisabled || command.busy}
                                        classNames={{popup: {root: 'ai-model-popup'}}}
                                        labelRender={({label}) => {
                                          const name = imageMode ? selectedMedia?.displayName ?? '生图模型' : option?.displayName;
                                          return <ComposerChoiceLabel icon={modelIconName(name)} title={name}>{name ?? label}</ComposerChoiceLabel>;
                                        }}
                                        optionRender={({data}) => <ModelPickerLabel name={data.label} capabilities={data.capabilities}/>}
                                        value={imageMode ? `media:${selectedMediaKey}` : activeTextKey}
                                        options={pickerOptions} onSelect={(key, item) => {
                                          if (item.media) {
                                            onChooseMedia?.(item.media);
                                          } else {
                                            onChooseModel(key);
                                          }
                                        }}/>} modelActions={!imageMode && thinkingCapability &&
      <ThinkingControl key={thinkingModel} capability={thinkingCapability}
                                                              value={thinkingValue ?? thinkingCapability.defaultValue}
                                                              disabled={!writable || dirty}
                                                              onChange={value => {
                                                                draftState.patch({
                                                                  thinking: {
                                                                    model: thinkingModel,
                                                                    value
                                                                  }
                                                                });
                                                              }}/>}/>
    {(publicSend || !assistantChat) && toolSettingsContainer && createPortal(
      <ToolChatSettings context={context} active={toolSettingsActive} value={publicSend ? toolChoices : toolChoice}
                        onChange={publicSend ? value => draftState.patch({toolSettings: value ?? undefined}) : setToolChoice}
                        fixedSelection={publicSend}
                        disabled={publicSend ? !writable : toolBlocked || pending || chat.activeIds.length > 0 || !writable}
                        currency={chat.budget?.currency} modelSupportsTools={option?.toolCallsSupported === true}/>,
      toolSettingsContainer,
    )}
    {publicSend && !toolSettingsContainer && <Drawer title="本轮工具费用与限制" open={toolSettingsOpen}
                                                     onClose={() => setToolSettingsOpen(false)}>
      <ToolChatSettings context={context} active={toolSettingsOpen} value={toolChoices} fixedSelection
                        onChange={value => draftState.patch({toolSettings: value ?? undefined})}
                        disabled={!writable}
                        currency={chat.budget?.currency} modelSupportsTools={option?.toolCallsSupported === true}/>
    </Drawer>}
    <Drawer title="预算与费用" open={fees} forceRender onClose={() => setFees(false)}>
      {config ? <><Button loading={chat.budgetLoading} onClick={() => void chat.loadBudget()}>刷新余额</Button>
        {chat.budget && <Descriptions column={1} size="small" className="ai-info ai-budget-info" items={[
          {key: 'available', label: '可用余额', children: `${chat.budget.available} ${chat.budget.currency}`},
          {key: 'limit', label: '额度', children: chat.budget.limit},
          {key: 'held', label: '预留', children: chat.budget.held},
          {key: 'charged', label: '已扣', children: chat.budget.charged},
        ]}/>}
        {error(chat.budgetError, () => void chat.loadBudget())}
        {chat.budget?.reconciliationHandling &&
          <Alert type="info" title={t(`reconciliation.handling.${chat.budget.reconciliationHandling.status}`)}
                 description={<>{chat.budget.reconciliationHandling.responsible && <Typography.Paragraph>
                   {chat.budget.reconciliationHandling.responsible.displayName ?? chat.budget.reconciliationHandling.responsible.subjectId}
                 </Typography.Paragraph>}<Typography.Paragraph>{t('reconciliation.evidenceUnavailable')}</Typography.Paragraph>
                   <Typography.Text copyable>{chat.budget.accountRef.resourceId}</Typography.Text></>}/>}
        <ReconciliationPanel key={config.budgetRef} context={context} config={config} t={t} writable={writable}
                             onUnsafeToLeave={setUnsafeReconciliation}
                             onPendingCount={count => setPendingFees({budgetRef: config.budgetRef, count})}
                             onConfirmed={chat.refreshAfterReconciliation}/>
      </> : <Typography.Paragraph>选择兼容预算后可查看费用。</Typography.Paragraph>}
      <BudgetReconciliationManager context={context} config={readingConfig} t={t}
                                   onUnsafeToLeave={setUnsafeManagedReconciliation}
                                   onChanged={() => {
                                     void chat.loadBudget(true);
                                   }}/>
      <Typography.Paragraph>单次最终费用未由状态接口提供，不能用余额差推算。未知费用不会补零。</Typography.Paragraph>
    </Drawer>
  </Flex>;
}
