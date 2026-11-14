import React, {useEffect, useRef, useState} from 'react';
import {Alert, Button, Flex, Input, Modal, Select, Typography} from 'antd';
import {
  type ChatDefaultSettings,
  type ChatPreview,
  type ChatResultCandidate,
  type ChatResultEvidence,
  type HistoryMode,
  type SelectionMode,
} from '@/services/arte-ai/chatCommands';
import {type AssistantSummary, listUsableAssistants} from '@/services/arte-ai/assistant';
import {listToolBindings, type ToolBinding} from '@/services/arte-ai/tool';
import {currentAiCredential} from '@/services/arte-ai/request';
import type {DefinitionRef} from '@/services/arte-ai';
import type {ComposerMaterial, useChatComposerDraft} from './chatComposerDraft';
import type {useChatCommands} from './useChatCommands';
import type {BrowserContext} from './storage';

export interface ChatPanelOptions {
  /** The host's stable workspace identifier. Remount the panel on identity changes. */
  workArea: string;
  publicSend: boolean;
  modelPlacement?: 'composer' | 'host';
  initialMaterials?: ComposerMaterial[];
  renderMaterialPicker?: (controls: {
    materials: ComposerMaterial[];
    onChange: (materials: ComposerMaterial[]) => void;
    disabled: boolean;
  }) => React.ReactNode;
  resultActions?: {
    canShow: (candidate: ChatResultCandidate) => boolean;
    render: (evidence: ChatResultEvidence) => React.ReactNode;
  };
}

const modes: { value: SelectionMode; label: string }[] = [
  {value: 'INHERIT', label: '沿用会话配置'},
  {value: 'NONE', label: '仅本轮不使用'},
  {value: 'OVERRIDE', label: '仅本轮指定'},
];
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
                               value,
                               onChange,
                               blocked,
                               busy,
                               reason,
                               onSend,
                               beforeInput,
                               controls,
                               stop,
                               recovery
                             }: {
  inputRef: React.Ref<React.ComponentRef<typeof Input.TextArea>>;
  value: string;
  onChange: (value: string) => void;
  blocked: boolean;
  busy: boolean;
  reason: string;
  onSend: () => void;
  beforeInput?: React.ReactNode;
  controls?: React.ReactNode;
  stop?: React.ReactNode;
  recovery?: React.ReactNode;
}) {
  const composing = useRef(false);
  return <Flex vertical gap={8} className="ainew-composer">
    {beforeInput}
    <Input.TextArea ref={inputRef} aria-label="输入问题" placeholder="输入问题，Enter 发送，Shift+Enter 换行"
                    className="ainew-composer-input" autoSize={{minRows: 3, maxRows: 10}} maxLength={1_000_000}
                    value={value} onChange={event => onChange(event.target.value)}
                    onCompositionStart={() => {
                      composing.current = true;
                    }}
                    onCompositionEnd={() => {
                      composing.current = false;
                    }}
                    onKeyDown={event => {
                      if (event.key !== 'Enter' || event.shiftKey || event.nativeEvent.isComposing || composing.current || event.keyCode === 229) return;
                      event.preventDefault();
                      if (!blocked && value.trim()) onSend();
                    }}/>
    <Flex align="center" gap={8} wrap className="ainew-compose-actions">
      {controls}
      <Typography.Text type="secondary" className="ainew-muted" role="status">{reason}</Typography.Text>
      {stop}
      {recovery ?? <Button aria-label="发送" type="primary" loading={busy} disabled={blocked || !value.trim()}
                           onClick={onSend}>发送</Button>}
    </Flex>
  </Flex>;
}

export function TurnSelectors({state, defaults, disabled, directory, onToolsSettings}: {
  state: ReturnType<typeof useChatComposerDraft>;
  defaults: ChatDefaultSettings | undefined;
  disabled: boolean;
  directory: ReturnType<typeof useChatSelectionDirectory>;
  onToolsSettings: () => void;
}) {
  const {draft, patch} = state;
  const assistantRefs = draft.assistant.mode === 'INHERIT' ? [defaults?.assistant].filter(ref => ref != null) : draft.assistant.values;
  const toolRefs = draft.tools.mode === 'INHERIT' ? defaults?.tools ?? [] : draft.tools.values;
  const selected = (mode: SelectionMode, values: DefinitionRef[], label: (ref: DefinitionRef) => string) =>
    mode === 'NONE' ? '本轮不用' : `${mode === 'INHERIT' ? '沿用' : '本轮'} · ${values.map(label).join('、') || '无'}`;
  const assistants = [...new Map([...draft.assistant.values, ...directory.assistants.map(item => item.chatProfile)]
    .map(ref => [referenceKey(ref), ref])).values()];
  const tools = [...new Map([...draft.tools.values, ...directory.tools.map(toolBindingReference)]
    .map(ref => [referenceKey(ref), ref])).values()];
  return <>
    <Select aria-label="助手使用方式" value={draft.assistant.mode} options={modes}
            labelRender={() => <span title={selected(draft.assistant.mode, assistantRefs, directory.assistantName)}>助手 · {selected(draft.assistant.mode, assistantRefs, directory.assistantName)}</span>}
            onOpenChange={open => {
              if (open) directory.open();
            }} disabled={disabled}
            onChange={mode => patch({assistant: {mode, values: []}})}/>
    {draft.assistant.mode === 'OVERRIDE' && <Select aria-label="本轮助手" placeholder="选择本轮助手"
                                                    value={draft.assistant.values[0] ? referenceKey(draft.assistant.values[0]) : undefined}
                                                    loading={directory.loading} disabled={disabled}
                                                    options={assistants.map(ref => ({
                                                      value: referenceKey(ref),
                                                      label: directory.assistantName(ref)
                                                    }))}
                                                    onChange={value => patch({
                                                      assistant: {
                                                        mode: 'OVERRIDE',
                                                        values: assistants.filter(ref => referenceKey(ref) === value)
                                                      }
                                                    })}/>}
    <Select aria-label="工具使用方式" value={draft.tools.mode} options={modes}
            labelRender={() => <span
              title={selected(draft.tools.mode, toolRefs, directory.toolName)}>工具 · {selected(draft.tools.mode, toolRefs, directory.toolName)}</span>}
            onOpenChange={open => {
              if (open) directory.open();
            }} disabled={disabled}
            onChange={mode => patch({tools: {mode, values: []}, toolSettings: undefined})}/>
    {draft.tools.mode === 'OVERRIDE' && <Select mode="multiple" aria-label="本轮工具" placeholder="选择本轮工具"
                                                maxTagCount="responsive" value={draft.tools.values.map(referenceKey)}
                                                loading={directory.loading} disabled={disabled}
                                                options={tools.map(ref => ({
                                                  value: referenceKey(ref),
                                                  label: directory.toolName(ref)
                                                }))}
                                                onChange={values => patch({
                                                  tools: {
                                                    mode: 'OVERRIDE',
                                                    values: values.flatMap(key => tools.filter(ref => referenceKey(ref) === key))
                                                  }, toolSettings: undefined
                                                })}/>}
    {toolRefs.length > 0 && <Button disabled={disabled} onClick={onToolsSettings}>工具费用与限制</Button>}
    {directory.issue && <Button onClick={directory.retry}>重读助手及工具目录</Button>}
  </>;
}

export function ChatMaterials({state, picker, disabled}: {
  state: ReturnType<typeof useChatComposerDraft>;
  picker: ChatPanelOptions['renderMaterialPicker'];
  disabled: boolean;
}) {
  const {draft, patch} = state;
  return <Flex align="center" wrap gap={8}>
    {picker?.({
      materials: draft.materials,
      onChange: materials => patch({materials, rewriteSource: undefined}),
      disabled
    })}
    {draft.materials.map((material, index) => <Button key={JSON.stringify(material.selection)} size="small"
                                                      disabled={disabled}
                                                      title={`${material.label} · ${material.selection.version}`}
                                                      aria-label={`移除资料：${material.label}`}
                                                      onClick={() => patch({materials: draft.materials.filter((_, i) => i !== index)})}>{material.label} ×</Button>)}
    {draft.rewriteSource && <Button size="small" disabled={disabled} onClick={() => patch({
      rewriteSource: undefined,
      historyMode: 'DEFAULT',
      tools: {mode: 'INHERIT', values: []},
      assistant: {mode: 'INHERIT', values: []},
    })}>移除历史回答来源</Button>}
    <Select size="small" aria-label="历史资料使用方式" value={draft.historyMode} options={historyOptions}
            disabled={disabled || !!draft.rewriteSource} onChange={historyMode => patch({historyMode})}/>
  </Flex>;
}

export function ChatCommandFeedback({
                                      command,
                                      writable,
                                      eligibleToContinue,
                                      canConfirm,
                                      model,
                                      directory,
                                      materials,
                                      correction
                                    }: {
  command: ReturnType<typeof useChatCommands>;
  writable: boolean;
  eligibleToContinue: boolean;
  canConfirm: boolean;
  model: string;
  directory: ReturnType<typeof useChatSelectionDirectory>;
  materials: ComposerMaterial[];
  correction?: React.ReactNode;
}) {
  const {preview, effective, pending, unregistered, storageError, lastReceipt, problem} = command;
  const [confirmWithdraw, setConfirmWithdraw] = useState(false);
  const fees = (plan: ChatPreview) => plan.fees.map(fee => `${fee.amount} ${fee.currency}`).join('、') || '无';
  return <>
    {storageError && <Alert type="warning" title="原发送记录无法安全读写。请检查浏览器存储。"
                            action={<Button onClick={command.retryStorage}>重新检查</Button>}/>}
    {problem && <Alert type="warning" title={problem} description={correction}
                       action={!command.ready && <Button onClick={() => void command.reload()}>重试</Button>}/>}
    {lastReceipt?.state === 'ACCEPTED' &&
      <Typography.Text type="secondary" role="status">原消息已受理。</Typography.Text>}
    {lastReceipt?.state === 'NOT_ACCEPTED' && <Alert type="info" title="已确认原消息未受理，草稿仍可编辑。"
                                                     description={lastReceipt.reason === 'WITHDRAWN' ? '已撤回。' : lastReceipt.reason === 'AI_DEADLINE_EXCEEDED' ? '原请求已过期。' : lastReceipt.reason}/>}
    {(pending || unregistered) && <Alert type="warning" title="原消息待确认"
                                         description={pending ? '服务端已登记。可继续原请求、撤回，或编辑下一条草稿。' : '暂未查到原键。可核对或按原键继续提交。'}
                                         action={<Flex wrap gap={8}>
                                           {(pending || unregistered) && <Button size="small"
                                                                                 disabled={!writable || !eligibleToContinue || command.busy}
                                                                                 onClick={() => void command.recover('continue')}>继续原发送</Button>}
                                           {pending && <Button size="small" disabled={!writable || command.busy}
                                                               onClick={() => setConfirmWithdraw(true)}>撤回原发送</Button>}
                                         </Flex>}/>}
    {effective && !preview && !(pending || unregistered) && <details>
      <summary>上次预检 · 费用上限 {fees(effective)}</summary>
      <div>助手 {effective.effective.assistant ? directory.assistantName(effective.effective.assistant) : '无'}</div>
      <div>工具 {effective.effective.tools.map(directory.toolName).join('、') || '无'}</div>
      <div>账户 {effective.accountRefs.join('、')}</div>
    </details>}
    <Modal title="确认本轮发送" open={!!preview} onCancel={command.closePreview}
           focusable={{trap: true, focusTriggerAfterClose: true}}
           footer={<Flex wrap gap={8} justify="end">
             <Button autoFocus onClick={command.closePreview}>返回编辑</Button>
             {preview?.plan.canRemember && <Button disabled={!canConfirm || command.busy}
                                                   onClick={() => command.confirm('REMEMBER')}>确认发送并在相同范围内沿用</Button>}
             <Button type="primary" disabled={!canConfirm || command.busy}
                     onClick={() => command.confirm('ONCE')}>仅本轮确认并发送</Button>
           </Flex>}>
      {preview && <>
        <Typography.Paragraph>本轮使用 {model}，费用上限 {fees(preview.plan)}。</Typography.Paragraph>
        {!!preview.plan.materials?.excludedHistory && <Typography.Paragraph>
          将略过 {preview.plan.materials.excludedHistory} 轮含受管资料的历史。
        </Typography.Paragraph>}
        {preview.plan.materials?.historyEvidenceIncomplete &&
          <Alert type="warning" title="部分历史的资料证据不完整，请检查本轮使用的历史范围。"/>}
        <Typography.Paragraph>助手 {preview.plan.effective.assistant ? directory.assistantName(preview.plan.effective.assistant) : '无'}；
          工具 {preview.plan.effective.tools.map(directory.toolName).join('、') || '无'}。</Typography.Paragraph>
        {preview.intent.rewriteSource && <Typography.Paragraph>使用指定历史回答，只做改写。</Typography.Paragraph>}
        <div>账户 {preview.plan.accountRefs.join('、')}</div>
        <div>选入 {preview.plan.historyTurnIds.length} 轮历史 ·
          输入 {preview.plan.inputTokens}/{preview.plan.maxInputTokens} tokens ·
          输出上限 {preview.plan.maxOutputTokens} tokens
        </div>
        {preview.intent.toolLimits && preview.plan.kind === 'RUN' &&
          <div>最多 {preview.intent.toolLimits.maxModelRounds} 轮模型、
            {preview.intent.toolLimits.maxToolCalls} 次工具调用、{preview.intent.toolLimits.maxConcurrentTools} 路并发</div>}
        {preview.plan.materials?.coverage.map(item => <details key={JSON.stringify(item.reference)}>
          <summary>{materials.find(m => m.selection.resourceId === item.reference.resourceId && (m.selection.rangeRef ?? null) === (item.reference.rangeRef ?? null))?.label ?? item.reference.resourceId}
            {' · '}{item.reference.version} ·
            选入 {item.includedCharacters} 字符{item.omittedCharacters > 0 && ` · 省略 ${item.omittedCharacters} 字符`}</summary>
          {item.previewText && <Typography.Paragraph>{item.previewText}</Typography.Paragraph>}
        </details>)}
        {!!preview.plan.materials?.included.length && <details>
          <summary>实际引用 · {preview.plan.materials.included.length} 项</summary>
          {preview.plan.materials.included.map(source => <div key={source.citationId}>
            {source.resource.resourceId} · {source.resource.version}{source.resource.rangeRef && ` · ${source.resource.rangeRef}`}
          </div>)}
        </details>}
        {!!preview.plan.materials?.truncations.length && <Alert type="warning" title="部分资料被裁剪"
                                                                description={preview.plan.materials.truncations.map(item => `${item.selectionId} · 省略 ${item.omittedCharacters} 字符`).join('、')}/>}
      </>}
    </Modal>
    <Modal title="撤回待确认的发送？" open={confirmWithdraw && !!pending} okText="撤回原发送" cancelText="返回"
           onCancel={() => setConfirmWithdraw(false)} onOk={() => {
      setConfirmWithdraw(false);
      void command.recover('withdraw');
    }}>
      如果原消息此时已受理，将显示原执行并保留观察入口。
    </Modal>
  </>;
}
