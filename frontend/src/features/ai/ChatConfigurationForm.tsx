import {
  Alert,
  Button,
  Col,
  Collapse,
  Descriptions,
  Flex,
  Form,
  Input,
  InputNumber,
  Row,
  Select,
  Spin,
  Typography
} from 'antd';
import React, {useEffect, useRef, useState} from 'react';
import {AiApiError, type ChatModelOption} from '@/services/arte-ai';
import {
  type ChatConfigValues,
  chatScopeSchema,
  type ChatTestConfig,
  DEFAULT_CHAT_CONFIG,
  matchesModel,
  modelOptionKey,
  selectedChatConfigSchema,
} from './config';
import {useConfigurationDiscovery, useSelectedBudget,} from './useConfigurationSelection';
import {hasAvailableBudget} from './useChatSession';
import {aiReadAccessIssue} from './accessFeedback';
import '../aiManagement.css';

export type ConfigurationDraft = ChatConfigValues & { modelKey?: string };
type Values = ChatConfigValues & { modelKey?: string };
const DEFAULT_TOKEN_CEILING = 100_000;

function recommendedLimits(option: ChatModelOption, current?: Values) {
  const inputLimit = Math.min(DEFAULT_TOKEN_CEILING, option.limits.maxInputTokens);
  // Leave room for a prompt when both model limits can nearly fill the window on their own.
  const inputReservation = current?.maxInputTokens ?? Math.min(inputLimit, Math.ceil(option.contextWindowTokens / 2));
  const maxOutputTokens = current?.maxOutputTokens ?? Math.min(DEFAULT_TOKEN_CEILING, option.limits.maxOutputTokens,
    Math.max(1, option.contextWindowTokens - inputReservation));
  const maxInputTokens = current?.maxInputTokens ?? Math.min(inputLimit,
    Math.max(1, option.contextWindowTokens - maxOutputTokens));
  return {maxInputTokens, maxOutputTokens, timeoutSeconds: current?.timeoutSeconds ?? option.defaults.timeoutSeconds};
}

export default function ChatConfigurationForm({
                                                restored,
                                                sharedDiscovery,
                                                invalidationRevision = 0,
                                                onApply,
                                                onRestore,
                                                onDirty,
                                                onReset,
                                                t,
                                                translate,
                                                fixedScope,
                                                onOptions,
                                                externalModel,
                                                applyRevision = 0,
                                                cancelRevision = 0,
                                                refreshRevision = 0,
                                                applied,
                                                onCancel,
                                                draftValues,
                                                initialDirty = false,
                                                requireExplicitApply = false,
                                                onDraftChange,
                                                onModelSelect,
                                                modelSelectionDisabled = false,
                                                autoApplyModelSelection = false,
                                                onModelNeedsConfiguration,
                                              }: {
  restored: ChatTestConfig | null;
  sharedDiscovery?: ReturnType<typeof useConfigurationDiscovery>;
  invalidationRevision?: number;
  onApply: (config: ChatTestConfig, option: ChatModelOption) => void;
  onRestore: (config: ChatTestConfig, option: ChatModelOption) => void;
  onDirty: () => void;
  onReset: () => void;
  t: (key: string) => string;
  translate: (key: string) => string;
  fixedScope?: import('@/services/arte-ai').AiScope;
  onOptions?: (options: ChatModelOption[], error: unknown, loading: boolean) => void;
  externalModel?: { key: string; revision: number; resourceId?: string; refresh?: boolean; applyAfterRefresh?: boolean };
  applyRevision?: number;
  cancelRevision?: number;
  refreshRevision?: number;
  applied?: ChatTestConfig | null;
  onCancel?: () => void;
  draftValues?: ConfigurationDraft;
  initialDirty?: boolean;
  requireExplicitApply?: boolean;
  onDraftChange?: (values: ConfigurationDraft) => void;
  onModelSelect?: (model: ChatModelOption | undefined) => void;
  modelSelectionDisabled?: boolean;
  autoApplyModelSelection?: boolean;
  onModelNeedsConfiguration?: () => void;
}) {
  const [form] = Form.useForm<Values>();
  const localDiscovery = useConfigurationDiscovery();
  const discovery = sharedDiscovery ?? localDiscovery;
  const selectedKey = Form.useWatch('modelKey', form);
  const budgetRef = Form.useWatch('budgetRef', form);
  const selected = discovery.options.find(
    (option) => modelOptionKey(option) === selectedKey,
  );
  const budget = useSelectedBudget(
    selected ? discovery.scope : null,
    budgetRef,
  );
  const [restoreInvalid, setRestoreInvalid] = useState(false);
  const [requestedModelError, setRequestedModelError] = useState('');
  const [limitsAdjusted, setLimitsAdjusted] = useState(false);
  const [advancedOpen, setAdvancedOpen] = useState(false);
  const [requestedRevision, setRequestedRevision] = useState(0);
  const requestedPending = !!externalModel?.refresh && requestedRevision !== externalModel.revision;
  const edited = useRef(initialDirty || requireExplicitApply);

  const markDirty = () => {
    edited.current = true;
    onDirty();
    onDraftChange?.(form.getFieldsValue(true));
  };
  const fieldErrors = (issues: { path: PropertyKey[]; message: string }[]) => {
    if (issues.some(issue => ['maxInputTokens', 'maxOutputTokens', 'timeoutSeconds', 'temperature', 'topP'].includes(String(issue.path[0])))) {
      setAdvancedOpen(true);
    }
    form.setFields(
      issues.map((issue) => ({
        name: [
          ([
            'bindingId',
            'bindingVersion',
            'capabilityId',
            'capabilityVersion',
          ].includes(String(issue.path[0]))
            ? 'modelKey'
            : issue.path[0]) as keyof Values,
        ],
        errors: [translate(issue.message)],
      })),
    );
  };

  function selectModel(option: ChatModelOption | undefined, previous?: Values) {
    const sameModel = option && previous && matchesModel(previous, option);
    let limits = option ? recommendedLimits(option, sameModel ? previous : undefined) : undefined;
    if (option && limits && previous?.bindingId && !sameModel) {
      const input = typeof previous.maxInputTokens === 'number'
        ? Math.min(previous.maxInputTokens, option.limits.maxInputTokens) : limits.maxInputTokens;
      let output = typeof previous.maxOutputTokens === 'number'
        ? Math.min(previous.maxOutputTokens, option.limits.maxOutputTokens) : limits.maxOutputTokens;
      const timeout = typeof previous.timeoutSeconds === 'number'
        ? Math.min(previous.timeoutSeconds, option.limits.maxTimeoutSeconds) : option.defaults.timeoutSeconds;
      // Keep an invalid combination visible for correction if no positive output fits.
      if (input >= 1 && output >= 1 && input < option.contextWindowTokens) {
        output = Math.min(output, option.contextWindowTokens - input);
      }
      limits = {maxInputTokens: input, maxOutputTokens: output, timeoutSeconds: timeout};
      setLimitsAdjusted(input !== previous.maxInputTokens || output !== previous.maxOutputTokens || timeout !== previous.timeoutSeconds);
    } else if (!sameModel) {
      setLimitsAdjusted(false);
    }
    form.setFieldsValue({
      modelKey: option ? modelOptionKey(option) : undefined,
      bindingId: option?.binding.id ?? '',
      bindingVersion: option?.binding.version ?? '',
      capabilityId: option?.capability.id ?? '',
      capabilityVersion: option?.capability.version ?? '',
      budgetRef: option?.budgetRefs.includes(previous?.budgetRef ?? '')
        ? previous?.budgetRef
        : option?.budgetRefs.length === 1
          ? option.budgetRefs[0]
          : undefined,
      ...limits,
    });
    form.setFields(
      [
        'modelKey',
        'budgetRef',
        'maxInputTokens',
        'maxOutputTokens',
        'timeoutSeconds',
      ].map((name) => ({name: name as keyof Values, errors: []})),
    );
  }

  function selectAndApplyModel(option: ChatModelOption | undefined) {
    selectModel(option, form.getFieldsValue(true));
    if (autoApplyModelSelection && option && discovery.scope && !discovery.loading && !modelSelectionDisabled) {
      const values = form.getFieldsValue(true) as Values;
      const valid = selectedChatConfigSchema(option).safeParse(values);
      if (values.tenantId === discovery.scope.tenantId && values.workspaceId === discovery.scope.workspaceId && valid.success) {
        edited.current = false;
        setRestoreInvalid(false);
        onApply(valid.data, option);
        return;
      }
    }
    markDirty();
    if (autoApplyModelSelection) onModelNeedsConfiguration?.();
  }

  async function loadOptions(restore = false, initialLoad = false, reuseDirectory = false) {
    const values = form.getFieldsValue(true) as Values;
    const parsed = chatScopeSchema.safeParse(values);
    if (!parsed.success) {
      fieldErrors(parsed.error.issues);
      return;
    }
    if (!initialLoad || !fixedScope) {
      edited.current = true;
      onDirty();
    }
    form.setFieldsValue(parsed.data);
    const reusable = reuseDirectory && fixedScope && discovery.scope?.tenantId === parsed.data.tenantId &&
      discovery.scope?.workspaceId === parsed.data.workspaceId && !discovery.error && !discovery.loading;
    const options = reusable ? discovery.options : await discovery.load(parsed.data);
    if (!options) return;
    const previous = options.find((option) => matchesModel(values, option));
    // 旧模型失效时可预选当前唯一选项；下拉框有值只表示草稿已填充，不代表旧配置恢复成功。
    const requested = externalModel?.refresh ? options.find(item => modelOptionKey(item) === externalModel.key
      && item.resourceId === externalModel.resourceId) : undefined;
    const option = externalModel?.refresh ? requested : previous ?? (options.length === 1 ? options[0] : undefined);
    setRequestedModelError(externalModel?.refresh && !requested
      ? '待选择的精确模型版本当前不可用。请核对权限、发布状态、凭据和兼容预算；不会改用其他模型。' : '');
    selectModel(option, previous ? values : undefined);
    if (!initialLoad || !fixedScope) onDraftChange?.(form.getFieldsValue(true));
    if (externalModel?.refresh) {
      markDirty();
      setRequestedRevision(externalModel.revision);
    }
    if (!requireExplicitApply && !externalModel?.refresh && !refreshRevision && fixedScope && !restored && !edited.current && option && option.budgetRefs.length === 1) {
      const valid = selectedChatConfigSchema(option).safeParse(form.getFieldsValue(true));
      if (valid.success) onRestore(valid.data, option);
    }
    if (!requireExplicitApply && !externalModel?.refresh && restore && restored && !edited.current) {
      // 校验加载目录前保存的旧值，避免 selectModel 补入的新引用、预算或推荐参数掩盖旧配置失效。
      // 模型绑定／能力版本不匹配、预算不兼容或参数不合法时，提示用户重新确认并手动应用。
      const valid = previous && selectedChatConfigSchema(previous).safeParse(values);
      if (previous && valid?.success) {
        setRestoreInvalid(false);
        onRestore(valid.data, previous);
      } else {
        setRestoreInvalid(true);
      }
    }
  }

  useEffect(() => {
    if (restored || fixedScope) void loadOptions(!!restored, true, true);
  }, []);

  useEffect(() => {
    if (refreshRevision) void loadOptions(false, true);
  }, [refreshRevision]);

  useEffect(() => {
    if (!invalidationRevision) return;
    edited.current = true;
    discovery.clear();
    // Keep references and parameters for explicit reselection; never auto-apply a replacement.
    form.setFieldsValue({modelKey: undefined});
  }, [invalidationRevision]);

  useEffect(() => {
    onOptions?.(discovery.options, discovery.error, discovery.loading);
  }, [discovery.options, discovery.error, discovery.loading]);
  useEffect(() => {
    if (!externalModel) return;
    if (externalModel.refresh) {
      edited.current = true;
      void loadOptions();
      return;
    }
    const option = discovery.options.find(option => modelOptionKey(option) === externalModel.key);
    if (option) {
      selectAndApplyModel(option);
    }
  }, [externalModel?.revision]);
  useEffect(() => {
    if (!externalModel?.applyAfterRefresh || requestedRevision !== externalModel.revision || requireExplicitApply
      || discovery.loading || modelSelectionDisabled || form.getFieldValue('modelKey') !== externalModel.key) {
      return;
    }
    const option = discovery.options.find(item => modelOptionKey(item) === externalModel.key
      && item.resourceId === externalModel.resourceId);
    if (option?.budgetRefs.length === 1) {
      selectAndApplyModel(option);
    }
  }, [externalModel, requestedRevision, requireExplicitApply, discovery.loading, modelSelectionDisabled]);
  useEffect(() => {
    if (applyRevision) form.submit();
  }, [applyRevision]);
  useEffect(() => {
    if (!cancelRevision) return;
    form.setFieldsValue({
      ...DEFAULT_CHAT_CONFIG, ...fixedScope, ...applied,
      modelKey: applied ? modelOptionKey({
        binding: {
          type: 'binding',
          id: applied.bindingId,
          version: applied.bindingVersion
        }
      }) : undefined
    });
    edited.current = false;
    setLimitsAdjusted(false);
  }, [cancelRevision]);

  function apply() {
    if (requestedPending || discovery.loading || !discovery.scope) return;
    const values = form.getFieldsValue(true) as Values;
    const chosen = discovery.options.find(
      (option) => modelOptionKey(option) === values.modelKey,
    );
    if (!chosen) return;
    if (
      values.tenantId.trim() !== discovery.scope.tenantId ||
      values.workspaceId.trim() !== discovery.scope.workspaceId
    )
      return;
    const parsed = selectedChatConfigSchema(chosen).safeParse(values);
    if (!parsed.success) {
      fieldErrors(parsed.error.issues);
      return;
    }
    // 当前选择和参数通过校验后，清除旧配置恢复失败的提示，并交给父组件应用、保存新配置。
    setRestoreInvalid(false);
    onApply(parsed.data, chosen);
  }

  const errorAlert = (error: unknown, source: 'configuration' | 'budget' = 'budget') => {
    if (!error) return null;
    const issue = aiReadAccessIssue(error);
    if (!issue && source === 'budget') return <Alert type="error" showIcon
                                                     title={error instanceof AiApiError ? error.message : t('error.network')}/>;
    const unavailable = error instanceof AiApiError && error.code === '205001';
    return <Alert
      type={issue || unavailable ? 'info' : 'error'}
      showIcon
      title={issue === 'login' ? '登录已失效'
        : issue === 'forbidden' ? source === 'configuration' ? '当前账号无法查看此空间的可用模型' : '当前账号暂无此预算的访问权限'
          : unavailable ? '此空间尚无可用 AI 模型或兼容预算。' : '可用模型暂时加载失败'}
      description={issue === 'login' ? t('error.login')
        : issue === 'forbidden' ? '请联系管理员确认使用权限，开通后重新加载。'
          : unavailable ? '请联系管理员确认当前空间的模型和预算配置。' : '请稍后重新加载，若仍无法读取，请联系管理员。'}
    />;
  };

  const numberField = (
    name: keyof Values,
    min: number,
    max: number,
    rangePlaceholder?: string,
  ) => (
    <Col key={name} span={12}>
    <Form.Item
      name={name}
      label={t(`field.${name}`)}
      required={!rangePlaceholder}
      extra={rangePlaceholder ? t('samplingDefault') : undefined}
    >
      <InputNumber
        className="w-full"
        min={min}
        max={max}
        step={rangePlaceholder ? 0.1 : 1}
        disabled={!selected || discovery.loading || requestedPending}
        placeholder={rangePlaceholder ?? `${min}～${max}`}
      />
    </Form.Item>
    </Col>
  );

  return (
    <Form
      form={form}
      name="ai-chat-config"
      className="ai-chat-configuration-form"
      aria-label={t('configuration')}
      layout="vertical"
      initialValues={{...DEFAULT_CHAT_CONFIG, ...fixedScope, ...restored, ...draftValues}}
      onFinish={apply}
      onValuesChange={(changed: Partial<Values>) => {
        if (!autoApplyModelSelection || !('modelKey' in changed)) markDirty();
        form.setFields(
          Object.keys(changed).map((name) => ({
            name: name as keyof Values,
            errors: [],
          })),
        );
        if ('tenantId' in changed || 'workspaceId' in changed) {
          discovery.clear();
          selectModel(undefined);
          setRestoreInvalid(false);
        }
      }}
    >
      {!fixedScope && <Typography.Title level={2} className="ai-management-title">{t('scope')}</Typography.Title>}
      <Row gutter={12} hidden={!!fixedScope} style={{display: fixedScope ? 'none' : undefined}}>
        {(['tenantId', 'workspaceId'] as const).map((name) => (
          <Col key={name} span={12}>
            <Form.Item name={name} label={t(`field.${name}`)} required>
            <Input maxLength={256}/>
          </Form.Item>
          </Col>
        ))}
      </Row>
      <Button
        className="mb-3"
        loading={discovery.loading}
        onClick={() => void loadOptions()}
      >
        {t('loadOptions')}
      </Button>
      {errorAlert(discovery.error, 'configuration')}
      {discovery.loading && <Flex align="center" gap={8} role="status" className="ai-management-loading">
        <Spin size="small"/><Typography.Text>{t('loadingOptions')}</Typography.Text>
      </Flex>}
      {discovery.scope &&
        !discovery.loading &&
        !discovery.error &&
        !discovery.options.length && (
          <Alert
            className="mb-3"
            type="info"
            showIcon
            title={t('optionsEmpty')}
          />
        )}
      {/* 此提示针对浏览器保存的旧配置，不表示当前模型不可用，也不由预算余额决定。
          操作：加载可用配置 → 确认模型和兼容预算 → 按需在高级参数中使用模型推荐额度 → 应用配置。
          仅重新选择模型或刷新预算不会清除此提示；应用失败时须查看字段错误，包括折叠的高级参数。 */}
      {requestedModelError && <Alert type="warning" showIcon title={requestedModelError}/>}
      {limitsAdjusted && <Alert type="info" showIcon title="已根据当前模型上限调整输入、输出或超时参数。"/>}
      {restoreInvalid && (
        <Alert
          className="mb-3"
          type="warning"
          showIcon
          title={t('savedSelectionUnavailable')}
        />
      )}
      <Form.Item name="modelKey" label={t('model')} required>
        <Select
          placeholder={t('selectModel')}
          loading={discovery.loading}
          disabled={!discovery.options.length || discovery.loading || modelSelectionDisabled}
          options={discovery.options.map((option) => ({
            value: modelOptionKey(option),
            label: `${option.displayName} · ${option.binding.id}@${option.binding.version}${option.toolCallsSupported ? ' · 支持工具调用' : ''}`,
          }))}
          onSelect={(key) => {
            const option = discovery.options.find(item => modelOptionKey(item) === key);
            if (key === selectedKey && option?.budgetRefs.length) return;
            onModelSelect?.(option);
            selectAndApplyModel(option);
          }}
        />
      </Form.Item>
      {(
        [
          'bindingId',
          'bindingVersion',
          'capabilityId',
          'capabilityVersion',
        ] as const
      ).map((name) => (
        <Form.Item hidden key={name} name={name}>
          <Input/>
        </Form.Item>
      ))}
      <Form.Item name="budgetRef" label={t('field.budgetRef')} required hidden={!selected?.budgetRefs.length}>
        {selected && selected.budgetRefs.length > 1 ? (
          <Select
            placeholder={t('selectBudget')}
            disabled={discovery.loading || requestedPending}
            options={selected.budgetRefs.map((value) => ({value, label: value}))}
          />
        ) : <Input readOnly/>}
      </Form.Item>
      {selected && (
        <Typography.Paragraph type="secondary" className="ai-management-muted">
          {t('contextWindow')}：{selected.contextWindowTokens} Token ·{' '}
          {t('inputByteLimit')}：{selected.limits.maxInputBytes} B
        </Typography.Paragraph>
      )}
      {budgetRef && selected && (
        <Flex component="section" vertical gap={8}
              className="ai-configuration-budget"
          aria-label={t('selectedBudget')}
          aria-live="polite"
        >
          <Button
            size="small"
            loading={budget.loading}
            onClick={budget.refresh}
          >
            {t('refreshBudget')}
          </Button>
          {budget.loading && <Flex align="center" gap={8} role="status">
            <Spin size="small"/><Typography.Text>{t('loadingBudget')}</Typography.Text>
          </Flex>}
          {errorAlert(budget.error)}
          {budget.account && (
            <>
              <Descriptions column={1} size="small" className="ai-management-info" items={[
                {
                  key: 'available',
                  label: t('budgetAvailable'),
                  children: `${budget.account.available} ${budget.account.currency}`
                },
                {key: 'limit', label: t('budgetLimit'), children: budget.account.limit},
                {key: 'held', label: t('budgetHeld'), children: budget.account.held},
                {key: 'charged', label: t('budgetCharged'), children: budget.account.charged},
              ]}/>
              {!hasAvailableBudget(budget.account.available) && (
                <Alert type="warning" title={t('insufficientBudget')}/>
              )}
            </>
          )}
        </Flex>
      )}
      <Collapse
        className="mb-3"
        activeKey={advancedOpen ? ['advanced'] : []}
        onChange={keys => setAdvancedOpen(keys.includes('advanced'))}
        items={[
          {
            key: 'advanced',
            label: t('advancedParameters'),
            forceRender: true,
            children: (
              <>
                <Typography.Paragraph className="ai-management-muted">{t('contextWindowHint')}</Typography.Paragraph>
                <Button
                  className="mb-3"
                  disabled={!selected || discovery.loading || requestedPending}
                  onClick={() => {
                    if (!selected) return;
                    form.setFieldsValue(recommendedLimits(selected));
                    setLimitsAdjusted(false);
                    form.setFields(
                      [
                        'maxInputTokens',
                        'maxOutputTokens',
                        'timeoutSeconds',
                      ].map((name) => ({
                        name: name as keyof Values,
                        errors: [],
                      })),
                    );
                    markDirty();
                  }}
                >
                  {t('useRecommendedLimits')}
                </Button>
                <Row gutter={12}>
                  {numberField(
                    'maxInputTokens',
                    1,
                    selected?.limits.maxInputTokens ?? 10_000_000,
                  )}
                  {numberField(
                    'maxOutputTokens',
                    1,
                    selected?.limits.maxOutputTokens ?? 1_000_000,
                  )}
                  {numberField(
                    'timeoutSeconds',
                    1,
                    selected?.limits.maxTimeoutSeconds ?? 3600,
                  )}
                </Row>
                <Typography.Title level={2} className="ai-management-title">{t('sampling')}</Typography.Title>
                <Row gutter={12}>
                  {numberField('temperature', 0, 2, '0～2')}
                  {numberField('topP', 0, 1, '0 < Top P ≤ 1')}
                </Row>
              </>
            ),
          },
        ]}
      />
      <Flex className="ai-chat-configuration-actions" gap={8} wrap>
        {onCancel && <Button onClick={onCancel}>取消修改</Button>}
        <Button
          type="primary"
          htmlType="submit"
          disabled={!selected?.budgetRefs.length || discovery.loading || requestedPending || modelSelectionDisabled}
        >
          {t('apply')}
        </Button>
        <Button
          onClick={() => {
            edited.current = true;
            discovery.clear();
            form.resetFields();
            form.setFieldsValue({
              ...DEFAULT_CHAT_CONFIG,
              modelKey: undefined,
            });
            setRestoreInvalid(false);
            setLimitsAdjusted(false);
            onReset();
          }}
        >
          {t('reset')}
        </Button>
      </Flex>
    </Form>
  );
}
