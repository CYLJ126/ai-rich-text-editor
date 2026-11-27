import React from 'react';
import {cleanup, fireEvent, render, screen, waitFor} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import ChatExamples, {COMMON_CHAT_EXAMPLES} from './ChatExamples';

afterEach(cleanup);

it('shows the fixed questions and fills the chosen text without sending', async () => {
  const onSelect = vi.fn();
  render(<ChatExamples disabled={false} onSelect={onSelect}/>);
  fireEvent.click(screen.getByRole('button', {name: '示例问题'}));
  for (const example of COMMON_CHAT_EXAMPLES) expect(screen.getByRole('button', {name: example})).toBeInTheDocument();
  expect(screen.queryByText('助手示例')).not.toBeInTheDocument();
  fireEvent.click(screen.getByRole('button', {name: '分析一下当前 AI 发展趋势'}));
  expect(onSelect).toHaveBeenCalledExactlyOnceWith('分析一下当前 AI 发展趋势');
  await waitFor(() => expect(screen.getByRole('button', {name: '示例问题'})).toHaveAttribute('aria-expanded', 'false'));
});

it('keeps examples visible but prevents replacing an existing draft', async () => {
  const onSelect = vi.fn();
  render(<ChatExamples disabled onSelect={onSelect} assistantExamples={['请总结这篇文章']}/>);
  fireEvent.click(screen.getByRole('button', {name: '示例问题'}));
  expect(screen.getByText('助手示例')).toBeInTheDocument();
  expect(screen.getByRole('button', {name: '请总结这篇文章'})).toBeDisabled();
  expect(screen.getByRole('button', {name: COMMON_CHAT_EXAMPLES[0]})).toBeDisabled();
  expect(onSelect).not.toHaveBeenCalled();
});
