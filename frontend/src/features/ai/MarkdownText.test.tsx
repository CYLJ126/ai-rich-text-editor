import {act, cleanup, fireEvent, render, screen, waitFor, within} from '@testing-library/react';
import React from 'react';
import {afterEach, expect, it, vi} from 'vitest';
import * as chatCommands from '@/services/arte-ai/chatCommands';
import * as articleAi from '@/services/arte-article/ai';
import ChatMarkdownCitations from './ChatMarkdownCitations';
import MarkdownText, {StreamingMarkdownText} from './MarkdownText';

const diagram = vi.hoisted(() => ({render: vi.fn(), initialize: vi.fn()}));
vi.mock('mermaid/dist/mermaid.esm.min.mjs', () => ({
  default: {...diagram, mermaidAPI: {defaultConfig: {secure: ['securityLevel']}}},
}));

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

it('LaTeX 支持四种定界符，货币、转义、代码和 GFM 继续按 Markdown 显示', async () => {
  const {container} = render(<MarkdownText text={[
    String.raw`对文档 $d$ 和 \(x_i^2\)。价格从 $5 涨到 $10，转义 \$y$。`,
    String.raw`$$\text{RRF}(d) = \sum_{r \in R} \frac{1}{k + \text{rank}_r(d)}$$`,
    String.raw`\[` + '\n' + String.raw`x = \frac{1}{2}` + '\n' + String.raw`\]`,
    '~~~txt\n$x$\n~~~',
    '**粗体**、~~删除~~及 `$z$`。[^source]',
    '| 表头 |\n| --- |\n| 内容 |',
    '- [x] 任务',
    '[链接](https://example.com)\n\n![图片](https://example.com/a.png)',
    '[^source]: 脚注内容',
  ].join('\n\n')}/>);
  await waitFor(() => expect(container.querySelectorAll('.katex')).toHaveLength(4));
  expect(container.querySelectorAll('.katex-display')).toHaveLength(2);
  expect(container.textContent).toContain('价格从 $5 涨到 $10，转义 $y$');
  expect(container.querySelector('pre code')).toHaveTextContent('$x$');
  expect(container.querySelector('p code')).toHaveTextContent('$z$');
  expect(container.querySelector('strong')).toHaveTextContent('粗体');
  expect(container.querySelector('del')).toHaveTextContent('删除');
  expect(screen.getByRole('table')).toBeInTheDocument();
  expect(screen.getByRole('checkbox')).toBeChecked();
  expect(screen.getByRole('link', {name: '链接'})).toHaveAttribute('href', 'https://example.com');
  expect(screen.getByRole('img', {name: '图片'})).toHaveAttribute('src', 'https://example.com/a.png');
  expect(screen.getByText('脚注内容')).toBeInTheDocument();
});

it('脚注和返回箭头在同一条回复内跳转，重复编号不串到其他回复', () => {
  const scroll = vi.spyOn(HTMLElement.prototype, 'scrollIntoView');
  const originalHash = location.hash;
  const {container} = render(<>
    <MarkdownText text={'上一条回复[^1]。\n\n[^1]: 第一条脚注。'}/>
    <MarkdownText text={'当前回复[^1]，再次引用[^1]。\n\n[^1]: 当前脚注。'}/>
  </>);
  const [previous, current] = container.querySelectorAll('.ai-markdown');
  const [first, second] = current.querySelectorAll<HTMLAnchorElement>('a[data-footnote-ref]');
  const note = current.querySelector<HTMLElement>('[data-footnotes] li')!;
  const [, back] = within(current as HTMLElement).getAllByRole('link', {name: '返回正文中的脚注标记'});

  expect(first.id).not.toBe(previous.querySelector('a[data-footnote-ref]')?.id);
  expect(first.getAttribute('aria-describedby')).toBe(current.querySelector('[data-footnotes] h2')?.id);
  expect(first.getAttribute('href')).toBe(`#${note.id}`);
  expect(first).not.toHaveAttribute('target');
  fireEvent.click(second);
  expect(document.activeElement).toBe(note);
  expect(back.getAttribute('href')).toBe(`#${second.id}`);
  expect(back).not.toHaveAttribute('target');
  fireEvent.click(back);
  expect(document.activeElement).toBe(second);
  expect(scroll).toHaveBeenCalledTimes(2);
  expect(location.hash).toBe(originalHash);
});

it('正文与脚注里的网页链接在新标签页打开，页内锚点保留当前页面', () => {
  render(<MarkdownText text={[
    '[外链](https://example.com) [站内链接](/docs) [页内锚点](#example)[^1]',
    '[^1]: [论文](https://example.com/paper)',
  ].join('\n\n')}/>);

  for (const name of ['外链', '站内链接', '论文']) {
    const link = screen.getByRole('link', {name});
    expect(link).toHaveAttribute('target', '_blank');
    expect(link).toHaveAttribute('rel', 'noopener noreferrer');
  }
  expect(screen.getByRole('link', {name: '页内锚点'})).not.toHaveAttribute('target');
});

it('不完整或无效的公式保留文字，补齐后可以排版', async () => {
  const view = render(<StreamingMarkdownText text={'公式 $x'}/>);
  expect(view.container).toHaveTextContent('公式 $x');
  view.rerender(<StreamingMarkdownText text={'公式 $x$'}/>);
  await waitFor(() => expect(view.container.querySelector('.katex')).toBeInTheDocument());
  view.rerender(<StreamingMarkdownText text={String.raw`公式 $x$；无效 $\frac{$`} mode="complete"/>);
  expect(view.container).toHaveTextContent(String.raw`无效 $\frac{$`);
});

it('代码围栏在流式结束该行前显示源码，随后高亮，复制仍使用原文', async () => {
  const source = 'const name = "<span>";';
  const text = '~~~js\n' + source;
  const view = render(<MarkdownText text={text} streaming/>);
  expect(view.container.querySelector('pre code')).toHaveTextContent(source);
  expect(view.container.querySelector('.hljs-keyword')).not.toBeInTheDocument();
  view.rerender(<MarkdownText text={text + '\n~~~'} streaming/>);
  expect(view.container.querySelector('.hljs-keyword')).not.toBeInTheDocument();
  view.rerender(<MarkdownText text={text + '\n~~~\n后续文字'} streaming/>);
  expect(screen.getByText('后续文字')).toBeInTheDocument();
  await waitFor(() => expect(view.container.querySelector('.hljs-keyword')).toHaveTextContent('const'));
  expect(view.container.querySelector('pre code')).toHaveTextContent(source);
  const write = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue(undefined);
  await act(async () => {
    fireEvent.click(screen.getByRole('button', {name: '复制代码'}));
  });
  expect(write).toHaveBeenCalledWith(source + '\n');
});

it('Mermaid 围栏闭合后异步生成图表，后续增量不会重复绘制，无效图保留源码', async () => {
  diagram.render.mockReset().mockResolvedValueOnce({svg: '<svg xmlns="http://www.w3.org/2000/svg"/>'})
    .mockRejectedValueOnce(new Error('invalid diagram'));
  const diagramSource = '~~~mermaid\ngraph LR\n  A --> B';
  const view = render(<MarkdownText text={diagramSource} streaming/>);
  expect(screen.queryByRole('img', {name: 'Mermaid 图表'})).not.toBeInTheDocument();
  expect(diagram.render).not.toHaveBeenCalled();
  const closed = diagramSource + '\n~~~\n\n';
  view.rerender(<MarkdownText text={closed + '继续上屏'} streaming/>);
  expect(screen.getByText('继续上屏')).toBeInTheDocument();
  const img = await screen.findByRole('img', {name: 'Mermaid 图表'});
  expect(img.getAttribute('src')).toMatch(/^data:image\/svg\+xml/);
  view.rerender(<MarkdownText text={closed + '继续上屏。第二个图：\n\n~~~mermaid\ninvalid diagram\n~~~'}/>);
  expect(screen.getByRole('img', {name: 'Mermaid 图表'})).toBe(img);
  await waitFor(() => expect(diagram.render).toHaveBeenCalledTimes(2));
  expect(view.container.querySelector('pre code.language-mermaid')).toBeInTheDocument();
  expect(screen.getByText('invalid diagram')).toBeInTheDocument();
});

it('只有当前回答具有可核对来源的角标可点击，按固定版本读取原文', async () => {
  const scope = {tenantId: 'tenant', workspaceId: 'workspace'};
  const candidate = {
    conversationId: 'conversation',
    turnId: 'turn',
    candidate: {kind: 'INVOCATION' as const, executionId: 'invocation'}
  };
  const resource = {
    resourceType: 'article',
    resourceId: 'article',
    version: '7',
    draftId: null,
    rangeRef: 'section',
    contentDigest: 'fixed'
  };
  const text = '有依据 [source-7]，未知 [2]，转义 \\[source-7]。\n\n[source-7](https://example.com) 与 `[source-7]`。';
  const evidence = vi.spyOn(chatCommands, 'getChatResultEvidence').mockResolvedValue({
    query: candidate,
    result: {resultId: 'result', resultType: 'GENERATION', schemaVersion: 1, contentDigest: 'fixed', partial: false},
    executionVersion: 1,
    text,
    sources: [{citationId: 'source-7', resource: {...resource, version: '7'}, excerptDigest: 'fixed'}],
    truncations: [],
    adoption: 'ELIGIBLE',
  });
  const source = vi.spyOn(articleAi, 'readArticleSource').mockResolvedValue({
    httpStatus: 200,
    body: {
      success: true,
      code: 'OK',
      desc: '',
      data: {reference: resource, title: '文章标题', text: '固定版本内容', truncated: false}
    },
  });
  const view = render(<ChatMarkdownCitations scope={scope} candidate={candidate} text={text}>
    <MarkdownText text={text}/>
  </ChatMarkdownCitations>);
  expect(view.container).toHaveTextContent('有依据');
  const citation = await screen.findByRole('button', {name: '查看来源 1'});
  expect(evidence).toHaveBeenCalledTimes(1);
  expect(screen.getByRole('link', {name: 'source-7'})).toHaveAttribute('href', 'https://example.com');
  expect(view.container.querySelector('code')).toHaveTextContent('[source-7]');
  expect(view.container).toHaveTextContent('未知 [2]');
  expect(view.container).toHaveTextContent('转义 [source-7]');
  fireEvent.click(citation);
  expect(await screen.findByText('固定版本内容')).toBeInTheDocument();
  expect(source).toHaveBeenCalledWith(scope, resource, {signal: expect.any(AbortSignal)});
  fireEvent.click(screen.getByRole('button', {name: '关闭来源'}));
  expect(screen.queryByText('固定版本内容')).not.toBeInTheDocument();
});
