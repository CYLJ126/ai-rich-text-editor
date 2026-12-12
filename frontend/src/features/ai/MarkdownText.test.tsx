import {act, cleanup, fireEvent, render, screen, within} from '@testing-library/react';
import React from 'react';
import {afterEach, expect, it, vi} from 'vitest';
import MarkdownText, {StreamingMarkdownText} from './MarkdownText';

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.useRealTimers();
});

it('代码复制成功只在当前按钮旁显示，再次复制后重新计时', async () => {
  vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
  const write = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue(undefined);
  render(<MarkdownText text={'```js\nlet x = 1;\n```\n\n```js\nlet y = 2;\n```'}/>);
  const [first, second] = screen.getAllByRole('button', {name: '复制代码'});
  const click = async () => act(async () => { fireEvent.click(first); });
  await click();
  expect(write).toHaveBeenCalledWith('let x = 1;\n');
  expect(within(first.parentElement!).getByText('已复制')).toBeInTheDocument();
  expect(within(second.parentElement!).queryByText('已复制')).not.toBeInTheDocument();
  act(() => { vi.advanceTimersByTime(1_000); });
  await click();
  act(() => { vi.advanceTimersByTime(1_499); });
  expect(screen.getByText('已复制')).toBeInTheDocument();
  act(() => { vi.advanceTimersByTime(1); });
  expect(screen.queryByText('已复制')).not.toBeInTheDocument();
});

it('复制失败替换成功提示并保持可见', async () => {
  vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
  vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValueOnce(undefined).mockRejectedValueOnce(new Error('denied'));
  render(<MarkdownText text={'```js\nlet x = 1;\n```'}/>);
  const button = screen.getByRole('button', {name: '复制代码'});
  await act(async () => { fireEvent.click(button); });
  expect(screen.getByText('已复制')).toBeInTheDocument();
  await act(async () => { fireEvent.click(button); });
  act(() => { vi.advanceTimersByTime(5_000); });
  expect(screen.getByText('复制失败，请选择文字后手动复制。')).toBeInTheDocument();
  expect(screen.queryByText('已复制')).not.toBeInTheDocument();
});

it('首段与稀疏增量在不积压时直接上屏', () => {
  const frame = vi.spyOn(window, 'requestAnimationFrame');
  const view = render(<StreamingMarkdownText text="首段文字"/>);
  expect(screen.getByText('首段文字')).toBeTruthy();
  view.rerender(<StreamingMarkdownText text="首段文字继续追加"/>);
  expect(screen.getByText('首段文字继续追加')).toBeTruthy();
  expect(frame).not.toHaveBeenCalled();
});

it('大首包立即显示一部分，随后在显示期限内追平并保留已结束的正文节点', () => {
  vi.useFakeTimers({toFake: ['requestAnimationFrame', 'cancelAnimationFrame', 'performance']});
  const text = '第一段已完成。\n\n' + '这是一段紧接着到达的长文本。'.repeat(10);
  const view = render(<StreamingMarkdownText text={text}/>);
  const first = screen.getByText('第一段已完成。');
  expect(view.container.textContent).not.toContain('这是一段紧接着到达的长文本。'.repeat(10));
  act(() => {
    vi.advanceTimersByTime(16);
  });
  expect(view.container.textContent?.length).toBeGreaterThan(20);
  act(() => {
    vi.advanceTimersByTime(80);
  });
  expect(view.container.textContent).toBe(text.replace('\n\n', ''));
  expect(screen.getByText('第一段已完成。')).toBe(first);
  expect(vi.getTimerCount()).toBe(0);
});

it('待确认停止期间冻结可见文字，终态直接校准并清除待绘制帧', () => {
  vi.useFakeTimers({toFake: ['requestAnimationFrame', 'cancelAnimationFrame', 'performance']});
  const text = '回答开头。' + '后续文字。'.repeat(20);
  const view = render(<StreamingMarkdownText text={text}/>);
  const beforeStop = view.container.textContent;
  view.rerender(<StreamingMarkdownText text={text + '停止请求发出后的增量。'} mode="paused"/>);
  act(() => {
    vi.advanceTimersByTime(160);
  });
  expect(view.container.textContent).toBe(beforeStop);
  view.rerender(<StreamingMarkdownText text="回答开头。已停止时保留的文本。" mode="complete"/>);
  expect(view.container.textContent).toBe('回答开头。已停止时保留的文本。');
  expect(vi.getTimerCount()).toBe(0);
});

it('页面可见性变化时追平，切换回复后丢弃旧文字', () => {
  vi.useFakeTimers({toFake: ['requestAnimationFrame', 'cancelAnimationFrame', 'performance']});
  const text = '第一轮模型回复内容。'.repeat(12);
  const view = render(<StreamingMarkdownText key="first" text={text}/>);
  act(() => {
    document.dispatchEvent(new Event('visibilitychange'));
  });
  expect(view.container.textContent).toBe(text);
  expect(vi.getTimerCount()).toBe(0);
  view.rerender(<StreamingMarkdownText key="second" text="第二轮新答复。"/>);
  act(() => {
    vi.advanceTimersByTime(160);
  });
  expect(view.container.textContent).toBe('第二轮新答复。');
});

it('同一条回复从临时位置移到正式消息行时，保留已经上屏的进度', () => {
  vi.useFakeTimers({toFake: ['requestAnimationFrame', 'cancelAnimationFrame', 'performance']});
  const displayed = {current: null} as React.RefObject<{ id: string; text: string } | null>;
  const text = '第一轮模型回复内容。'.repeat(12);
  const view = render(<StreamingMarkdownText key="temporary" invocationId="first" text={text} displayed={displayed}/>);
  act(() => {
    vi.advanceTimersByTime(48);
  });
  const beforeMove = view.container.textContent!;
  expect(beforeMove.length).toBeGreaterThan(20);
  view.rerender(<StreamingMarkdownText key="history" invocationId="first" text={text} displayed={displayed}/>);
  expect(view.container.textContent).toBe(beforeMove);
  act(() => {
    vi.advanceTimersByTime(96);
  });
  expect(view.container.textContent).toBe(text);
});

it('分批上屏时保持跨边界 emoji 完整，并在后续包接全代理对', () => {
  vi.useFakeTimers({toFake: ['requestAnimationFrame', 'cancelAnimationFrame', 'performance']});
  const family = '👩‍👩‍👧‍👦';
  const prefix = '甲'.repeat(18);
  const view = render(<StreamingMarkdownText text={prefix + family + '乙'.repeat(20) + '\ud83d'}/>);
  expect([prefix, prefix + family]).toContain(view.container.textContent);
  act(() => {
    vi.advanceTimersByTime(96);
  });
  expect(view.container.textContent).toBe(prefix + family + '乙'.repeat(20));
  view.rerender(<StreamingMarkdownText text={prefix + family + '乙'.repeat(20) + '😄'}/>);
  expect(view.container.textContent?.endsWith('😄')).toBe(true);
});
