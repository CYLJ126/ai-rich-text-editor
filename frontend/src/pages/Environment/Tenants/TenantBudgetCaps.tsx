import React, {useEffect, useMemo, useState} from 'react';
import {Alert, Button, Flex, Input, Popconfirm, Select, Typography} from 'antd';
import {AiApiError} from '@/services/arte-ai/request';
import {getTenantBudgetCaps, refKey, type TenantBudgetCaps as Caps, type TenantBudgetCapsCommand, updateTenantBudgetCaps} from '@/services/platform/ai';
import {catalogVersionLabel} from '@/services/platform/connection';
import {listCatalogWorkspaces} from '@/services/platform/modelPlan';
import {useConfigurationDraft} from '@/features/configuration/ConfigurationBoundary';
import {readOperation, saveOperation} from '@/features/ai/storage';
import {notifyAiConfiguration} from '@/features/workspace/aiConfigurationEvents';

const operationKind = 'tenant-ai-budget-caps';
const validAmount = /^[0-9]{1,18}(\.[0-9]{1,18})?$/;

export default function TenantBudgetCaps({userId, tenantId}: {userId: string; tenantId: string}) {
  const [workspaces, setWorkspaces] = useState<{id: string; name: string}[]>([]);
  const [workspaceId, setWorkspaceId] = useState<string>();
  const [locked, setLocked] = useState(false);
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    const controller = new AbortController();
    void listCatalogWorkspaces(tenantId, {signal: controller.signal}).then(list => {
      if (!controller.signal.aborted) setWorkspaces(list);
    }).catch(() => {
      if (!controller.signal.aborted) setFailed(true);
    });
    return () => controller.abort();
  }, [tenantId]);
  return <Flex vertical gap={12}>
    {failed && <Alert type="warning" title="租户工作空间读取失败。"/>}
    <Select aria-label="预算审批空间" placeholder="选择预算审批空间" value={workspaceId} disabled={locked}
      options={workspaces.map(workspace => ({value: workspace.id, label: workspace.name}))} onChange={setWorkspaceId}/>
    {workspaceId && <CapsEditor key={workspaceId} userId={userId} tenantId={tenantId} workspaceId={workspaceId} onLock={setLocked}/>}
  </Flex>;
}

function CapsEditor({userId, tenantId, workspaceId, onLock}: {
  userId: string; tenantId: string; workspaceId: string; onLock: (locked: boolean) => void;
}) {
  const context = useMemo(() => ({userId, scope: {tenantId, workspaceId}}), [userId, tenantId, workspaceId]);
  const [restored] = useState(() => readOperation<TenantBudgetCapsCommand>(context, operationKind, ''));
  const [pending, setPending] = useState(restored.value);
  const [blocked, setBlocked] = useState(!!restored.warning);
  const [view, setView] = useState<Caps>();
  const [amounts, setAmounts] = useState<Record<string, string>>({});
  const [saving, setSaving] = useState(false);
  const [dirty, setDirty] = useState(false);
  const [revision, setRevision] = useState(0);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const locked = blocked || saving || !!pending;

  function loadFields(caps: Caps) {
    setAmounts(Object.fromEntries(caps.approval.rules.map(rule => [refKey(rule.rate), String(rule.limit.amount)])));
  }

  useEffect(() => {
    onLock(locked || dirty);
    return () => onLock(false);
  }, [locked, dirty, onLock]);
  useEffect(() => {
    const controller = new AbortController();
    setView(undefined);
    void getTenantBudgetCaps(context.scope, {signal: controller.signal}).then(caps => {
      if (!controller.signal.aborted) {
        setView(caps);
        loadFields(caps);
      }
    }).catch(() => {
      if (!controller.signal.aborted) setError('审批读取失败，请重新读取。');
    });
    return () => controller.abort();
  }, [context, revision]);

  useConfigurationDraft({
    group: 'tenant-rate-caps', label: '空间预算审批',
    status: blocked ? 'blocked' : saving ? 'submitting' : pending ? 'pending' : dirty ? 'dirty' : 'clean',
    discard: () => {
      if (view) loadFields(view);
      setDirty(false);
      return true;
    }
  });

  async function save(retry = false) {
    if (saving || blocked) return;
    if (!retry && (!view || !dirty || pending || Object.values(amounts).some(amount => amount && !validAmount.test(amount)))) return;
    const operation = pending ?? (view ? {
      key: crypto.randomUUID(),
      request: {scope: context.scope, expectedVersion: view.approval.version,
        rules: view.rates.flatMap(rate => {
          const amount = amounts[refKey(rate.rate)];
          return amount ? [{rate: rate.rate, limit: {amount, currency: rate.currency}}] : [];
        })},
    } : null);
    if (!operation) return;
    if (!saveOperation(context, operationKind, '', operation)) {
      setBlocked(true);
      return;
    }
    setPending(operation);
    setSaving(true);
    setError('');
    setNotice('');
    try {
      await updateTenantBudgetCaps(operation.request, operation.key);
      setPending(null);
      setBlocked(!saveOperation(context, operationKind, '', null));
      setDirty(false);
      setNotice('空间预算审批已保存。');
      setRevision(value => value + 1);
      notifyAiConfiguration(userId, context.scope, true);
    } catch (failure) {
      if (failure instanceof AiApiError && (failure.httpStatus === 400 || failure.httpStatus === 409)
          && failure.code !== 'PLATFORM_IDEMPOTENCY_CONFLICT') {
        setPending(null);
        setBlocked(!saveOperation(context, operationKind, '', null));
        setError('目录、审批版本或输入已变化。请重新读取后再保存。');
      } else setError('提交结果待确认，请使用原操作重试。');
    } finally {
      setSaving(false);
    }
  }

  return <Flex vertical gap={10}>
    <Typography.Text type="secondary">额度上限按成员与精确费率生效。留空会撤回该费率的额度审批。</Typography.Text>
    {notice && <Alert type="success" title={notice}/>}
    {error && <Alert type="warning" title={error}/>}
    {blocked && <Alert type="warning" title="审批恢复记录无法读取或保存。"/>}
    {view?.rates.map(rate => {
      const key = refKey(rate.rate);
      const label = `${rate.rate.id}@${catalogVersionLabel(rate.rate.version)}`;
      return <Flex gap={8} align="center" key={key} wrap>
        <Typography.Text>{label}</Typography.Text>
        <Input aria-label={`${label} 额度上限`} value={amounts[key] ?? ''} disabled={locked} placeholder={rate.currency}
          onChange={event => {
            setAmounts(current => ({...current, [key]: event.target.value}));
            setDirty(true);
          }}/>
      </Flex>;
    })}
    {view && !view.rates.length && <Typography.Text>先在租户目录发布适用于该空间的方案。</Typography.Text>}
    <Flex gap={8}>
      {pending ? <Button loading={saving} disabled={blocked} onClick={() => void save(true)}>重试原预算审批</Button>
        : <Popconfirm title="保存本空间的费率和额度审批？" description="已记费用和在途预留保留，降额后按新上限受理。"
            onConfirm={() => save()}>
            <Button type="primary" disabled={locked || !dirty || !view || Object.values(amounts).some(amount => amount && !validAmount.test(amount))}>保存审批</Button>
          </Popconfirm>}
      <Button disabled={locked} onClick={() => {
        setDirty(false);
        setError('');
        setRevision(value => value + 1);
      }}>重新读取</Button>
    </Flex>
  </Flex>;
}
