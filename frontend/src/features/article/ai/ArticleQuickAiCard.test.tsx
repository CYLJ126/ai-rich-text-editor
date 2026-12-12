import {fireEvent, render, screen} from '@testing-library/react';
import {expect, it, onTestFinished, vi} from 'vitest';
import ClipboardUtil from '@/utils/ClipboardUtil';
import ArticleQuickAiCard from './ArticleQuickAiCard';
import type {useArticleQuickAi} from './useArticleQuickAi';

it.each([['MacIntel', '⌘'], ['Win32', 'Ctrl']])('正文写作在 %s 上显示快捷键，默认附前文且可取消', (platform, modifier) => {
  const platformSpy = vi.spyOn(navigator, 'platform', 'get').mockReturnValue(platform);
  onTestFinished(() => platformSpy.mockRestore());
  const execute = vi.fn();
  const ai = {
    entry: {task: 'WRITE_AT_CURSOR', rect: {top: 30, left: 30},
      selection: {material: 'INSERTION', insertion: {nodeId: 'paragraph', offset: 2}}},
    busy: false, unavailableTasks: [], execute,
  } as unknown as ReturnType<typeof useArticleQuickAi>;
  render(<ArticleQuickAiCard ai={ai} language="英文" openSidebar={vi.fn()} onExit={vi.fn()} canAsk/>);
  expect(screen.getByText('资料配置').closest('details')).toHaveAttribute('open');
  const before = screen.getByRole('checkbox', {name: '附前文'});
  expect(before).toBeChecked();
  fireEvent.change(screen.getByRole('textbox', {name: '本次要求'}), {target: {value: '续写'}});
  fireEvent.click(screen.getByRole('button', {name: `生成 (${modifier} + Enter)`}));
  expect(execute).toHaveBeenLastCalledWith(expect.objectContaining({selection: expect.objectContaining({before: true})}), '续写', true);
  fireEvent.click(before);
  fireEvent.click(screen.getByRole('button', {name: `生成 (${modifier} + Enter)`}));
  expect(execute).toHaveBeenLastCalledWith(expect.objectContaining({selection: expect.objectContaining({before: false})}), '续写', true);
});

it('输入框中的退出快捷键在事件被拦截前生效', () => {
  const onExit = vi.fn();
  const ai = {
    entry: {task: 'WRITE_AT_CURSOR', rect: {top: 30, left: 30}, selection: {material: 'INSERTION'}},
    busy: false, unavailableTasks: [],
  } as unknown as ReturnType<typeof useArticleQuickAi>;
  render(<ArticleQuickAiCard ai={ai} language="英文" openSidebar={vi.fn()} onExit={onExit} canAsk/>);
  const input = screen.getByRole('textbox', {name: '本次要求'});
  input.focus();
  const intercept = (event: KeyboardEvent) => event.stopPropagation();
  input.addEventListener('keydown', intercept);
  fireEvent.keyDown(input, {key: 'Escape', metaKey: true, isComposing: true});
  expect(onExit).not.toHaveBeenCalled();
  expect(fireEvent.keyDown(input, {key: 'Escape', metaKey: true})).toBe(false);
  expect(onExit).toHaveBeenCalledOnce();
  input.removeEventListener('keydown', intercept);
});

it('逐次渲染 Markdown，保留失败预览和可采纳结果的原始文本', async () => {
  const recover = vi.fn();
  const apply = vi.fn();
  const onExit = vi.fn();
  const articlePage = document.createElement('div');
  const articleEditor = document.createElement('div');
  articleEditor.className = 'tiptap';
  articleEditor.setAttribute('contenteditable', 'true');
  articlePage.appendChild(articleEditor);
  document.body.appendChild(articlePage);
  const ai: ReturnType<typeof useArticleQuickAi> = {
    entry: {
      task: 'WRITE_AT_CURSOR', rect: {top: 30, left: 30},
      selection: {material: 'INSERTION', insertion: {nodeId: 'paragraph', offset: 2}},
      questionRange: {nodeId: 'paragraph', from: 0, to: 2},
    },
    preview: '### 西晋书法家', result: undefined, busy: true, error: '', recovery: false,
    writingTranslation: false, configuration: undefined, canContinueTranslation: false,
    configureInSidebar: vi.fn(), retryTranslation: vi.fn(),
    handoff: undefined, modelName: undefined, unavailableTasks: [],
    open: vi.fn(), close: vi.fn(), execute: vi.fn(), apply, recover, onModel: vi.fn(),
  };

  function card(state: Partial<typeof ai> = {}) {
    return <ArticleQuickAiCard ai={{...ai, ...state}} language="英文" articlePage={articlePage}
                               openSidebar={vi.fn()} onExit={onExit} canAsk/>;
  }

  const view = render(card());
  expect(fireEvent.keyDown(document.body, {key: 'Escape', ctrlKey: true})).toBe(false);
  expect(onExit).toHaveBeenCalledOnce();
  fireEvent.keyDown(document.body, {key: 'Enter', ctrlKey: true, shiftKey: true});
  expect(apply).not.toHaveBeenCalled();
  expect(screen.getByRole('heading', {level: 3, name: '西晋书法家'})).toBeVisible();
  const preview = `${ai.preview}\n\n- **卫瓘**`;
  view.rerender(card({preview}));
  expect(screen.getByRole('listitem')).toHaveTextContent('卫瓘');
  expect(screen.getByText('卫瓘', {selector: 'strong'})).toBeVisible();

  view.rerender(card({preview, busy: false, error: '本次生成未成功。', recovery: true}));
  expect(screen.getByRole('alert')).toHaveTextContent('本次生成未成功。');
  expect(screen.getByRole('listitem')).toHaveTextContent('卫瓘');
  fireEvent.click(screen.getByRole('button', {name: '核对原调用'}));
  expect(recover).toHaveBeenCalledOnce();

  const text = '### 定稿\n\n| 姓名 | 朝代 |\n| --- | --- |\n| 卫瓘 | 西晋 |';
  view.rerender(card({
    preview, busy: false, result: {
      text, proposal: {
        invocationId: 'invocation', resultVersion: 1, resultDigest: 'digest', task: 'WRITE_AT_CURSOR',
        originalText: null, text, selection: {material: 'INSERTION'}, sources: [], truncations: [],
      }
    }
  }));
  expect(screen.getByRole('heading', {level: 3, name: '定稿'})).toBeVisible();
  expect(screen.queryByRole('heading', {name: '西晋书法家'})).not.toBeInTheDocument();
  expect(screen.getByRole('table')).toHaveTextContent('卫瓘');
  fireEvent.click(screen.getByRole('button', {name: '编辑建议'}));
  const editor = screen.getByRole('textbox', {name: '编辑 AI 建议'});
  expect(editor).toHaveValue(text);
  const edited = '### 修改后的定稿';
  fireEvent.change(editor, {target: {value: edited}});
  editor.focus();
  fireEvent.keyDown(editor, {key: 'Enter', ctrlKey: true, shiftKey: true, isComposing: true});
  fireEvent.keyDown(editor, {key: 'Enter', ctrlKey: true, shiftKey: true, repeat: true});
  expect(apply).not.toHaveBeenCalled();
  fireEvent.change(editor, {target: {value: ' '}});
  fireEvent.keyDown(editor, {key: 'Enter', ctrlKey: true, shiftKey: true});
  expect(apply).not.toHaveBeenCalled();
  fireEvent.change(editor, {target: {value: edited}});
  expect(fireEvent.keyDown(editor, {key: 'Enter', metaKey: true, shiftKey: true})).toBe(false);
  expect(apply).toHaveBeenCalledExactlyOnceWith(edited);
  apply.mockClear();
  const editorKeydown = vi.fn();
  articleEditor.addEventListener('keydown', editorKeydown);
  fireEvent.blur(window);
  fireEvent.focus(window);
  articleEditor.focus();
  expect(fireEvent.keyDown(articleEditor, {key: 'Enter', metaKey: true, shiftKey: true})).toBe(false);
  expect(apply).toHaveBeenCalledExactlyOnceWith(edited);
  expect(editorKeydown).not.toHaveBeenCalled();
  apply.mockClear();
  const outside = document.createElement('input');
  document.body.appendChild(outside);
  outside.focus();
  fireEvent.keyDown(outside, {key: 'Enter', ctrlKey: true, shiftKey: true});
  expect(apply).not.toHaveBeenCalled();
  outside.remove();
  editor.focus();
  expect(fireEvent.keyDown(editor, {key: 'Enter', ctrlKey: true, shiftKey: true})).toBe(false);
  expect(apply).toHaveBeenCalledExactlyOnceWith(edited);
  apply.mockClear();
  const copy = vi.spyOn(ClipboardUtil, 'writeText').mockResolvedValueOnce(true).mockResolvedValueOnce(false);
  try {
    const copyButton = screen.getByRole('button', {name: /^复\s*制$/});
    fireEvent.click(copyButton);
    expect(copy).toHaveBeenCalledExactlyOnceWith(edited);
    expect(await screen.findByText('已复制到剪贴板')).toBeInTheDocument();
    fireEvent.click(copyButton);
    expect(await screen.findByText('复制失败，请选择文字后手动复制。')).toBeInTheDocument();
  } finally {
    copy.mockRestore();
  }
  fireEvent.click(screen.getByRole('button', {name: /^插入到本段之后 \((?:Ctrl|⌘) \+ Shift \+ Enter\)$/}));
  expect(apply).toHaveBeenCalledExactlyOnceWith(edited);
  articlePage.remove();
});
