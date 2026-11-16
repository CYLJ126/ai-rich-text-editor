import {Alert, Button, Card, Checkbox, Flex, Input, Select, Typography} from 'antd';
import {useEffect, useRef, useState} from 'react';
import {z} from 'zod';
import {modelOptionKey} from '@/features/ainew/config';
import {readValue, storageKey, writeValue} from '@/features/ainew/storage';
import type {ActionConfiguration, ActionOverride, PersonalMessageTemplate, TemplateIssue} from '@/services/arte-ai/actionConfiguration';
import {
  listTrialSamples, previewTemplateTrial, submitTemplateTrial, templateTrialReceipt, templateTrialResult,
  type TrialCandidate, type TrialComparison, type TrialOptions, type TrialResult, type TrialVariant
} from '@/services/arte-ai/actionTemplateTrial';
import {discoverChatOptions} from '@/services/arte-ai/configuration';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import type {AiScope, ChatModelOption} from '@/services/arte-ai/types';
import {describeTemplateIssue} from './ActionMessageTemplateEditor';

const trialRecord = z.object({
  prepareId: z.string().uuid(), key: z.string().uuid(), label: z.string(),
  invocationId: z.string().optional(),
});
type TrialRecord = z.infer<typeof trialRecord>;
const trialRecords = z.array(trialRecord).max(12);
const transientStates = new Set(['ACCEPTED', 'WAITING_APPROVAL', 'QUEUED', 'RUNNING']);

const fee = (value: TrialComparison['maximumFee']) => `${value.amount} ${value.currency}`;
const failure = (reason: unknown) => reason instanceof AiApiError ? reason.message : '操作未完成，请重试。';
const sameAccount = (signal: AbortSignal, credential: string | null) =>
  !signal.aborted && currentAiCredential() === credential;

export function hasTrialRecords(userId: string, scope: AiScope, entryId: string) {
  const stored = readValue(storageKey({userId, scope}, 'action-template-trials', entryId));
  return stored.value != null || !!stored.warning;
}

export default function ActionTemplateTrialPanel({userId, scope, configuration, sourceId, overrides, messageTemplate, invalid, readOnly}: {
  userId: string;
  scope: AiScope;
  configuration: ActionConfiguration;
  sourceId?: string;
  overrides: Record<string, ActionOverride>;
  messageTemplate?: PersonalMessageTemplate;
  invalid: boolean;
  readOnly: boolean;
}) {
  const definitionRef = configuration.definition.definitionRef;
  const entryId = definitionRef.id;
  const storage = storageKey({userId, scope}, 'action-template-trials', entryId);
  const [records, setRecords] = useState<TrialRecord[]>(() => {
    const stored = trialRecords.safeParse(readValue(storage).value);
    return stored.success ? stored.data : [];
  });
  const recordRef = useRef(records);
  const [tab, setTab] = useState(sourceId ? 'ARTICLE' : 'SAMPLE');
  const [samples, setSamples] = useState<{sampleId: string; title: string; version: string}[]>([]);
  const [sample, setSample] = useState('');
  const [models, setModels] = useState<ChatModelOption[]>([]);
  const [modelKey, setModel] = useState('');
  const [budget, setBudget] = useState('');
  const [variantKey, setVariant] = useState('DRAFT');
  const [instruction, setInstruction] = useState('');
  const [compare, setCompare] = useState(false);
  const [error, setError] = useState('');
  const [discoveryError, setDiscoveryError] = useState('');
  const [reload, setReload] = useState(0);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [prepared, setPrepared] = useState<{fingerprint: string; value: TrialComparison}>();
  const [confirmFee, setConfirmFee] = useState(false);
  const previewRun = useRef<AbortController | null>(null);
  const submitRun = useRef<AbortController | null>(null);
  const recordId = useRef(new Set<string>());
  const selected = models.find(model => modelOptionKey(model) === modelKey);
  const personal = configuration.history.records.filter(revision => revision.definitionRef.version === definitionRef.version);
  const personalKey = (ref: {presetId: string; presetRevision: string}) => `${ref.presetId}:${ref.presetRevision}`;
  const requestedRevision = personal.find(revision => personalKey(revision.ref) === variantKey);
  const variant: TrialVariant | undefined = variantKey === 'DRAFT' ? {kind: 'DRAFT', definitionRef, overrides, messageTemplate}
    : variantKey === 'SYSTEM_DEFAULT' ? {kind: 'SYSTEM_DEFAULT', definitionRef}
      : requestedRevision ? {kind: 'PERSONAL', definitionRef, ...requestedRevision.ref} : undefined;
  const activeSource = tab === 'ARTICLE' ? sourceId : undefined;
  const options: TrialOptions | undefined = selected && variant && selected.budgetRefs.includes(budget) ? {
    variant, compareWithDefault: compare, instruction, capability: selected.capability, binding: selected.binding,
    budgetRef: budget, maxInputTokens: selected.defaults.maxInputTokens,
    maxOutputTokens: Math.min(2048, selected.defaults.maxOutputTokens), timeoutSeconds: selected.defaults.timeoutSeconds,
  } : undefined;
  const fingerprint = JSON.stringify([options, tab, sample, activeSource, invalid && variantKey === 'DRAFT']);
  const preview = prepared?.fingerprint === fingerprint ? prepared.value : undefined;

  useEffect(() => {
    if (readOnly) return;
    const controller = new AbortController();
    const credential = currentAiCredential();
    const current = () => sameAccount(controller.signal, credential);
    const request = {signal: controller.signal};
    setLoading(true);
    setDiscoveryError('');
    void Promise.all([listTrialSamples(scope, entryId, request), discoverChatOptions({scope}, request)])
      .then(([availableSamples, availableModels]) => {
        if (!current()) return;
        const list = availableModels.body.data.modelOptions.filter(model => model.budgetRefs.length);
        setModels(list);
        setSamples(availableSamples.body.data);
        setSample(previous => availableSamples.body.data.some(item => item.sampleId === previous)
          ? previous : availableSamples.body.data[0]?.sampleId ?? '');
        setModel(previous => list.some(item => modelOptionKey(item) === previous) ? previous : list[0] ? modelOptionKey(list[0]) : '');
      }).catch(reason => {
        if (current()) setDiscoveryError(failure(reason));
      }).finally(() => { if (current()) setLoading(false); });
    return () => controller.abort();
  }, [scope, entryId, reload, readOnly]);

  useEffect(() => {
    setConfirmFee(false);
    setPrepared(undefined);
    setBusy(false);
    setError('');
    return () => previewRun.current?.abort();
  }, [fingerprint]);
  useEffect(() => () => submitRun.current?.abort(), []);
  useEffect(() => {
    setBudget(value => selected?.budgetRefs.includes(value) ? value : selected?.budgetRefs[0] ?? '');
  }, [selected]);

  async function prepare() {
    if (busy || !options || (!activeSource && !sample)) return;
    const controller = new AbortController();
    const credential = currentAiCredential();
    previewRun.current?.abort();
    previewRun.current = controller;
    setBusy(true);
    setPrepared(undefined);
    setConfirmFee(false);
    setError('');
    try {
      const {body} = await previewTemplateTrial(scope, entryId, sample, options, activeSource, {signal: controller.signal});
      if (sameAccount(controller.signal, credential)) setPrepared({fingerprint, value: body.data});
    } catch (reason) {
      if (sameAccount(controller.signal, credential)) {
        const response = reason instanceof AiApiError ? reason.body as {data?: {issues?: TemplateIssue[]}} | null : null;
        const issues = response?.data?.issues;
        const detail = Array.isArray(issues) ? issues.map(issue => {
          const template = variant?.kind === 'DRAFT' ? messageTemplate : requestedRevision?.messageTemplate;
          const field = issue.role === 'SYSTEM' ? 'system' : 'user';
          return describeTemplateIssue(issue, template?.[field] ?? configuration.templateEditor?.defaultMessages[field]);
        }).join('；') : '';
        setError([failure(reason), detail,
          compare ? '可取消对比，分别预览两个版本。' : '',
          activeSource ? '资料到期时，请回文章重新固定选区，或改用固定示例。' : ''].filter(Boolean).join(' '));
      }
    } finally {
      if (sameAccount(controller.signal, credential)) setBusy(false);
    }
  }

  function remember(values: TrialRecord[]) {
    if (!writeValue(storage, values)) return false;
    recordRef.current = values;
    setRecords(values);
    return true;
  }

  async function execute(items: TrialRecord[], recover: boolean) {
    if (submitRun.current) return;
    const controller = new AbortController();
    const credential = currentAiCredential();
    const request = {signal: controller.signal};
    submitRun.current = controller;
    setSubmitting(true);
    setError('');
    try {
      const outcomes = await Promise.allSettled(items.map(async item => {
        if (recover) {
          const {body} = await templateTrialReceipt(scope, item.prepareId, item.key, request);
          if (body.data.accepted && body.data.execution) return {...item, invocationId: body.data.execution.executionId};
          if (body.data.accepted) throw new Error('试跑回执缺少执行标识');
          if (readOnly) throw new Error('原试跑尚未受理');
        }
        const {body} = await submitTemplateTrial(scope, item.prepareId, item.key, request);
        return {...item, invocationId: body.data.executionId};
      }));
      if (!sameAccount(controller.signal, credential)) return;
      const next = recordRef.current.map(item => {
        const outcome = outcomes[items.findIndex(record => record.key === item.key)];
        return outcome?.status === 'fulfilled' ? outcome.value : item;
      });
      if (!remember(next)) setError('浏览器无法更新回执。请按原操作键核对。');
      else setError(outcomes.flatMap((outcome, index) => outcome.status === 'rejected'
        ? [`${items[index].label} · ${failure(outcome.reason)}`] : []).join('；'));
    } finally {
      if (submitRun.current === controller) submitRun.current = null;
      if (sameAccount(controller.signal, credential)) setSubmitting(false);
    }
  }

  function submit() {
    if (!preview || !confirmFee || submitRun.current) return;
    const candidates = [{label: '候选版本', value: preview.candidate},
      ...(preview.baseline ? [{label: '系统模板（相同参数）', value: preview.baseline}] : [])];
    if (candidates.some(({value}) => Date.parse(value.preview.expiresAt) <= Date.now())) {
      setPrepared(undefined);
      setError('预览已到期，请重新预览消息。');
      return;
    }
    if (candidates.some(({value}) => recordId.current.has(value.preview.prepareId) ||
        recordRef.current.some(item => item.prepareId === value.preview.prepareId))) return;
    const next = candidates.map(({label, value}) => ({key: crypto.randomUUID(), prepareId: value.preview.prepareId, label}));
    if (!remember([...next, ...records].slice(0, 12))) {
      setError('浏览器无法保存原操作键，请检查会话存储后重试。');
      return;
    }
    next.forEach(item => recordId.current.add(item.prepareId));
    void execute(next, false);
  }

  return <Card size="small" title="预览试跑">
    <Flex vertical gap={10}>
      {!readOnly && <>
        <Flex wrap gap={8}>
          <Select aria-label="试跑资料来源" value={tab} onChange={setTab} options={[
            {value: 'SAMPLE', label: '固定示例'},
            ...(sourceId ? [{value: 'ARTICLE', label: '文章固定选区'}] : []),
          ]}/>
          {tab === 'SAMPLE' && <Select aria-label="固定示例" value={sample || undefined} placeholder="选择示例"
                                      onChange={setSample} options={samples.map(item => ({
                                        value: item.sampleId, label: `${item.title} · v${item.version}`,
                                      }))}/>}
          <Select aria-label="试跑版本" value={variantKey} onChange={setVariant} options={[
            {value: 'DRAFT', label: '当前编辑内容'},
            {value: 'SYSTEM_DEFAULT', label: '系统默认'},
            ...personal.map(item => ({value: personalKey(item.ref), label: `个人 v${item.ref.presetRevision}`})),
          ]}/>
          <Select aria-label="试跑模型" value={modelKey || undefined} onChange={setModel} loading={loading}
                  placeholder="选择已授权模型" options={models.map(model => ({value: modelOptionKey(model), label: model.displayName}))}/>
          <Select aria-label="试跑预算" value={budget || undefined} onChange={setBudget} disabled={!selected}
                  placeholder="选择预算" options={selected?.budgetRefs.map(value => ({value, label: value})) ?? []}/>
        </Flex>
        {discoveryError && <Alert type="warning" title={discoveryError}
                                  action={<Button onClick={() => setReload(value => value + 1)}>重试</Button>}/>}
        {!loading && !models.length && !discoveryError &&
          <Alert type="info" title="请在工作空间的 AI 配置中启用模型并准备适用的预算。"/>}
        <Input.TextArea aria-label="试跑写作要求" value={instruction} onChange={event => setInstruction(event.target.value)}
                        maxLength={4096} placeholder="补充本次试跑的写作要求" autoSize={{minRows: 2, maxRows: 5}}/>
        <Flex wrap align="center" gap={8}>
          <Checkbox checked={compare} onChange={event => setCompare(event.target.checked)}>与系统模板对比</Checkbox>
          <Button loading={busy} disabled={!options || (!activeSource && !sample) || invalid && variantKey === 'DRAFT'}
                  onClick={() => void prepare()}>预览消息</Button>
        </Flex>
        {preview && <Flex vertical gap={8}>
          <Typography.Text>
            {preview.source.kind === 'SAMPLE' ? '固定示例' : '文章固定选区'} · {preview.source.title} · 版本 {preview.source.version}
            {preview.source.range && ` · 范围 ${preview.source.range}`}
          </Typography.Text>
          <Flex wrap gap={8}>
            <TrialPreview title="候选版本" candidate={preview.candidate}/>
            {preview.baseline && <TrialPreview title="系统模板（相同参数）" candidate={preview.baseline}/>}
          </Flex>
          <Flex wrap gap={8} align="center">
            <Checkbox checked={confirmFee} onChange={event => setConfirmFee(event.target.checked)}>
              确认费用上限 {fee(preview.maximumFee)}
            </Checkbox>
            <Button type="primary" loading={submitting} disabled={!confirmFee || recordId.current.has(preview.candidate.preview.prepareId)}
                    onClick={submit}>执行试跑</Button>
          </Flex>
        </Flex>}
      </>}
      {error && <Alert type="warning" title={error}/>}
      {records.length > 0 && <Typography.Text strong>试跑记录</Typography.Text>}
      <Flex wrap gap={8}>
        {records.map(item => <Card size="small" key={item.key} title={item.label} className="tool-action-trial-preview">
          {item.invocationId
            ? <TrialResultView scope={scope} id={item.invocationId}/>
            : <Button loading={submitting} onClick={() => void execute([item], true)}>核对原试跑</Button>}
        </Card>)}
      </Flex>
    </Flex>
  </Card>;
}

function TrialPreview({candidate, title}: {candidate: TrialCandidate; title: string}) {
  const {preview} = candidate;
  return <div className="tool-action-trial-preview">
    <Typography.Text strong>{title}</Typography.Text>
    <div>{preview.estimatedInputTokens} 估算输入 Token · 上限 {fee(preview.maximumFee)}</div>
    {candidate.messages.map(message => <details key={message.role}>
      <summary>{message.role === 'SYSTEM' ? '实际 System message' : '实际 User message'}</summary>
      <pre className="tool-action-template-text">{message.text}</pre>
    </details>)}
    <details>
      <summary>变量、资料范围及裁剪</summary>
      <pre className="tool-action-template-text">{JSON.stringify(candidate.variables, null, 2)}</pre>
      {preview.materials.map(item => <div key={item.source.citationId}>
        {({TARGET: '原文', BEFORE: '前文', AFTER: '后文', USER_SELECTED: '参考资料'})[item.role]} ·
        已选入 {item.includedCharacters} 字符
        {preview.truncations.filter(value => value.selectionId === item.source.citationId)
          .map(value => ` · 裁剪 ${value.omittedCharacters} 字符`)}
      </div>)}
    </details>
  </div>;
}

function TrialResultView({scope, id}: {scope: AiScope; id: string}) {
  const [value, setValue] = useState<TrialResult>();
  const [error, setError] = useState('');
  const [refresh, setRefresh] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    const credential = currentAiCredential();
    const current = () => sameAccount(controller.signal, credential);
    let timer: ReturnType<typeof setTimeout>;
    setError('');
    async function load() {
      try {
        const {body} = await templateTrialResult(scope, id, {signal: controller.signal});
        if (!current()) return;
        setValue(body.data);
        if (transientStates.has(body.data.state)) timer = setTimeout(load, 2000);
      } catch (reason) {
        if (current()) {
          setValue(undefined);
          setError(failure(reason));
        }
      }
    }
    void load();
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [id, scope, refresh]);
  return <Flex vertical gap={4}>
    {error && <Typography.Text type="danger">{error}</Typography.Text>}
    {value ? <>
      <Typography.Text>{value.state} · {value.settlementState} · 上限 {fee(value.maximumFee)}
        {value.actualFee && ` · 实际 ${fee(value.actualFee)}`}</Typography.Text>
      {value.error && <Typography.Text type="warning">{value.error.code}</Typography.Text>}
      {!value.resultAccessible && <Typography.Text type="secondary">当前资料不可访问，已隐藏试跑内容。</Typography.Text>}
      {value.output?.reason && <Typography.Text type="warning">输出格式校验失败 · {value.output.reason}</Typography.Text>}
      {value.output?.value?.text && <div className="grid gap-2 sm:grid-cols-2" aria-label="试跑结果预览">
        {value.originalText && <div>
          <Typography.Text type="secondary">固定原文</Typography.Text>
          <div className="max-h-36 overflow-auto whitespace-pre-wrap rounded border p-2">{value.originalText}</div>
        </div>}
        <div>
          <Typography.Text type="secondary">在选区末尾插入</Typography.Text>
          <Typography.Paragraph copyable={{text: value.output.value.text}}
                                className="max-h-36 overflow-auto whitespace-pre-wrap rounded border p-2">
            {value.output.value.text}
          </Typography.Paragraph>
        </div>
      </div>}
      {value.rawResult && <details>
        <summary>查看模型原始输出</summary>
        <pre className="tool-action-template-text">{value.rawResult}</pre>
      </details>}
    </> : !error && <Typography.Text type="secondary">正在读取试跑结果…</Typography.Text>}
    <Button size="small" onClick={() => setRefresh(value => value + 1)}>刷新结果</Button>
  </Flex>;
}
