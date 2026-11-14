import {Alert, Button, Flex, Input, Modal, Select, Tabs, Typography} from 'antd';
import {history} from '@umijs/max';
import {useEffect, useMemo, useRef, useState} from 'react';
import BusinessChatPanel, {type ChatInteractionState} from '@/features/ainew/BusinessChatPanel';
import ChatConversationDefaults from '@/features/ainew/ChatConversationDefaults';
import {referenceKey, toolBindingReference, useChatSelectionDirectory} from '@/features/ainew/ChatComposer';
import {chatConfigSchema, type ChatTestConfig, modelOptionKey, selectedChatConfigSchema} from '@/features/ainew/config';
import ConversationDirectorySidebar from '@/features/ainew/ConversationDirectorySidebar';
import ModelUsagePreparationPanel from '@/features/ainew/ModelUsagePreparationPanel';
import {type BrowserContext, readValue, removeValue, storageKey, writeValue} from '@/features/ainew/storage';
import {useConversationDirectory} from '@/features/ainew/useConversationDirectory';
import {useConversationExecutionState} from '@/features/ainew/useConversationExecutionState';
import messages from '@/locales/zh-CN/aiChat';
import {type ChatModelOption, discoverChatOptions, getConversation} from '@/services/arte-ai';
import type {ChatDefaultSettings, ChatResultEvidence} from '@/services/arte-ai/chatCommands';
import {
  articleChatPage,
  articleChatWindow,
  articleConversationOrigin,
  createArticleChat,
  type NewArticleConversation,
} from '@/services/arte-article/ai';
import {getWorkspace} from '@/services/platform/workspace';
import ArticleAiPanel, {type ArticleAiPanelProps} from './ArticleAiPanel';
import ArticleChatProposal, {
  ArticleChatProposalAction,
  articleRejection,
  type Availability,
  readPendingArticleAdoption
} from './ArticleChatProposal';
import ArticleChatMaterials from './ArticleChatMaterials';
import './articleAiSidebar.css';

type Tab = 'tasks' | 'directory' | 'settings' | 'messages';
type Props = Omit<ArticleAiPanelProps, 'open' | 'close' | 'inlineTasks' | 'sharedConfig'> & {
  active: boolean;
  onNavigate: (open: () => void) => void;
};

const t = (key: string) => messages[`app.aiChat.${key}` as keyof typeof messages] ?? key;

export default function ArticleAiSidebar(props: Props) {
  const {target, active} = props;
  const context = useMemo<BrowserContext>(() => ({userId: props.chatUserId ?? props.subjectId, scope: target.scope}),
    [props.chatUserId, props.subjectId, target.scope.tenantId, target.scope.workspaceId]);
  const configKey = storageKey(context, 'article-sidebar-chat-config', target.articleId);
  const [applied, setApplied] = useState(() => chatConfigSchema.safeParse(readValue(configKey).value).data ?? null);
  const [model, setModel] = useState(applied ? referenceKey({
    id: applied.bindingId,
    version: applied.bindingVersion
  }) : undefined);
  const [budget, setBudget] = useState(applied?.budgetRef);
  const [limits, setLimits] = useState(() => applied && {
    maxInputTokens: String(applied.maxInputTokens),
    maxOutputTokens: String(applied.maxOutputTokens),
    timeoutSeconds: String(applied.timeoutSeconds),
  });
  const [options, setOptions] = useState<ChatModelOption[]>([]);
  const [loading, setLoading] = useState(false);
  const [directoryRestricted, setDirectoryRestricted] = useState(false);
  const [preferenceError, setPreferenceError] = useState('');
  const [modelError, setModelError] = useState('');
  const [modelRevision, setModelRevision] = useState(0);
  const [workspace, setWorkspace] = useState<{ name: string; writable: boolean }>();
  const [tab, setTab] = useState<Tab>('tasks');
  const [query, setQuery] = useState('');
  const [title, setTitle] = useState('');
  const [searchRevision, setSearchRevision] = useState(0);
  const [visited, setVisited] = useState(false);
  const [linked, setLinked] = useState<string>();
  const [opening, setOpening] = useState(false);
  const [routeError, setRouteError] = useState('');
  const [interaction, setInteraction] = useState<ChatInteractionState>({pending: false, active: false});
  const [result, setResult] = useState<{ evidence: ChatResultEvidence; availability: Availability } | null>(null);
  const [notice, setNotice] = useState('');
  const [creation, setCreation] = useState(false);
  const [budgetUnsafe, setBudgetUnsafe] = useState(false);
  const [adoptionRecovery, setAdoptionRecovery] = useState(false);
  const adoption = readPendingArticleAdoption(context, target);
  const directoryId = JSON.stringify(['article', target.articleId]);
  const createKey = storageKey(context, 'article-shared-chat-create', target.articleId);
  const [pendingCreate, setPendingCreate] = useState(() => !!readValue(createKey).value);
  const source = useMemo(() => ({
    window: async (request: { normalSize: number; anchorConversationId?: string }, signal: AbortSignal) => {
      const {normalSize, anchorConversationId} = request;
      return (await articleChatWindow(target, title, {normalSize, anchorConversationId}, {signal})).body.data;
    },
    next: async (request: { pinned: boolean; size: number; cursor?: string }, signal: AbortSignal) => {
      const {pinned, size, cursor} = request;
      return (await articleChatPage(target, title, {pinned, size, cursor: cursor ?? null}, {signal})).body.data;
    },
  }), [target.articleId, target.scope.tenantId, target.scope.workspaceId, title]);
  const directory = useConversationDirectory(context.scope, context, source, directoryId, false);
  const current = useRef(directory);
  current.current = directory;
  const appliedOption = options.find(option => applied && option.binding.id === applied.bindingId && option.binding.version === applied.bindingVersion);
  const config = applied && appliedOption && selectedChatConfigSchema(appliedOption).safeParse(applied).success ? applied : null;
  const selectedModel = options.find(option => modelOptionKey(option) === model);
  const dirty = model !== (appliedOption && modelOptionKey(appliedOption)) || budget !== applied?.budgetRef ||
    !!(limits && applied && (Number(limits.maxInputTokens) !== applied.maxInputTokens ||
      Number(limits.maxOutputTokens) !== applied.maxOutputTokens || Number(limits.timeoutSeconds) !== applied.timeoutSeconds));
  const writable = workspace?.writable === true;
  useEffect(() => {
    const error = directory.listError;
    if (error instanceof Error && 'httpStatus' in error && [401, 403, 404].includes(Number(error.httpStatus))) {
      setDirectoryRestricted(true);
      setLinked(undefined);
    } else if (!directory.listLoading && !error) setDirectoryRestricted(false);
  }, [directory.listError, directory.listLoading]);
  const conversation = directory.selected?.conversationId === linked ? directory.selected : null;

  useEffect(() => {
    if (active) setVisited(true);
  }, [active]);
  useEffect(() => {
    if (props.taskPreset) setTab('tasks');
  }, [props.taskPreset]);
  useEffect(() => {
    if (!active) return;
    const controller = new AbortController();
    const {signal} = controller;
    setLoading(true);
    setModelError('');
    void discoverChatOptions({scope: context.scope, includeUnpreparedModels: true}, {signal}).then(({body}) => {
      if (!signal.aborted) setOptions(body.data.modelOptions);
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
  }, [visited, title, searchRevision]);

  const navigation = useRef<AbortController | null>(null);

  async function open(id: string, to: Tab) {
    if (interaction.unsafeToLeave && id !== linked) {
      setRouteError('请先在原会话核对浏览器里的待确认操作。');
      return;
    }
    navigation.current?.abort();
    const controller = new AbortController();
    navigation.current = controller;
    setRouteError('');
    setOpening(true);
    try {
      const {body: {data: {link}}} = await articleConversationOrigin(context.scope, id, {signal: controller.signal});
      if (!link || link.conversationId !== id || link.target.articleId !== target.articleId ||
        link.target.scope.tenantId !== target.scope.tenantId || link.target.scope.workspaceId !== target.scope.workspaceId)
        throw new Error('此会话与当前文章没有可用关联。');
      const {body: {data: detail}} = await getConversation({
        scope: context.scope,
        conversationId: id
      }, {signal: controller.signal});
      if (controller.signal.aborted || detail.conversationId !== id || !await current.current.finishEdit() || controller.signal.aborted) return;
      current.current.openPrepared(detail);
      setInteraction({pending: false, active: false});
      setLinked(id);
      setTab(to);
    } catch (error) {
      if (!controller.signal.aborted) setRouteError(error instanceof Error ? error.message : '无法打开该会话。');
    } finally {
      if (navigation.current === controller) setOpening(false);
    }
  }

  const latestOpen = useRef(open);
  latestOpen.current = open;
  useEffect(() => {
    if (!visited) return;
    const savedId = readValue<string>(storageKey(context, 'selectedConversation', directoryId)).value;
    if (props.initialConversationId) void latestOpen.current(props.initialConversationId, 'messages');
    else if (savedId) void latestOpen.current(savedId, 'tasks');
    return () => navigation.current?.abort();
  }, [visited, props.initialConversationId, context, directoryId]);

  function chooseModel(key: string) {
    const option = options.find(item => modelOptionKey(item) === key);
    setPreferenceError('');
    setModel(key);
    setBudget(option?.budgetRefs.length === 1 ? option.budgetRefs[0] : undefined);
    setLimits(option ? {
      maxInputTokens: String(option.defaults.maxInputTokens), maxOutputTokens: String(option.defaults.maxOutputTokens),
      timeoutSeconds: String(option.defaults.timeoutSeconds),
    } : null);
  }

  function applyPreferences() {
    if (!selectedModel || !budget) return;
    const next: ChatTestConfig = {
      ...context.scope,
      bindingId: selectedModel.binding.id, bindingVersion: selectedModel.binding.version,
      capabilityId: selectedModel.capability.id, capabilityVersion: selectedModel.capability.version,
      budgetRef: budget, ...selectedModel.defaults,
      ...(limits && {
        maxInputTokens: Number(limits.maxInputTokens),
        maxOutputTokens: Number(limits.maxOutputTokens),
        timeoutSeconds: Number(limits.timeoutSeconds)
      }),
      temperature: null, topP: null,
    };
    if (!selectedChatConfigSchema(selectedModel).safeParse(next).success) {
      setPreferenceError('请核对预算、输入输出上限和超时。');
      return;
    }
    if (!writeValue(configKey, next)) {
      setPreferenceError('浏览器暂时无法保存发送偏好。');
      return;
    }
    setApplied(next);
    setLimits({
      maxInputTokens: String(next.maxInputTokens),
      maxOutputTokens: String(next.maxOutputTokens),
      timeoutSeconds: String(next.timeoutSeconds),
    });
    setPreferenceError('');
  }

  const pane = (key: Tab, child: React.ReactNode) => <div
    className={key === 'messages' || key === 'directory' ? 'article-ai-fill' : 'article-ai-scroll'}>{child}</div>;
  return <section className="article-ai-sidebar" aria-label="文章 AI">
    <Flex vertical gap={6} className="article-ai-model">
      <Select aria-label="文章 AI 可用模型" placeholder="选择文章 AI 模型" value={model} loading={loading}
              showSearch={{optionFilterProp: 'label'}} onChange={key => chooseModel(key)} disabled={budgetUnsafe}
              options={options.map(item => ({
                value: modelOptionKey(item),
                label: `${item.displayName} · ${item.binding.version}${item.budgetRefs.length ? '' : ' · 预算待准备'}`
              }))}/>
      <Typography.Text type="secondary">
        {config ? `已应用 ${appliedOption?.displayName} · ${config.budgetRef}` : '请选择模型并应用可用预算'}
        {dirty && model ? ' · 有待应用选择' : ''}
      </Typography.Text>
      {selectedModel && (dirty || !config) && <Flex wrap gap={6} align="center">
        <Select aria-label="文章 AI 兼容预算" placeholder="兼容预算" value={budget} onChange={setBudget}
                options={selectedModel.budgetRefs.map(value => ({value, label: value}))}/>
        <Button size="small" disabled={!budget || budgetUnsafe} onClick={applyPreferences}>应用发送偏好</Button>
        {config && <Button size="small" onClick={() => {
          setModel(modelOptionKey(appliedOption!));
          setBudget(config.budgetRef);
          setLimits({
            maxInputTokens: String(config.maxInputTokens),
            maxOutputTokens: String(config.maxOutputTokens),
            timeoutSeconds: String(config.timeoutSeconds)
          });
        }}>取消修改</Button>}
      </Flex>}
      {selectedModel?.resourceId && !selectedModel.budgetRefs.length && <details>
        <summary>准备兼容预算</summary>
        <ModelUsagePreparationPanel context={context}
                                    target={{resourceId: selectedModel.resourceId, binding: selectedModel.binding}}
                                    onPrepared={() => setModelRevision(n => n + 1)} onUnsafeChange={setBudgetUnsafe}/>
      </details>}
      {preferenceError && <Alert type="warning" title={preferenceError}/>}
      {modelError && <Alert type="warning" title={modelError}
                            action={<Button size="small" onClick={() => setModelRevision(n => n + 1)}>重试</Button>}/>}
      {active && !loading && !modelError && !options.length &&
        <Typography.Text type="secondary">该工作空间暂无可用模型。</Typography.Text>}
      {directoryRestricted && <Alert type="warning" title="当前文章的关联会话不可读。"
                                     action={<Button size="small"
                                                     onClick={() => setSearchRevision(n => n + 1)}>重新核对权限</Button>}/>}
      {opening && <Typography.Text role="status">正在核对文章会话…</Typography.Text>}
      {routeError && <Alert type="warning" title={routeError}/>}
      {notice && <Typography.Text role="status">{notice}</Typography.Text>}
    </Flex>
    <Tabs className="article-ai-tabs" size="small" activeKey={tab} onChange={value => setTab(value as Tab)}
          destroyOnHidden={false} items={[
      {
        key: 'tasks',
        label: '写作任务',
        children: pane('tasks', visited && <ArticleAiPanel {...props} close={() => undefined}
                                                           inlineTasks open sharedConfig={dirty ? null : config}/>)
      },
      {
        key: 'directory', label: '会话列表', children: pane('directory', <ConversationDirectorySidebar
          directory={{...directory, hasPendingCreate: pendingCreate}} writable={writable}
          readBlocked={directoryRestricted} createBesideSearch
          onCreate={() => setCreation(true)}
          onOpen={id => void open(id, 'messages')}
          presentation={{
            onConfigure: id => void open(id, 'settings'), mouseShortcuts: true, hideUnavailableActions: true,
            emptyText: title ? '没有匹配的关联会话。' : '此文章还没有关联会话。'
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
        key: 'settings', label: '会话配置', children: pane('settings', <>
          {conversation ? <ChatConversationDefaults key={conversation.conversationId} context={context}
                                                    conversationId={conversation.conversationId}
                                                    writable={writable} active={active && tab === 'settings'}/> :
            <Button onClick={() => setTab('directory')}>选择或创建会话</Button>}
          <details>
            <summary>发送偏好 · 仅此浏览器</summary>
            {limits && <Flex vertical gap={6}>
              {([
                ['maxInputTokens', '输入 Token 上限'], ['maxOutputTokens', '输出 Token 上限'], ['timeoutSeconds', '超时秒数'],
              ] as const).map(([field, label]) => <label key={field}>{label}
                <Input type="number" min={1} aria-label={label} value={limits[field]} onChange={event =>
                  setLimits({...limits, [field]: event.target.value})}/></label>)}
              <Button disabled={!selectedModel || !budget} onClick={applyPreferences}>应用发送偏好</Button>
            </Flex>}
          </details>
          {conversation && <ArticleChatInfo context={context} conversation={conversation} articleTitle={props.title}
                                            space={workspace?.name ?? target.scope.workspaceId}
                                            active={active && tab === 'settings'} onOpen={() => props.onNavigate(() =>
            history.push(`/AI/ChatNew?${new URLSearchParams({articleConversation: conversation.conversationId, ...target.scope})}`))}/>}
        </>)
      },
      {
        key: 'messages', label: '消息列表', forceRender: !!conversation, children: pane('messages', conversation
          ? <BusinessChatPanel key={conversation.conversationId} config={config} conversation={conversation}
                               context={context}
                               options={options} dirty={!!dirty} t={t} onUpdated={directory.updateConversation}
                               onTitleUpdated={directory.onTitleUpdated}
                               onConfigurationRejected={() => setModelRevision(n => n + 1)} onChooseModel={chooseModel}
                               onOpenToolSettings={() => undefined}
                               onInteraction={setInteraction} writable={writable}
                               presentation={{
                                 workArea: directoryId, publicSend: true, modelPlacement: 'host',
                                 renderMaterialPicker: controls => <ArticleChatMaterials {...controls} target={target}
                                                                                         base={props.base}
                                                                                         active={active && tab === 'messages'}
                                                                                         clean={props.clean}
                                                                                         chapters={props.chapters}
                                                                                         capture={props.capture}/>,
                                 resultActions: {
                                   canShow: () => true,
                                   render: evidence => <ArticleChatProposalAction target={target} evidence={evidence}
                                                                                  onOpen={(candidate, availability) => setResult({
                                                                                    evidence: candidate,
                                                                                    availability
                                                                                  })}/>
                                 },
                               }}/>
          : <Button onClick={() => setTab('directory')}>选择或创建会话</Button>)
      },
    ]}/>
    {creation && <CreateArticleChat target={target} context={context} title={props.title} writable={writable}
                                    onClose={() => setCreation(false)} onPending={setPendingCreate}
                                    onCreated={id => {
                                      setCreation(false);
                                      setQuery('');
                                      setTitle('');
                                      setSearchRevision(n => n + 1);
                                      void open(id, 'messages');
                                    }}/>}
    {visited && !result && !adoptionRecovery &&
      (adoption.value || adoption.warning) &&
      <Button size="small" onClick={() => setAdoptionRecovery(true)}>核对原采纳操作</Button>}
    {visited && (result || adoptionRecovery) &&
      <ArticleChatProposal context={context} target={target} result={result} base={props.base} clean={props.clean}
                           editable={props.editable} instance={props.instance} capture={props.capture}
                           articleTitle={props.title}
                           onClose={() => {
                             setResult(null);
                             setAdoptionRecovery(false);
                           }} onAdopt={async (value, original, metadataOnly) => {
        await props.onAdopt(value, original, metadataOnly);
        setNotice(metadataOnly ? '文章摘要已采纳。' : '提案已采纳。');
      }}/>}
  </section>;
}

function ArticleChatInfo({context, conversation, articleTitle, space, active, onOpen}: {
  context: BrowserContext; conversation: import('@/services/arte-ai').ConversationResponse;
  articleTitle: string; space: string; active: boolean; onOpen: () => void;
}) {
  const execution = useConversationExecutionState(context.scope, conversation.conversationId, active);
  return <Flex vertical gap={4}>
    <Typography.Text strong>{conversation.title}</Typography.Text>
    <Typography.Text>关联文章 {articleTitle} · {space}</Typography.Text>
    <Typography.Text>最近活动 {new Date(conversation.updatedAt).toLocaleString('zh-CN')}</Typography.Text>
    <Typography.Text>{execution.loading ? '正在核对会话状态…' : execution.error ? '会话状态待核对' : execution.state?.activeExecution ? '有活动执行' : '无活动执行'}</Typography.Text>
    <Button onClick={onOpen}>在 ChatNew 打开</Button>
  </Flex>;
}

function CreateArticleChat({target, context, title, writable, onClose, onCreated, onPending}: {
  target: Props['target']; context: BrowserContext; title: string; writable: boolean;
  onClose: () => void; onCreated: (id: string) => void; onPending: (pending: boolean) => void;
}) {
  const key = storageKey(context, 'article-shared-chat-create', target.articleId);
  const [restored, setRestored] = useState(() => readValue<{ key: string; input: NewArticleConversation }>(key));
  const [name, setName] = useState(`${title}会话`.slice(0, 256));
  const [settings, setSettings] = useState<ChatDefaultSettings>({assistant: null, tools: []});
  const [failure, setFailure] = useState('');
  const [busy, setBusy] = useState(false);
  const request = useRef<AbortController | null>(null);
  const choices = useChatSelectionDirectory(context, true);
  useEffect(() => {
    choices.open();
    return () => request.current?.abort();
  }, []);

  function submit() {
    const stored = readValue<{ key: string; input: NewArticleConversation }>(key);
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
    const value = stored.value ?? {key: crypto.randomUUID(), input: {target, title: name.trim(), settings}};
    if (!writeValue(key, value)) {
      setFailure('浏览器无法保存原创建键，请检查存储。');
      return;
    }
    setRestored({value, warning: null});
    onPending(true);
    setBusy(true);
    setFailure('');
    const controller = new AbortController();
    request.current = controller;
    void createArticleChat(value.input, value.key, {signal: controller.signal}).then(({body: {data}}) => {
      if (controller.signal.aborted) return;
      if (data.target.articleId !== target.articleId || data.target.scope.tenantId !== target.scope.tenantId ||
        data.target.scope.workspaceId !== target.scope.workspaceId || !data.conversationId)
        throw new Error('会话创建结果待核对。');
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
      if (!controller.signal.aborted) setBusy(false);
    });
  }

  return <Modal title={restored.value ? '确认原会话创建' : '新建文章会话'} open onCancel={onClose} onOk={submit}
                okText={restored.value ? '核对原创建' : '创建并打开消息'} cancelText="返回" confirmLoading={busy}
                okButtonProps={{disabled: !writable || !!restored.warning || (!restored.value && !name.trim())}}>
    <Flex vertical gap={8}>
      {restored.warning && <Alert type="warning" title={restored.warning}/>}
      {failure && <Alert type="warning" title={failure}/>}
      {restored.value ? <Typography.Text>{restored.value.input.title}</Typography.Text> : <>
        <Input aria-label="新会话名称" value={name} maxLength={256} onChange={event => setName(event.target.value)}/>
        <Select aria-label="新会话默认助手" placeholder="默认助手 · 无" allowClear loading={choices.loading}
                value={settings.assistant ? referenceKey(settings.assistant) : undefined}
                options={choices.assistants.map(item => ({
                  value: referenceKey(item.chatProfile),
                  label: item.displayName
                }))}
                onChange={value => setSettings({
                  ...settings,
                  assistant: choices.assistants.find(item => referenceKey(item.chatProfile) === value)?.chatProfile ?? null
                })}/>
        <Select mode="multiple" aria-label="新会话默认工具" placeholder="默认工具 · 无" loading={choices.loading}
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
    </Flex>
  </Modal>;
}
