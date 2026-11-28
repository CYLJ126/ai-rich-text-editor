import React from 'react';
import {render, screen} from '@testing-library/react';
import {describe, expect, it} from 'vitest';
import {ComposerChoiceLabel, modelIconName} from './ComposerChoiceLabel';

describe('composer choice icons', () => {
  it('recognizes supported model families and uses a default for unknown names', () => {
    expect(modelIconName('qwen4-max')).toBe('QwenFilled');
    expect(modelIconName('DeepSeek-flash')).toBe('DeepSeekFilled');
    expect(modelIconName('gpt-4o')).toBe('OpenAIFilled');
    expect(modelIconName('claude-3')).toBe('ClaudeFilled');
    expect(modelIconName('gemini-2')).toBe('GoogleOutlined');
    expect(modelIconName('custom-model')).toBe('AppstoreOutlined');
    expect(modelIconName('qwen-custom-alias')).toBe('QwenFilled');
    expect(modelIconName('qwenish')).toBe('AppstoreOutlined');
    expect(modelIconName()).toBe('AppstoreOutlined');
  });

  it('keeps the label readable and its decorative icon hidden from assistive technology', () => {
    render(<ComposerChoiceLabel icon="ClockCircleOutlined" title="使用会话历史">使用会话历史</ComposerChoiceLabel>);
    const label = screen.getByText('使用会话历史').parentElement!;
    expect(label).toHaveAttribute('title', '使用会话历史');
    expect(label.querySelector('.anticon-clock-circle')).toHaveAttribute('aria-hidden', 'true');
  });
});
