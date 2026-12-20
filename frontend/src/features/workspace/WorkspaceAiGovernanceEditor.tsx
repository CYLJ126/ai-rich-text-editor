import React, {useEffect, useRef, useState} from 'react';
import {Alert, Button, Card, Flex, Form, Select, Switch, Table, Typography} from 'antd';
import {
  type AiModel,
  type BudgetPreset,
  type BudgetRateOption,
  getTenantBudgetCaps,
  getWorkspaceAi,
  getWorkspaceBudgetRules,
  listWorkspaceBudgetRateOptions,
  type ModelSelection,
  prepareWorkspaceAi,
  refKey,
  sameBudgetPresets,
  type TenantBudgetCaps,
  type TenantBudgetCapsCommand,
  updateTenantBudgetCaps,
  updateWorkspaceAi,
  updateWorkspaceBudgetRules,
  type WorkspaceAiView,
  type WorkspaceBudgetRulesView
} from '@/services/platform/ai';
import {AiApiError} from '@/services/arte-ai';
import type {WorkspaceScope} from '@/services/platform/workspace';
import {type BrowserContext, readOperation, sameScope, saveOperation} from '@/features/ai/storage';
import {RateLabel, rateDisplayLabel, rateDisplayLabels} from '@/features/ai/rateDisplay';
import {useConfigurationDraft} from '@/features/configuration/ConfigurationBoundary';
import {confirmedWorkspaceVersion, type WorkspaceVersionChange} from './workspaceVersionChange';

import type {PolicyField} from '@/services/platform/policy';
import {policyFieldNames} from './policyForm';
import WorkspaceAiBudgetRules from './WorkspaceAiBudgetRules';

type Operation = { kind: 'prepare' | 'models' | 'rules' | 'caps'; request: unknown; confirmed?: boolean };

function rebaseBudgetDraft(previous: BudgetPreset[], draft: BudgetPreset[], current: BudgetPreset[]) {
  const original = new Map(previous.map(rule => [refKey(rule.rate), rule]));
  const drafted = new Map(draft.map(rule => [refKey(rule.rate), rule]));
  const merged = new Map(current.map(rule => [refKey(rule.rate), rule]));
  for (const key of original.keys()) if (!drafted.has(key)) merged.delete(key);
  for (const [key, rule] of drafted) {
    const before = original.get(key);
    if (!before || !sameBudgetPresets([before], [rule])) merged.set(key, rule);
  }
  return [...merged.values()];
}

/** 空间治理命令分别保存原请求和原键；不将模型选择联动为预算修改或账户准备。 */
export default function WorkspaceAiGovernanceEditor({
                                                      scope,
                                                      context,
                                                      onUpdated,
                                                      onUnsafeChange,
                                                      refreshRevision = 0,
                                                      versionChange,
                                                      focusedModel, focusBudget, focusBudgetSection, onPolicyField,
                                                      approvalOnly = false,
                                                      disabled = false
                                                    }: {
  disabled?: boolean;
  refreshRevision?: number;
  versionChange?: WorkspaceVersionChange;
  focusedModel?: AiModel;
  focusBudget?: boolean;
  focusBudgetSection?: boolean;
  approvalOnly?: boolean;
  onPolicyField?: (field: PolicyField) => void;
  scope: WorkspaceScope;
  context: BrowserContext;
  onUpdated: (change?: WorkspaceVersionChange) => void;
  onUnsafeChange?: (unsafe: boolean) => void
}) {
  const [restored] = useState(() => readOperation<Operation>(context, 'workspace-ai-governance', ''));
  const [restoredCaps] = useState(() => readOperation<TenantBudgetCapsCommand>(context, 'tenant-ai-budget-caps', ''));
  const pending = useRef<(Operation & {key: string}) | null>(restored.value ? {key: restored.value.key, ...restored.value.request}
    : restoredCaps.value ? {key: restoredCaps.value.key, kind: 'caps', request: restoredCaps.value.request} : null);
  const [blocked, setBlocked] = useState(!!restored.warning || !!restoredCaps.warning);
  const [uncertain, setUncertain] = useState(!!pending.current);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const [saved, setSaved] = useState('');
  const [view, setView] = useState<WorkspaceAiView>();
  const [ruleView, setRuleView] = useState<WorkspaceBudgetRulesView>();
  const [approvalView, setApprovalView] = useState<TenantBudgetCaps>();
  const [approvalDraft, setApprovalDraft] = useState<BudgetPreset[]>([]);
  const [hasApprovalEdits, setHasApprovalEdits] = useState(false);
  const [approvalReadFailed, setApprovalReadFailed] = useState(false);
  const [budgetFocus, setBudgetFocus] = useState<{ key: string } | null>(null);
  const [rates, setRates] = useState<BudgetRateOption[]>([]);
  const [models, setModels] = useState<ModelSelection[]>([]);
  const [enabled, setEnabled] = useState(false);
  const [rules, setRules] = useState<BudgetPreset[]>([]);
  const [dirtyKind, setDirtyKind] = useState<'models' | 'rules' | null>(null);
  const dirty = dirtyKind !== null;
  const live = useRef(true);
  const writing = useRef(false);
  const reader = useRef<AbortController | null>(null);
  const [loading, setLoading] = useState(false);
  const loadedRevision = useRef(refreshRevision);
  const unsafe = blocked || uncertain || saving || dirty;
  useConfigurationDraft({
    group: 'workspace-ai', label: dirtyKind === 'rules' ? '空间预算规则' : '空间 AI 配置', order: 20,
    status: blocked ? 'blocked' : saving ? 'submitting' : uncertain ? 'pending' : dirty ? 'dirty' : 'clean',
    save: dirtyKind === 'models' ? async () => {
      if (!view?.configuration || !view.canManage || disabled) return false;
      return run('models', {
        scope, expectedWorkspaceVersion: view.workspaceVersion,
        expectedVersion: view.configuration.version, enabled, models
      });
    } : undefined,
    discard: async () => {
      try {
        await load();
        return true;
      } catch {
        setError('配置读取失败，当前修改已保留。');
        return false;
      }
    }
  });
  useEffect(() => {
    onUnsafeChange?.(unsafe);
  }, [unsafe, onUnsafeChange]);
  useEffect(() => () => onUnsafeChange?.(false), [onUnsafeChange]);
  useEffect(() => {
    const warn = (event: BeforeUnloadEvent) => {
      if (unsafe) {
        event.preventDefault();
        event.returnValue = '';
      }
    };
    window.addEventListener('beforeunload', warn);
    return () => window.removeEventListener('beforeunload', warn);
  }, [unsafe]);

  useEffect(() => {
    if (!versionChange) return;
    setView(value => value?.workspaceVersion === versionChange.from ? {
      ...value,
      workspaceVersion: versionChange.to
    } : value);
    setRuleView(value => value?.workspaceVersion === versionChange.from ? {
      ...value,
      workspaceVersion: versionChange.to
    } : value);
  }, [versionChange, view?.workspaceVersion, ruleView?.workspaceVersion]);

  async function load(outerSignal?: AbortSignal, preserve = false, rebase = false) {
    reader.current?.abort();
    const controller = new AbortController();
    reader.current = controller;
    const signal = controller.signal;
    const cancel = () => controller.abort();
    if (outerSignal?.aborted) return;
    outerSignal?.addEventListener('abort', cancel, {once: true});
    setLoading(true);
    try {
      const [result, approval] = await Promise.all([
        approvalOnly ? Promise.resolve(undefined) : getWorkspaceAi(scope, {signal}).then(response => response.body.data),
        getTenantBudgetCaps(scope, {signal}).then(value => ({value, failed: false})).catch(failure => {
          if (approvalOnly) throw failure;
          return {value: undefined, failed: !(failure instanceof AiApiError && [403, 404].includes(failure.httpStatus))};
        })
      ]);
      if (!live.current || signal?.aborted) return;
      if (result?.configuration && (result.configuration.scope.tenantId !== scope.tenantId || result.configuration.scope.workspaceId !== scope.workspaceId)) {
        throw new AiApiError(200, {code: 'INVALID_WORKSPACE_AI_RESPONSE'});
      }
      let budget: WorkspaceBudgetRulesView | undefined;
      const options: BudgetRateOption[] = [];
      if (result?.canManage && result.configuration) {
        budget = (await getWorkspaceBudgetRules(scope, {signal})).body.data;
        if (!sameScope(budget.scope, scope) || !sameScope(budget.configuration?.scope, scope)
          || budget.workspaceVersion !== result.workspaceVersion || !budget.canManage || !budget.configuration) {
          throw new AiApiError(200, {code: 'INVALID_WORKSPACE_RULE_RESPONSE'});
        }
        const configured = new Set(budget.configuration.rules.map(rule => refKey(rule.rate)));
        let cursor: string | undefined;
        const seen = new Set<string>();
        const seenRates = new Set<string>();
        do {
          const page = (await listWorkspaceBudgetRateOptions(scope, cursor, {signal})).body.data;
          if (signal.aborted) return;
          if (!sameScope(page.scope, scope) || page.workspaceVersion !== result.workspaceVersion
            || page.ruleVersion !== budget.configuration.version || page.catalogVersion !== result.templateVersion) {
            throw new AiApiError(200, {code: 'INVALID_WORKSPACE_RATE_SNAPSHOT'});
          }
          for (const option of page.items) {
            const key = refKey(option.rate);
            if (seenRates.has(key) || configured.has(key) !== option.configured) {
              throw new AiApiError(200, {code: 'INVALID_WORKSPACE_RATE_RESPONSE'});
            }
            seenRates.add(key);
            options.push(option);
          }
          cursor = page.nextCursor ?? undefined;
          if (cursor && seen.has(cursor)) throw new AiApiError(200, {code: 'INVALID_WORKSPACE_RATE_CURSOR'});
          if (cursor) seen.add(cursor);
        } while (cursor);
        if ([...configured].some(key => !seenRates.has(key))) {
          throw new AiApiError(200, {code: 'INCOMPLETE_WORKSPACE_RATE_RESPONSE'});
        }
        // 保留草稿重读时，禁止因候选集变化而静默丢弃草稿里的费率。
        if (preserve && ruleView?.configuration && !sameBudgetPresets(ruleView.configuration.rules, rules)
          && rules.some(rule => !seenRates.has(refKey(rule.rate)))) {
          throw new AiApiError(200, {code: 'WORKSPACE_RATE_DRAFT_UNAVAILABLE'});
        }
      }
      if (!live.current || signal?.aborted) return;
      const before = ruleView?.configuration;
      const after = budget?.configuration;
      const keepRules = preserve && !!before && !sameBudgetPresets(before.rules, rules);
      const keepApproval = preserve && hasApprovalEdits && !!approvalView;
      if (keepApproval && !approval.value) {
        setApprovalReadFailed(true);
        throw new AiApiError(200, {code: 'WORKSPACE_BUDGET_APPROVAL_UNAVAILABLE'});
      }
      if ((keepRules && (!after || !rebase && before.version !== after.version))
        || (keepApproval && !rebase && approvalView.approval.version !== approval.value?.approval.version)) {
        throw new AiApiError(409, {code: 'WORKSPACE_BUDGET_DRAFT_VERSION_CHANGED'});
      }
      const currentApproval = approval.value?.approval.rules ?? [];
      const nextApproval = keepApproval && rebase ? rebaseBudgetDraft(approvalView.approval.rules, approvalDraft, currentApproval)
        : keepApproval ? approvalDraft : currentApproval;
      const currentRules = after?.rules ?? [];
      const nextRules = keepRules && rebase ? rebaseBudgetDraft(before.rules, rules, currentRules)
        : keepRules ? rules : currentRules;
      setApprovalDraft(nextApproval);
      setHasApprovalEdits(!sameBudgetPresets(currentApproval, nextApproval));
      setApprovalView(approval.value);
      setApprovalReadFailed(approval.failed);
      setView(result);
      setRuleView(budget);
      setRates(options);
      setBudgetFocus(current => current && [...options, ...(approval.value?.rates ?? [])]
        .some(option => refKey(option.rate) === current.key) ? current : null);
      if (!preserve || dirtyKind !== 'models') {
        setEnabled(result?.configuration?.enabled ?? false);
        setModels(result?.configuration?.models ?? []);
      }
      setRules(nextRules);
      if (!preserve) setDirtyKind(null);
      else if (dirtyKind === 'rules' && sameBudgetPresets(currentApproval, nextApproval) && sameBudgetPresets(currentRules, nextRules)) setDirtyKind(null);
    } finally {
      outerSignal?.removeEventListener('abort', cancel);
      if (live.current && !signal.aborted) setLoading(false);
    }
  }

  useEffect(() => {
    live.current = true;
    const controller = new AbortController();
    const logout = (event: Event) => {
      if ((event as CustomEvent<string>).detail === context.userId) {
        live.current = false;
        controller.abort();
        reader.current?.abort();
      }
    };
    window.addEventListener('arte-account-session-cleared', logout);
    void load(controller.signal).catch(() => {
      if (live.current && !controller.signal.aborted) setError('空间 AI 配置读取失败，请重新读取。');
    });
    return () => {
      live.current = false;
      controller.abort();
      reader.current?.abort();
      window.removeEventListener('arte-account-session-cleared', logout);
    };
  }, [scope, context.userId, approvalOnly]);

  useEffect(() => {
    if (refreshRevision === loadedRevision.current || saving || uncertain || blocked) return;
    loadedRevision.current = refreshRevision;
    void load(undefined, true).catch(() => {
      if (live.current) setError('空间配置有更新，暂时无法读取最新版本状态。请重新读取。');
    });
  }, [refreshRevision, saving, uncertain, blocked]);

  async function run(kind: Operation['kind'], request: unknown) {
    if (!live.current || writing.current || blocked) return false;
    const operation = pending.current ?? {kind, request, key: crypto.randomUUID()};
    if (operation.kind !== kind) return false;
    pending.current = operation;
    const storageKind = kind === 'caps' ? 'tenant-ai-budget-caps' : 'workspace-ai-governance';
    const persist = () => saveOperation(context, storageKind, '', kind === 'caps'
      ? {key: operation.key, request: operation.request} : {
      key: operation.key,
      request: {scope, kind: operation.kind, request: operation.request, confirmed: operation.confirmed ?? false}
    });
    if (!persist()) {
      setBlocked(true);
      setUncertain(true);
      return false;
    }
    writing.current = true;
    setSaving(true);
    setUncertain(true);
    setError('');
    try {
      if (!operation.confirmed) {
        if (kind === 'caps') {
          await updateTenantBudgetCaps(operation.request as TenantBudgetCapsCommand, operation.key);
        } else {
          const response = kind === 'prepare'
            ? await prepareWorkspaceAi(operation.request as Parameters<typeof prepareWorkspaceAi>[0], operation.key)
            : kind === 'models'
              ? await updateWorkspaceAi(operation.request as Parameters<typeof updateWorkspaceAi>[0], operation.key)
              : await updateWorkspaceBudgetRules(operation.request as Parameters<typeof updateWorkspaceBudgetRules>[0], operation.key);
          const receipt = response.body.data;
          const resultScope = 'scope' in receipt.value ? receipt.value.scope : receipt.value.configuration?.scope;
          if (receipt.status !== 1 || !sameScope(resultScope, scope)) {
            throw new AiApiError(200, {code: 'INVALID_WORKSPACE_AI_RESPONSE'});
          }
        }
        if (!live.current) return false;
        operation.confirmed = true;
        if (!persist()) {
          setBlocked(true);
          return false;
        }
      }
      await load();
      if (!live.current) return false;
      if (!saveOperation(context, storageKind, '', null)) {
        setBlocked(true);
        return false;
      }
      const remaining = kind !== 'caps' ? readOperation<TenantBudgetCapsCommand>(context, 'tenant-ai-budget-caps', '') : undefined;
      pending.current = remaining?.value ? {key: remaining.value.key, kind: 'caps', request: remaining.value.request} : null;
      setUncertain(!!pending.current);
      setBlocked(!!remaining?.warning);
      setSaved(operation.kind === 'prepare' ? '首次准备已保存；尚未选择模型或创建账户。'
        : operation.kind === 'models' ? '空间开关与模型版本已保存；预算规则保持独立。'
          : operation.kind === 'caps' ? '租户预算上限已保存。' : '预算规则已保存。');
      const request = operation.request as { expectedWorkspaceVersion?: unknown } | undefined;
      onUpdated(confirmedWorkspaceVersion(request?.expectedWorkspaceVersion));
      return true;
    } catch (failure) {
      if (!live.current) return false;
      const unknown = operation.confirmed || !(failure instanceof AiApiError) || failure.httpStatus >= 500 || failure.httpStatus < 300
        || (kind === 'caps' && (![400, 409].includes(failure.httpStatus) || failure.code === 'PLATFORM_IDEMPOTENCY_CONFLICT'));
      if (!unknown) {
        pending.current = null;
        setUncertain(false);
        setBlocked(!saveOperation(context, storageKind, '', null));
      }
      setError(unknown ? '保存结果待确认，请保留本页并按原操作重试。'
        : failure instanceof AiApiError && failure.httpStatus === 409 ? '配置已变化。可读取最新版本并保留草稿，核对后再保存。'
          : kind === 'caps' ? '未能保存租户预算上限，请核对审批权限和费率状态。' : '配置未保存，请核对当前权限、版本和批准额度。');
      return false;
    } finally {
      writing.current = false;
      if (live.current) setSaving(false);
    }
  }

  const unlocked = !disabled && !loading && !saving && !uncertain && !blocked;
  const canEdit = unlocked && !!view?.canManage;
  const canEditModels = canEdit && dirtyKind !== 'rules';
  const canEditRules = canEdit && !!ruleView?.canManage && dirtyKind !== 'models';
  const canApprove = unlocked && !!approvalView && dirtyKind !== 'models';
  const approvalDraftUnavailable = hasApprovalEdits && !approvalView;
  const visibleModels = new Map(view?.models.map(model => [refKey(model.binding), model]));
  const savedSelections = view?.configuration?.models ?? [];
  const readModel = (selection: ModelSelection) => {
    const model = visibleModels.get(refKey(selection.binding));
    return model?.resourceId === selection.resourceId ? model : undefined;
  };
  const linkedModels = savedSelections.flatMap(selection => {
    const model = readModel(selection);
    return model ? [model] : [];
  });
  const savedRules = ruleView?.configuration?.rules;
  const rateByKey = new Map([...(approvalView?.rates ?? []), ...rates].map(rate => [refKey(rate.rate), rate]));
  const budgetOptions = [...rateByKey.values()];
  const modelRows = models.map(selection => ({selection, model: readModel(selection)}));
  const rateLabels = rateDisplayLabels([...budgetOptions, ...visibleModels.values()].map(item => item.rate));
  const modelLabel = (model: AiModel) => `${model.name}${model.kind === 'TENANT' ? ' · 租户' : ''} · ${model.binding.version}`;
  const modelChanges = [...savedSelections.filter(item => !models.some(next => next.resourceId === item.resourceId
    && refKey(next.binding) === refKey(item.binding))).map(item => ({item, action: '移除'})),
    ...models.filter(item => !savedSelections.some(previous => previous.resourceId === item.resourceId
      && refKey(previous.binding) === refKey(item.binding))).map(item => ({item, action: '配置'}))];
  const focusRate = (key: string) => setBudgetFocus({key});

  function saveBudget() {
    const rulesChanged = !!savedRules && !sameBudgetPresets(savedRules, rules);
    const approvalChanged = !!approvalView && !sameBudgetPresets(approvalView.approval.rules, approvalDraft);
    if ((rulesChanged && !canEditRules) || (approvalChanged && !canApprove) || approvalDraftUnavailable) return;
    const approval = approvalChanged && approvalView ? {
      expectedVersion: approvalView.approval.version,
      rules: approvalDraft.map(rule => ({...rule, limit: {...rule.limit, amount: String(rule.limit.amount)}}))
    } : undefined;
    if (rulesChanged && ruleView?.configuration) {
      void run('rules', {
        scope, expectedWorkspaceVersion: ruleView.workspaceVersion, expectedRuleVersion: ruleView.configuration.version, rules,
        ...(approval ? {tenantApproval: approval} : {})
      });
    } else if (approval) void run('caps', {scope, ...approval});
  }
  const ruleStatus = (rate: AiModel['rate']) => {
    if (!savedRules || !rateByKey.has(refKey(rate))) return '规则未核验';
    const rule = savedRules.find(item => refKey(item.rate) === refKey(rate));
    if (!rule) return '缺少规则';
    return Number(rule.limit.amount) > 0 ? '已有正额度规则' : '规则额度为零';
  };
  const focusedKey = focusedModel ? refKey(focusedModel.binding) : '';
  const currentFocus = focusedModel ? readModel(focusedModel) : undefined;
  const availableFocus = currentFocus && !currentFocus.versionDisabled;
  const savedFocus = focusedModel && view?.configuration?.models.some(item =>
    item.resourceId === focusedModel.resourceId && refKey(item.binding) === focusedKey);
  const draftFocus = focusedModel && models.some(item =>
    item.resourceId === focusedModel.resourceId && refKey(item.binding) === focusedKey);
  const focusedRateKey = focusedModel && refKey(focusedModel.rate);
  const canFocusRoute = !!(availableFocus && focusedRateKey && savedRules && rateByKey.has(focusedRateKey));
  useEffect(() => {
    if (focusBudget && canFocusRoute && focusedRateKey) setBudgetFocus({key: focusedRateKey});
  }, [focusBudget, canFocusRoute, focusedRateKey]);
  return <Flex component="section" vertical gap={12} aria-label="空间 AI 配置">
    {!approvalOnly && <Typography.Paragraph>为此空间启用模型固定版本，并按费率管理预算。</Typography.Paragraph>}
    {focusedModel && <Flex vertical gap={8} aria-label="定位模型版本">
      <Typography.Text strong>{focusedModel.name} · 版本 {focusedModel.binding.version}</Typography.Text>
      {!view ? <Typography.Text type="secondary">等待读取执行空间配置。</Typography.Text>
        : currentFocus?.versionDisabled ? <Alert type="warning" title="此模型版本已停用，无法发起新调用。"/>
        : !availableFocus ? <Alert type="warning" title="该精确版本已不在此空间的可配置目录中。"/>
          : <>
            <Typography.Text>{view.configuration
              ? `${view.configuration.enabled ? '空间 AI 已启用。' : '空间 AI 尚未启用。'}${savedFocus
                ? '此版本已配置在空间中。' : '此版本尚未配置在空间中。'}`
              : '待首次准备空间 AI 配置。'}</Typography.Text>
            <Typography.Text><RateLabel rate={focusedModel.rate} label={rateDisplayLabel(focusedModel.rate,
              rateByKey.get(refKey(focusedModel.rate))?.currency, rateLabels)}/> · {ruleStatus(focusedModel.rate)}。本人使用条件可在模型详情中重新检查。</Typography.Text>
            {canFocusRoute && focusedRateKey &&
              <Button onClick={() => focusRate(focusedRateKey)}>定位此模型预算规则</Button>}
            {canEditModels && view.configuration && !draftFocus && <Button onClick={() => {
              setModels(current => [...current.filter(item => item.resourceId !== focusedModel.resourceId),
                {resourceId: focusedModel.resourceId, binding: focusedModel.binding}]);
              setDirtyKind('models');
            }}>加入模型草稿</Button>}
          </>}
    </Flex>}
    {focusBudget && view && !loading && !canFocusRoute &&
      <Alert type="info" title="当前无法定位此版本的预算规则。请核对空间治理权限、首次准备状态及费率。"/>}
    {dirty && !approvalOnly && <Typography.Text>模型启用和预算规则分别保存。</Typography.Text>}
    {saved && <Alert type="success" title={saved}/>}
    {error && <Alert type="warning" title={error}/>}
    {blocked && <Alert type="warning" title="原操作记录暂不可用，请恢复浏览器存储后确认。"/>}
    {uncertain && <Button loading={saving} disabled={blocked}
                          onClick={() => pending.current && void run(pending.current.kind, pending.current.request)}>重试确认原配置操作</Button>}
    {view && !view.canManage && <Alert type="info" title="只有当前空间负责人可以修改空间 AI 设置。"/>}
    {view?.needsImport && <Alert type="info" title="平台尚未初始化审核目录，请联系平台配置管理员。"/>}
    {view && !view.configuration && !view.needsImport &&
      <Button type="primary" disabled={!canEdit} loading={saving} onClick={() => void run('prepare', {
        scope, expectedWorkspaceVersion: view.workspaceVersion, expectedTemplateVersion: view.templateVersion
      })}>首次准备空间 AI 配置</Button>}
    {view?.configuration && <>
      <Card size="small" title="总开关与摘要">
        <Flex vertical gap={8}>
          <Typography.Text>已保存：空间 AI {view.configuration.enabled ? '启用' : '关闭'} ·
            已配置 {savedSelections.length} 个固定模型版本</Typography.Text>
          <Flex align="center" gap={8}>
            <Typography.Text>启用此空间 AI</Typography.Text>
            <Switch aria-label="启用此空间 AI" disabled={!canEditModels} checked={enabled}
                    onChange={value => {
                      setEnabled(value);
                      setDirtyKind('models');
                    }}/>
          </Flex>
        </Flex>
      </Card>
      <Card size="small" title="启用模型">
        <Flex vertical gap={12}>
          {modelRows.some(row => row.model?.versionDisabled) && <Alert type="warning" showIcon
                                                                       title="已停用的模型版本无法发起新调用。请移除或选择其他版本。"/>}
          <Form layout="vertical">
            <Form.Item label="空间可用模型">
              <Select aria-label="空间可用模型" mode="multiple" disabled={!canEditModels}
                      value={models.filter(readModel).map(model => refKey(model.binding))}
                      options={view.models.filter(model => !model.versionDisabled).map(model => ({
                        value: refKey(model.binding),
                        label: modelLabel(model)
                      }))}
                      labelRender={({value, label}) => {
                        const model = visibleModels.get(String(value));
                        return model?.versionDisabled ? `${modelLabel(model)} · 已停用` : label;
                      }}
                      onChange={keys => {
                        const selected = new Map<string, ModelSelection>(
                          models.filter(item => !readModel(item)).map(item => [item.resourceId, item])
                        );
                        for (const key of keys) {
                          const model = visibleModels.get(key);
                          if (!model || (model.versionDisabled && !models.some(item => refKey(item.binding) === key))) continue;
                          selected.set(model.resourceId, {
                            resourceId: model.resourceId,
                            binding: model.binding
                          });
                        }
                        setModels([...selected.values()]);
                        setDirtyKind('models');
                      }}/>
            </Form.Item>
          </Form>
          <Table size="small" pagination={false} scroll={{x: 590}}
                 rowKey={row => JSON.stringify([row.selection.resourceId, refKey(row.selection.binding)])}
                 dataSource={modelRows} locale={{emptyText: '尚未选择模型版本。'}} columns={[
            {title: '模型', key: 'name', render: (_, row) => row.model?.name ?? '当前不可读的已配置模型'},
            {
              title: '固定版本', key: 'version', render: (_, row) =>
                `${row.selection.binding.version}${!row.model ? ' · 当前不可读' : row.model.versionDisabled ? ' · 已停用' : ''}`
            },
            {
              title: '费率', key: 'rate', render: (_, row) => row.model
                ? <RateLabel rate={row.model.rate} label={rateDisplayLabel(row.model.rate, undefined, rateLabels)}/>
                : '未核验'
            },
            {
              title: 'AI 政策', key: 'policy', render: (_, row) => {
                const restrictions = row.model?.policyRestrictions;
                if (!restrictions) return '未核验';
                if (!restrictions.length) return '政策范围内';
                return <Flex vertical align="start">
                  <Typography.Text>受限</Typography.Text>
                  {restrictions.filter(field => Object.hasOwn(policyFieldNames, field)).map(field =>
                    view.canManage && onPolicyField
                      ? <Button type="link" size="small" key={field}
                                onClick={() => onPolicyField(field)}>{policyFieldNames[field]}</Button>
                      : <Typography.Text key={field}>{policyFieldNames[field]}</Typography.Text>
                  )}
                </Flex>;
              }
            },
            {
              title: '已保存规则状态',
              key: 'status',
              render: (_, row) => row.model ? ruleStatus(row.model.rate) : '未核验'
            },
            {
              title: '操作', key: 'actions', render: (_, row) => {
                if (!row.model || row.model.versionDisabled) return <Button disabled={!canEditModels} onClick={() => {
                  setModels(models.filter(item => item !== row.selection));
                  setDirtyKind('models');
                }}>从草稿移除</Button>;
                const key = refKey(row.model.rate);
                return savedRules && rateByKey.has(key)
                  ? <Button onClick={() => focusRate(key)}>配置预算</Button> : null;
              }
            },
          ]}/>
          {dirtyKind === 'models' && <section aria-label="空间模型变更预览">
            <Typography.Text strong>保存效果预览</Typography.Text>
            {enabled !== view.configuration.enabled &&
              <div>空间 AI：{view.configuration.enabled ? '启用' : '关闭'} → {enabled ? '启用' : '关闭'}</div>}
            {modelChanges.map(({item, action}) => {
              const model = readModel(item);
              return <div
                key={`${action}-${refKey(item.binding)}`}>{action} {model ? `${model.name} · ${model.binding.version}` : '当前不可读的版本'}</div>;
            })}
          </section>}
          <Typography.Text type="secondary">移除模型后保留对应的规则及历史账户。</Typography.Text>
          <Button type="primary" disabled={!canEditModels} loading={saving} onClick={() => {
            if (view.configuration) void run('models', {
              scope,
              expectedWorkspaceVersion: view.workspaceVersion,
              expectedVersion: view.configuration.version,
              enabled,
              models
            });
          }}>保存空间 AI 配置</Button>
        </Flex>
      </Card>
    </>}
    {(ruleView?.configuration || approvalView) && <WorkspaceAiBudgetRules
      options={budgetOptions} rateLabels={rateLabels} saved={savedRules ?? []} rules={rules}
      caps={ruleView?.approvedCaps ?? []} models={linkedModels}
      associationIncomplete={linkedModels.length !== savedSelections.length} canRaise={ruleView?.canRaiseBudget === true}
      showSpaceRules={!!ruleView?.configuration} editable={canEditRules} saving={saving}
      approval={approvalView && {rates: approvalView.rates, saved: approvalView.approval.rules, draft: approvalDraft, editable: canApprove,
        onChange: value => {
          const changed = !sameBudgetPresets(approvalView.approval.rules, value);
          setApprovalDraft(value);
          setHasApprovalEdits(changed);
          setDirtyKind(changed || !sameBudgetPresets(savedRules ?? [], rules) ? 'rules' : null);
        }}}
      approvalReadFailed={approvalReadFailed} approvalDraftUnavailable={approvalDraftUnavailable}
      focus={budgetFocus} focusSection={focusBudgetSection} onFocus={focusRate}
      onChange={value => {
        setRules(value);
        setDirtyKind(hasApprovalEdits || !sameBudgetPresets(savedRules ?? [], value) ? 'rules' : null);
      }} onSave={saveBudget}/>}
    <Flex gap={8} wrap>
      {dirty && <Button disabled={loading || saving || uncertain || blocked}
                        onClick={() => void load(undefined, true, true).then(() => {
                          if (live.current) setError('已读取最新版本，当前草稿已保留。保存前请核对完整模型或预算规则。');
                        }).catch(() => setError('最新配置读取失败，当前草稿已保留。'))}>读取最新版本并保留 AI
        草稿</Button>}
      <Button disabled={loading || saving || uncertain || blocked}
              onClick={() => void load().catch(() => setError('最新配置读取失败，请重试。'))}>
        {dirty ? '放弃 AI 草稿并重新读取' : '重新读取配置'}
      </Button>
    </Flex>
  </Flex>;
}
