import React, {useEffect, useRef, useState} from 'react';
import {
  Alert,
  Button,
  Checkbox,
  ConfigProvider,
  Flex,
  Input,
  Modal,
  Popover,
  Select,
  type ThemeConfig,
  Typography
} from 'antd';
import {CloseOutlined, DownOutlined, EllipsisOutlined, ExclamationCircleOutlined, UpOutlined} from '@ant-design/icons';
import {useThemeContext} from '@/contexts/ThemeContext';
import {
  type ChatDefaultSettings,
  type ChatPreview,
  type ChatResultCandidate,
  type HistoryMode,
} from '@/services/arte-ai/chatCommands';
import {type AssistantSummary, listUsableAssistants} from '@/services/arte-ai/assistant';
import {listToolBindings, type ToolBinding} from '@/services/arte-ai/tool';
import {currentAiCredential} from '@/services/arte-ai/request';
import type {DefinitionRef} from '@/services/arte-ai';
import type {ComposerMaterial, useChatComposerDraft} from './chatComposerDraft';
import type {useChatCommands} from './useChatCommands';
import type {BrowserContext} from './storage';
import {ComposerChoiceLabel} from './ComposerChoiceLabel';
import type {ChatDraftSources, ChatSourcesView} from './ChatSourcesPanel';

export interface ChatPanelOptions {
  /** The host's stable workspace identifier. Remount the panel on identity changes. */
  workArea: string;
  publicSend: boolean;
  initiallyCompact?: boolean;
  configurationPendingMessage?: string;
  configurationUnavailableMessage?: string;
  onConfigurationUnavailable?: () => void;
  onOpenConfiguration?: () => void;
  initialMaterials?: ComposerMaterial[];
  initialQuestion?: string;
  onInitialQuestionUsed?: () => void;
  answerAction?: {
    label: string;
    onClick: (candidate: ChatResultCandidate, question: string) => void;
  };
  composerNotice?: React.ReactNode;
  articleContextLabel?: string;
  historicalArticleMaterials?: boolean;
  onDraftSources?: (sources: ChatDraftSources) => void;
  onOpenSources?: (view?: ChatSourcesView) => void;
  historyPrefix?: React.ReactNode;
  hasHistoryPrefix?: boolean;
  defaultArticle?: ComposerMaterial & { hasUnsavedChanges?: boolean };
  renderMaterialPicker?: (controls: {
    materials: ComposerMaterial[];
    onChange: (materials: ComposerMaterial[]) => void;
    disabled: boolean;
    onClose: () => void;
  }) => React.ReactNode;

}

const composerTextColor = 'var(--ant-color-primary-text, #176b43)';
const composerHoverBackground = 'var(--ant-color-primary-bg, #dff2e6)';
const composerTheme: ThemeConfig = {
  token: {
    colorPrimary: '#64bd89',
    colorPrimaryHover: '#348455',
    colorPrimaryActive: '#286c46',
    colorPrimaryBorder: '#348455',
    colorPrimaryText: '#176b43',
    colorPrimaryTextHover: '#245c3d',
    colorPrimaryTextActive: '#16492e',
  },
  components: {
    Button: {
      defaultColor: composerTextColor,
      defaultHoverColor: composerTextColor,
      defaultActiveColor: composerTextColor,
      defaultHoverBg: composerHoverBackground,
      defaultActiveBg: 'var(--ant-color-primary-bg-hover, #caebd8)',
      textTextColor: composerTextColor,
      textTextHoverColor: composerTextColor,
      textTextActiveColor: composerTextColor,
      textHoverBg: composerHoverBackground,
      colorLink: composerTextColor,
      colorLinkHover: 'var(--ant-color-primary-text-hover, #348455)',
      colorLinkActive: 'var(--ant-color-primary-text-active, #286c46)',
    },
  },
};
const darkComposerTheme: ThemeConfig = {
  ...composerTheme,
  token: {
    ...composerTheme.token,
    colorPrimaryText: '#a1dcb7',
    colorPrimaryTextHover: '#bceacd',
    colorPrimaryTextActive: '#d6f2e1',
  },
};

const historyOptions: { value: HistoryMode; label: string }[] = [
  {value: 'DEFAULT', label: '使用会话历史'},
  {value: 'EXCLUDE_MANAGED', label: '排除含受管资料的历史'},
  {value: 'NONE', label: '本轮不使用历史'},
];

export const referenceKey = (ref: Pick<DefinitionRef, 'id' | 'version'>) => JSON.stringify([ref.id, ref.version]);
export const toolBindingReference = (item: ToolBinding): DefinitionRef<'binding'> => ({
  type: 'binding',
  id: item.bindingId,
  version: 'r' + item.version
});

export function useChatSelectionDirectory(context: BrowserContext, enabled: boolean) {
  const [open, setOpen] = useState(false);
  const [revision, setRevision] = useState(0);
  const [assistants, setAssistants] = useState<AssistantSummary[]>([]);
  const [tools, setTools] = useState<ToolBinding[]>([]);
  const [issue, setIssue] = useState('');
  const [loading, setLoading] = useState(false);

  useEffect(() => {
    if (!enabled || !open) return;
    const controller = new AbortController();
    const {signal} = controller;
    const credential = currentAiCredential();
    const current = () => !signal.aborted && credential === currentAiCredential();
    setIssue('');
    setLoading(true);
    const load = async () => {
      const types = await Promise.allSettled([
        (async () => {
          let cursor: string | null = null;
          const results = new Map<string, AssistantSummary>();
          do {
            const page = await listUsableAssistants({scope: context.scope, cursor, limit: 50}, {signal});
            if (!current()) return;
            for (const item of page.items) results.set(referenceKey(item.chatProfile), item);
            if (cursor && cursor === page.nextCursor) throw new Error('Invalid assistant cursor');
            cursor = page.nextCursor;
          } while (cursor);
          setAssistants([...results.values()]);
        })(),
        (async () => {
          let cursor: string | null = null;
          const results = new Map<string, ToolBinding>();
          do {
            const {body: {data: page}} = await listToolBindings(context.scope, cursor, {signal});
            if (!current()) return;
            for (const item of page.records) if (item.enabled) results.set(referenceKey(toolBindingReference(item)), item);
            if (cursor && cursor === page.nextCursor) throw new Error('Invalid tool cursor');
            cursor = page.exhausted ? null : page.nextCursor;
          } while (cursor);
          setTools([...results.values()]);
        })(),
      ]);
      if (current()) {
        if (types.some(result => result.status === 'rejected')) setIssue('部分助手或工具目录读取失败，可重新读取或调整本轮选择。');
        setLoading(false);
      }
    };
    void load();
    return () => controller.abort();
  }, [context.userId, context.scope.tenantId, context.scope.workspaceId, enabled, open, revision]);

  return {
    assistants, tools, loading, issue,
    open: () => setOpen(true),
    retry: () => setRevision(value => value + 1),
    assistantName: (ref: DefinitionRef) => assistants.find(item => referenceKey(item.chatProfile) === referenceKey(ref))?.displayName ?? `${ref.id}@${ref.version}`,
    toolName: (ref: DefinitionRef) => tools.find(item => referenceKey(toolBindingReference(item)) === referenceKey(ref))?.name ?? `${ref.id}@${ref.version}`,
  };
}

export function ChatComposer({
                               inputRef,
                               focusRevision,
                               value,
                               onChange,
                               blocked,
                               busy,
                               reason,
                               onSend,
                               sendLabel = '发送',
                               placeholder = '输入问题，Enter 发送，Shift+Enter 换行',
                               beforeInput,
                               onFiles,
                               addAction,
                               hasImageInput = false,
                               statusItems = [],
                               statusDetails,
                               hasStatusDetails = false,
                               statusAction,
                               articleContextNotice,
                               exampleAction,
                               historyControl,
                               controls,
                               compactControls,
                               compactPrimary,
                               overflowActive,
                               modelControl,
                               modelActions,
                               stop,
                               recovery,
                               initiallyCompact = false,
                             }: {
  inputRef: React.Ref<React.ComponentRef<typeof Input.TextArea>>;
  focusRevision?: number;
  value: string;
  onChange: (value: string) => void;
  blocked: boolean;
  busy: boolean;
  reason: string;
  onSend: () => void;
  sendLabel?: string;
  placeholder?: string;
  beforeInput?: React.ReactNode;
  onFiles?: (files: File[]) => void;
  addAction?: React.ReactNode;
  hasImageInput?: boolean;
  statusItems?: string[];
  statusDetails?: React.ReactNode;
  hasStatusDetails?: boolean;
  statusAction?: React.ReactNode;
  articleContextNotice?: { message: string; onDismiss: () => void };
  exampleAction?: React.ReactNode;
  historyControl?: React.ReactNode;
  controls?: React.ReactNode;
  compactControls?: React.ReactNode;
  compactPrimary?: React.ReactNode;
  overflowActive?: boolean;
  modelControl?: React.ReactNode;
  modelActions?: React.ReactNode;
  stop?: React.ReactNode;
  recovery?: React.ReactNode;
  initiallyCompact?: boolean;
}) {
  const {isDark} = useThemeContext();
  const composing = useRef(false);
  const container = useRef<HTMLDivElement>(null);
  const textAreaContainer = useRef<HTMLDivElement>(null);
  const statusContainer = useRef<HTMLDivElement>(null);
  const expandButton = useRef<HTMLButtonElement>(null);
  const [collapsed, setCollapsed] = useState(false);
  const [composerWidth, setComposerWidth] = useState<number>();
  const [maxInputHeight, setMaxInputHeight] = useState<number>();
  const [statusOpen, setStatusOpen] = useState(false);
  const [overflowOpen, setOverflowOpen] = useState(false);
  const statusDetailsId = React.useId();
  const composerId = React.useId();
  useEffect(() => {
    if (collapsed) expandButton.current?.focus();
  }, [collapsed]);
  useEffect(() => {
    if (!focusRevision) return;
    setCollapsed(false);
    const frame = requestAnimationFrame(() => textAreaContainer.current?.querySelector('textarea')?.focus());
    return () => cancelAnimationFrame(frame);
  }, [focusRevision]);
  useEffect(() => {
    const node = container.current;
    if (!node || typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(entries => {
      const width = entries[0].contentRect.width;
      if (width > 0) {
        setComposerWidth(width);
        if (width >= 700) setOverflowOpen(false);
      }
    });
    observer.observe(node);
    return () => observer.disconnect();
  }, []);
  useEffect(() => {
    const node = container.current;
    const chat = node?.closest<HTMLElement>('.ai-chat');
    const textArea = textAreaContainer.current;
    if (!node || !chat || !textArea || typeof ResizeObserver === 'undefined') return;
    const update = () => {
      if (!chat.clientHeight) return;
      const styles = getComputedStyle(node);
      const margins = (parseFloat(styles.marginTop) || 0) + (parseFloat(styles.marginBottom) || 0);
      const otherHeight = node.offsetHeight - textArea.offsetHeight + margins;
      setMaxInputHeight(Math.max(48, Math.floor(chat.clientHeight * 0.4 - otherHeight)));
    };
    const observer = new ResizeObserver(update);
    observer.observe(chat);
    observer.observe(node);
    update();
    return () => observer.disconnect();
  }, []);
  const messages = [...new Set([reason, ...statusItems].filter(Boolean))];
  const compact = composerWidth === undefined ? initiallyCompact : composerWidth < 700;
  const tight = composerWidth !== undefined && composerWidth < 520;
  const narrowest = composerWidth !== undefined && composerWidth < 300;
  const expandable = messages.length > 1 || hasStatusDetails;
  const interruptAction = stop || recovery;
  const collapseAction = <Button type="text" className={narrowest ? undefined : 'ai-composer-collapse'}
                                 aria-label="收起输入区" title="收起输入区"
                                 aria-expanded aria-controls={composerId} icon={<DownOutlined/>} onClick={() => {
    setOverflowOpen(false);
    setStatusOpen(false);
    setCollapsed(true);
  }}>{narrowest && '收起输入区'}</Button>;
  useEffect(() => {
    if (!messages.length || !expandable) setStatusOpen(false);
  }, [messages.length, expandable]);
  useEffect(() => {
    if (!statusOpen) return;
    const closeOutside = (event: MouseEvent) => {
      if (event.target instanceof Node && !statusContainer.current?.contains(event.target)) setStatusOpen(false);
    };
    document.addEventListener('click', closeOutside, true);
    return () => document.removeEventListener('click', closeOutside, true);
  }, [statusOpen]);
  return <ConfigProvider theme={isDark ? darkComposerTheme : composerTheme}>
    {collapsed && <div className="ai-composer-collapsed">
      <Button ref={expandButton} shape="circle" className="ai-scroll-button ai-composer-expand"
              aria-label="展开输入区"
              title={messages.length ? `展开输入区 · ${messages[0]}` : '展开输入区'}
              aria-description={messages.length ? `有待查看的提示：${messages[0]}` : undefined}
              aria-expanded={false} aria-controls={composerId} icon={<UpOutlined style={{fontSize: 14}}/>}
              onClick={() => {
                setCollapsed(false);
                requestAnimationFrame(() => textAreaContainer.current?.querySelector('textarea')?.focus());
              }}/>
      {messages.length > 0 && <span className="ai-composer-collapsed-indicator" aria-hidden="true"/>}
      {interruptAction && <div className="ai-composer-collapsed-action">{interruptAction}</div>}
    </div>}
    <Flex ref={container} id={composerId} hidden={collapsed} vertical gap={8} className="ai-composer"
          onDragOver={event => {
            if (onFiles && event.dataTransfer.types.includes('Files')) {
              event.preventDefault();
            }
          }} onDrop={event => {
            if (!onFiles || !event.dataTransfer.files.length) {
              return;
            }
            event.preventDefault();
            onFiles(Array.from(event.dataTransfer.files));
          }} onPaste={event => {
            const files = Array.from(event.clipboardData.files);
            if (!onFiles || !files.length) {
              return;
            }
            if (!event.clipboardData.getData('text/plain')) {
              event.preventDefault();
            }
            onFiles(files);
          }}>
      {(messages.length > 0 || articleContextNotice) &&
        <div ref={statusContainer} className="ai-composer-status" onKeyDown={event => {
      if (event.key === 'Escape') setStatusOpen(false);
    }}>
          {messages.length > 0 && <div className="ai-composer-status-warning">
            <div className="ai-composer-status-summary" role="status">
              <ExclamationCircleOutlined aria-hidden/>
              <span className="ai-composer-status-text" title={messages[0]}>{messages[0]}</span>
              {statusAction}
              {expandable && <Button type="link" size="small"
                                     aria-expanded={statusOpen} aria-controls={statusDetailsId}
                                     onClick={() => setStatusOpen(value => !value)}>{messages.length > 1 ? `还有 ${messages.length - 1} 项` : '查看详情'}</Button>}
            </div>
            <div id={statusDetailsId} className="ai-composer-status-details tiny-scrollbar" hidden={!statusOpen}>
              {statusOpen && <Typography.Paragraph>{messages[0]}</Typography.Paragraph>}
              {messages.slice(1).map(message => <Typography.Paragraph key={message}>{message}</Typography.Paragraph>)}
              {statusDetails}
            </div>
          </div>}
          {articleContextNotice && <div className="ai-composer-status-summary">
        <span className="ai-composer-status-text" role="status" title={articleContextNotice.message}>
          {articleContextNotice.message}
        </span>
            <Button type="text" size="small" icon={<CloseOutlined/>} aria-label="关闭会话引用提示"
                    title="关闭会话引用提示" onClick={articleContextNotice.onDismiss}/>
          </div>}
    </div>}
    {beforeInput}
    <div ref={textAreaContainer} className="ai-composer-text">
    <Input.TextArea ref={inputRef} aria-label="输入问题" placeholder={placeholder}
                    className="ai-composer-input tiny-scrollbar" autoSize={{minRows: 2}}
                    style={{maxHeight: maxInputHeight}} maxLength={1_000_000}
                    value={value} onChange={event => {
      setStatusOpen(false);
      onChange(event.target.value);
    }}
                    onCompositionStart={() => {
                      composing.current = true;
                    }}
                    onCompositionEnd={() => {
                      composing.current = false;
                    }}
                    onKeyDown={event => {
                      if (event.key !== 'Enter' || event.shiftKey || event.nativeEvent.isComposing || composing.current || event.keyCode === 229) return;
                      event.preventDefault();
                      if (!blocked && !busy && !interruptAction && (value.trim() || hasImageInput)) {
                        onSend();
                      }
                    }}/>
    </div>
      <Flex align="center" className="ai-compose-actions">
        {!narrowest && collapseAction}
      {addAction}
        {!tight && exampleAction}
        {!narrowest && historyControl}
      {compact ? <>
        {!tight && <div className="ai-compact-primary">{compactPrimary}</div>}
        {modelControl && <div className="ai-compact-model">{modelControl}</div>}
        <Popover trigger="click" placement="topLeft" open={overflowOpen} onOpenChange={setOverflowOpen}
                 content={<Flex vertical align="start" gap={8} className="ai-compose-overflow">
                   {narrowest && historyControl}{tight && exampleAction}{tight && compactPrimary}
                   {compactControls ?? controls}{modelActions}{narrowest && collapseAction}
                 </Flex>}>
          <Button aria-label={overflowActive ? '更多配置，有已启用的配置' : '更多配置'} shape="circle" size="small"
                  color="default" variant="outlined"
                  className={`ai-composer-control${overflowActive ? ' ai-overflow-active' : ''}`}
                  icon={<EllipsisOutlined/>}/>
        </Popover></> : <div className="ai-compose-controls">{controls}{modelControl}{modelActions}</div>}
        <div className="ai-compose-send">{interruptAction ||
          <Button aria-label={sendLabel} title={`Enter ${sendLabel}，Shift + Enter 换行`} type="primary" shape="circle"
                icon={<svg className="ai-send-icon" viewBox="0 0 24 24" aria-hidden="true">
                  <path fill="currentColor" d="M3 3.6 21 12 3 20.4l2.3-7 9.1-1.4-9.1-1.4L3 3.6Z"/>
                </svg>} loading={busy}
                  disabled={blocked || (!value.trim() && !hasImageInput)} onClick={onSend}/>}</div>
    </Flex>
    </Flex></ConfigProvider>;
}

export function TurnSelectors({state, defaults, disabled, directory, onToolsSettings, part = 'all', toolSelection}: {
  state: ReturnType<typeof useChatComposerDraft>;
  defaults: ChatDefaultSettings | undefined;
  disabled: boolean;
  directory: ReturnType<typeof useChatSelectionDirectory>;
  onToolsSettings: () => void;
  part?: 'all' | 'assistant' | 'tools';
  toolSelection?: ReturnType<typeof useChatComposerDraft>['draft']['tools'];
}) {
  const {draft, patch} = state;
  const [toolsOpen, setToolsOpen] = useState(false);
  const assistantRefs = draft.assistant.mode === 'INHERIT' ? [defaults?.assistant].filter(ref => ref != null) : draft.assistant.values;
  const selectedTools = toolSelection ?? draft.tools;
  const toolRefs = selectedTools.mode === 'INHERIT' ? defaults?.tools ?? [] : selectedTools.values;
  const assistants = [...new Map([...draft.assistant.values, ...directory.assistants.map(item => item.chatProfile)]
    .map(ref => [referenceKey(ref), ref])).values()];
  const tools = [...new Map([...toolRefs, ...draft.tools.values, ...directory.tools.map(toolBindingReference)]
    .map(ref => [referenceKey(ref), ref])).values()];
  const assistantValue = draft.assistant.mode === 'INHERIT' ? 'mode:inherit' : draft.assistant.mode === 'NONE' ? 'mode:none' :
    draft.assistant.values[0] ? `ref:${referenceKey(draft.assistant.values[0])}` : undefined;
  const assistantLabel = draft.assistant.mode === 'INHERIT' ? '助手 · 沿用' : draft.assistant.mode === 'NONE' ? '助手 · 不使用' :
    `助手 · ${draft.assistant.values[0] ? directory.assistantName(draft.assistant.values[0]) : '请选择'}`;
  const toolLabel = selectedTools.mode === 'INHERIT' ? '工具 · 沿用' : selectedTools.mode === 'NONE' ? '工具 · 不使用' :
    `工具 · ${toolRefs.map(directory.toolName).join('、') || '请选择'}`;
  const toolActive = selectedTools.mode !== 'NONE' && toolRefs.length > 0;

  function chooseTool(ref: DefinitionRef<'binding'>, checked: boolean) {
    const values = checked ? [...toolRefs.filter(item => referenceKey(item) !== referenceKey(ref)), ref]
      : toolRefs.filter(item => referenceKey(item) !== referenceKey(ref));
    patch({
      tools: values.length ? {mode: 'OVERRIDE', values} : {mode: 'NONE', values: []},
      toolSettings: undefined, articleToolResolution: undefined
    });
  }
  return <>
    {part !== 'tools' && <Select
      className={`ai-composer-select${draft.assistant.mode !== 'NONE' && assistantRefs.length ? ' ai-composer-choice' : ' ai-composer-empty'}`}
      size="small" variant="outlined" suffixIcon={null} aria-label="助手使用方式" placeholder="助手 · 请选择"
      value={assistantValue}
      loading={directory.loading} disabled={disabled} popupMatchSelectWidth={false}
      options={[
        {
          label: '会话配置',
          options: [{value: 'mode:inherit', label: '沿用会话配置'}, {value: 'mode:none', label: '不使用助手'}]
        },
        {
          label: '选择助手',
          options: assistants.map(ref => ({value: `ref:${referenceKey(ref)}`, label: directory.assistantName(ref)}))
        },
      ]}
      labelRender={() => <ComposerChoiceLabel icon="RobotOutlined"
                                              title={draft.assistant.mode === 'INHERIT' && assistantRefs.length ? `沿用 · ${directory.assistantName(assistantRefs[0])}` : assistantLabel}>{assistantLabel}</ComposerChoiceLabel>}
      popupRender={menu => <>{menu}{directory.issue &&
        <Button size="small" onClick={directory.retry}>重读助手及工具目录</Button>}</>}
      onOpenChange={open => {
        if (open) directory.open();
      }}
      onChange={value => {
        if (value === 'mode:inherit' || value === 'mode:none') {
          patch({assistant: {mode: value === 'mode:inherit' ? 'INHERIT' : 'NONE', values: []}});
        } else {
          const ref = assistants.find(item => `ref:${referenceKey(item)}` === value);
          if (ref) patch({assistant: {mode: 'OVERRIDE', values: [ref]}});
        }
      }}/>}
    {part !== 'assistant' && <Popover open={toolsOpen && !disabled} trigger="click" placement="topLeft"
                                      onOpenChange={open => {
                                        setToolsOpen(open);
                                        if (open) directory.open();
                                      }} content={<Flex vertical gap={8} role="dialog" aria-label="工具选择"
                                                        className="ai-tool-picker">
      <Button size="small" type={selectedTools.mode === 'INHERIT' ? 'primary' : 'text'}
              onClick={() => {
                patch({
                  tools: {mode: 'INHERIT', values: []},
                  toolSettings: undefined,
                  articleToolResolution: undefined
                });
                setToolsOpen(false);
              }}>沿用会话配置</Button>
      <Button size="small" type={selectedTools.mode === 'NONE' ? 'primary' : 'text'}
              onClick={() => {
                patch({tools: {mode: 'NONE', values: []}, toolSettings: undefined, articleToolResolution: undefined});
                setToolsOpen(false);
              }}>不使用工具</Button>
      <Typography.Text type="secondary">选择工具（可多选）</Typography.Text>
      {directory.loading && <Typography.Text type="secondary" role="status">正在读取工具…</Typography.Text>}
      {!directory.loading && !tools.length && <Typography.Text type="secondary">暂无可用工具</Typography.Text>}
      <Flex vertical gap={6} className="ai-tool-picker-list tiny-scrollbar">
        {tools.map(ref => <Checkbox key={referenceKey(ref)}
                                    checked={toolRefs.some(item => referenceKey(item) === referenceKey(ref))}
                                    onChange={event => chooseTool(ref, event.target.checked)}>{directory.toolName(ref)}</Checkbox>)}
      </Flex>
      {directory.issue && <Button size="small" onClick={directory.retry}>重读助手及工具目录</Button>}
      {toolRefs.length > 0 && <Button size="small" onClick={() => {
        setToolsOpen(false);
        onToolsSettings();
      }}>工具费用与限制</Button>}
    </Flex>}>
      <Button size="small" color="default" variant="outlined" disabled={disabled} aria-label="工具使用方式"
              aria-description={toolLabel} aria-haspopup="dialog" aria-expanded={toolsOpen && !disabled}
              className={`ai-composer-control ai-tool-selector${toolActive ? ' ai-tool-selector-active' : ''}`}
              title={selectedTools.mode === 'INHERIT' && toolRefs.length ? `沿用 · ${toolRefs.map(directory.toolName).join('、')}` : toolLabel}>
        <ComposerChoiceLabel icon="ToolOutlined">{toolLabel}</ComposerChoiceLabel>
      </Button>
    </Popover>}
  </>;
}

export function ChatHistorySelector({state, disabled}: {
  state: ReturnType<typeof useChatComposerDraft>;
  disabled: boolean;
}) {
  const {draft, patch} = state;
  const nonDefault = draft.historyMode !== 'DEFAULT';
  const label = draft.historyMode === 'DEFAULT' ? '使用会话历史' :
    draft.historyMode === 'NONE' ? '不使用历史' : '排除受管资料历史';
  const fullLabel = historyOptions.find(option => option.value === draft.historyMode)?.label ?? label;
  return <div className={`ai-history-control${nonDefault ? ' is-nondefault' : ''}`}>
    <Select className={`ai-composer-select${nonDefault ? ' ai-history-modified' : ''}`} size="small"
            variant="outlined" suffixIcon={null} aria-label="历史资料使用方式" aria-description={fullLabel}
            value={draft.historyMode} options={historyOptions} popupMatchSelectWidth={220}
            labelRender={() => <ComposerChoiceLabel icon="ClockCircleOutlined"
                                                    title={fullLabel}>{label}</ComposerChoiceLabel>}
            disabled={disabled || !!draft.rewriteSource} onChange={historyMode => patch({historyMode})}/>
  </div>;
}

export function ChatCommandFeedback({
                                      command,
                                      writable,
                                      eligibleToContinue,
                                      correction
                                    }: {
  command: ReturnType<typeof useChatCommands>;
  writable: boolean;
  eligibleToContinue: boolean;
  correction?: React.ReactNode;
}) {
  const {pending, unregistered, storageError, lastReceipt, problem} = command;
  const [confirmWithdraw, setConfirmWithdraw] = useState(false);
  return <>
    {storageError && <Alert type="warning" title="原发送记录无法安全读写。请检查浏览器存储。"
                            action={<Button onClick={command.retryStorage}>重新检查</Button>}/>}
    {problem && <Alert type="warning" title={problem} description={correction}
                       action={!command.ready && <Button onClick={() => void command.reload()}>重试</Button>}/>}
    {lastReceipt?.state === 'NOT_ACCEPTED' && <Alert type="info" title="已确认原消息未受理，草稿仍可编辑。"
                                                     description={lastReceipt.reason === 'WITHDRAWN' ? '已撤回。' : lastReceipt.reason === 'AI_DEADLINE_EXCEEDED' ? '原请求已过期。' : lastReceipt.reason}/>}
    {(pending || unregistered) && !command.busy && <Flex align="center" wrap gap={8} role="status">
      <Typography.Text
        type="secondary">{pending ? '原发送尚未完成，可继续或撤回。' : '原发送状态尚未确认，请核对或继续。'}</Typography.Text>
      <Button size="small" disabled={!writable || !eligibleToContinue}
              onClick={() => void command.recover('continue')}>继续原发送</Button>
      {pending &&
        <Button size="small" disabled={!writable} onClick={() => setConfirmWithdraw(true)}>撤回原发送</Button>}
    </Flex>}
    <Modal title="撤回待确认的发送？" open={confirmWithdraw && !!pending} okText="撤回原发送" cancelText="返回"
           onCancel={() => setConfirmWithdraw(false)} onOk={() => {
      setConfirmWithdraw(false);
      void command.recover('withdraw');
    }}>
      如果原消息此时已受理，将显示原执行并保留观察入口。
    </Modal>
  </>;
}

export function ChatPreflightDetails({effective, directory}: {
  effective: ChatPreview;
  directory: ReturnType<typeof useChatSelectionDirectory>;
}) {
  const fees = (plan: ChatPreview) => plan.fees.map(fee => `${fee.amount} ${fee.currency}`).join('、') || '无';
  return <>
    <div>
      <div>预检 · 费用上限 {fees(effective)}</div>
      <div>助手 {effective.effective.assistant ? directory.assistantName(effective.effective.assistant) : '无'}</div>
      <div>工具 {effective.effective.tools.map(directory.toolName).join('、') || '无'}</div>
      <div>账户 {effective.accountRefs.join('、')}</div>
      <div>选入 {effective.historyTurnIds.length} 轮历史 ·
        输入 {effective.inputTokens}/{effective.maxInputTokens} tokens ·
        输出上限 {effective.maxOutputTokens} tokens
      </div>
      {!!effective.materials?.excludedHistory &&
        <div>略过 {effective.materials.excludedHistory} 轮含受管资料的历史。</div>}
      {effective.materials?.historyEvidenceIncomplete &&
        <Alert type="warning" title="部分历史的资料证据不完整"/>}
      {effective.materials?.coverage.map(item => <details key={JSON.stringify(item.reference)}>
        <summary>{item.reference.resourceId}
          {' · '}{item.reference.version} · 选入 {item.includedCharacters} 字符
          {item.omittedCharacters > 0 && ` · 省略 ${item.omittedCharacters} 字符`}</summary>
        {item.previewText && <Typography.Paragraph>{item.previewText}</Typography.Paragraph>}
      </details>)}
      {!!effective.materials?.included.length && <details>
        <summary>实际引用 · {effective.materials.included.length} 项</summary>
        {effective.materials.included.map(source => <div key={source.citationId}>
          {source.resource.resourceId} · {source.resource.version}{source.resource.rangeRef && ` · ${source.resource.rangeRef}`}
        </div>)}
      </details>}
      {!!effective.materials?.truncations.length && <Alert type="warning" title="部分资料被裁剪"
                                                           description={effective.materials.truncations.map(item => `${item.selectionId} · 省略 ${item.omittedCharacters} 字符`).join('、')}/>}
    </div>
  </>;
}
