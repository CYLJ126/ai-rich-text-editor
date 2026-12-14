import React from 'react';
import {act, cleanup, render, screen} from '@testing-library/react';
import {afterEach, expect, it, vi} from 'vitest';
import {ReplyStreamStatus} from './ReplyStreamStatus';

afterEach(() => {
  cleanup();
  vi.useRealTimers();
});

it('四秒无新正文时提示等待，有增量后恢复生成提示', () => {
  vi.useFakeTimers();
  const view = render(<ReplyStreamStatus phase="generating" text="首段"/>);
  expect(screen.getByRole('status')).toHaveTextContent('正在生成…');
  act(() => vi.advanceTimersByTime(3999));
  expect(screen.getByRole('status')).toHaveTextContent('正在生成…');
  act(() => vi.advanceTimersByTime(1));
  expect(screen.getByRole('status')).toHaveTextContent('暂未收到新内容，仍在等待模型返回…');
  view.rerender(<ReplyStreamStatus phase="generating" text="首段和新段落"/>);
  expect(screen.getByRole('status')).toHaveTextContent('正在生成…');
});

it('按最后一次收到正文的时刻测量等待，重挂载不会重计四秒', () => {
  vi.useFakeTimers();
  const receivedAt = Date.now();
  act(() => vi.advanceTimersByTime(3000));
  render(<ReplyStreamStatus phase="generating" text="同一次生成" receivedAt={receivedAt}/>);
  act(() => vi.advanceTimersByTime(1000));
  expect(screen.getByRole('status')).toHaveTextContent('暂未收到新内容，仍在等待模型返回…');
});

it('连接恢复提示覆盖普通等待，停止后去掉转动图标，完成收起状态行', () => {
  vi.useFakeTimers();
  const view = render(<ReplyStreamStatus phase="reconnecting" text="部分内容"/>);
  act(() => vi.advanceTimersByTime(5000));
  expect(screen.getByRole('status')).toHaveTextContent('连接中断，正在恢复接收…');
  view.rerender(<ReplyStreamStatus phase="generating" text="部分内容"/>);
  expect(screen.getByRole('status')).toHaveTextContent('暂未收到新内容，仍在等待模型返回…');
  view.rerender(<ReplyStreamStatus phase="stopped" text="部分内容"/>);
  expect(screen.getByRole('status')).toHaveTextContent('已停止生成');
  expect(view.container.querySelector('.ai-reply-stream-spinner')).not.toBeInTheDocument();
  view.rerender(<ReplyStreamStatus text="完整内容"/>);
  expect(screen.queryByRole('status')).not.toBeInTheDocument();
});
