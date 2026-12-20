import React, {type ComponentPropsWithoutRef} from 'react';
import {Tooltip, Typography} from 'antd';
import {type DefinitionRef, refKey} from '@/services/platform/ai';
import {catalogVersionLabel} from '@/services/platform/connection';

const exactRateLabel = (rate: DefinitionRef) => `${rate.id}@${rate.version}`;

function shortRateLabel(rate: DefinitionRef) {
  return `${rate.id.replace(/^reviewed-(?=.)/, '')} · ${catalogVersionLabel(rate.version)}`;
}

export function rateDisplayLabels(rates: DefinitionRef[]) {
  const groups = new Map<string, Map<string, DefinitionRef>>();
  for (const rate of rates) {
    const label = shortRateLabel(rate);
    const group = groups.get(label) ?? new Map<string, DefinitionRef>();
    group.set(refKey(rate), rate);
    groups.set(label, group);
  }
  const labels = new Map<string, string>();
  for (const [label, group] of groups) {
    const nameCollision = new Set([...group.values()].map(rate => rate.id)).size > 1;
    for (const [key, rate] of group) {
      const version = catalogVersionLabel(rate.version);
      const displayed = nameCollision ? `${rate.id} · ${version}` : label;
      const suffix = group.size > 1 && rate.version !== version ? ` · ${rate.version.slice(-8)}` : '';
      labels.set(key, `${displayed}${suffix}`);
    }
  }
  const counts = new Map<string, number>();
  for (const label of labels.values()) counts.set(label, (counts.get(label) ?? 0) + 1);
  for (const group of groups.values()) {
    for (const [key, rate] of group) {
      const label = labels.get(key);
      if (label && (counts.get(label) ?? 0) > 1) labels.set(key, exactRateLabel(rate));
    }
  }
  return labels;
}

export function rateDisplayLabel(rate: DefinitionRef, currency?: string, labels?: Map<string, string>) {
  const label = labels?.get(refKey(rate)) ?? shortRateLabel(rate);
  return currency ? `${label} · ${currency}` : label;
}

export function rateSelectOption(rate: DefinitionRef, label: string) {
  const title = exactRateLabel(rate);
  return {value: refKey(rate), label, title, searchLabel: `${label} ${title}`};
}

export function RateLabel({rate, label, ...props}: ComponentPropsWithoutRef<'span'> & {rate: DefinitionRef; label: string}) {
  const exact = exactRateLabel(rate);
  return <Tooltip trigger={['hover', 'focus']} title={
    <Typography.Text style={{color: 'inherit', overflowWrap: 'anywhere'}} copyable={{text: exact}}>{exact}</Typography.Text>
  }>
    <span tabIndex={0} {...props}>{label}</span>
  </Tooltip>;
}

export function TokenRatePrice({input, output, currency}: {
  input?: string | number | null; output?: string | number | null; currency: string;
}) {
  return <>
    <span style={{overflowWrap: 'anywhere'}}>输入 {input ?? '—'} · 输出 {output ?? '—'}</span><br/>
    <Typography.Text type="secondary">{currency} / 百万 Token</Typography.Text>
  </>;
}
