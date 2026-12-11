import {Button, Flex, Input, Typography} from 'antd';
import {useId} from 'react';
import {
  CHAT_PARAMETER_CEILINGS,
  type ChatLimits,
  type ChatTestConfig,
  recommendedChatLimits,
  selectedChatConfigSchema
} from '@/features/ai/config';
import messages from '@/locales/zh-CN/aiChat';
import type {ChatModelOption} from '@/services/arte-ai';
import {articleParameterLabels} from './useArticleModelSelection';

export type ArticleChatParameterValues = Record<keyof ChatLimits, string>;

const fields = [
  {name: 'maxInputTokens', limit: 'maxInputTokens'},
  {name: 'maxOutputTokens', limit: 'maxOutputTokens'},
  {name: 'timeoutSeconds', limit: 'maxTimeoutSeconds'},
] as const;

function inputValues(config: ChatLimits): ArticleChatParameterValues {
  return {
    maxInputTokens: String(config.maxInputTokens),
    maxOutputTokens: String(config.maxOutputTokens),
    timeoutSeconds: String(config.timeoutSeconds),
  };
}

export default function ArticleChatParameters({config, option, draft, disabled, stale, onChange, onApply}: {
  config: ChatTestConfig | null;
  option?: ChatModelOption;
  draft?: ArticleChatParameterValues;
  disabled: boolean;
  stale: boolean;
  onChange: (values?: ArticleChatParameterValues) => void;
  onApply: (values: ChatTestConfig) => void;
}) {
  const id = useId();
  const current = config ? inputValues(config) : undefined;
  const values = draft ?? current;
  const parsed = draft && config && option ? selectedChatConfigSchema(option).safeParse({
    ...config,
    maxInputTokens: draft.maxInputTokens.trim() ? Number(draft.maxInputTokens) : undefined,
    maxOutputTokens: draft.maxOutputTokens.trim() ? Number(draft.maxOutputTokens) : undefined,
    timeoutSeconds: draft.timeoutSeconds.trim() ? Number(draft.timeoutSeconds) : undefined,
  }) : undefined;

  function change(next: ArticleChatParameterValues) {
    onChange(fields.some(({name}) => next[name] !== current?.[name]) ? next : undefined);
  }

  return <details>
    <summary>发送参数</summary>
    <Flex vertical gap={8} className="article-ai-settings-details">
      {stale && <Typography.Text role="status" type="warning">已应用配置有更新，请取消修改后再编辑。</Typography.Text>}
      {values && option ? <>
        <Typography.Text
          type="secondary">输入与输出额度之和最多 {option.contextWindowTokens.toLocaleString('zh-CN')} Token。</Typography.Text>
        {fields.map(({name, limit}) => {
          const max = Math.min(CHAT_PARAMETER_CEILINGS[name], option.limits[limit]);
          const range = `1～${max.toLocaleString('zh-CN')}`;
          const issue = parsed?.error?.issues.find(item => item.path[0] === name);
          const error = !issue ? undefined : !values[name].trim() ? '请填写此项。'
            : ['app.aiChat.validation.serverLimit', 'app.aiChat.validation.range', 'app.aiChat.validation.positive'].includes(issue.message)
              ? `请输入 ${range} 范围内的整数。`
              : messages[issue.message as keyof typeof messages] ?? issue.message;
          return <div key={name} className="article-ai-parameter">
            <Flex justify="space-between" gap={4} wrap>
              <label htmlFor={`${id}-${name}`}>{articleParameterLabels[name]}</label>
              <Typography.Text id={`${id}-${name}-hint`} type="secondary">允许范围 {range}</Typography.Text>
            </Flex>
            <Input id={`${id}-${name}`} type="number" min={1} max={max} step={1} placeholder={range}
                   value={values[name]} disabled={disabled || stale} status={error ? 'error' : undefined}
                   aria-invalid={!!error} aria-describedby={`${id}-${name}-hint${error ? ` ${id}-${name}-error` : ''}`}
                   onChange={event => change({...values, [name]: event.target.value})}/>
            {error && <Typography.Text id={`${id}-${name}-error`} type="danger">{error}</Typography.Text>}
          </div>;
        })}
        <Button size="small" disabled={disabled || stale}
                onClick={() => change(inputValues(recommendedChatLimits(option)))}>
          使用模型推荐值
        </Button>
      </> : !draft && <Typography.Text type="secondary">请先在上方选择可用模型和兼容预算。</Typography.Text>}
      {draft && <Flex gap={8} wrap>
        <Button type="primary" disabled={disabled || stale || !parsed?.success}
                onClick={() => parsed?.success && onApply(parsed.data)}>应用参数</Button>
        <Button onClick={() => onChange()}>取消修改</Button>
      </Flex>}
    </Flex>
  </details>;
}
