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
  return <span className="ainew-choice-label" title={title}>
    <DynamicIcon iconName={icon} size={14} aria-hidden="true"/>
    <span className="ainew-choice-text">{children}</span>
  </span>;
}
