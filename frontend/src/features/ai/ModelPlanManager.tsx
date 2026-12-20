import {useConfigurationDraft} from '@/features/configuration/ConfigurationBoundary';
import React, {useEffect, useMemo, useRef, useState} from 'react';
import {
  Alert,
  Button,
  Card,
  Checkbox,
  Flex,
  Form,
  Input,
  InputNumber,
  Modal,
  Popconfirm,
  Select,
  Switch,
  Typography
} from 'antd';
import {AiApiError} from '@/services/arte-ai/request';
import {
  catalogVersionLabel,
  connectionRouteKey,
  type ConnectionView,
  getConnections
} from '@/services/platform/connection';
import {
  getModelPlans,
  listCatalogWorkspaces,
  type ManagedModelPlan,
  type ModelPlanAudience,
  type ModelPlanAudienceCommand,
  type ModelPlanCommand,
  type ModelPlanSettings,
  modelPlanSettingsSchema,
  type ModelPlanStateCommand,
  type ModelPlanView,
  publishModelPlan,
  setModelPlanAudience,
  setModelPlanEnabled
} from '@/services/platform/modelPlan';
import {refKey} from '@/services/platform/ai';
import {type Operation, readOperation, readValue, saveOperation, storageKey, writeValue} from './storage';
import {RateLabel, rateDisplayLabel, rateDisplayLabels, TokenRatePrice} from './rateDisplay';
import MasterDetailLayout from '@/components/MasterDetailLayout';
import './configurationStateToggle.css';

type Fields = Omit<ModelPlanSettings, 'connection'> & {
  connectionKey: string; retireOtherVersions: boolean; audience?: ModelPlanAudience;
  imagePrice?: string; inputBound?: number; outputBound?: number; priceEvidence?: string
};
type CatalogCommand = ModelPlanCommand | ModelPlanStateCommand | ModelPlanAudienceCommand;
type Saved = { scope: { tenantId: string; workspaceId: string }; command: CatalogCommand };
const planVersionLabel = (plan: ManagedModelPlan) => `${plan.planRef.id}@${catalogVersionLabel(plan.planRef.version)}`;

function describePlanAudience(audience: ModelPlanAudience | undefined, names: Map<string, string>) {
  if (!audience || !audience.allWorkspaces && !audience.workspaceIds.length) return '适用空间 · 未授权';
  if (audience.allWorkspaces) return '适用空间 · 本租户全部空间';
  const namesToShow = audience.workspaceIds.slice(0, 2).map(id => names.get(id) ?? id).join('、');
  return `适用空间 · ${namesToShow}${audience.workspaceIds.length > 2 ? ` 等 ${audience.workspaceIds.length} 个空间` : ''}`;
}

type Props = {
  userId: string; tenantId: string; onUnsafeChange?: (value: boolean) => void;
  connectionRevision?: number;
  onCatalogChanged?: () => void;
  toolbarStart?: React.ReactNode;
};
const defaults = {
  currency: 'CNY',
  contextWindowTokens: 8192,
  usageReporting: false,
  toolCalls: false,
  retireOtherVersions: false
};

/** 租户方案登记价格，模型使用仍需验证、发布和空间启用。 */
export default function ModelPlanManager(props: Props) {
  return <Manager key={JSON.stringify([props.userId, props.tenantId])} {...props}/>;
}

function Manager({userId, tenantId, onUnsafeChange, connectionRevision, onCatalogChanged, toolbarStart}: Props) {
  const context = useMemo(() => ({userId, scope: {tenantId, workspaceId: 'model-plans'}}), [userId, tenantId]);
  const filterKey = storageKey(context, 'model-plan-list-filter');
  const [initialFilters] = useState(() => readValue<{ showDisabled?: boolean; workspaceId?: string }>(filterKey).value);
  const [restored] = useState(() => readOperation<Saved>(context, 'model-plan-configuration', ''));
  const operation = useRef<Operation<Saved> | null>(restored.value);
  const [pending, setPending] = useState(operation.current);
  const [blocked, setBlocked] = useState(!!restored.warning);
  const [view, setView] = useState<ModelPlanView>();
  const [workspaces, setWorkspaces] = useState<{ id: string; name: string }[]>([]);
  const [audienceEditor, setAudienceEditor] = useState<{plan: ManagedModelPlan; audience: ModelPlanAudience}>();
  const [connections, setConnections] = useState<ConnectionView>();
  const [loading, setLoading] = useState(false);
  const [saving, setSaving] = useState(false);
  const [dirty, setDirty] = useState(false);
  const [editing, setEditing] = useState(() => !!restored.value && 'settings' in restored.value.request.command);
  const [showDisabled, setShowDisabled] = useState(initialFilters?.showDisabled === true);
  const [workspaceFilter, setWorkspaceFilter] = useState(
    typeof initialFilters?.workspaceId === 'string' ? initialFilters.workspaceId : undefined);
  const [selected, setSelected] = useState<string>();
  const [publishConfirmation, setPublishConfirmation] = useState<{ command: ModelPlanCommand; affected: string[] }>();
  const [stale, setStale] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [form] = Form.useForm<Fields>();
  const selectedConnectionKey = Form.useWatch('connectionKey', form);
  const live = useRef(true);
  const writing = useRef(false);
  const reader = useRef<AbortController | null>(null);
  const unsafe = !!audienceEditor || dirty || saving || !!pending || blocked;
  const locked = loading || saving || !!pending || blocked;
  const audiences = new Map(view?.audiences?.map(entry => [refKey(entry.planRef), entry.audience]));
  const workspaceNames = new Map(workspaces.map(space => [space.id, space.name]));
  const visiblePlans = view?.plans.filter(plan => {
    if (!showDisabled && !plan.enabled) return false;
    if (!workspaceFilter) return true;
    const audience = audiences.get(refKey(plan.planRef));
    return audience?.allWorkspaces || audience?.workspaceIds.includes(workspaceFilter);
  }).reverse() ?? [];
  const rateLabels = rateDisplayLabels((view?.plans ?? []).map(plan => plan.rate));

  useEffect(() => {
    writeValue(filterKey, {showDisabled, workspaceId: workspaceFilter});
  }, [filterKey, showDisabled, workspaceFilter]);
  useConfigurationDraft({
    group: 'plans', label: '模型方案与费率修改',
    status: blocked ? 'blocked' : saving ? 'submitting' : pending ? 'pending' : dirty || audienceEditor ? 'dirty' : 'clean',
    discard: () => {
      setDirty(false);
      setAudienceEditor(undefined);
      form.resetFields();
      setEditing(false);
      setSelected(undefined);
      return true;
    }
  });

  const routeKeys = new Set(connections?.routes.map(connectionRouteKey));
  const enabled = connections?.connections.filter(c => c.state === 'ENABLED' && routeKeys.has(connectionRouteKey(c))) ?? [];
  const selectedConnection = connections?.connections.find(c => refKey(c.reference) === selectedConnectionKey);
  const openAiImage = selectedConnection?.protocol.id === 'openai-image-http';
  const qwenImage = selectedConnection?.protocol.id === 'dashscope-image-http';
  const imagePlan = openAiImage || qwenImage;
  const selectedConnectionUnavailable = !!selectedConnectionKey && !!connections && !enabled.some(c => refKey(c.reference) === selectedConnectionKey);
  const unavailableConnectionMessage = selectedConnection?.state === 'DISABLED'
    ? `连接 ${selectedConnection.reference.id}@${catalogVersionLabel(selectedConnection.reference.version)} ${selectedConnection.connectionEnabled === false ? '所属连接已整体停用' : '已停用'}，请重新选择或联系平台配置管理员。`
    : '所选连接版本不可用，请重新选择，或联系平台配置管理员。';
  useEffect(() => {
    onUnsafeChange?.(unsafe);
  }, [unsafe, onUnsafeChange]);
  useEffect(() => () => onUnsafeChange?.(false), [onUnsafeChange]);
  useEffect(() => {
    const protect = (event: BeforeUnloadEvent) => {
      if (unsafe) {
        event.preventDefault();
        event.returnValue = '';
      }
    };
    window.addEventListener('beforeunload', protect);
    return () => window.removeEventListener('beforeunload', protect);
  }, [unsafe]);

  function failure(value: unknown, stateChange = false) {
    if (value instanceof AiApiError) {
      if (value.httpStatus === 401) return '登录已失效，请重新登录后确认原模型方案操作。';
      if (value.httpStatus === 403) return '当前账号没有此租户的 AI 目录管理权限。';
      if (value.httpStatus === 400) return stateChange ? '方案状态未更新，请核对方案版本。' : '方案未发布，请检查连接状态、容量、币种和十进制价格。';
      if (value.httpStatus === 404) return stateChange ? '找不到指定方案版本，请重新读取目录。' : '当前部署尚未开放模型与费率管理，请同步更新后端并使用 DATABASE 模式。';
      if (value.code === 'PLATFORM_IDEMPOTENCY_CONFLICT') return '原操作参数不一致，请保留原记录并核对，不能换键创建竞争操作。';
      if (value.httpStatus === 409) return stateChange ? '目录已变化，请重新读取后再切换方案状态。' : '目录已变化，草稿已保留。请重新读取并核对，再明确发布。';
    }
    return '请求结果暂时无法确认，请保留原方案并使用原操作键重试确认。';
  }

  async function load() {
    reader.current?.abort();
    const controller = new AbortController();
    reader.current = controller;
    setLoading(true);
    setError('');
    try {
      const options = {signal: controller.signal};
      const [plans, links, spaces] = await Promise.all([
        getModelPlans(options, tenantId),
        getConnections(options, tenantId),
        listCatalogWorkspaces(tenantId, options),
      ]);
      if (!live.current || controller.signal.aborted) return false;
      if (plans.version !== links.version) throw new AiApiError(409, {code: 'CATALOG_CHANGED'});
      setView(plans);
      setConnections(links);
      setWorkspaces(spaces);
      setWorkspaceFilter(current => spaces.some(space => space.id === current) ? current : undefined);
      setStale(false);
      return true;
    } catch (value) {
      if (live.current && !controller.signal.aborted) {
        setView(undefined);
        setConnections(undefined);
        setError(failure(value));
      }
      return false;
    } finally {
      if (live.current && !controller.signal.aborted) setLoading(false);
    }
  }

  useEffect(() => {
    live.current = true;
    const original = operation.current?.request.command;
    if (original && 'settings' in original) {
      form.setFieldsValue({
        ...original.settings, connectionKey: refKey(original.settings.connection),
        retireOtherVersions: original.retireOtherVersions ?? false, audience: original.audience
      });
    }
    return () => {
      live.current = false;
      reader.current?.abort();
    };
  }, []);
  useEffect(() => {
    void load();
  }, [connectionRevision]);

  async function run(command?: CatalogCommand) {
    if (!live.current || writing.current || blocked || (command && operation.current)) return;
    const original = operation.current ?? (command ? {
      key: crypto.randomUUID(),
      request: {scope: context.scope, command}
    } : null);
    if (!original) return;
    if (!saveOperation(context, 'model-plan-configuration', '', original)) {
      setBlocked(true);
      return;
    }
    operation.current = original;
    setPending(original);
    writing.current = true;
    setSaving(true);
    setError('');
    setNotice('');
    const request = original.request.command;
    const stateChange = !('settings' in request);
    try {
      if ('settings' in request) await publishModelPlan(request, original.key, tenantId);
      else if ('enabled' in request) await setModelPlanEnabled(request, original.key, tenantId);
      else await setModelPlanAudience(request, original.key, tenantId);
      if (!live.current) return;
      operation.current = null;
      setPending(null);
      setBlocked(!saveOperation(context, 'model-plan-configuration', '', null));
      if (!stateChange) {
        form.resetFields();
        setEditing(false);
        setSelected(undefined);
        setDirty(false);
      }
      onCatalogChanged?.();
      const refreshed = await load();
      if (live.current) {
        if (stateChange) {
          setNotice(`${'enabled' in request ? (request.enabled ? '方案版本已恢复采用' : '方案版本已停止新采用') : '适用空间已更新'}。${refreshed ? '' : '目录重读失败，请重新读取。'}`);
        } else {
          setNotice(!refreshed ? '模型与费率已确认发布，目录重读失败；请重新读取，不要重复发布。'
            : request.retireOtherVersions ? '模型与费率已发布，同一方案仅保留新版本可采用。'
              : '模型与费率已发布到数据库，旧版本和预算保持原值。');
        }
      }
    } catch (value) {
      if (!live.current) return;
      const uncertain = !(value instanceof AiApiError) || value.httpStatus < 300 || value.httpStatus >= 500
        || [401, 403, 408].includes(value.httpStatus) || value.code === 'PLATFORM_IDEMPOTENCY_CONFLICT';
      if (!uncertain) {
        operation.current = null;
        setPending(null);
        if (!stateChange) setDirty(true);
        setBlocked(!saveOperation(context, 'model-plan-configuration', '', null));
      }
      if (value instanceof AiApiError && value.httpStatus === 409) setStale(true);
      if (value instanceof AiApiError && [401, 403, 404].includes(value.httpStatus)) {
        setView(undefined);
        setConnections(undefined);
      }
      setError(failure(value, stateChange));
    } finally {
      writing.current = false;
      if (live.current) setSaving(false);
    }
  }

  function edit(plan: ManagedModelPlan) {
    if (locked || dirty) return;
    setEditing(true);
    setSelected(refKey(plan.planRef));
    form.setFieldsValue({
      id: plan.planRef.id.startsWith('reviewed-') ? plan.planRef.id.slice(9) : '',
      connectionKey: refKey(plan.connection),
      audience: view?.audiences?.find(entry => refKey(entry.planRef) === refKey(plan.planRef))?.audience,
      remoteModel: plan.remoteModel,
      contextWindowTokens: plan.contextWindowTokens,
      currency: plan.currency,
      inputPerMillion: plan.imageRate?.inputPerMillion ? String(plan.imageRate.inputPerMillion.amount) : plan.inputPerMillion ?? undefined,
      outputPerMillion: plan.imageRate?.outputPerMillion ? String(plan.imageRate.outputPerMillion.amount) : plan.outputPerMillion ?? undefined,
      imagePrice: plan.imageRate?.perImage ? String(plan.imageRate.perImage.amount) : undefined,
      inputBound: plan.imageRate?.inputBound ?? undefined,
      outputBound: plan.imageRate?.outputBound ?? undefined,
      priceEvidence: plan.imageRate?.evidence,
      usageReporting: plan.usageReporting,
      toolCalls: plan.toolCalls,
      thinking: plan.thinking,
      retireOtherVersions: false
    });
    setDirty(false);
    setNotice('');
  }

  return <MasterDetailLayout label="审核模型与费率管理"
                             toolbarStart={toolbarStart}
                             actions={[
                               {
                                 key: 'refresh',
                                 label: '重新读取方案与连接',
                                 icon: 'ReloadOutlined',
                                 loading,
                                 disabled: saving || !!pending || blocked,
                                 onClick: () => void load()
                               },
                               {
                                 key: 'show-disabled',
                                 label: showDisabled ? '隐藏已停用版本' : '显示已停用版本',
                                 icon: showDisabled ? 'EyeOutlined' : 'EyeInvisibleOutlined',
                                 pressed: showDisabled,
                                 onClick: () => setShowDisabled(value => !value)
                               },
                               {
                                 key: 'add',
                                 label: '创建模型与费率新版本',
                                 icon: 'PlusOutlined',
                                 disabled: !view || locked || dirty,
                                 onClick: () => {
                                   setSelected(undefined);
                                   setEditing(true);
                                   form.resetFields();
                                   setDirty(false);
                                   setNotice('');
                                 }
                               },
                             ]}
                             selectedKey={selected} onSelect={key => {
    const plan = view?.plans.find(p => refKey(p.planRef) === key);
    if (plan) edit(plan);
  }}
                             emptyText={workspaceFilter ? '所选空间暂无匹配方案。' : view?.plans.length ? '暂无可采用版本，可显示已停用版本。'
                               : '尚无审核模型方案，可以从已有审核连接独立创建。'}
                             listHeader={view && <Flex vertical gap={8}>
                               <Typography.Text type="secondary">目录版本 {view.version}</Typography.Text>
                               {(workspaces.length > 0 || workspaceFilter) && <Select aria-label="筛选适用空间"
                                                                                      placeholder="不限适用空间"
                                                                                      className="model-plan-space-filter"
                                                                                      allowClear showSearch
                                                                                      optionFilterProp="label"
                                                                                      value={workspaceFilter}
                                                                                      onChange={setWorkspaceFilter}
                                                                                      options={workspaces.map(space => ({
                                                                                        value: space.id,
                                                                                        label: space.name
                                                                                      }))}/>}
                             </Flex>}
                             items={view ? visiblePlans.map(plan => ({
                               key: refKey(plan.planRef),
                               label: `参考此版本编辑方案 ${plan.planRef.id}@${catalogVersionLabel(plan.planRef.version)}`,
                               disabled: locked || dirty,
                               actions: <Flex gap={4}><Popconfirm
                                 title={`${plan.enabled ? '停用' : '恢复采用'} ${planVersionLabel(plan)}？`}
                                 description={plan.enabled ? '此版本将退出审核方案下拉，现有已发布模型可继续使用。' : '此版本将重新出现在审核方案下拉中。'}
                                 okText={plan.enabled ? '确认停用' : '确认恢复'} cancelText="取消"
                                 disabled={locked || stale || dirty}
                                   onConfirm={() => void run({
                                     expectedVersion: view.version,
                                     planRef: plan.planRef,
                                     enabled: !plan.enabled
                                   })}>
                                 <Button size="small"
                                         className={`configuration-state-toggle${plan.enabled ? ' is-enabled' : ''}`}
                                         aria-label={`${plan.enabled ? '停用' : '恢复采用'} ${planVersionLabel(plan)}`}
                                         aria-pressed={plan.enabled} disabled={locked || stale || dirty}>
                                   {plan.enabled ? '可采用' : '已停用'}
                                   </Button>
                               </Popconfirm>
                               <Button size="small" disabled={locked || stale || dirty}
                                 onClick={event => {
                                   event.stopPropagation();
                                   const audience = audiences.get(refKey(plan.planRef));
                                   if (audience) setAudienceEditor({plan, audience});
                                 }}>适用空间</Button>
                               </Flex>,
                               content: <Flex vertical gap={8}>
                                 <Typography.Text
                                   strong>{plan.remoteModel} · {plan.planRef.id}@{catalogVersionLabel(plan.planRef.version)}</Typography.Text>
                                 <Typography.Text>{plan.connection.id}@{catalogVersionLabel(plan.connection.version)} ·
                                   {plan.imageRate ? ' 单张生图' : ` 上下文 ${plan.contextWindowTokens} Token`}</Typography.Text>
                                 <Typography.Text type="secondary">
                                   {describePlanAudience(audiences.get(refKey(plan.planRef)), workspaceNames)}
                                 </Typography.Text>
                                 <Typography.Text>费率 <RateLabel rate={plan.rate}
                                   label={rateDisplayLabel(plan.rate, plan.currency, rateLabels)}/></Typography.Text>
                                 {plan.imageRate?.perImage
                                   ? <Typography.Text>{plan.imageRate.perImage.amount} {plan.imageRate.perImage.currency} / 张</Typography.Text>
                                   : <div><TokenRatePrice input={plan.imageRate?.inputPerMillion?.amount ?? plan.inputPerMillion}
                                     output={plan.imageRate?.outputPerMillion?.amount ?? plan.outputPerMillion}
                                     currency={plan.imageRate?.inputPerMillion?.currency ?? plan.currency}/></div>}
                                 {plan.imageRate && <Typography.Text type="secondary">审核证据 {plan.imageRate.evidence}</Typography.Text>}
                               </Flex>
                             })) : []}>
    <Typography.Paragraph>向本租户的指定空间发布方案和费率。空间维护者采用后，需要验证、发布并启用模型。</Typography.Paragraph>

    {audienceEditor && <Modal open title="调整方案适用空间" okText="保存适用空间" cancelText="取消"
      onCancel={() => setAudienceEditor(undefined)} okButtonProps={{disabled: locked || stale}}
      onOk={() => {
        if (!view || locked || stale) return;
        const {plan, audience} = audienceEditor;
        setAudienceEditor(undefined);
        void run({expectedVersion: view.version, planRef: plan.planRef, audience});
      }}>
      <Typography.Paragraph>移出空间后，该空间基于此方案的已发布模型将停止接收新调用。</Typography.Paragraph>
      <AudienceInput value={audienceEditor.audience} workspaces={workspaces}
        onChange={audience => setAudienceEditor({...audienceEditor, audience})}/>
    </Modal>}

    {blocked &&
      <Alert showIcon type="warning" title="恢复记录无法可靠保存或读取，已阻止新操作；请保留本页并检查浏览器存储。"/>}
    {error && <Alert showIcon type="warning" title={error}/>}{notice && <Alert showIcon type="info" title={notice}/>}

    {pending && <Card size="small" title="待确认模型方案">
      <Typography.Paragraph>
        {'settings' in pending.request.command ? `${pending.request.command.settings.remoteModel}${pending.request.command.retireOtherVersions ? ' · 发布后仅保留新版本可采用' : ''}`
          : `${pending.request.command.planRef.id}@${catalogVersionLabel(pending.request.command.planRef.version)} · ${'enabled' in pending.request.command ? (pending.request.command.enabled ? '恢复采用' : '停止新采用') : '调整适用空间'}`}
        {' · 保留完整请求和原操作键，刷新后不自动提交。'}
      </Typography.Paragraph>
      <Button aria-label="重试确认原方案"
              loading={saving} disabled={blocked}
              onClick={() => void run()}>
        重试确认原方案
      </Button>
    </Card>}

    {view && !enabled.length && <Alert type="info" title="请先在审核连接管理发布并启用一个受支持连接，然后重新读取。"/>}
    {view && !editing &&
      <Typography.Paragraph>选择已发布版本查看或编辑，点击添加图标创建新版本。刷新目录会保留当前草稿。</Typography.Paragraph>}

    {view && editing && <>
      <Card size="small" title="发布模型及费率新版本">
        <Form form={form} name="ai-model-plan" layout="vertical" initialValues={defaults} disabled={locked}
              onValuesChange={() => setDirty(true)} onFinish={values => {
          if (locked || stale || publishConfirmation) return;
          const connection = enabled.find(c => refKey(c.reference) === values.connectionKey)?.reference;
          if (values.connectionKey && !connection) {
            setError(unavailableConnectionMessage);
            return;
          }
          const {connectionKey: _key, retireOtherVersions, audience, ...fields} = values;
          const {imagePrice, inputBound, outputBound, priceEvidence, imageRate: _oldImageRate, ...pricing} = fields;
          const settings = modelPlanSettingsSchema.safeParse(imagePlan ? {
            id: pricing.id, remoteModel: pricing.remoteModel, connection, currency: pricing.currency,
            contextWindowTokens: 0, usageReporting: false, toolCalls: false,
            imageRate: qwenImage ? {
              perImage: {amount: imagePrice, currency: pricing.currency},
              evidence: priceEvidence
            } : {
              inputPerMillion: {amount: pricing.inputPerMillion, currency: pricing.currency},
              outputPerMillion: {amount: pricing.outputPerMillion, currency: pricing.currency}, inputBound, outputBound,
              evidence: priceEvidence,
            },
          } : {...pricing, connection});
          if (!settings.success) {
            setError('请填写方案标识、有效连接、远端模型、容量及精确十进制价格。');
            return;
          }
          if (!audience || !audience.allWorkspaces && !audience.workspaceIds.length) {
            setError('请选择全部空间或至少一个指定空间。');
            return;
          }
          const command: ModelPlanCommand = {
            expectedVersion: view.version, settings: settings.data,
            ...(retireOtherVersions ? {retireOtherVersions: true} : {}),
            audience
          };
          const affected = retireOtherVersions ? view.plans.filter(plan => plan.enabled && plan.planRef.id === `reviewed-${settings.data.id}`)
            .map(planVersionLabel) : [];
          if (affected.length) setPublishConfirmation({command, affected});
          else void run(command);
        }}>
          <Form.Item name="id" label="方案标识"
                     rules={[{required: true, pattern: /^[A-Za-z0-9][A-Za-z0-9._-]{0,95}$/}]}>
            <Input aria-label="方案标识" maxLength={96}/>
          </Form.Item>
          <Form.Item name="connectionKey" label="精确审核连接" rules={[{required: true}]}
                     validateStatus={selectedConnectionUnavailable ? 'error' : undefined}
                     help={selectedConnectionUnavailable ? unavailableConnectionMessage : undefined}>
            <Select aria-label="精确审核连接"
                    placeholder={enabled.length ? '请选择连接版本' : '暂无可用连接版本，请联系租户目录管理员'}
                    options={[...enabled.map(c => ({
                      value: refKey(c.reference),
                      label: `${c.providerId} · ${c.reference.id}@${catalogVersionLabel(c.reference.version)}`
                    })), ...(selectedConnectionUnavailable && selectedConnection ? [{
                      value: selectedConnectionKey,
                      label: `${selectedConnection.providerId} · ${selectedConnection.reference.id}@${catalogVersionLabel(selectedConnection.reference.version)}（已停用或不可用）`,
                      disabled: true
                    }] : [])]}/>
          </Form.Item>
          <Form.Item name="audience" label="适用空间">
            <AudienceInput workspaces={workspaces}/>
          </Form.Item>
          <Form.Item name="remoteModel" label="远端模型名" rules={[{required: true, whitespace: true, max: 256}]}>
            <Input aria-label="方案远端模型名" maxLength={256}/>
          </Form.Item>
          {!imagePlan && <Form.Item name="contextWindowTokens" label="审核上下文容量（Token）" rules={[{required: true}]}>
            <InputNumber aria-label="审核上下文容量" min={2} max={10_000_000} precision={0}/>
          </Form.Item>}
          <Form.Item name="currency" label="币种" rules={[{required: true}]}>
            <Select aria-label="费率币种" options={['CNY', 'USD', 'EUR'].map(value => ({value}))}/>
          </Form.Item>
          {!qwenImage && <><Form.Item name="inputPerMillion" label="每百万输入 Token 价格" rules={[{required: true}]}>
            <InputNumber aria-label="输入单价" stringMode min="0"/>
          </Form.Item>
          <Form.Item name="outputPerMillion" label="每百万输出 Token 价格" rules={[{required: true}]}>
            <InputNumber aria-label="输出单价" stringMode min="0"/>
          </Form.Item></>}
          {qwenImage && <Form.Item name="imagePrice" label="每张图片价格" rules={[{required: true}]}>
            <InputNumber stringMode min="0"/>
          </Form.Item>}
          {openAiImage && <><Form.Item name="inputBound" label="审核输入 Token 上界" rules={[{required: true}]}>
            <InputNumber min={1} precision={0}/>
          </Form.Item><Form.Item name="outputBound" label="审核图片输出 Token 上界" rules={[{required: true}]}>
            <InputNumber min={1} precision={0}/>
          </Form.Item></>}
          {imagePlan ?
            <Form.Item name="priceEvidence" label="审核证据编号" rules={[{required: true}]}><Input/></Form.Item> : <>
          <Form.Item name="usageReporting" label="声明支持用量报告" valuePropName="checked">
            <Switch aria-label="声明支持用量报告"/>
          </Form.Item>
          <Form.Item name="toolCalls" label="声明支持工具调用" valuePropName="checked">
            <Switch aria-label="声明支持工具调用"/>
          </Form.Item>
          <Form.Item name="thinking" label="声明支持思考" valuePropName="checked">
            <Switch aria-label="声明支持思考"/>
          </Form.Item></>}

          <Typography.Paragraph type="secondary">
            能力声明需要审核者核实；工具调用和思考能力还须通过对应适配器的核验。
          </Typography.Paragraph>
          <Typography.Paragraph type="secondary">
            价格按原币种十进制保存，不自动换汇。修改价格、容量或目标均追加新固定版本；旧模型、历史调用及预算不会自动升级。
          </Typography.Paragraph>

          <Form.Item name="retireOtherVersions" valuePropName="checked">
            <Checkbox>发布后该方案仅保留新版本可用，停用其他版本</Checkbox>
          </Form.Item>
          <Flex gap={8} wrap>
            <Button aria-label="发布模型与费率版本" type="primary"
                    htmlType="submit" loading={saving}
                    disabled={locked || stale || !enabled.length}>
              发布模型与费率版本
            </Button>
            <Popconfirm title="放弃未保存的方案修改？" onConfirm={() => {
              form.resetFields();
              setDirty(false);
              setEditing(false);
              setSelected(undefined);
            }}><Button disabled={locked}>放弃方案修改</Button></Popconfirm></Flex>
        </Form>
      </Card>
    </>}
    <Modal title="发布并停用同一方案的旧版本？" open={!!publishConfirmation}
           okText="确认发布并停用" cancelText="取消" onCancel={() => setPublishConfirmation(undefined)}
           onOk={() => {
             if (!publishConfirmation || locked) return;
             setPublishConfirmation(undefined);
             if (stale || view?.version !== publishConfirmation.command.expectedVersion) {
               setError('目录已变化，请核对将停用的版本后重新发布。');
               return;
             }
             void run(publishConfirmation.command);
           }} okButtonProps={{disabled: locked}}>
      <Typography.Paragraph>将停用以下版本。引用这些版本的草稿需要改选方案后才能验证或发布。</Typography.Paragraph>
      <ul>{publishConfirmation?.affected.map(label => <li key={label}>{label}</li>)}</ul>
      <Typography.Paragraph>已发布模型和历史记录继续使用原引用。</Typography.Paragraph>
    </Modal>
  </MasterDetailLayout>;
}


function AudienceInput({value, workspaces, onChange}: {
  value?: ModelPlanAudience; workspaces: {id: string; name: string}[]; onChange?: (value: ModelPlanAudience) => void;
}) {
  const allWorkspaces = value?.allWorkspaces ?? false;
  return <Flex vertical gap={8}>
    <Select aria-label="方案适用范围" value={allWorkspaces ? 'all' : 'selected'}
      options={[{value: 'selected', label: '指定空间'}, {value: 'all', label: '本租户全部符合条件的空间'}]}
      onChange={scope => onChange?.({allWorkspaces: scope === 'all', workspaceIds: []})}/>
    {!allWorkspaces && <Select mode="multiple" aria-label="选择适用空间" placeholder="选择适用空间" maxCount={100}
      value={value?.workspaceIds ?? []} options={workspaces.map(workspace => ({value: workspace.id, label: workspace.name}))}
      onChange={workspaceIds => onChange?.({allWorkspaces: false, workspaceIds})}/>}
  </Flex>;
}
