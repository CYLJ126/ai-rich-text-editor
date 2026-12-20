import {useConfigurationDraft, useConfigurationNavigation} from '@/features/configuration/ConfigurationBoundary';
import React, {useEffect, useId, useMemo, useRef, useState} from 'react';
import {
  Alert,
  Button,
  Card,
  Descriptions,
  Flex,
  Form,
  Input,
  InputNumber,
  Popconfirm,
  Select,
  Spin,
  Steps,
  Switch,
  Tag,
  Typography
} from 'antd';
import {
  listModelCreationPlans,
  type ManagedModel,
  MAX_MODEL_DRAFT_CONTEXT_TOKENS,
  MAX_MODEL_DRAFT_OUTPUT_TOKENS,
  type ModelCommand,
  type ModelFields,
  modelFieldsSchema,
  type ModelKind,
  type ModelListFilter,
  modelListFilterSchema,
  type PublicationOption
} from '@/services/platform/model';
import type {ModelUsageChecks} from '@/services/platform/modelUsage';
import type {ModelSelection} from '@/services/platform/ai';
import {refKey} from '@/services/platform/ai';
import {catalogVersionLabel} from '@/services/platform/connection';
import {type BrowserContext, readValue, storageKey, writeValue} from './storage';
import {type ModelChange, useModelManagement} from './useModelManagement';
import {modelStatusText, validationText} from './modelManagementState';
import ModelSharingManager from './ModelSharingManager';
import {readSharingOperation} from './modelSharingRecovery';
import {subscribeAiConfiguration} from '@/features/workspace/aiConfigurationEvents';
import ModelUsagePreparationPanel from './ModelUsagePreparationPanel';
import {RateLabel, rateDisplayLabel, rateDisplayLabels} from './rateDisplay';
import './personalModels.css';
import MasterDetailLayout, {type MasterDetailItem} from '@/components/MasterDetailLayout';

interface Props {
  context: BrowserContext;
  disabled?: boolean;
  executionScope?: BrowserContext['scope'];
  initialModel?: ModelSelection;
  initialResourceId?: string;
  authorization?: boolean;
  onConfigureWorkspace?: (model: ModelSelection, scope?: BrowserContext['scope'], focus?: 'budget') => void;
  onUpdated: (change: ModelChange) => void;
  onUnsafeChange?: (unsafe: boolean) => void;
  onBrowse?: () => void;
  onUseInChat?: () => void;
  useInChatDisabled?: boolean;
  showListFilters?: boolean;
  workspacePicker?: React.ReactNode;
  renderCreationWorkspacePicker?: (props: {id: string; disabled: boolean}) => React.ReactNode;
  initiallyCreating?: boolean;
  managementName?: string;
  reviewedPlansRevision?: number;
  onOpenPlans?: () => void;
}

type Fields = Omit<ModelFields, 'planRef' | 'contextWindowTokens' | 'maxOutputTokens'> & {
  template: string;
  contextWindowTokens: number | null;
  maxOutputTokens: number | null;
};
function planSelectOption({displayName, planRef, connection}: Pick<PublicationOption, 'displayName' | 'planRef' | 'connection'>) {
  const label = `${displayName} · 方案 ${catalogVersionLabel(planRef.version)} · 连接 ${connection.id}@${catalogVersionLabel(connection.version)}`;
  const exactPlan = `${planRef.id}@${planRef.version}`;
  const title = `方案 ${exactPlan} · 连接 ${connection.id}@${connection.version}`;
  return {value: refKey(planRef), label, title, searchLabel: `${label} ${title}`, planId: planRef.id, exactPlan};
}
export const modelAddAction = {key: 'add', label: '添加模型', icon: 'PlusOutlined'};
export const modelRefreshAction = {key: 'refresh', label: '重新读取模型', icon: 'ReloadOutlined'};
const stateName = {DRAFT: '草稿', PUBLISHED: '已发布', DISABLED: '已停用'};
const commandName = {
  create: '创建模型',
  createDraft: '创建模型草稿',
  save: '保存草稿',
  credential: '保存凭据',
  credentialUse: '变更空间共用批准',
  revoke: '撤销凭据',
  validate: '连接验证',
  publish: '发布版本',
  disable: '停用模型',
  versionState: '变更模型版本状态'
};

/**
 * 构建模型管理列表项
 */
function buildModelItems(models: ManagedModel[], disabled: boolean): MasterDetailItem[] {
  return models.map(model => ({
    key: model.resourceId,
    label: `管理 ${model.name}`,
    disabled,
    content: <Flex vertical gap={8}>
      <Typography.Text strong>{model.name}</Typography.Text>
      <Flex justify="end" wrap gap={6}>
        {model.ownershipType === 'TENANT' &&
          <Tag color="#15c2c2" style={{marginInlineEnd: 0}}>租户模型</Tag>}
        <Tag color={model.state === 'PUBLISHED' ? 'green' : 'default'} style={{marginInlineEnd: 0}}>
          {stateName[model.state]}
        </Tag>
      </Flex>
    </Flex>
  }));
}

/**
 * 模型管理组件
 * 同一组件用于聊天页右侧管理及独立配置页面。
 * 换账号/完整空间即卸载所有旧读取和临时密钥。
 */
export default function UnifiedModelManager(props: Props) {
  return <ModelManager
    key={JSON.stringify([storageKey(props.context, 'model-management'), props.initialModel, props.initialResourceId, props.executionScope])} {...props}/>;
}

function ModelManager({
                        context,
                        onUpdated,
                        onUnsafeChange,
                        onBrowse,
                        onUseInChat,
                        useInChatDisabled,
                        initialModel,
                        initialResourceId,
                        authorization,
                        onConfigureWorkspace,
                        disabled: blockedByOther = false,
                        executionScope, showListFilters, workspacePicker, renderCreationWorkspacePicker, initiallyCreating,
                        managementName, reviewedPlansRevision, onOpenPlans
                      }: Props) {
  const usageContext = useMemo(() => ({
    userId: context.userId,
    scope: executionScope ?? context.scope
  }), [context, executionScope]);
  const [sharingRecovery] = useState(() => readSharingOperation(context));
  const original = sharingRecovery.operation?.command;
  const sharingResource = original && original.kind !== 'create'
    ? ('target' in original.request ? original.request.target.resourceId : original.request.resourceId) : undefined;
  const filterKey = showListFilters ? storageKey(context, 'model-management-list-filter') : undefined;
  const [initialFilter] = useState(() => filterKey
    ? modelListFilterSchema.safeParse(readValue(filterKey).value).data ?? {} : {});
  const vm = useModelManagement(context, onUpdated, sharingResource ?? initialModel?.resourceId ?? initialResourceId, initialModel, initialFilter);
  const initialCreation = vm.pending?.kind === 'createDraft' ? vm.pending.request : null;
  const [creating, setCreating] = useState(initiallyCreating || !!initialCreation);
  const [overviewAfterForm, setOverviewAfterForm] = useState(creating);
  const [modelKind, setModelKind] = useState<ModelKind>(initialCreation?.modelKind ?? 'PERSONAL');
  const [creationPlans, setCreationPlans] = useState<PublicationOption[]>([]);
  const [creationPlansLoading, setCreationPlansLoading] = useState(creating);
  const [creationPlansError, setCreationPlansError] = useState(false);
  const [creationPlansRead, setCreationPlansRead] = useState(0);
  const [sharingUnsafe, setSharingUnsafe] = useState(false);
  const [usageRevision, setUsageRevision] = useState(0);
  const [form] = Form.useForm<Fields>();
  const draftTemplateKey = Form.useWatch('template', form);
  const draftContextWindow = Form.useWatch('contextWindowTokens', form);
  const [dirty, setDirty] = useState(false);
  const formRevision = useRef(0);
  const submittedDraftRevision = useRef<number | undefined>(undefined);
  const [token, setToken] = useState('');
  const [credentialKind, setCredentialKind] = useState<'PERSONAL' | 'WORKSPACE'>('PERSONAL');
  const [formError, setFormError] = useState('');
  const [usageUnsafe, setUsageUnsafe] = useState(false);
  const [usageChecks, setUsageChecks] = useState<ModelUsageChecks | null>(null);
  const [checkingPublication, setCheckingPublication] = useState(false);
  const checkingRef = useRef(false);
  const sectionId = useId();
  const detail = vm.detail;
  const formTarget = creating ? 'new' : detail?.model.resourceId;
  const lastPlansRevision = useRef(reviewedPlansRevision);

  useEffect(() => {
    if (lastPlansRevision.current !== reviewedPlansRevision && !vm.detailLoading) {
      lastPlansRevision.current = reviewedPlansRevision;
      if (detail) void vm.refreshPublicationOptions(true);
    }
  }, [reviewedPlansRevision, detail?.model.resourceId, vm.detailLoading]);

  useEffect(() => {
    if (!creating || vm.closed) return;
    const controller = new AbortController();
    setCreationPlansLoading(true);
    setCreationPlansError(false);
    void listModelCreationPlans(context.scope, modelKind, {signal: controller.signal}).then(result => {
      if (!controller.signal.aborted) setCreationPlans(result.body.data);
    }).catch(() => {
      if (!controller.signal.aborted) {
        setCreationPlans([]);
        setCreationPlansError(true);
      }
    }).finally(() => {
      if (!controller.signal.aborted) setCreationPlansLoading(false);
    });
    return () => controller.abort();
  }, [creating, vm.closed, context.scope.tenantId, context.scope.workspaceId, modelKind, creationPlansRead, reviewedPlansRevision]);

  const unsafe = sharingUnsafe || usageUnsafe || dirty || !!token || vm.hasTemporarySecret || !!vm.pending && !vm.saving || vm.blocked;

  useEffect(() => subscribeAiConfiguration(usageContext.userId, usageContext.scope, () => {
    setUsageRevision(value => value + 1);
  }), [usageContext]);

  useEffect(() => {
    onUnsafeChange?.(unsafe);
  }, [unsafe, onUnsafeChange]);

  useEffect(() => () => onUnsafeChange?.(false), [onUnsafeChange]);

  useEffect(() => {
    const preventLoss = (event: BeforeUnloadEvent) => {
      if (unsafe || vm.saving || checkingPublication) {
        event.preventDefault();
        event.returnValue = '';
      }
    };
    window.addEventListener('beforeunload', preventLoss);
    return () => window.removeEventListener('beforeunload', preventLoss);
  }, [unsafe, vm.saving, checkingPublication]);

  useEffect(() => {
    if (creating) {
      form.setFieldsValue({
        name: initialCreation?.name ?? '',
        template: initialCreation ? refKey(initialCreation.settings.planRef) : undefined,
        contextWindowTokens: initialCreation?.settings.contextWindowTokens ?? null,
        maxOutputTokens: initialCreation?.settings.maxOutputTokens ?? null
      });
      if (!initialCreation) form.getFieldInstance('name')?.focus?.({preventScroll: true});
      setFormError('');
      return;
    }
    if (!detail) return;
    const draft = detail.draft.draft;
    form.setFieldsValue({
      name: draft?.name ?? detail.model.name, template: draft ? refKey(draft.settings.planRef) : undefined,
      contextWindowTokens: draft?.settings.contextWindowTokens ?? null,
      maxOutputTokens: draft?.settings.maxOutputTokens ?? null
    });
    setDirty(false);
    setFormError('');
  }, [formTarget, form]);

  useEffect(() => {
    if (vm.closed) {
      setToken('');
      setDirty(false);
      form.resetFields();
    }
  }, [vm.closed]);

  const disabled = checkingPublication || blockedByOther || sharingUnsafe || usageUnsafe || vm.closed || vm.saving || !!vm.pending || vm.blocked || vm.detailLoading;
  const navigation = useConfigurationNavigation();
  const located = {scope: context.scope, resourceId: detail?.model.resourceId ?? ''};
  const draft = creating ? null : detail?.draft.draft;
  const plan = draft ? refKey(draft.settings.planRef) : undefined;
  const credential = detail?.draft.credential;
  const workspaceCredential = credential?.kind === 'WORKSPACE';
  const workspaceUseReady = !workspaceCredential || credential.workspaceUse?.approved === true;
  useEffect(() => {
    setCredentialKind(workspaceCredential ? 'WORKSPACE' : 'PERSONAL');
  }, [formTarget, workspaceCredential]);
  const validation = detail?.validation;
  const canCredential = !!credential && !!detail?.actions.has('model:edit') && (credential.state === 'MISSING' || credential.mayMaintain);
  const validationMatches = !!draft && !!validation && validation.draftVersion === draft.version && validation.credentialVersion === credential?.version;
  const deadline = validation?.publishableUntil ? Date.parse(validation.publishableUntil) : undefined;
  const [expiredDeadline, setExpiredDeadline] = useState<number>();
  useEffect(() => {
    if (deadline === undefined || !Number.isFinite(deadline)) return;
    const timer = window.setTimeout(() => setExpiredDeadline(deadline), Math.max(0, deadline - Date.now()));
    return () => window.clearTimeout(timer);
  }, [deadline]);
  const validationExpired = deadline !== undefined && (expiredDeadline === deadline || !(Date.now() < deadline));
  const validationPassed = validationMatches && validation?.state === 'SUCCEEDED' && !validationExpired && credential?.state === 'CONFIGURED' && workspaceUseReady;
  const planDisabled = !creating && detail?.draft.planDisabled === true;
  const savedPlanOption = draft && planSelectOption(draft.plan);
  const planOptions = creating ? creationPlans : detail?.options.filter(item => !planDisabled || refKey(item.planRef) !== plan) ?? [];
  const draftPlan = planOptions.find(item => refKey(item.planRef) === draftTemplateKey)
    ?? (draftTemplateKey === plan ? draft?.plan : undefined);
  const planContextLimit = draftPlan?.contextWindowTokens;
  const draftIsMedia = planContextLimit === 0;
  const draftContextLimit = planContextLimit ?? MAX_MODEL_DRAFT_CONTEXT_TOKENS;
  const hasDraftContext = draftContextWindow != null && draftContextWindow >= 2;
  const contextForOutput = hasDraftContext ? Math.min(draftContextWindow, draftContextLimit) : draftContextLimit;
  const draftOutputLimit = Math.min(MAX_MODEL_DRAFT_OUTPUT_TOKENS, contextForOutput - 1);
  const contextPlaceholder = planContextLimit ? `2–${draftContextLimit} Token` : '请先选择审核模型方案';
  const outputPlaceholder = planContextLimit
    ? `1–${draftOutputLimit} Token${hasDraftContext ? '' : '，须小于上下文窗口'}` : '请先选择审核模型方案';
  const planOptionsLoading = creating ? creationPlansLoading : vm.optionsLoading;
  const canEditDraft = creating ? vm.creationKinds.includes(modelKind) : !!detail?.actions.has('model:edit');
  const savingDraft = vm.saving && vm.pending?.kind === 'save';
  const draftFormDisabled = !canEditDraft || (savingDraft ? blockedByOther || vm.closed : disabled);
  const publicationOption = planOptions.find(item => refKey(item.planRef) === plan);
  const currentPlanUnavailable = !creating && !!draft && canEditDraft && !planDisabled && !planOptionsLoading && !vm.optionsError && !publicationOption;
  const canValidate = !planDisabled && !currentPlanUnavailable && !!draft && !!credential?.mayMaintain && credential.state === 'CONFIGURED' && workspaceUseReady && !!detail?.actions.has('model:validate');
  const optionsByLabel = new Map<string, string[]>();
  const planChoices = planOptions.map(planSelectOption);
  for (const choice of planChoices) {
    const ids = optionsByLabel.get(choice.label) ?? [];
    ids.push(choice.planId);
    optionsByLabel.set(choice.label, ids);
  }
  const selectPlanOptions = planChoices.map(({planId, exactPlan, ...choice}) => {
    const ids = optionsByLabel.get(choice.label);
    if (!ids || ids.length === 1) return choice;
    const distinction = ids.filter(id => id === planId).length > 1 ? exactPlan : planId;
    return {...choice, label: `${choice.label}（${distinction}）`};
  });

  function selectedPlanLabel(value: string | number, label: React.ReactNode) {
    if (selectPlanOptions.some(option => option.value === value)) return label;
    if (value === plan && savedPlanOption) {
      return <span title={savedPlanOption.title}>{savedPlanOption.label} · {planDisabled ? '已停用' : '当前不可采用'}</span>;
    }
    return label ? <>{label} · 当前不可采用</> : '当前不可采用';
  }
  const validationPending = validationMatches && (validation?.state === 'PENDING' || validation?.state === 'RUNNING');
  const canPublish = !planDisabled && validationPassed && !dirty && !vm.optionsLoading && !!publicationOption && !!detail?.actions.has('model:publish');
  const version = vm.selectedVersion;
  const rateLabels = rateDisplayLabels([...(draft ? [draft.plan.rate] : []), ...(version ? [version.rate] : []),
    ...(detail?.versions ?? []).map(item => item.rate), ...planOptions.map(item => item.rate)]);
  const currentChecks = version && usageChecks?.resource.resourceId === version.resourceId
  && refKey(usageChecks.binding) === refKey(version.binding)
  && usageChecks.scope.workspaceId === usageContext.scope.workspaceId
  && usageChecks.scope.tenantId === usageContext.scope.tenantId ? usageChecks : null;
  const allConditions = [...(currentChecks?.spaceConditions ?? []), ...(currentChecks?.personalConditions ?? [])];
  const usagePassed = !!currentChecks && allConditions.every(check => check.status === 'PASS');
  const usageBlocked = allConditions.some(check => check.status === 'BLOCKED');
  const sameDraftPublished = detail?.model.state === 'PUBLISHED' && detail.draft.currentPublicationMatchesDraft !== false;
  const next = dirty || (!draft && !sameDraftPublished) ? 'config'
    : (credential?.state !== 'CONFIGURED' || !workspaceUseReady) && (!sameDraftPublished || !!draft) ? 'key'
    : !sameDraftPublished ? 'release' : 'usage';
  const nextAction = next === 'config'
    ? detail?.actions.has('model:edit') && !!planOptions.length ? '前往填写或保存配置' : null
    : next === 'key' ? canCredential ? '前往维护密钥' : null
      : next === 'release' ? canPublish ? '前往发布版本' : !validationPassed && canValidate
          ? validationPending ? '前往查看原验证' : '前往连接验证' : null
        : version ? '查看使用条件' : detail?.versions.length ? '前往选择固定版本' : null;

  function goToSection(section: string) {
    const node = document.getElementById(`${sectionId}-${section}`);
    node?.focus({preventScroll: true});
    node?.scrollIntoView?.({block: 'start'});
  }

  const canMove = !blockedByOther && !sharingUnsafe && !usageUnsafe && !dirty && !token && !vm.hasTemporarySecret && !vm.pending && !vm.saving && !checkingPublication && !vm.blocked;

  useConfigurationDraft({
    group: 'models', label: token || vm.hasTemporarySecret ? '模型临时密钥输入' : '模型配置草稿',
    status: vm.blocked ? 'blocked' : vm.saving || checkingPublication ? 'submitting' : vm.pending ? 'pending'
      : dirty || !!token || vm.hasTemporarySecret ? 'dirty' : 'clean',
    save: !token && !vm.hasTemporarySecret ? async () => {
      try {
        return await save(await form.validateFields());
      } catch {
        return false;
      }
    } : undefined,
    discard: async () => {
      setToken('');
      vm.clearSecret();
      setDirty(false);
      if (creating) {
        setCreating(false);
        setOverviewAfterForm(false);
      } else if (detail) await vm.open(detail.model.resourceId);
      return true;
    }
  });
  const move = (action: () => void) => {
    if (navigation.available) navigation.request(action, ['models']);
    else if (canMove) action();
  };

  async function submit(kind: ModelCommand['kind'], request: ModelCommand['request'], secret?: string) {
    setFormError('');
    const command = {kind, key: crypto.randomUUID(), request} as ModelCommand;
    if (kind === 'credential') setToken('');
    const submittedRevision = formRevision.current;
    if (kind === 'save') submittedDraftRevision.current = submittedRevision;
    if (await vm.run(command, secret, creating ? creationPlans : undefined)) {
      setToken('');
      if ((kind === 'save' || kind === 'createDraft') && submittedRevision === formRevision.current) setDirty(false);
      if (kind === 'createDraft') setCreating(false);
      return true;
    }
    return false;
  }

  async function publish() {
    if (disabled || !canPublish || checkingRef.current || !detail || !draft || !credential || !validation || !publicationOption) return;
    checkingRef.current = true;
    setCheckingPublication(true);
    setFormError('');
    try {
      const current = await vm.queryValidation();
      if (!current || current.state !== 'SUCCEEDED' || current.draftVersion !== draft.version
        || current.credentialVersion !== credential.version
        || (current.publishableUntil && !(Date.now() < Date.parse(current.publishableUntil)))) return;
      await submit('publish', {
        ...located,
        expectedVersion: detail.model.version,
        draftVersion: draft.version,
        credentialVersion: credential.version,
        validationId: current.validationId,
        planRef: publicationOption.planRef,
        catalogRevision: publicationOption.catalogRevision
      });
    } finally {
      checkingRef.current = false;
      setCheckingPublication(false);
    }
  }

  async function save(values: Fields) {
    if (disabled || planOptionsLoading || creating && !vm.creationKinds.includes(modelKind)) return false;
    const template = planOptions.find(item => refKey(item.planRef) === values.template);
    const parsed = modelFieldsSchema.safeParse({
      ...values, planRef: template?.planRef,
      ...(template?.contextWindowTokens === 0 ? {contextWindowTokens: 0, maxOutputTokens: 0} : {}),
    });
    if (!parsed.success) {
      setFormError('请填写名称、有效审核方案和正确的容量；输出上限须小于上下文窗口。');
      return false;
    }
    if (template && parsed.data.contextWindowTokens > template.contextWindowTokens) {
      setFormError(`该审核方案的上下文窗口上限为 ${template.contextWindowTokens} Token。`);
      return false;
    }
    const {name: displayName, ...settings} = parsed.data;
    const revision = formRevision.current;
    const saved = creating ? await submit('createDraft', {scope: context.scope, modelKind, name: displayName, settings})
      : await submit('save', {...located, expectedVersion: draft?.version ?? 0, name: displayName, settings});
    if (saved && formRevision.current === revision) form.setFieldValue('name', displayName);
    return saved;
  }

  function feedback(kinds: ModelCommand['kind'][], binding?: string) {
    const value = vm.feedback;
    if (!value || !kinds.includes(value.kind) || (binding && value.binding !== binding)) return null;
    return <Flex align="center" gap={8} wrap>
      <Typography.Text role={value.error ? 'alert' : 'status'}
                       type={value.error ? 'danger' : 'success'}>{value.message}</Typography.Text>
      {value.version && <Button type="link" size="small" onClick={() => {
        void vm.selectVersion(value.version!);
        goToSection('versions');
      }}>查看 {value.version.binding.version}</Button>}
    </Flex>;
  }

  const overview = detail && <>
    <Card size="small" title={detail.model.name}>
      <Descriptions column={1} size="small" className="ai-management-info" items={[
        {key: 'management', label: '管理空间', children: managementName ?? context.scope.workspaceId},
        ...(usageContext.scope.workspaceId !== context.scope.workspaceId ? [{
          key: 'execution', label: '使用检查的执行空间', children: usageContext.scope.workspaceId,
        }] : []),
        {key: 'state', label: '状态', children: stateName[detail.model.state]},
      ]}/>
      <details>
        <summary>技术详情</summary>
        <Typography.Text type="secondary">资源 {detail.model.resourceId} · 管理版本 {detail.model.version} ·
          草稿版本 {draft?.version ?? '无'} · 密钥代次 {credential?.version ?? '无'}</Typography.Text>
      </details>
    </Card>

    <Card size="small" title="模型维护进度">
      <Flex vertical gap={12}>
        <Steps className="model-maintenance-steps" size="small"
               current={['config', 'key', 'release', 'usage'].indexOf(next)} items={[
          {
            title: '基本配置',
            content: dirty ? '有未保存修改' : draft ? '草稿已保存' : '尚未保存草稿',
            status: draft && !dirty ? 'finish' : undefined
          },
          {
            title: '密钥',
            content: credential?.state === 'CONFIGURED' ? '已配置' : credential?.state === 'REVOKED' ? '已撤销' : '尚未配置',
            status: credential?.state === 'CONFIGURED' ? 'finish' : undefined
          },
          {
            title: '验证发布', content: sameDraftPublished ? '当前配置已有发布版本'
              : validationPassed ? '验证通过，等待发布' : validationExpired || validation?.state === 'STALE' || validation && !validationMatches
                ? '验证已失效' : validation?.state === 'FAILED' ? '验证未通过'
                  : validation ? '等待验证结果' : '需要验证当前配置',
            status: sameDraftPublished ? 'finish' : validationMatches && validation?.state === 'FAILED' ? 'error' : undefined
          },
          {
            title: '使用条件',
            content: !version ? '尚未选择固定版本' : usagePassed ? '当前检查全部通过' : usageBlocked ? '存在待处理项' : '有条件未核验',
            status: usagePassed ? 'finish' : undefined
          },
        ]}/>
        {nextAction ? <Button type="primary" disabled={disabled}
                              onClick={() => goToSection(next === 'usage' && !version ? 'versions' : next)}>
          {nextAction}
        </Button> : <Typography.Text type="secondary">
          {next === 'config' ? detail.actions.has('model:edit') ? '请联系租户目录管理员核对审核模型方案。' : '请联系模型维护者保存配置。' : next === 'key' ? '请联系密钥责任人维护密钥。'
            : next === 'release' ? validationPassed
              ? detail.actions.has('model:publish') ? '请联系租户目录管理员核对审核发布方案。' : '验证已通过，请联系模型发布负责人。'
              : '请联系模型维护者验证并发布。' : '当前没有可供检查的版本。'}
        </Typography.Text>}
        {next !== 'usage' && detail.model.state === 'PUBLISHED' && detail.versions.length > 0 &&
          <Button type="link" onClick={() => goToSection('versions')}>查看已有发布版本</Button>}
      </Flex>
    </Card>
  </>;

  return <MasterDetailLayout
    label="模型管理" style={onBrowse ? {height: '75dvh'} : undefined}
    actions={[
      {
        ...modelRefreshAction,
        loading: !showListFilters && vm.loading,
        disabled: !canMove || vm.closed || vm.loading,
        onClick: () => {
          void vm.loadList();
          if (vm.selected) void vm.open(vm.selected);
        }
      },
      {
        ...modelAddAction,
        disabled: creating || (!navigation.available && !canMove) || !vm.canCreate,
        onClick: () => move(() => {
          setCreating(true);
          setOverviewAfterForm(true);
          setCreationPlans([]);
          setCreationPlansLoading(true);
          setModelKind(vm.creationKinds[0] ?? 'PERSONAL');
        })
      }
    ]}
    selectedKey={creating ? undefined : vm.selected ?? undefined}
    detailScrollKey={creating || overviewAfterForm ? 'new-model-draft' : vm.selected ?? ''}
    onSelect={key => move(() => {
      setCreating(false);
      setOverviewAfterForm(false);
      void vm.open(key);
    })}
    listHeader={showListFilters && <ModelListControls onFilter={vm.setListFilter}
                                                  initialFilter={initialFilter} filterKey={filterKey}
                                                  workspacePicker={workspacePicker}/>}
    emptyText={vm.loading ? '正在读取模型列表…' : vm.cursor ? '本批没有匹配模型，可以继续加载。' : '没有匹配的可读模型。'}
    listFooter={vm.cursor && <Button loading={vm.loading} disabled={vm.loading}
                                     onClick={() => void vm.loadList(true)}>继续查找可读模型</Button>}
    items={buildModelItems(vm.records, !navigation.available && !canMove)}>
    {/* 右侧模型表单详情 */}
    <div className="personal-models ai-management-panel">
      <Flex vertical gap={10} className="personal-models-intro">
        {vm.closed && <Alert type="warning" title="账号会话已结束，请重新登录后打开模型管理。"/>}
        {vm.listError && <Alert type="warning" title={vm.listError}/>}
        {vm.error && <Alert type="warning" showIcon title={vm.error}/>}
        {!detail && !creating && vm.feedback && feedback([vm.feedback.kind])}
        {vm.blocked && <Alert type="warning" title="恢复记录不可用，暂不能创建新操作。请保留本页并检查浏览器存储。"/>}
        {vm.pending && !vm.saving && <Card size="small" title={`待确认：${commandName[vm.pending.kind]}`}>
          <Flex vertical gap={8}>
            <Typography.Paragraph>按原参数和原操作键确认；不会自动换键或重复创建。刷新后也请先处理这项操作。</Typography.Paragraph>
            {vm.pending.kind === 'credential' &&
              <Typography.Text>密钥没有写入浏览器存储。重新打开页面后，须填写原操作的同一密钥。</Typography.Text>}
            {vm.pending.kind === 'credential' && !vm.hasTemporarySecret &&
              <Input.Password aria-label="原操作密钥" value={token}
                              onChange={event => setToken(event.target.value)} visibilityToggle={false}
                              autoComplete="new-password" maxLength={8192}/>}
            <Button aria-label="重试确认原操作" loading={vm.saving}
                    disabled={vm.closed || vm.pending.kind === 'credential' && !vm.hasTemporarySecret && !token}
                    onClick={async () => {
                      const value = token;
                      setToken('');
                      const operation = vm.pending;
                      if (await vm.retry(value || undefined, creationPlans)) {
                        if (operation?.kind === 'createDraft') {
                          setCreating(false);
                          setDirty(false);
                        } else if (operation?.kind === 'save' && (!dirty || submittedDraftRevision.current === formRevision.current)) {
                          if ((draft?.version ?? 0) <= operation.request.expectedVersion) {
                            const {name, settings} = operation.request;
                            form.setFieldsValue({...settings, name, template: refKey(settings.planRef)});
                          }
                          setDirty(false);
                        }
                      }
                    }}>重试确认原操作</Button>
          </Flex>
        </Card>}

        {(token || vm.hasTemporarySecret) && <Button onClick={() => {
          setToken('');
          vm.clearSecret();
        }}>清除临时密钥输入
        </Button>}

        {dirty && <Alert type="info" title="配置有未保存修改；保存或放弃后再切换模型、空间。"/>}
        {onBrowse && <Button disabled={!canMove} onClick={onBrowse}>返回可用模型目录</Button>}
      </Flex>

      <Flex vertical gap={12} className="personal-models-detail">
        {!creating && vm.detailLoading && <Flex gap={8} role="status"><Spin size="small"/>正在读取模型当前资格…</Flex>}
        {!creating && !detail && !vm.detailLoading &&
          <Typography.Paragraph>选择左侧模型查看详情，或点击「添加模型」填写新草稿。</Typography.Paragraph>}
        {!creating && !overviewAfterForm && overview}
        {(creating || detail) &&
          <Card id={`${sectionId}-config`} role="region" tabIndex={-1} aria-label="基本配置"
                size="small" title={creating ? '新建模型草稿' : '配置草稿'}>
            {!creating && !canEditDraft &&
              <Typography.Paragraph>当前只有读取资格，不能编辑此草稿。</Typography.Paragraph>}
            {!creating && vm.optionsError && <Alert type="warning" title={vm.optionsError}/>}
            {planDisabled &&
              <Alert type="warning" title="草稿所用的审核方案版本已停用，请选择可采用的方案并保存草稿。"/>}
            {currentPlanUnavailable &&
              <Alert type="warning" title="草稿所用方案或连接版本当前不可采用，请检查连接状态和政策，或选择其他方案。"/>}
            {!creating && !planOptionsLoading && !vm.optionsError && !planOptions.length &&
              <Alert type="info" title="当前没有可采用审核方案，请核对租户与空间的连接政策、平台出口和审核方案。"/>}
            <Form<Fields> form={form} layout="vertical" onFinish={save}
                          className={creating ? 'ai-management-form model-create-form' : 'ai-management-form'}
                          onValuesChange={() => {
                            formRevision.current++;
                            setDirty(true);
                          }}
                          disabled={draftFormDisabled} autoComplete="off">
              {creating && <Form.Item className="model-create-wide" label="工作空间" htmlFor={`${sectionId}-workspace`}
                                     extra={!canEditDraft && !vm.loading && '当前无权在此空间创建该归属的模型。'}>
                {renderCreationWorkspacePicker?.({id: `${sectionId}-workspace`, disabled}) ??
                  <Select id={`${sectionId}-workspace`} disabled value={context.scope.workspaceId}
                          options={[{value: context.scope.workspaceId, label: managementName ?? context.scope.workspaceId}]}/>}
              </Form.Item>}
              {creating && vm.creationKinds.length > 1 && <Form.Item className="model-create-wide" label="模型归属"
                                                                      htmlFor={`${sectionId}-kind`}>
                <Select id={`${sectionId}-kind`} value={modelKind} disabled={disabled}
                        options={vm.creationKinds.map(value => ({value, label: value === 'PERSONAL' ? '空间模型' : '租户模型'}))}
                        onChange={value => {
                          setModelKind(value);
                          setDirty(true);
                          setCreationPlans([]);
                          setCreationPlansLoading(true);
                          form.setFieldValue('template', undefined);
                        }}/>
              </Form.Item>}
              <Form.Item name="name" label="展示名称" rules={[{required: true, whitespace: true, max: 100}]}><Input
                aria-label="模型展示名称" maxLength={100}/></Form.Item>
              <Form.Item name="template" label="审核模型方案" rules={[{required: true}]}
                         extra={creating && !planOptionsLoading && !planOptions.length &&
                           <Flex gap={6} align="center" wrap>
                             <Typography.Text
                               type="secondary">{creationPlansError ? '暂时无法读取审核方案。' : '当前空间没有可采用的审核方案。'}</Typography.Text>
                             {creationPlansError && <Button type="link" size="small"
                                                            onClick={() => setCreationPlansRead(value => value + 1)}>重试读取</Button>}
                             {onOpenPlans &&
                               <Button type="link" size="small" onClick={onOpenPlans}>前往模型方案与费率</Button>}
                           </Flex>}><Select
                aria-label="审核模型方案" loading={planOptionsLoading} showSearch={{optionFilterProp: 'searchLabel'}}
                onOpenChange={open => {
                  if (open && !creating) void vm.refreshPublicationOptions();
                }}
                labelRender={({value, label}) => selectedPlanLabel(value, label)}
                options={selectPlanOptions}/></Form.Item>
              {draft && <details>
                <summary>审核方案技术详情</summary>
                <Typography.Text type="secondary">{draft.plan.planRef.id}@{draft.plan.planRef.version} ·
                  方案模型 {draft.plan.remoteModel} ·
                  费率 <RateLabel rate={draft.plan.rate} label={rateDisplayLabel(draft.plan.rate, undefined, rateLabels)}/></Typography.Text>
              </details>}
              {draftIsMedia ? <Typography.Text className="model-create-wide" type="secondary">单张生图 · 1024 × 1024 · PNG</Typography.Text> : <>
              <Form.Item name="contextWindowTokens" label="上下文窗口（Token）" rules={[{required: true}]}><InputNumber
                aria-label="上下文窗口" min={2} max={draftContextLimit} precision={0} placeholder={contextPlaceholder}/></Form.Item>
              <Form.Item name="maxOutputTokens" label="输出上限（Token）" rules={[{required: true}]}><InputNumber
                aria-label="输出上限" min={1} max={draftOutputLimit} precision={0}
                placeholder={outputPlaceholder}/></Form.Item></>}

              <Flex className="model-create-wide" gap={8} wrap>
                <Button htmlType="submit" aria-label="保存模型草稿"
                        type={canEditDraft && planOptions.length ? 'primary' : 'default'}
                        loading={vm.saving && (vm.pending?.kind === 'save' || vm.pending?.kind === 'createDraft')}
                        disabled={disabled || planOptionsLoading || !canEditDraft || !planOptions.length}>
                  保存模型草稿
                </Button>
                <Button disabled={usageUnsafe || checkingPublication || vm.saving || !!vm.pending}
                        onClick={() => {
                          setDirty(false);
                          setToken('');
                          vm.clearSecret();
                          if (creating) {
                            setCreating(false);
                            setOverviewAfterForm(false);
                          } else if (detail) void vm.open(detail.model.resourceId);
                        }}>
                  {creating ? '取消添加模型' : '放弃修改并读取当前内容'}
                </Button>
              </Flex>
            </Form>

            {formError && <Typography.Text type="danger" role="alert">{formError}</Typography.Text>}
            {feedback(['create', 'createDraft', 'save'])}
            {!creating && <Typography.Paragraph
              type="secondary">保存只修改草稿，不改变已发布版本。远端模型及费率还须匹配平台审核方案。</Typography.Paragraph>}
          </Card>}
        {!creating && overviewAfterForm && overview}

        {!creating && detail && <>
            <Card id={`${sectionId}-key`} role="region" tabIndex={-1} aria-label="密钥"
                  size="small" title={detail.model.ownershipType === 'TENANT' ? '租户凭据' : workspaceCredential ? '空间共用凭据' : '个人凭据'}>
              <Flex vertical gap={8}>
                <Typography.Text>
                  {credential?.state === 'MISSING' ? '尚未配置密钥' : credential?.state === 'REVOKED' ? '密钥已撤销' : '密钥已配置，不能读取原值'}
                </Typography.Text>

                {!canCredential && <Typography.Text
                  type="secondary">当前不能维护此密钥。编辑或使用模型不自动转交凭据责任。</Typography.Text>}

                {detail.model.ownershipType === 'WORKSPACE' && canCredential && <Select
                  aria-label="密钥用途" value={credentialKind} disabled={disabled || !!token}
                  onChange={setCredentialKind} options={[{value: 'PERSONAL', label: '仅本人使用'}, {value: 'WORKSPACE', label: '空间共用凭据'}]}/>}

                <Input.Password aria-label={detail.model.ownershipType === 'TENANT' ? '租户 API 密钥'
                  : credentialKind === 'WORKSPACE' ? '空间共用 API 密钥' : '个人 API 密钥'}
                                value={token}
                                onChange={event => setToken(event.target.value)}
                                disabled={disabled || !canCredential || !draft}
                                visibilityToggle={false} autoComplete="new-password"
                                maxLength={8192}
                                placeholder={credential?.state === 'CONFIGURED' ? '••••••••'
                                  : detail.model.ownershipType === 'TENANT' ? '仅输入有权提供给该租户使用的密钥' : credentialKind === 'WORKSPACE' ? '输入有权提供给本空间的密钥' : '仅输入本人提供的密钥'}/>

                <Button disabled={disabled || dirty || !draft || !canCredential || !token}
                        loading={vm.saving && vm.pending?.kind === 'credential'}
                        onClick={() => {
                          if (credential) void submit('credential', {
                            ...located,
                            expectedVersion: credential.version,
                            ...(detail.model.ownershipType === 'TENANT' ? {credentialKind: 'TENANT' as const}
                              : credentialKind === 'WORKSPACE' ? {credentialKind} : {}),
                          }, token);
                        }}>
                  {detail.model.ownershipType === 'TENANT' ? '保存或替换租户密钥' : credentialKind === 'WORKSPACE' ? '保存或替换空间密钥' : '保存或替换本人密钥'}
                </Button>

                <Popconfirm
                  title={`撤销${detail.model.ownershipType === 'TENANT' ? '租户' : workspaceCredential ? '空间' : '本人'}密钥？旧发布将停止新调用，历史和费用记录保留。`}
                  okText="确认撤销"
                  cancelText="取消"
                  onConfirm={async () => {
                    if (credential) await submit('revoke', {...located, expectedVersion: credential.version});
                  }}>
                  <Button danger disabled={disabled || !credential?.mayMaintain || credential.state !== 'CONFIGURED'}
                          loading={vm.saving && vm.pending?.kind === 'revoke'}>
                    {detail.model.ownershipType === 'TENANT' ? '撤销租户密钥' : workspaceCredential ? '撤销空间密钥' : '撤销本人密钥'}
                  </Button>
                </Popconfirm>
                {workspaceCredential && credential.state === 'CONFIGURED' && <>
                  <Typography.Text>{workspaceUseReady ? '密钥已获空间共用批准' : '密钥待凭据责任人批准'}</Typography.Text>
                  {credential.mayMaintain && <Popconfirm
                    title={workspaceUseReady ? '撤回当前密钥的空间共用授权？' : '允许在此空间共用此模型的密钥？'}
                    description={workspaceUseReady ? '撤回后，使用当前密钥的版本会停止接收新调用。' : '空间成员仍需具有此模型的使用权限。'}
                    onConfirm={() => submit('credentialUse', {...located, credentialVersion: credential.version,
                      approvalVersion: credential.workspaceUse?.version ?? 0, approved: !workspaceUseReady})}>
                    <Button disabled={disabled || dirty || !!token}>{workspaceUseReady ? '撤回共用批准' : '允许密钥共用'}</Button>
                  </Popconfirm>}
                </>}
                {feedback(['credential', 'revoke', 'credentialUse'])}

                <Typography.Text
                  type="secondary">密钥不写入本地或会话存储。租户密钥须另行授权用途，模型共享不会转交个人密钥。替换后须重新验证并发布，旧代次不会自动升级。</Typography.Text>
              </Flex>
            </Card>

            <Card id={`${sectionId}-release`} role="region" tabIndex={-1} aria-label="验证发布"
                  size="small" title="连接验证与发布">
              <Flex vertical gap={8}>
                <Typography.Text
                  type="secondary">验证只检查认证后的模型列表，不生成内容，也不保证供应商所有能力。</Typography.Text>

                <Button
                  loading={vm.saving && vm.pending?.kind === 'validate'}
                  disabled={disabled || dirty || !canValidate || validationPending}
                  onClick={() => {
                    if (draft && credential) void submit('validate', {
                      ...located,
                      draftVersion: draft.version,
                      credentialVersion: credential.version
                    });
                  }}>
                  验证当前连接
                </Button>
                {vm.feedback?.error && feedback(['validate'])}

                {validation && <>
                  <Alert
                    type={validationPassed ? 'success' : validation.state === 'FAILED' || validationExpired ? 'warning' : 'info'}
                    title={!validationMatches ? '此验证针对旧草稿或旧凭据，请重新验证。' : validationExpired ? validationText.VALIDATION_EXPIRED
                      : validationText[validation.code] ?? '验证状态已更新，请检查当前结果。'}/>
                  <details>
                    <summary>验证技术详情</summary>
                    验证 {validation.validationId} · {validation.state}</details>
                  {detail.actions.has('model:validate') &&
                    <Button disabled={vm.saving || checkingPublication}
                            onClick={() => void vm.queryValidation()}>查询原验证状态</Button>}
                </>}

                <Typography.Text>审核发布方案</Typography.Text>

                <Select aria-label="审核发布方案" value={plan}
                        disabled
                        labelRender={({value, label}) => selectedPlanLabel(value, label)}
                        options={selectPlanOptions}/>

                {!planOptions.length && <Typography.Text
                  type="secondary">暂无可采用方案，请联系租户目录管理员发布审核方案后重新读取。</Typography.Text>}

                {detail.actions.has('model:publish') &&
                  <Button aria-label="发布新的固定版本" type={canPublish ? 'primary' : 'default'}
                          disabled={disabled || !canPublish} loading={checkingPublication}
                          onClick={() => void publish()}>
                  发布新的固定版本
                  </Button>}
                {!detail.actions.has('model:publish') &&
                  <Typography.Text type="secondary">当前没有发布权限，请联系模型发布负责人。</Typography.Text>}
                {feedback(['publish'])}

                <Typography.Text
                  type="secondary">发布采用十分钟内且依赖一致的成功验证。发布不分配预算，也不自动替换会话已应用的模型。</Typography.Text>
              </Flex>
            </Card>

            <Card id={`${sectionId}-versions`} role="region" tabIndex={-1} aria-label="发布版本"
                  size="small" title="发布版本与依赖状态">
              <Flex vertical gap={8}>
                {!detail.versions.length && <Typography.Text type="secondary">尚无发布版本。</Typography.Text>}
                {detail.versions.map(item => {
                  const enabled = detail.model.state === 'PUBLISHED' && item.enabled !== false;
                  const canToggle = canMove && !disabled && detail.model.state === 'PUBLISHED'
                    && item.source === 'RESOURCE' && item.enabled !== undefined && detail.actions.has('model:disable');
                  const setEnabled = (next: boolean) => submit('versionState', {
                    ...located, binding: item.binding, expectedVersion: detail.model.version, enabled: next
                  });
                  const changing = vm.saving && vm.pending?.kind === 'versionState'
                    && refKey(vm.pending.request.binding) === refKey(item.binding);
                  return <Flex key={refKey(item.binding)} vertical gap={4}>
                    <Flex align="center" justify="space-between" gap={12} wrap>
                      <Button disabled={!canMove}
                              aria-pressed={!!version && refKey(item.binding) === refKey(version.binding)}
                              onClick={() => void vm.selectVersion(item)}>
                        {item.remoteOperation} · 查看版本 {item.binding.version}
                      </Button>
                      <Flex align="center" gap={8}>
                        <Tag color={enabled ? 'green' : 'default'}>{enabled ? '已启用' : '已停用'}</Tag>
                        {item.source === 'RESOURCE' && item.enabled !== undefined &&
                          <Popconfirm title={`停用 ${item.remoteOperation} ${item.binding.version}？`}
                                      description="所有使用该版本的空间将无法发起新调用。已经派发的调用可继续，历史记录仍可查看。"
                                      disabled={!canToggle || !enabled} okText="确认停用" cancelText="取消"
                                      onConfirm={() => setEnabled(false)}>
                            <Switch size="small" checked={enabled} disabled={!canToggle} loading={changing}
                                    aria-label={`启用 ${item.remoteOperation} ${item.binding.version}`}
                                    onChange={() => {
                                      if (!enabled && canToggle) void setEnabled(true);
                                    }}/>
                          </Popconfirm>}
                      </Flex>
                    </Flex>
                    {feedback(['versionState'], refKey(item.binding))}
                  </Flex>;
                })}

                {detail.totalVersions > 10 && <Flex gap={8} wrap>
                  <Button disabled={!canMove || vm.versionsLoading || detail.versionPage <= 1}
                          onClick={() => void vm.refreshVersions(detail.model.resourceId, detail.versionPage - 1)}>上一页版本</Button>
                  <Button disabled={!canMove || vm.versionsLoading || detail.versionPage * 10 >= detail.totalVersions}
                          onClick={() => void vm.refreshVersions(detail.model.resourceId, detail.versionPage + 1)}>下一页版本</Button>
                </Flex>}
                {vm.versionsLoading &&
                  <Typography.Text role="status" type="secondary">正在读取版本列表…</Typography.Text>}
                {vm.versionsError && <Flex gap={8} wrap>
                  <Typography.Text role="alert" type="danger">{vm.versionsError}</Typography.Text>
                  <Button size="small"
                          onClick={() => void vm.refreshVersions(detail.model.resourceId, detail.versionPage)}>重试读取</Button>
                </Flex>}

                {version && onConfigureWorkspace &&
                  <Button disabled={!canMove || useInChatDisabled || version.enabled === false}
                                                            onClick={() => onConfigureWorkspace({
                                                              resourceId: version.resourceId,
                                                              binding: version.binding
                                                            })}>
                  选择执行空间
                </Button>}
                {version && <Typography.Text>对应费率 <RateLabel rate={version.rate}
                  label={rateDisplayLabel(version.rate, undefined, rateLabels)}/></Typography.Text>}
                {vm.selectedVersion && <details>
                  <summary>所选版本技术详情</summary>
                  <Typography.Paragraph type="secondary">
                    {vm.selectedVersion.source} · {vm.selectedVersion.binding.id}@{vm.selectedVersion.binding.version}<br/>
                    {vm.selectedVersion.remoteOperation} · {vm.selectedVersion.contextWindowTokens === null
                    ? '单张生图' : `上下文 ${vm.selectedVersion.contextWindowTokens}`}
                  </Typography.Paragraph>
                </details>}

                {vm.selectedVersion?.source !== 'RESOURCE' && vm.selectedVersion &&
                  <Typography.Text>此版本来自原平台目录，当前可用性请在聊天目录中重新核验。</Typography.Text>}

                {vm.statusError && <Alert type="warning" title={vm.statusError}/>}
                {vm.statusLoading &&
                  <Typography.Text role="status" type="secondary">正在核对版本依赖状态…</Typography.Text>}
                {vm.status && <Alert type={vm.status.valid ? 'success' : 'warning'}
                                     title={modelStatusText[vm.status.reason] ?? '当前尚未就绪，请重新检查权限与发布依赖。'}/>}
                {(vm.status || vm.statusError) && <Button
                  onClick={() => vm.selectedVersion && void vm.selectVersion(vm.selectedVersion)}>
                  重新检查此版本
                </Button>}

                <Popconfirm title="停用此模型的全部版本？将阻止新调用，保留历史记录。"
                            okText="确认停用"
                            cancelText="取消"
                            onConfirm={() => submit('disable', {...located, expectedVersion: detail.model.version})}>

                  <Button danger
                          loading={vm.saving && vm.pending?.kind === 'disable'}
                          disabled={disabled || dirty || detail.model.state !== 'PUBLISHED' || !detail.actions.has('model:disable')}>
                    停用模型全部版本
                  </Button>
                </Popconfirm>
                {feedback(['disable'])}
              </Flex>
            </Card>
          </>}
      </Flex>
      {!creating && <>
        {/* 授权恢复操作可能尚未读到模型详情，仍保留原操作的确认入口。 */}
        {(detail || sharingRecovery.operation || sharingRecovery.blocked) &&
          <Card size="small" title={authorization ? '模型授权（来源入口）' : '模型授权与使用范围'}>
            <ModelSharingManager context={context} embedded model={detail?.model}
                                 disabled={blockedByOther || usageUnsafe || dirty || !!token || vm.hasTemporarySecret || !!vm.pending || vm.saving || vm.blocked || vm.closed || vm.detailLoading}
                                 onCreated={resourceId => void vm.open(resourceId)} onUnsafeChange={setSharingUnsafe}/>
          </Card>}
        <section className="model-usage-section" id={`${sectionId}-usage`} tabIndex={-1} aria-label="使用条件">
          {detail && !version && <Card size="small" title="使用条件">
            请先在发布版本中选择一个固定版本。检查将在执行空间 {usageContext.scope.workspaceId} 中进行。
          </Card>}
          <ModelUsagePreparationPanel
            key={storageKey(usageContext, 'usage-target')} context={usageContext}
            refreshRevision={usageRevision}
            onChecks={setUsageChecks}
            onConfigureWorkspace={onConfigureWorkspace && (model => onConfigureWorkspace(model, usageContext.scope))}
            onConfigureBudget={onConfigureWorkspace && (model => onConfigureWorkspace(model, usageContext.scope, 'budget'))}
            target={vm.selectedVersion ? {
              resourceId: vm.selectedVersion.resourceId,
              binding: {...vm.selectedVersion.binding, type: 'binding'}
            } : null}
            disabled={checkingPublication || blockedByOther || dirty || !!token || vm.hasTemporarySecret || vm.saving || !!vm.pending || vm.blocked || vm.closed || vm.detailLoading}
            navigationDisabled={useInChatDisabled}
            onUnsafeChange={setUsageUnsafe}
            onPrepared={() => {
              onUpdated({
                kind: 'prepare',
                resourceId: vm.selectedVersion?.resourceId ?? vm.selected
              });
              if (vm.selectedVersion) void vm.selectVersion(vm.selectedVersion);
            }} onUseInChat={onUseInChat}/>
        </section>
      </>}
    </div>
  </MasterDetailLayout>;
}

export function ModelListControls({onFilter, initialFilter = {}, filterKey, workspacePicker}: {
  onFilter?: (query: ModelListFilter) => void;
  initialFilter?: ModelListFilter;
  filterKey?: string;
  workspacePicker?: React.ReactNode;
}) {
  const [search, setSearch] = useState(initialFilter.search ?? '');
  const [query, setQuery] = useState(initialFilter);
  const applied = useRef(initialFilter);
  const searchTimer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const composing = useRef(false);
  useEffect(() => () => clearTimeout(searchTimer.current), []);

  function updateFilter(change: ModelListFilter, debounce = false) {
    clearTimeout(searchTimer.current);
    if (!onFilter) return;
    const previous = applied.current;
    const next = {...previous, ...change};
    if (filterKey) writeValue(filterKey, next);
    if (next.search === previous.search && next.modelKind === previous.modelKind && next.state === previous.state) return;
    const apply = () => {
      applied.current = next;
      setQuery(next);
      onFilter(next);
    };
    if (debounce) searchTimer.current = setTimeout(apply, 250);
    else apply();
  }

  return <div className="model-list-filters">
    <div className="model-list-search">
      {workspacePicker}
      <Input type="search" aria-label="搜索模型名称" placeholder="搜索模型名称" maxLength={100} allowClear
           disabled={!onFilter} value={search}
           onChange={event => {
             const value = event.target.value;
             setSearch(value);
             if (!composing.current) updateFilter({search: value.trim() || undefined}, true);
           }}
           onCompositionStart={() => {
             composing.current = true;
             clearTimeout(searchTimer.current);
           }}
           onCompositionEnd={event => {
             composing.current = false;
             updateFilter({search: event.currentTarget.value.trim() || undefined}, true);
           }}
           onPressEnter={event => updateFilter({search: event.currentTarget.value.trim() || undefined})}/>
    </div>
    <Select aria-label="筛选模型归属" placeholder="全部归属" allowClear disabled={!onFilter} value={query.modelKind}
            options={[{label: '空间模型', value: 'PERSONAL'}, {label: '租户模型', value: 'TENANT'}]}
            onChange={modelKind => updateFilter({modelKind, search: search.trim() || undefined})}/>
    <Select aria-label="筛选模型状态" placeholder="全部状态" allowClear disabled={!onFilter} value={query.state}
            options={Object.entries(stateName).map(([value, label]) => ({value, label}))}
            onChange={state => updateFilter({state, search: search.trim() || undefined})}/>
  </div>;
}
