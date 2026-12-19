import React, {useEffect, useId} from 'react';
import {Alert, Card, Table, Typography} from 'antd';
import type {PolicyField, PolicyPreview, TenantPolicyView, WorkspacePolicyView} from '@/services/platform/policy';
import {policyFieldNames, policyValueText} from './policyForm';

function PolicyValue({text, limited = false}: { text: string; limited?: boolean }) {
  // Keep complete list items together and choose the separator closest to the middle.
  const midpoint = text.length / 2;
  let splitAt = 0;
  if (text.length > 40) {
    for (const match of text.matchAll(/[、；]/g)) {
      const position = match.index + 1;
      if (!splitAt || Math.abs(position - midpoint) < Math.abs(splitAt - midpoint)) splitAt = position;
    }
  }
  return <span style={{whiteSpace: 'nowrap'}}>
    {splitAt ? <>{text.slice(0, splitAt)}<br/>{text.slice(splitAt)}</> : text}
    {limited && <>{!splitAt && <br/>}<Typography.Text type="secondary" style={splitAt ? {marginInlineStart: 8} : undefined}>
      受租户上限限制
    </Typography.Text></>}
  </span>;
}

export default function PolicyEffectTable({snapshot, ceiling, ceilingStatus, preview, focus, stale}: {
  snapshot: WorkspacePolicyView;
  ceiling?: TenantPolicyView | null;
  ceilingStatus?: 'denied' | 'error' | 'mismatch';
  preview: PolicyPreview | null;
  focus?: { field: PolicyField };
  stale: boolean;
}) {
  const id = useId();
  const effect = stale ? undefined : snapshot.effect;
  const limit = !stale && ceiling?.policy.version === snapshot.tenantPolicyVersion ? ceiling.policy.rules : undefined;
  const current = snapshot.policy.rules;
  const ceilingUnavailable = ceilingStatus === 'denied' ? '无权查看'
    : ceilingStatus === 'error' ? '读取失败' : '待核验';
  const fields = (Object.keys(policyFieldNames) as (PolicyField | 'membersMayCreateWorkspace')[])
    .filter(field => field !== 'membersMayCreateWorkspace');
  useEffect(() => {
    if (!focus) return;
    const target = document.getElementById(`${id}-${focus.field}`);
    target?.focus({preventScroll: true});
    target?.scrollIntoView?.({block: 'nearest'});
  }, [focus, id]);

  const result = (field: PolicyField, value?: typeof effect) => value
    ? <PolicyValue text={policyValueText(field, value.effective[field])} limited={value.limitedFields.includes(field)}/>
    : '未知';

  return <Card size="small" title="本空间生效政策">
    {effect?.limitedFields.length ? <Alert type="warning"
                                           title="已保存的空间设置超出当前租户上限"
                                           description="生效值已按当前上限收紧。原空间设置仍保留，可在本空间设置中调整后保存。"/> : null}
    {!effect && <Alert type="info" title="当前政策效果未知，请重新读取政策。"/>}
    <Typography.Paragraph type="secondary">
      空间保存独立规则。下方仅比较两层政策，实际调用还会核验模型、凭据、预算及部署出口。
    </Typography.Paragraph>
    <Table<PolicyField> size="small" pagination={false} tableLayout="auto" scroll={{x: 'max-content'}} rowKey={field => field}
                        dataSource={fields} columns={[
      {
        title: '项目', key: 'field', width: 144, minWidth: 144, render: (_, field) =>
          <span id={`${id}-${field}`} tabIndex={-1} style={{whiteSpace: 'nowrap'}}>{policyFieldNames[field]}</span>
      },
      {
        title: '租户政策上限', key: 'limit', render: (_, field) => limit
          ? <PolicyValue text={policyValueText(field, limit[field])}/> : ceilingUnavailable
      },
      {title: '本空间已保存设置', key: 'saved', render: (_, field) => <PolicyValue text={policyValueText(field, current[field])}/>},
      {title: '本空间生效政策', key: 'effect', render: (_, field) => result(field, effect)},
      ...(preview && !stale ? [{
        title: '草稿政策效果', key: 'preview',
        render: (_: unknown, field: PolicyField) => result(field, preview.proposed)
      }] : []),
    ]}/>
  </Card>;
}
