import React, {useCallback, useEffect, useId, useRef, useState} from 'react';
import {
  Alert,
  Button,
  Card,
  Dropdown,
  Empty,
  Flex,
  Form,
  Input,
  InputNumber,
  message,
  Modal,
  Select,
  Spin,
  Switch,
  Tag,
  Typography
} from 'antd';
import {DownOutlined, SearchOutlined, UpOutlined} from '@ant-design/icons';
import {z} from 'zod';
import MasterDetailLayout from '@/components/MasterDetailLayout';
import ViewportPage from '@/components/MasterDetailLayout/ViewportPage';
import {readValue, removeValue, storageKey, writeValue} from '@/features/ainew/storage';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {
  ACTION_CONFIGURATION_CHANGED,
  type ActionActive,
  type ActionConfiguration,
  actionConfigurationReceipt,
  type ActionOverride,
  type ActionRevision,
  type ActionRevisionRef,
  type ActionSummary,
  type ActionVersionFilter,
  getActionConfiguration,
  listActionConfigurations,
  type PersonalMessageTemplate,
  type TemplateIssue,
  validateActionTemplate,
  writeActionConfiguration,
} from '@/services/arte-ai/actionConfiguration';
import type {AiScope} from '@/services/arte-ai/types';
import {useToolPage} from './useToolPage';
import ActionMessageTemplateEditor from './ActionMessageTemplateEditor';
import ActionTemplateTrialPanel, {hasTrialRecords} from './ActionTemplateTrialPanel';

const pendingSchema = z.object({
  key: z.string().uuid(), entryId: z.string().min(1).max(256),
  path: z.enum(['saveRevision', 'setActiveRevision', 'setEnabled']), fields: z.record(z.string(), z.unknown()),
});
type Pending = z.infer<typeof pendingSchema>;
type Draft = Record<string, ActionOverride | null>;
type VersionSelection = {selection: 'SYSTEM_DEFAULT'} | ({selection: 'PERSONAL'} & ActionRevisionRef);
const versionOptions: {value: ActionVersionFilter | 'ALL'; label: string}[] = [
  {value: 'ALL', label: '全部版本'},
  {value: 'SYSTEM_DEFAULT', label: '系统默认'},
  {value: 'PERSONAL', label: '个人版本'},
  {value: 'UNAVAILABLE', label: '当前版本不可用'},
];

function activeVersion(active: ActionActive) {
  const version = active.selection === 'SYSTEM_DEFAULT' ? '系统默认' : `个人 v${active.ref?.presetRevision}`;
  return active.available ? version : `${version}（已不可用）`;
}

function matches(first: ActionRevisionRef | null, second: ActionRevisionRef) {
  return first?.presetId === second.presetId && first.presetRevision === second.presetRevision;
}

function appendHistory(current: ActionConfiguration | undefined, next: ActionConfiguration): ActionConfiguration {
  if (!current) return next;
  return {...next, history: {
    ...next.history,
    records: [...current.history.records, ...next.history.records.filter(item =>
      !current.history.records.some(previous => matches(previous.ref, item.ref)))],
  }};
}

function failure(error: unknown) {
  if (!(error instanceof AiApiError)) return '连接中断，请确认原操作或重新读取。';
  if (error.httpStatus === 409) return '配置已变化，请重新读取后核对。';
  if (error.httpStatus === 404) return 'AI 任务配置未启用，或该配置已不可访问。';
  if (error.httpStatus === 403) return '当前账号在此空间没有 AI 任务配置权限。';
  return error.desc || '暂时无法处理 AI 任务配置。';
}

export default function ActionConfigurationPanel({userId, scope, initialEntry, trialSourceId, onDirty}: {
  userId: string;
  scope: AiScope;
  initialEntry?: string;
  trialSourceId?: string;
  onDirty(dirty: boolean): void;
}) {
  const storage = storageKey({userId, scope}, 'action-configuration-command');
  const [initial] = useState(() => {
    const stored = readValue<unknown>(storage);
    if (stored.value == null) return {blocked: !!stored.warning, pending: null};
    const parsed = pendingSchema.safeParse(stored.value);
    return parsed.success ? {blocked: false, pending: parsed.data} : {blocked: true, pending: null};
  });
  const [blocked, setBlocked] = useState(initial.blocked);
  const [pending, setPending] = useState(initial.pending);
  const [busy, setBusy] = useState(false);
  const run = useRef<AbortController | null>(null);
  const [keyword, setKeyword] = useState('');
  const [versionFilter, setVersionFilter] = useState<ActionVersionFilter | 'ALL'>('ALL');
  const [expandedEntries, setExpandedEntries] = useState<Set<string>>(() => new Set());
  const cardDetailsId = useId();
  const [entry, setEntry] = useState(initial.pending?.entryId ?? initialEntry ?? '');
  const [nextEntry, setNextEntry] = useState<string>();
  const [detail, setDetail] = useState<ActionConfiguration>();
  const [base, setBase] = useState<ActionRevision | null>(null);
  const [draft, setDraft] = useState<Draft>({});
  const [messageTemplate, setMessageTemplate] = useState<PersonalMessageTemplate>();
  const [issues, setIssues] = useState<TemplateIssue[]>([]);
  const [validating, setValidating] = useState(false);
  const [trialOpen, setTrialOpen] = useState(!!trialSourceId);
  const validation = useRef<AbortController | null>(null);
  const [dirty, setDirty] = useState(false);
  const [reload, setReload] = useState(0);
  const [catalogRevision, setCatalogRevision] = useState(0);
  const [loaded, setLoaded] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [messageApi, messageContext] = message.useMessage();
  const historyRead = useRef<AbortController | null>(null);
  const pendingRef = useRef(pending);
  const action = detail?.definition.definitionRef.id === entry ? detail : undefined;
  const loadCatalog = useCallback(async (cursor: string | null, signal: AbortSignal) => {
    const credential = currentAiCredential();
    const response = await listActionConfigurations(scope, cursor, {signal}, {
      keyword: keyword || undefined,
      versionFilter: versionFilter === 'ALL' ? undefined : versionFilter,
    });
    if (credential !== currentAiCredential()) throw new DOMException('Account changed', 'AbortError');
    const page = response.body.data;
    return {...response, body: {...response.body, data: {...page, exhausted: page.nextCursor === null}}};
  }, [scope, keyword, versionFilter, catalogRevision]);
  const catalog = useToolPage(loadCatalog, failure);

  useEffect(() => {
    const first = catalog.records[0];
    if (first) setEntry(current => current || first.entryId);
  }, [catalog.records]);

  useEffect(() => onDirty(dirty), [dirty, onDirty]);
  useEffect(() => () => onDirty(false), [onDirty]);

  useEffect(() => () => {
    run.current?.abort();
    historyRead.current?.abort();
    validation.current?.abort();
  }, []);

  useEffect(() => {
    historyRead.current?.abort();
    if (!entry) return;
    const controller = new AbortController();
    const credential = currentAiCredential();
    setLoaded(false);
    void getActionConfiguration(scope, entry, null, {signal: controller.signal}).then(({body}) => {
      if (controller.signal.aborted || credential !== currentAiCredential()) return;
      setDetail(body.data);
    }).catch(reason => {
      if (!controller.signal.aborted && credential === currentAiCredential()) {
        setDetail(undefined);
        setError(failure(reason));
      }
    }).finally(() => {
      if (!controller.signal.aborted && credential === currentAiCredential()) setLoaded(true);
    });
    return () => controller.abort();
  }, [scope, entry, reload]);

  const readNextHistory = async () => {
    const cursor = action?.history.nextCursor;
    if (!cursor || historyRead.current) return;
    const controller = new AbortController();
    const credential = currentAiCredential();
    historyRead.current = controller;
    try {
      const {body} = await getActionConfiguration(scope, entry, cursor, {signal: controller.signal});
      if (controller.signal.aborted || credential !== currentAiCredential()) return;
      setDetail(current => current?.definition.definitionRef.id === entry ? appendHistory(current, body.data) : current);
    } catch (reason) {
      if (!controller.signal.aborted && credential === currentAiCredential()) setError(failure(reason));
    } finally {
      if (historyRead.current === controller) historyRead.current = null;
    }
  };

  function clearPending() {
    if (!removeValue(storage)) {
      setBlocked(true);
      setError('浏览器无法清理原操作记录，请刷新后确认。');
    }
    pendingRef.current = null;
    setPending(null);
  }

  async function execute(operation: Pending, recover: boolean) {
    if (run.current || blocked) return;
    const controller = new AbortController();
    run.current = controller;
    const credential = currentAiCredential();
    const options = {signal: controller.signal};
    const current = () => !controller.signal.aborted && credential === currentAiCredential();
    const refresh = () => {
      setCatalogRevision(value => value + 1);
      if (operation.entryId === entry) {
        setLoaded(false);
        setReload(value => value + 1);
      }
    };
    const write = () => writeActionConfiguration(operation.path, {
      ...operation.fields,
      scope,
      entryId: operation.entryId
    }, operation.key, options);
    setBusy(true);
    setError('');
    setNotice('');
    try {
      const response = recover ? await actionConfigurationReceipt(scope, operation.entryId, operation.key, options).catch(reason => {
        if (current() && reason instanceof AiApiError && reason.httpStatus === 404) return write();
        throw reason;
      }) : await write();
      if (!current()) return;
      const receipt = response.body.data;
      if (receipt.operationKey !== operation.key) throw new Error('Unexpected configuration receipt');
      clearPending();
      window.dispatchEvent(new CustomEvent(ACTION_CONFIGURATION_CHANGED, {detail: scope}));
      if (operation.path === 'saveRevision') {
        if (receipt.savedRevision && operation.entryId === entry) edit(receipt.savedRevision);
        void messageApi.success('个人版本已保存');
      } else if (operation.path === 'setEnabled') {
        void messageApi.success(receipt.active.enabled === false ? '任务已停用' : '任务已启用');
      } else if (operation.entryId === entry) {
        setNotice('使用版本已更新。');
      } else {
        void messageApi.success('使用版本已更新');
      }
      refresh();
    } catch (reason) {
      if (!current()) return;
      setError(failure(reason));
      if (reason instanceof AiApiError) {
        const payload = reason.body as {data?: {issues?: TemplateIssue[]}} | null;
        if (Array.isArray(payload?.data?.issues)) setIssues(payload.data.issues);
      }
      if (reason instanceof AiApiError && (reason.httpStatus >= 400 && reason.httpStatus < 500 && reason.httpStatus !== 408
          || reason.code === '205060' || reason.code === '205030' || reason.code === '205028')) {
        clearPending();
        refresh();
      }
    } finally {
      if (run.current === controller) run.current = null;
      if (current()) setBusy(false);
    }
  }

  function start(path: Pending['path'], fields: Pending['fields'], target = loaded ? action : undefined) {
    return target ? startForEntry(path, fields, target.definition.definitionRef.id, target.configurationVersion) : false;
  }

  function startForEntry(path: Pending['path'], fields: Pending['fields'], entryId: string, expectedVersion?: string) {
    if (blocked || pendingRef.current || run.current || expectedVersion === undefined) return false;
    const operation: Pending = {
      key: crypto.randomUUID(), entryId, path, fields: {...fields, expectedVersion}
    };
    if (!writeValue(storage, operation)) {
      setError('浏览器无法保存原操作记录，请检查存储后重试。');
      return false;
    }
    pendingRef.current = operation;
    setPending(operation);
    void execute(operation, false);
    return true;
  }

  function clearValidation() {
    validation.current?.abort();
    validation.current = null;
    setValidating(false);
    setIssues([]);
  }

  function edit(revision: ActionRevision | null) {
    clearValidation();
    setBase(revision);
    setDraft(revision?.overrides ?? {});
    setMessageTemplate(revision?.messageTemplate);
    setDirty(false);
  }

  function editTemplate(value?: PersonalMessageTemplate) {
    clearValidation();
    setMessageTemplate(value);
    setDirty(true);
  }

  function change(name: string, value: ActionOverride | null) {
    clearValidation();
    setDraft(previous => ({...previous, [name]: value}));
    setDirty(true);
  }

  function switchEntry(value: string) {
    setDetail(undefined);
    setLoaded(false);
    setError('');
    setNotice('');
    setEntry(value);
    setTrialOpen(value === initialEntry && !!trialSourceId);
    edit(null);
  }

  const valueFor = (name: string) => Object.hasOwn(draft, name) ? draft[name] : action?.definition.fields[name]?.defaultValue;
  const invalid = !!action && (Object.keys(action.definition.fields).some(name => valueFor(name) == null) ||
    action.definition.ranges.some(({lower, upper}) => Number(valueFor(lower)) > Number(valueFor(upper))));
  const overrides = Object.fromEntries(Object.entries(action?.definition.fields ?? {}).flatMap(([name, field]) => {
    const value = valueFor(name);
    return value != null && value !== field.defaultValue ? [[name, value]] : [];
  }));
  const editor = action?.templateEditor;
  const canOpenTrials = editor || (action && hasTrialRecords(userId, scope, entry));

  async function validate() {
    if (!action || !editor || invalid || validation.current) return;
    const controller = new AbortController();
    const credential = currentAiCredential();
    const current = () => !controller.signal.aborted && credential === currentAiCredential();
    validation.current = controller;
    setValidating(true);
    setIssues([]);
    try {
      const {body} = await validateActionTemplate({scope, entryId: entry, definitionRef: action.definition.definitionRef,
        overrides, messageTemplate}, {signal: controller.signal});
      if (!current()) return;
      setIssues(body.data.issues);
      if (body.data.valid) void messageApi.success('模板校验通过');
    } catch (reason) {
      if (current()) setError(failure(reason));
    } finally {
      if (validation.current === controller) {
        validation.current = null;
        if (current()) setValidating(false);
      }
    }
  }

  const disabled = !!pending || busy || blocked || !loaded;
  const detailPane = <Flex vertical gap={16} className="tool-action-detail-pane">
    {action && <Card size="small" title="个人版本历史" className="tool-action-history"
                     classNames={{body: 'tool-action-history-body tiny-scrollbar'}}
                     role="region" aria-label="个人版本历史">
      {action.history.records.length === 0 && <Empty description="暂无个人版本"/>}
      <Flex vertical gap={8}>
        {action.history.records.map(revision => {
          const active = matches(action.active.ref, revision.ref);
          const compatible = revision.definitionRef.version === action.definition.definitionRef.version;
          return <Flex key={`${revision.ref.presetId}:${revision.ref.presetRevision}`} gap={8} align="center" wrap>
            <Typography.Text strong={active} aria-current={active || undefined}>
              {`个人 v${revision.ref.presetRevision}`}
            </Typography.Text>
            <Button size="small" disabled={disabled || dirty} onClick={() => edit(revision)}>基于此版本编辑</Button>
            <Button size="small" disabled={disabled || active || !compatible}
                    onClick={() => start('setActiveRevision',
                      {selection: 'PERSONAL', ...revision.ref})}>设为使用版本</Button>
          </Flex>;
        })}
        {action.history.nextCursor && <Button onClick={() => void readNextHistory()}>更多历史版本</Button>}
      </Flex>
    </Card>}
    {error && <Alert type="warning" showIcon title={error} action={<Button onClick={() => {
      setError('');
      setReload(value => value + 1);
      setCatalogRevision(value => value + 1);
    }}>重新读取</Button>}/>}
    {blocked && <Alert type="warning" title="原操作记录不可用，请检查浏览器存储后刷新。"/>}
    {pending && <Alert type="info" title="原配置操作待确认" action={<Button loading={busy}
                                                                            disabled={blocked}
                                                                            onClick={() => void execute(pending, true)}>确认原操作</Button>}/>}
    {notice && <Alert type="success" showIcon title={notice}/>}
    {!entry && !catalog.loading && !catalog.error && <Empty description="请选择要配置的 AI 任务"/>}
    {entry && !loaded && <Spin/>}
    {action && <Card size="small" title={base ? `编辑个人 v${base.ref.presetRevision}` : '新增个人版本'}>
      <Form layout="vertical" onFinish={() => start('saveRevision', {
        definitionRef: action.definition.definitionRef, presetId: (base ?? action.history.records[0])?.ref.presetId,
        fromPresetRevision: base?.ref.presetRevision,
        overrides,
        ...(editor && {templateMode: messageTemplate ? 'OVERRIDE' : 'INHERIT', messageTemplate}),
      })}>
        {Object.entries(action.definition.fields).map(([name, field]) => {
          const label = `action-field-${name}`;
          const value = valueFor(name);
          return <Form.Item key={name} label={field.title} htmlFor={label}>
            {field.kind === 'BOOLEAN' ? <Switch id={label} aria-label={field.title} checked={value === true}
                                                disabled={disabled}
                                                onChange={next => change(name, next)}/> : field.kind === 'INTEGER'
              ?
              <InputNumber id={label} value={typeof value === 'number' ? value : null} min={field.min} max={field.max}
                           precision={0}
                           disabled={disabled} onChange={next => change(name, next)}/>
              : <Input.TextArea id={label} value={typeof value === 'string' ? value : ''} maxLength={field.max}
                                disabled={disabled} autoSize={{minRows: 2, maxRows: 6}}
                                onChange={event => change(name, event.target.value)}/>}
          </Form.Item>;
        })}
        {invalid && <Typography.Text type="danger">请填写有效的数值范围，最小值不能大于最大值。</Typography.Text>}
        {editor && <div className="tool-action-message-editor">
          <ActionMessageTemplateEditor contract={editor} value={messageTemplate} onChange={editTemplate}
                                       disabled={disabled || invalid} issues={issues} onValidate={() => void validate()}
                                       validating={validating}/>
        </div>}
        <Flex gap={8} wrap>
          <Button type="primary" htmlType="submit" disabled={disabled || invalid}>保存为新版本</Button>
          {dirty && <Button disabled={disabled} onClick={() => edit(base)}>放弃修改</Button>}
          {canOpenTrials && <Button onClick={() => setTrialOpen(open => !open)}>{trialOpen ? '收起试跑面板' : editor ? '预览试跑' : '查看试跑记录'}</Button>}
        </Flex>
      </Form>
    </Card>}
    {action && canOpenTrials && trialOpen && <ActionTemplateTrialPanel key={entry} userId={userId} scope={scope}
      configuration={action} sourceId={entry === initialEntry ? trialSourceId : undefined}
      invalid={invalid} overrides={overrides} messageTemplate={messageTemplate} readOnly={!editor}/>}
  </Flex>;

  return <ViewportPage as="section" className="tool-action-configuration" label="AI 任务配置">
    {messageContext}
    <Modal title="有尚未保存的配置" open={nextEntry !== undefined}
           okText="放弃并切换" cancelText="继续编辑" onCancel={() => setNextEntry(undefined)}
           onOk={() => {
             if (nextEntry && !pendingRef.current && !run.current) switchEntry(nextEntry);
             setNextEntry(undefined);
           }}>切换任务将放弃当前表单的修改。</Modal>
    <MasterDetailLayout label="AI 任务" actions={[]} selectedKey={entry}
                        onSelect={value => {
                          if (value === entry || pendingRef.current || run.current) return;
                          if (dirty) setNextEntry(value);
                          else switchEntry(value);
                        }}
                        listHeader={<div className="tool-action-filters">
                          <Input.Search aria-label="搜索 AI 任务" placeholder="搜索任务名称或标识" maxLength={100}
                                        allowClear onSearch={value => setKeyword(value.trim())}
                                        enterButton={<Button aria-label="搜索" icon={<SearchOutlined/>}/>}/>
                          <Select aria-label="使用版本筛选" value={versionFilter} onChange={setVersionFilter}
                                  options={versionOptions}/>
                        </div>}
                        emptyText={catalog.loading ? '正在读取 AI 任务…' : catalog.error ? '无法读取 AI 任务。'
                          : keyword || versionFilter !== 'ALL' ? '没有匹配的 AI 任务。' : '当前空间没有可配置的 AI 任务。'}
                        items={catalog.records.map(item => {
                          const expanded = expandedEntries.has(item.entryId);
                          const detailsId = `${cardDetailsId}-${item.entryId}`;
                          return {
                            key: item.entryId, label: `配置 ${item.title}`, disabled: !!pending || busy,
                            inlineActions: true,
                            content: <Typography.Text strong ellipsis className="tool-action-card-title"
                                                      title={item.title}>{item.title}</Typography.Text>,
                            actions: <>
                              <ActionVersionDropdown scope={scope} task={item} disabled={!!pending || busy || blocked}
                                                     onActivate={(configuration, selection) =>
                                                       start('setActiveRevision', {...selection}, configuration)}/>
                              <Switch size="small" aria-label={`启用 ${item.title}`}
                                      checked={item.active.enabled !== false}
                                      loading={busy && pending?.path === 'setEnabled' && pending.entryId === item.entryId}
                                      disabled={!!pending || busy || blocked || item.configurationVersion === undefined}
                                      onChange={enabled => startForEntry('setEnabled', {enabled}, item.entryId, item.configurationVersion)}/>
                              <Button type="text" size="small" className="tool-action-card-expand"
                                      icon={expanded ? <UpOutlined/> : <DownOutlined/>} aria-expanded={expanded}
                                      aria-controls={expanded ? detailsId : undefined}
                                      aria-label={`${expanded ? '收起' : '展开'} ${item.title} 的版本详情`}
                                      onClick={() => setExpandedEntries(previous => {
                                        const next = new Set(previous);
                                        if (next.has(item.entryId)) next.delete(item.entryId);
                                        else next.add(item.entryId);
                                        return next;
                                      })}/>
                            </>,
                            details: expanded && <div id={detailsId} role="region" aria-label={`${item.title} 的版本详情`}>
                              <ActionVersionDetails scope={scope} entryId={item.entryId}/>
                            </div>,
                          };
                        })}
                        listFooter={catalog.error || catalog.cursor ? <div className="tool-action-pagination">
                          {catalog.error ? <Alert type="warning" showIcon title={catalog.error}
                                                   action={<Button onClick={catalog.cursor ? catalog.more : catalog.refresh}>重试</Button>}/>
                            : <Button loading={catalog.loading} onClick={catalog.more}>继续加载</Button>}
                        </div> : undefined}>
      {detailPane}
    </MasterDetailLayout>
  </ViewportPage>;
}

function ActionVersionDetails({scope, entryId}: {scope: AiScope; entryId: string}) {
  const [configuration, setConfiguration] = useState<ActionConfiguration>();
  const [error, setError] = useState('');
  const [reload, setReload] = useState(0);

  useEffect(() => {
    const controller = new AbortController();
    const credential = currentAiCredential();
    const current = () => !controller.signal.aborted && credential === currentAiCredential();
    void getActionConfiguration(scope, entryId, null, {signal: controller.signal}).then(({body}) => {
      if (!current()) return;
      if (body.data.definition.definitionRef.id !== entryId) throw new Error('Unexpected action configuration');
      setConfiguration(body.data);
    }).catch(reason => {
      if (current()) setError(failure(reason));
    });
    return () => controller.abort();
  }, [scope, entryId, reload]);

  if (error) return <Flex gap={4} align="center" wrap>
    <Typography.Text type="danger">{error}</Typography.Text>
    <Button type="link" size="small" onClick={() => {
      setError('');
      setReload(value => value + 1);
    }}>重试</Button>
  </Flex>;
  if (!configuration) return <Typography.Text type="secondary" role="status">正在读取版本详情…</Typography.Text>;
  const {active, definition, history, activeRevision} = configuration;
  if (!active.available) return <Typography.Text type="warning">当前使用版本已不可用。</Typography.Text>;

  const revision = activeRevision ?? history.records.find(item => matches(active.ref, item.ref));
  if (active.selection === 'PERSONAL' && !revision)
    return <Typography.Text type="warning">无法读取当前使用的个人版本。</Typography.Text>;

  const fields = Object.entries(definition.fields);
  if (fields.length === 0) return <Typography.Text type="secondary">无可配置参数。</Typography.Text>;
  return <dl className="tool-action-version-details">
    {fields.map(([name, field]) => {
      const value = revision?.overrides[name] ?? field.defaultValue;
      return <React.Fragment key={name}>
        <dt>{field.title}</dt>
        <dd>{typeof value === 'boolean' ? (value ? '开启' : '关闭') : value === '' ? '未设置' : value}</dd>
      </React.Fragment>;
    })}
  </dl>;
}

function ActionVersionDropdown({scope, task, disabled, onActivate}: {
  scope: AiScope;
  task: ActionSummary;
  disabled: boolean;
  onActivate(configuration: ActionConfiguration, selection: VersionSelection): boolean;
}) {
  const [open, setOpen] = useState(false);
  const [configuration, setConfiguration] = useState<ActionConfiguration>();
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const read = useRef<AbortController | null>(null);
  const popup = useRef<HTMLDivElement>(null);
  useEffect(() => () => {
    read.current?.abort();
    read.current = null;
  }, []);

  async function load(cursor: string | null) {
    if (read.current) return;
    const controller = new AbortController();
    const credential = currentAiCredential();
    const current = () => !controller.signal.aborted && credential === currentAiCredential();
    read.current = controller;
    setLoading(true);
    setError('');
    if (!cursor) setConfiguration(undefined);
    try {
      const {body} = await getActionConfiguration(scope, task.entryId, cursor, {signal: controller.signal});
      if (!current()) return;
      if (body.data.definition.definitionRef.id !== task.entryId) throw new Error('Unexpected action configuration');
      setConfiguration(previous => cursor ? appendHistory(previous, body.data) : body.data);
    } catch (reason) {
      if (current()) setError(failure(reason));
    } finally {
      if (read.current === controller) {
        read.current = null;
        setLoading(false);
      }
    }
  }

  function changeOpen(next: boolean) {
    setOpen(next);
    if (next) {
      void load(null);
    } else {
      read.current?.abort();
      read.current = null;
      setLoading(false);
    }
  }

  function versionRow(label: string, selection: VersionSelection, active: boolean, compatible = true) {
    return <Flex align="center" justify="space-between" gap={8}>
      <Flex align="center" gap={4} wrap>
        <Typography.Text>{label}</Typography.Text>
        {active && <Tag color="green">使用中</Tag>}
        {!compatible && <Tag>基准已更新</Tag>}
      </Flex>
      <Button size="small" aria-label={`设为使用版本 ${label}`} disabled={disabled || active || !compatible} onClick={() => {
        if (configuration && onActivate(configuration, selection)) changeOpen(false);
      }}>设为使用版本</Button>
    </Flex>;
  }

  const cursor = configuration?.history.nextCursor ?? null;
  return <Dropdown trigger={['click']} placement="bottomLeft" open={open} onOpenChange={changeOpen}
                   destroyOnHidden disabled={disabled} popupRender={() =>
      <Card size="small" className="tool-action-versions" role="group" aria-label={`${task.title} 的版本列表`}
            ref={popup} tabIndex={-1} onKeyDown={event => {
              if (event.key === 'Tab') event.stopPropagation();
            }}>
        <Flex vertical gap={8}>
          {configuration && <>
            {versionRow('系统默认', {selection: 'SYSTEM_DEFAULT'}, configuration.active.selection === 'SYSTEM_DEFAULT')}
            {configuration.history.records.map(revision =>
              <React.Fragment key={`${revision.ref.presetId}:${revision.ref.presetRevision}`}>
                {versionRow(`个人 v${revision.ref.presetRevision}`, {selection: 'PERSONAL', ...revision.ref},
                  matches(configuration.active.ref, revision.ref),
                  configuration.definition.definitionRef.version === revision.definitionRef.version)}
              </React.Fragment>)}
          </>}
          {loading && !configuration && <Spin/>}
          {error ? <Alert type="warning" showIcon title={error}
                          action={<Button size="small" onClick={() => void load(cursor)}>重试</Button>}/>
            : cursor && <Button size="small" loading={loading} onClick={() => void load(cursor)}>更多历史版本</Button>}
        </Flex>
      </Card>}>
    <button type="button" disabled={disabled} aria-expanded={open}
            aria-label={`选择 ${task.title} 的使用版本`}
            className="tool-action-version-trigger" onKeyDown={event => {
              if (open && event.key === 'Tab' && !event.shiftKey && popup.current) {
                event.preventDefault();
                event.stopPropagation();
                popup.current.focus();
              }
            }}>
      <Tag color={task.active.available ? 'green' : 'orange'} variant="filled" disabled={disabled}
           className="tool-action-version-tag">
        <span className="tool-action-version-label">{activeVersion(task.active)}</span>
        <DownOutlined aria-hidden/>
      </Tag>
    </button>
  </Dropdown>;
}
