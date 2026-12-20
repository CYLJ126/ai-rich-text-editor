import React, {useEffect, useId, useRef} from 'react';
import {Alert, Button, Card, Flex, Input, InputNumber, Select, Table, Typography, type TableColumnsType} from 'antd';
import {type AiModel, type BudgetPreset, type BudgetRateOption, type Money, refKey, sameBudgetPresets} from '@/services/platform/ai';
import {RateLabel, rateDisplayLabel, rateSelectOption, TokenRatePrice} from '@/features/ai/rateDisplay';

const amountLabel = (value?: Money) => value ? `${value.amount} ${value.currency}` : '无规则';
const validApprovalAmount = /^[0-9]{1,18}(\.[0-9]{1,18})?$/;
const tenantRate = /^v[1-9][0-9]*-t-[0-9a-f]{64}$/;

type Approval = {
  rates: BudgetRateOption[];
  saved: BudgetPreset[];
  draft: BudgetPreset[];
  editable: boolean;
  onChange: (rules: BudgetPreset[]) => void;
};

export default function WorkspaceAiBudgetRules({
  options, rateLabels, saved, rules, caps, models, associationIncomplete, canRaise, showSpaceRules,
  editable, approval, approvalReadFailed, approvalDraftUnavailable, saving, focus, focusSection, onFocus, onChange, onSave
}: {
  options: BudgetRateOption[];
  rateLabels: Map<string, string>;
  saved: BudgetPreset[];
  rules: BudgetPreset[];
  caps: BudgetPreset[];
  models: AiModel[];
  associationIncomplete: boolean;
  canRaise: boolean;
  showSpaceRules: boolean;
  editable: boolean;
  approval?: Approval;
  approvalReadFailed: boolean;
  approvalDraftUnavailable?: boolean;
  saving: boolean;
  focus: {key: string} | null;
  focusSection?: boolean;
  onFocus: (key: string) => void;
  onChange: (rules: BudgetPreset[]) => void;
  onSave: () => void;
}) {
  const sectionId = useId();
  const section = useRef<HTMLDivElement>(null);
  const anchorId = (key: string) => `${sectionId}-${encodeURIComponent(key)}`;
  const rateName = ({rate, currency}: BudgetRateOption) => rateDisplayLabel(rate, currency, rateLabels);
  const savedByRate = new Map(saved.map(rule => [refKey(rule.rate), rule]));
  const draftByRate = new Map(rules.map(rule => [refKey(rule.rate), rule]));
  const capByRate = new Map(caps.map(rule => [refKey(rule.rate), rule.limit]));
  const savedApprovalByRate = new Map(approval?.saved.map(rule => [refKey(rule.rate), rule]));
  const draftApprovalByRate = new Map(approval?.draft.map(rule => [refKey(rule.rate), rule]));
  const approvalRateKeys = new Set(approval?.rates.map(row => refKey(row.rate)));
  const linkedRateKeys = new Set(models.map(model => refKey(model.rate)));
  const rulesChanged = !sameBudgetPresets(saved, rules);
  const approvalChanged = !!approval && !sameBudgetPresets(approval.saved, approval.draft);
  const invalidApproval = approval?.draft.some(rule => !validApprovalAmount.test(String(rule.limit.amount)));
  const rows = options.filter(option => {
    const key = refKey(option.rate);
    return !showSpaceRules || key === focus?.key || linkedRateKeys.has(key) || savedByRate.has(key) || draftByRate.has(key)
      || savedApprovalByRate.has(key) || draftApprovalByRate.has(key);
  });
  const limitsExceeded = new Map(rules.flatMap(rule => {
    const key = refKey(rule.rate);
    const scoped = tenantRate.test(rule.rate.version);
    if (!scoped && canRaise && !savedApprovalByRate.has(key) && !draftApprovalByRate.has(key)) return [];
    const usesApprovalDraft = approvalRateKeys.has(key) && (scoped || savedApprovalByRate.has(key) || draftApprovalByRate.has(key));
    const ceiling = usesApprovalDraft ? draftApprovalByRate.get(key)?.limit : capByRate.get(key);
    return Number(rule.limit.amount) > Number(ceiling?.amount ?? 0)
      ? [[key, ceiling ?? {amount: '0', currency: rule.limit.currency}] as const] : [];
  }));
  const changes = rows.flatMap(option => {
    const key = refKey(option.rate);
    const before = savedByRate.get(key), after = draftByRate.get(key);
    return sameBudgetPresets(before ? [before] : [], after ? [after] : []) ? [] :
      [{key, option, before: before?.limit, after: after?.limit}];
  });
  useEffect(() => {
    if (focusSection) section.current?.scrollIntoView?.({block: 'start'});
  }, [focusSection]);
  useEffect(() => {
    if (!focus) return;
    const row = document.getElementById(`${sectionId}-${encodeURIComponent(focus.key)}`);
    row?.focus({preventScroll: true});
    row?.scrollIntoView?.({block: 'nearest'});
  }, [focus, sectionId]);

  const columns: TableColumnsType<BudgetRateOption> = [
    {
      title: '费率', key: 'rate', render: (_, option) =>
        <span id={anchorId(refKey(option.rate))} tabIndex={-1} style={{overflowWrap: 'anywhere'}}>
          <RateLabel rate={option.rate} label={rateName(option)}/>
          {focus?.key === refKey(option.rate) ? '（当前定位）' : ''}
        </span>
    },
    {
      title: '审核单价', key: 'price', width: 150, render: (_, option) => {
        if (option.kind === 'TOOL') return `${option.toolPerCall ?? '—'} ${option.currency} / 次`;
        if (option.perImage != null) return `${option.perImage} ${option.currency} / 张`;
        if (option.inputPerMillion == null && option.outputPerMillion == null) return '—';
        return <TokenRatePrice input={option.inputPerMillion} output={option.outputPerMillion} currency={option.currency}/>;
      }
    }
  ];
  if (showSpaceRules) columns.push({
    title: '关联模型', key: 'models', width: 150, render: (_, option) => {
      if (option.kind === 'TOOL') return '工具费率';
      const linked = models.filter(model => refKey(model.rate) === refKey(option.rate));
      return linked.length ? linked.map(model =>
        <div key={refKey(model.binding)}>{model.name} · {model.binding.version}</div>) :
        associationIncomplete ? '关联未完全核验' : '当前无关联模型';
    }
  });
  columns.push({
    title: '租户上限', key: 'cap', width: 145, render: (_, option) => {
      const key = refKey(option.rate);
      if (!approval || !approvalRateKeys.has(key)) {
        const limit = savedApprovalByRate.get(key)?.limit ?? capByRate.get(key);
        return limit ? amountLabel(limit) : '未批准';
      }
      const current = draftApprovalByRate.get(key);
      return <Input aria-label={`租户上限 ${rateName(option)}`} inputMode="decimal" suffix={option.currency}
                    placeholder="未批准" disabled={!approval.editable} value={current ? String(current.limit.amount) : ''}
                    status={current && !validApprovalAmount.test(String(current.limit.amount)) ? 'error' : undefined}
                    onChange={event => {
                      const amount = event.target.value;
                      const next = approval.draft.filter(item => refKey(item.rate) !== key);
                      approval.onChange(amount === '' ? next : [...next, {
                        rate: option.rate, limit: {amount, currency: option.currency}
                      }]);
                    }}/>;
    }
  });
  if (showSpaceRules) columns.push({
    title: '空间额度', key: 'rule', width: 235, render: (_, option) => {
      const key = refKey(option.rate);
      const rule = draftByRate.get(key);
      const original = savedByRate.get(key);
      const lowerLimit = limitsExceeded.get(key);
      if (!rule) return <Button disabled={!editable} onClick={() => {
        onChange([...rules, original ?? {rate: option.rate, limit: {amount: '0', currency: option.currency}}]);
      }}>{original ? '撤销移除' : '添加规则'}</Button>;
      return <Flex vertical gap={4}>
        <Flex align="center" gap={8} wrap="nowrap">
          <InputNumber aria-label={`预算额度 ${rateName(option)}`} stringMode min="0" max="1000000000"
                       style={{flex: 1, minWidth: 0}} disabled={!editable} value={String(rule.limit.amount)}
                       status={rulesChanged && lowerLimit ? 'error' : undefined}
                       onChange={amount => onChange(rules.map(item => refKey(item.rate) === key
                         ? {...item, limit: {...item.limit, amount: amount ?? '0'}} : item))}/>
          <Button danger disabled={!editable} style={{flexShrink: 0}}
                  aria-label={`移除预算规则 ${rateName(option)}`}
                  onClick={() => onChange(rules.filter(item => refKey(item.rate) !== key))}>移除规则</Button>
        </Flex>
        {lowerLimit && <Typography.Text type={rulesChanged ? 'danger' : 'secondary'}>
          {rulesChanged ? '空间额度须在批准上限内。' : `按上限 ${amountLabel(lowerLimit)} 生效`}
        </Typography.Text>}
      </Flex>;
    }
  });

  return <div ref={section}>
    <Card size="small" title="预算规则">
      <Flex vertical gap={12}>
        <Typography.Text>额度按当前空间、成员和精确费率生效。同一成员在此空间使用相同费率的模型时共用一个预算账户。</Typography.Text>
        <Select aria-label="查找预算费率" showSearch={{optionFilterProp: 'searchLabel'}}
                placeholder="查找费率并定位规则" value={focus?.key}
                options={options.map(option => rateSelectOption(option.rate,
                  `${rateName(option)}${option.kind === 'TOOL' ? ' · 工具' : ''}`))} onChange={onFocus}/>
        {associationIncomplete && <Alert type="info" title="部分已配置模型当前不可读，关联栏仅列出可核验的模型。"/>}
        {approvalReadFailed && <Alert type="warning" title="无法读取租户预算审批，请重新读取配置。"/>}
        {approvalDraftUnavailable && <Alert type="warning" title="预算审批草稿已保留，请重新读取审批权限和上限后再保存。"/>}
        <Table<BudgetRateOption> size="small" pagination={false} scroll={{x: showSpaceRules ? 880 : 520}}
                                 rowKey={option => refKey(option.rate)} dataSource={rows}
                                 locale={{emptyText: showSpaceRules ? '暂无规则，可按模型或费率定位。' : '此空间暂无可审批费率。'}}
                                 columns={columns}/>
        {showSpaceRules && changes.length > 0 && <section aria-label="预算规则变更预览">
          <Typography.Text strong>保存效果预览</Typography.Text>
          <ul>{changes.map(change => <li key={change.key}>
            <RateLabel rate={change.option.rate} label={rateName(change.option)}/> · {amountLabel(change.before)} → {amountLabel(change.after)}
            {!change.after ? '。该费率缺少规则，将阻止新的使用。'
              : Number(change.after.amount) === 0 ? '。规则额度为零，将阻止新的使用。'
                : '。同空间、同费率的已有账户沿用原账本并调整额度。'}</li>)}</ul>
        </section>}
        {invalidApproval && <Typography.Text type="danger">请输入有效的非负额度。</Typography.Text>}
        {approval?.editable && <Typography.Text type="secondary">清空租户上限并保存会撤回审批。降额后按新上限受理，已记费用和在途预留保留。</Typography.Text>}
        <Button type="primary" disabled={approvalDraftUnavailable || !((editable && rulesChanged) || (approval?.editable && approvalChanged))
          || approvalChanged && (!approval?.editable || invalidApproval) || rulesChanged && limitsExceeded.size > 0}
                loading={saving} onClick={onSave}>保存预算规则</Button>
      </Flex>
    </Card>
  </div>;
}
