import React from 'react';
import {MyDynamicIcon as DynamicIcon} from '@/components/DynamicIcon';

/** The option API currently exposes a display name, not a provider identity. */
export function modelIconName(displayName?: string): string {
  const name = displayName?.trim().toLowerCase() ?? '';
  if (/^deepseek(?:\d|[-_.\s]|$)/.test(name)) return 'DeepSeekFilled';
  if (/^qwen(?:\d|[-_.\s]|$)/.test(name)) return 'QwenFilled';
  if (/^(?:gpt|chatgpt|openai)(?:\d|[-_.\s]|$)/.test(name)) return 'OpenAIFilled';
  if (/^claude(?:\d|[-_.\s]|$)/.test(name)) return 'ClaudeFilled';
  if (/^gemini(?:\d|[-_.\s]|$)/.test(name)) return 'GoogleOutlined';
  return 'AppstoreOutlined';
}

export function ComposerChoiceLabel({icon, children, title}: {
  icon: string;
  children: React.ReactNode;
  title?: string;
}) {
  return <span className="ai-choice-label" title={title}>
    <DynamicIcon iconName={icon} size={14} aria-hidden="true"/>
    <span className="ai-choice-text">{children}</span>
  </span>;
}

export function ModelPickerLabel({name, capabilities}: {name: string; capabilities: string[]}) {
  return <span className="ai-model-option">
    <ComposerChoiceLabel icon={modelIconName(name)} title={name}>{name}</ComposerChoiceLabel>
    <span className="ai-model-capabilities">
      {capabilities.map(feature => <span key={feature}>{feature}</span>)}
    </span>
  </span>;
}
