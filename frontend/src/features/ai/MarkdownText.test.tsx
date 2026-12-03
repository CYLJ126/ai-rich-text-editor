import {act, cleanup, fireEvent, render, screen, within} from '@testing-library/react';
import React from 'react';
import {afterEach, expect, it, vi} from 'vitest';
import MarkdownText from './MarkdownText';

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

it('流式首段直接进入 DOM，Markdown 不再等待或重排绘制帧', () => {
  const frame = vi.spyOn(window, 'requestAnimationFrame');
  const view = render(<MarkdownText text="首段文字" streaming/>);
  expect(screen.getByText('首段文字')).toBeTruthy();
  view.rerender(<MarkdownText text="首段文字继续追加" streaming/>);
  expect(screen.getByText('首段文字继续追加')).toBeTruthy();
  expect(frame).not.toHaveBeenCalled();
});
