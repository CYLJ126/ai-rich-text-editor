import React, {useEffect, useRef, useState} from 'react';
import {Alert, Button, Card, Empty, Flex, Form, Input, InputNumber, message, Select, Spin, Switch, Tag, Typography} from 'antd';
import {z} from 'zod';
import {readValue, removeValue, storageKey, writeValue} from '@/features/ainew/storage';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {
  type ActionConfiguration,
  actionConfigurationReceipt,
  type ActionOverride,
  type ActionRevision,
  type ActionRevisionRef,
  type ActionSummary,
  getActionConfiguration,
  listActionConfigurations,
  writeActionConfiguration,
} from '@/services/arte-ai/actionConfiguration';
import type {AiScope} from '@/services/arte-ai/types';

const pendingSchema = z.object({
  key: z.string().uuid(), entryId: z.string().min(1).max(256),
  path: z.enum(['saveRevision', 'setActiveRevision']), fields: z.record(z.string(), z.unknown()),
});
type Pending = z.infer<typeof pendingSchema>;
type Draft = Record<string, ActionOverride | null>;

function matches(first: ActionRevisionRef | null, second: ActionRevisionRef) {
  return first?.presetId === second.presetId && first.presetRevision === second.presetRevision;
}

function failure(error: unknown) {
  if (!(error instanceof AiApiError)) return '连接中断，请确认原操作或重新读取。';
  if (error.httpStatus === 409) return '配置已变化，请重新读取后核对。';
  if (error.httpStatus === 404) return 'AI 任务配置未启用，或该配置已不可访问。';
  if (error.httpStatus === 403) return '当前账号在此空间没有 AI 任务配置权限。';
  return error.desc || '暂时无法处理 AI 任务配置。';
}

export default function ActionConfigurationPanel({userId, scope, initialEntry, onDirty}: {
  userId: string;
  scope: AiScope;
  initialEntry?: string;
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
  const [catalog, setCatalog] = useState<ActionSummary[]>();
  const [catalogCursor, setCatalogCursor] = useState<string | null>(null);
  const [entry, setEntry] = useState(initial.pending?.entryId ?? initialEntry ?? '');
  const [detail, setDetail] = useState<ActionConfiguration>();
  const [base, setBase] = useState<ActionRevision | null>(null);
  const [draft, setDraft] = useState<Draft>({});
  const [dirty, setDirty] = useState(false);
  const [reload, setReload] = useState(0);
  const [loaded, setLoaded] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [messageApi, messageContext] = message.useMessage();
  const catalogRead = useRef<AbortController | null>(null);
  const historyRead = useRef<AbortController | null>(null);
  const pendingRef = useRef(pending);
  const action = detail?.definition.definitionRef.id === entry ? detail : undefined;

  useEffect(() => onDirty(dirty), [dirty, onDirty]);
  useEffect(() => () => onDirty(false), [onDirty]);

  useEffect(() => () => {
    run.current?.abort();
    catalogRead.current?.abort();
    historyRead.current?.abort();
  }, []);

  useEffect(() => {
    const controller = new AbortController();
    const credential = currentAiCredential();
    void listActionConfigurations(scope, null, {signal: controller.signal}).then(({body}) => {
      if (controller.signal.aborted || currentAiCredential() !== credential) return;
      setCatalog(body.data.records);
      setCatalogCursor(body.data.nextCursor);
      setEntry(current => current || body.data.records[0]?.entryId || '');
    }).catch(reason => {
      if (!controller.signal.aborted && credential === currentAiCredential()) {
        setCatalog(undefined);
        setError(failure(reason));
      }
    });
    return () => controller.abort();
  }, [scope, reload]);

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

  const readNextCatalog = async () => {
    if (!catalogCursor || catalogRead.current) return;
    const controller = new AbortController();
    const credential = currentAiCredential();
    catalogRead.current = controller;
    try {
      const {body} = await listActionConfigurations(scope, catalogCursor, {signal: controller.signal});
      if (controller.signal.aborted || credential !== currentAiCredential()) return;
      setCatalog(previous => [...(previous ?? []), ...body.data.records.filter(item => !previous?.some(p => p.entryId === item.entryId))]);
      setCatalogCursor(body.data.nextCursor);
    } catch (reason) {
      if (!controller.signal.aborted && credential === currentAiCredential()) setError(failure(reason));
    } finally {
      if (catalogRead.current === controller) catalogRead.current = null;
    }
  };

  const readNextHistory = async () => {
    const cursor = action?.history.nextCursor;
    if (!cursor || historyRead.current) return;
    const controller = new AbortController();
    const credential = currentAiCredential();
    historyRead.current = controller;
    try {
      const {body} = await getActionConfiguration(scope, entry, cursor, {signal: controller.signal});
      if (controller.signal.aborted || credential !== currentAiCredential()) return;
      setDetail(current => current?.definition.definitionRef.id === entry ? {
        ...body.data, history: {
          ...body.data.history,
          records: [...current.history.records, ...body.data.history.records.filter(item => !current.history.records.some(p => matches(p.ref, item.ref)))],
        }
      } : current);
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
      if (receipt.savedRevision) {
        setBase(receipt.savedRevision);
        setDraft(receipt.savedRevision.overrides);
        setDirty(false);
      }
      setLoaded(false);
      clearPending();
      if (operation.path === 'saveRevision') {
        void messageApi.success('个人版本已保存');
      } else {
        setNotice('使用版本已更新。');
      }
      setEntry(operation.entryId);
      setReload(value => value + 1);
    } catch (reason) {
      if (!current()) return;
      setError(failure(reason));
      if (reason instanceof AiApiError && reason.httpStatus >= 400 && reason.httpStatus < 500 && reason.httpStatus !== 408) {
        clearPending();
        setReload(value => value + 1);
      }
    } finally {
      if (run.current === controller) run.current = null;
      if (current()) setBusy(false);
    }
  }

  function start(path: Pending['path'], fields: Pending['fields']) {
    if (blocked || pendingRef.current || run.current || !action || !loaded) return;
    const operation: Pending = {
      key: crypto.randomUUID(), entryId: entry, path,
      fields: {...fields, expectedVersion: action.configurationVersion}
    };
    if (!writeValue(storage, operation)) {
      setError('浏览器无法保存原操作记录，请检查存储后重试。');
      return;
    }
    pendingRef.current = operation;
    setPending(operation);
    void execute(operation, false);
  }

  function edit(revision: ActionRevision | null) {
    setBase(revision);
    setDraft(revision?.overrides ?? {});
    setDirty(false);
  }

  function change(name: string, value: ActionOverride | null) {
    setDraft(previous => ({...previous, [name]: value}));
    setDirty(true);
  }

  const valueFor = (name: string) => Object.hasOwn(draft, name) ? draft[name] : action?.definition.fields[name]?.defaultValue;
  const invalid = !!action && (Object.keys(action.definition.fields).some(name => valueFor(name) == null) ||
    action.definition.ranges.some(({lower, upper}) => Number(valueFor(lower)) > Number(valueFor(upper))));
  const disabled = !!pending || busy || blocked || !loaded;
  return <Flex vertical gap={16}>
    {messageContext}
    {error && <Alert type="warning" showIcon title={error} action={<Button onClick={() => {
      setError('');
      setReload(value => value + 1);
    }}>重新读取</Button>}/>}
    {blocked && <Alert type="warning" title="原操作记录不可用，请检查浏览器存储后刷新。"/>}
    {pending && <Alert type="info" title="原配置操作待确认" action={<Button loading={busy}
                                                                            disabled={blocked}
                                                                            onClick={() => void execute(pending, true)}>确认原操作</Button>}/>}
    {notice && <Alert type="success" showIcon title={notice}/>}
    {!catalog && !error && <Spin/>}
    {catalog?.length === 0 && <Empty description="当前空间没有可配置的 AI 任务"/>}
    {!!catalog?.length && <Flex gap={8} align="center">
      <Select aria-label="AI 任务" value={entry || undefined} disabled={!!pending || dirty}
              options={catalog.map(item => ({value: item.entryId, label: item.title}))} onChange={value => {
        setDetail(undefined);
        setEntry(value);
        edit(null);
      }}/>
      {catalogCursor && <Button onClick={() => void readNextCatalog()}>更多任务</Button>}
    </Flex>}
    {entry && !loaded && <Spin/>}
    {catalog && action && <>
      <Card size="small" title={`${action.definition.title} · 使用版本`}>
        <Flex gap={8} align="center" wrap>
          <Tag color={action.active.available ? 'blue' : 'orange'}>{action.active.selection === 'SYSTEM_DEFAULT'
            ? '系统默认' : `个人 v${action.active.ref?.presetRevision}${action.active.available ? '' : '（已不可用）'}`}</Tag>
          <Button disabled={disabled || action.active.selection === 'SYSTEM_DEFAULT'}
                  onClick={() => start('setActiveRevision', {selection: 'SYSTEM_DEFAULT'})}>使用系统默认</Button>
        </Flex>
      </Card>
      <Card size="small" title={base ? `编辑个人 v${base.ref.presetRevision}` : '新增个人版本'}>
        <Form layout="vertical" onFinish={() => start('saveRevision', {
          definitionRef: action.definition.definitionRef, presetId: (base ?? action.history.records[0])?.ref.presetId,
          fromPresetRevision: base?.ref.presetRevision,
          overrides: Object.fromEntries(Object.entries(action.definition.fields)
            .map(([name]) => [name, valueFor(name)]).filter(([name, value]) => value !== action.definition.fields[String(name)].defaultValue)),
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
          <Flex gap={8} wrap>
            <Button type="primary" htmlType="submit" disabled={disabled || invalid}>保存为新版本</Button>
            {dirty && <Button disabled={disabled} onClick={() => edit(base)}>放弃修改</Button>}
          </Flex>
        </Form>
      </Card>
      <Card size="small" title="个人版本历史">
        {action.history.records.length === 0 && <Empty description="暂无个人版本"/>}
        <Flex vertical gap={8}>
          {action.history.records.map(revision => {
            const active = matches(action.active.ref, revision.ref);
            const compatible = revision.definitionRef.version === action.definition.definitionRef.version;
            return <Flex key={`${revision.ref.presetId}:${revision.ref.presetRevision}`} gap={8} align="center" wrap>
              <Typography.Text>{`个人 v${revision.ref.presetRevision}`}</Typography.Text>
              {active && <Tag color="green">使用中</Tag>}
              {!compatible && <Tag>基准已更新</Tag>}
              <Button size="small" disabled={disabled || dirty} onClick={() => edit(revision)}>基于此版本编辑</Button>
              <Button size="small" disabled={disabled || active || !compatible}
                      onClick={() => start('setActiveRevision',
                        {selection: 'PERSONAL', ...revision.ref})}>设为使用版本</Button>
            </Flex>;
          })}
          {action.history.nextCursor && <Button onClick={() => void readNextHistory()}>更多历史版本</Button>}
        </Flex>
      </Card>
    </>}
  </Flex>;
}
