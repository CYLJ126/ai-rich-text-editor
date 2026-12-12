import {useEffect, useLayoutEffect, useRef, useState} from 'react';
import {createPortal} from 'react-dom';
import {Button, Input, message, Segmented, theme} from 'antd';
import MarkdownText from '@/features/ai/MarkdownText';
import ChatMarkdownCitations from '@/features/ai/ChatMarkdownCitations';
import {formatModShortcut} from '@/utils/formatModShortcut';
import ClipboardUtil from '@/utils/ClipboardUtil';
import {type QuickTask, quickTaskLabels} from './articleQuickAi';
import {appliesQuickTranslation, type useArticleQuickAi} from './useArticleQuickAi';
import './articleQuickAiCard.css';

const labels: Record<QuickTask, string> = {
  ...quickTaskLabels,
  WRITE_AT_CURSOR: 'AI 任务', INLINE_COMPLETE: '行内补全', QUESTION: '提问',
};

const bottomTolerance = 8;

export default function ArticleQuickAiCard({
                                             ai,
                                             language,
                                             openSidebar,
                                             openConfiguration,
                                             onExit,
                                             canAsk,
                                             canWriteAtCursor = true,
                                             container,
                                             articlePage
                                           }: {
  ai: ReturnType<typeof useArticleQuickAi>;
  language: string;
  openSidebar: () => void;
  openConfiguration?: () => void;
  onExit: () => void;
  canAsk: boolean;
  canWriteAtCursor?: boolean;
  container?: HTMLElement;
  articlePage?: HTMLElement | null;
}) {
  const {entry, result, preview, busy, error} = ai;
  const resultMarkdown = result && <MarkdownText text={result.text} className="article-quick-ai-markdown"/>;
  const inputMode = entry?.task === 'WRITE_AT_CURSOR' || entry?.task === 'QUESTION';
  const compact = appliesQuickTranslation(entry) || !!ai.configuration && !inputMode;
  const [instruction, setInstruction] = useState('');
  const [questionMode, setQuestion] = useState(false);
  const [before, setBefore] = useState(true);
  const [after, setAfter] = useState(false);
  const [material, setMaterial] = useState(true);
  const [edited, setEdited] = useState<string>();
  const [task, setTask] = useState<QuickTask>('WRITE_AT_CURSOR');
  const [pageBounds, setPageBounds] = useState<Pick<DOMRect, 'left' | 'top' | 'right' | 'bottom'>>();
  const {token} = theme.useToken();
  const [feedback, messageContext] = message.useMessage();
  const card = useRef<HTMLElement>(null);
  const followCard = useRef(true);
  const followEditor = useRef(false);
  const wasGenerating = useRef(false);
  const generating = busy && !result;
  const editorScroll = container?.closest<HTMLElement>('.tiptap-editor-content');
  const floating = !container && !!entry;
  const canInsertShortcut = entry?.task === 'WRITE_AT_CURSOR' && !entry.translationMode &&
    (result?.proposal?.task === 'WRITE_AT_CURSOR' || result?.proposal?.task === 'CONTINUE');
  useEffect(() => {
    if (!canInsertShortcut || busy || !(edited ?? result?.text ?? '').trim()) return;
    const insertOnShortcut = (event: KeyboardEvent) => {
      if (event.defaultPrevented || event.key !== 'Enter' || !(event.metaKey || event.ctrlKey) ||
        !event.shiftKey || event.altKey || event.isComposing || event.repeat) return;
      const focused = document.activeElement;
      const articleEditor = focused instanceof Element ? focused.closest('.tiptap[contenteditable="true"]') : null;
      if (focused !== document.body && !card.current?.contains(focused) &&
        !(articleEditor && articlePage?.contains(articleEditor))) return;
      event.preventDefault();
      event.stopPropagation();
      void ai.apply(edited);
    };
    window.addEventListener('keydown', insertOnShortcut, true);
    return () => window.removeEventListener('keydown', insertOnShortcut, true);
  }, [ai.apply, articlePage, busy, canInsertShortcut, edited, result?.text]);
  useEffect(() => {
    if (!inputMode) return;
    const exitOnShortcut = (event: KeyboardEvent) => {
      if (event.defaultPrevented || event.key !== 'Escape' || !(event.metaKey || event.ctrlKey) ||
        event.altKey || event.shiftKey || event.isComposing || event.repeat) return;
      const focused = document.activeElement;
      // 生成时输入框会禁用，此时焦点可能暂时落在 body 上。
      if (focused !== document.body && !card.current?.contains(focused) && !articlePage?.contains(focused)) return;
      event.preventDefault();
      event.stopPropagation();
      onExit();
    };
    window.addEventListener('keydown', exitOnShortcut, true);
    return () => window.removeEventListener('keydown', exitOnShortcut, true);
  }, [inputMode, articlePage, onExit]);
  useLayoutEffect(() => {
    if (!floating || !articlePage) return;
    const pane = articlePage.closest('[data-article-paper-pane]');
    const measure = () => {
      const page = articlePage.getBoundingClientRect();
      if (!page.width || !page.height) return;
      const visible = pane?.getBoundingClientRect() ?? page;
      setPageBounds({
        left: Math.max(0, page.left, visible.left), top: Math.max(0, page.top, visible.top),
        right: Math.min(window.innerWidth, page.right, visible.right),
        bottom: Math.min(window.innerHeight, page.bottom, visible.bottom)
      });
    };
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(articlePage);
    if (pane) observer.observe(pane);
    window.addEventListener('resize', measure);
    return () => {
      observer.disconnect();
      window.removeEventListener('resize', measure);
    };
  }, [articlePage, floating]);
  useLayoutEffect(() => {
    if (container && !compact) card.current?.scrollIntoView?.({block: 'nearest', inline: 'nearest'});
  }, [container, compact]);
  useLayoutEffect(() => {
    const panel = card.current;
    if (!editorScroll || !panel || compact) return;
    const trackEditorScroll = () => {
      const viewport = editorScroll.getBoundingClientRect();
      const bottom = panel.getBoundingClientRect().bottom;
      followEditor.current = bottom > viewport.top && bottom <= viewport.bottom + bottomTolerance;
    };
    trackEditorScroll();
    editorScroll.addEventListener('scroll', trackEditorScroll, {passive: true});
    return () => editorScroll.removeEventListener('scroll', trackEditorScroll);
  }, [editorScroll, compact]);
  useLayoutEffect(() => {
    const panel = card.current;
    const follow = generating || wasGenerating.current;
    if (generating && !wasGenerating.current) followCard.current = true;
    wasGenerating.current = generating;
    if (!panel || !follow || !followCard.current || compact) return;

    panel.scrollTop = panel.scrollHeight;
    if (editorScroll && followEditor.current) {
      const overflow = panel.getBoundingClientRect().bottom - editorScroll.getBoundingClientRect().bottom;
      if (overflow > 0) editorScroll.scrollTop += overflow;
    }
  }, [editorScroll, generating, preview, result, error, compact]);
  if (!entry || ai.configuration === 'sidebar') return null;
  const slash = entry.task === 'WRITE_AT_CURSOR';
  const question = entry.task === 'QUESTION' || slash && canAsk && (!canWriteAtCursor || questionMode);
  const canSubmit = !slash || canWriteAtCursor || canAsk;
  const inline = entry.task === 'INLINE_COMPLETE';
  if (inline && !error) return null;
  const bounds = pageBounds ?? {left: 0, top: 0, right: window.innerWidth, bottom: window.innerHeight};
  if (compact) {
    const writing = ai.writingTranslation;
    const status = writing ? '正在写入…' : busy ? '正在翻译…' : error;
    return createPortal(<div
      className={`article-quick-ai-status not-prose${container ? '' : ' fixed z-[1050] shadow-sm'}`}
      style={{
        backgroundColor: token.colorBgElevated, borderColor: token.colorBorderSecondary,
        color: token.colorTextSecondary,
        ...(!container && {
          top: Math.max(bounds.top + 8, Math.min(entry.rect.top, bounds.bottom - 72)),
          left: Math.max(bounds.left + 8, Math.min(entry.rect.left, bounds.right - 248)),
          maxWidth: Math.max(0, bounds.right - bounds.left - 16)
        }),
      }}>
      {messageContext}
      <span role={error ? 'alert' : 'status'}>{status}</span>
      {ai.configuration === 'prompt' ? <Button size="small" type="link" onClick={openConfiguration}>去配置</Button>
        : busy ? !writing && <Button size="small" type="text" onClick={onExit}>停止</Button>
          : error && <Button size="small" type="link" onClick={ai.retryTranslation}>重试</Button>}
      {!busy && error && result && <Button size="small" type="text" onClick={async () => {
        if (await ClipboardUtil.writeText(result.text)) void feedback.success('已复制到剪贴板');
        else void feedback.error('复制失败，请重试。');
      }}>复制译文</Button>}
      {!busy && <Button size="small" type="text" aria-label="关闭正文 AI" onClick={() => ai.close()}>×</Button>}
    </div>, container ?? document.body);
  }
  const overlayTop = Math.max(bounds.top + 8, Math.min(entry.rect.top, bounds.top + (bounds.bottom - bounds.top) * 0.45));
  const visibleWidth = Math.max(0, bounds.right - bounds.left);
  const usePageMargins = !inline && !!pageBounds;
  const overlayWidth = usePageMargins ? `${visibleWidth * 0.7}px` : `min(26rem, ${Math.max(0, visibleWidth - 16)}px)`;
  const overlayLeft = usePageMargins ? bounds.left + visibleWidth * 0.2
    : `clamp(${bounds.left + 8}px, ${entry.rect.left}px, calc(${bounds.right - 8}px - ${overlayWidth}))`;
  const canAdopt = !!result?.proposal && result.proposal.task !== 'EXPLAIN' && !inline && !entry.translationMode;
  const rangeTask = slash && task !== 'WRITE_AT_CURSOR' && !!entry.questionRange;
  const afterParagraph = slash && !!entry.questionRange;
  const translating = !question && rangeTask && task === 'TRANSLATE';
  const inserts = result?.proposal?.task === 'WRITE_AT_CURSOR' || result?.proposal?.task === 'CONTINUE';

  function submit() {
    if (!entry || busy || !canSubmit || !instruction.trim() && !translating) return;
    setEdited(undefined);
    const next = question
      ? {
        ...entry, task: 'QUESTION' as const, selection: material && entry.questionRange
          ? {material: 'RANGE' as const, range: entry.questionRange}
          : {material: 'NONE' as const}
      }
      : rangeTask ? {...entry, task, selection: {material: 'RANGE' as const, range: entry.questionRange, before, after}}
        : slash ? {...entry, selection: {...entry.selection, before, after}} : entry;
    const prompt = translating ? [`目标语言：${language}`, instruction.trim()].filter(Boolean).join('\n') : instruction.trim();
    void ai.execute(next, prompt, true);
  }

  return createPortal(<section ref={card} aria-label={labels[entry.task]} role="dialog" onScroll={event => {
    const panel = event.currentTarget;
    followCard.current = panel.scrollHeight - panel.scrollTop - panel.clientHeight <= bottomTolerance;
  }}
                               className={`not-prose tiny-scrollbar flex max-h-[min(55vh,30rem)] flex-col gap-2 overflow-auto rounded-lg border p-3 shadow-lg
      ${container ? 'my-2 w-full' : 'fixed z-[1050]'}`}
                               style={{
                                 ...(floating && {
                                   top: overlayTop, width: overlayWidth, left: overlayLeft,
                                   maxHeight: `min(55vh, 30rem, ${Math.max(0, bounds.bottom - overlayTop - 8)}px)`
                                 }),
                                 backgroundColor: token.colorBgElevated,
                                 borderColor: token.colorBorderSecondary,
                                 color: token.colorText
                               }}>
    {messageContext}
    <header className="flex items-center justify-between gap-2">
      <div className="flex min-w-0 items-baseline gap-[20px]">
        <strong className="shrink-0">{labels[entry.task]}</strong>
        <span className="truncate text-xs font-normal opacity-75"
              title={ai.modelName}>{ai.modelName ?? '模型未就绪'}</span>
      </div>
      <div className="flex shrink-0 items-center gap-1">
        {slash && <Button size="small" onClick={ai.configuration ? openConfiguration : openSidebar}>
          {ai.configuration ? '去配置' : '打开 AI 侧栏'}
        </Button>}
        <Button size="small" type="text" onClick={() => ai.close()} aria-label="关闭正文 AI">×</Button>
      </div>
    </header>
    {entry.excerpt && !inline &&
      <div className="line-clamp-2 whitespace-pre-wrap text-xs opacity-75">{entry.excerpt}</div>}
    {inputMode && <form className="flex flex-col gap-2"
                        onSubmit={event => {
                          event.preventDefault();
                          submit();
                        }}
                        onKeyDown={slash ? event => {
                          if (event.key !== 'Enter' || !(event.metaKey || event.ctrlKey) || event.altKey || event.shiftKey ||
                            event.nativeEvent.isComposing) return;
                          event.preventDefault();
                          if (!event.repeat) submit();
                        } : undefined}>
      {slash && canAsk && canWriteAtCursor && <Segmented<'write' | 'question'> className="self-start" size="small"
                                                                               aria-label="AI 任务模式" disabled={busy}
                                                                               value={question ? 'question' : 'write'}
                                                                               onChange={value => setQuestion(value === 'question')}
                                                                               options={[{
                                                                                 value: 'write',
                                                                                 label: '生成正文'
                                                                               }, {
                                                                                 value: 'question',
                                                                                 label: '提问'
                                                                               }]}/>}
      <Input.TextArea aria-label="本次要求" autoFocus disabled={busy}
                      value={instruction} onChange={event => setInstruction(event.target.value)}
                      maxLength={4096} rows={2}/>
      {inputMode && <details open>
        <summary>资料配置</summary>
        {!question && entry.questionRange && <label className="flex items-center gap-2">
          任务
          <select value={task} onChange={event => setTask(event.target.value as QuickTask)} disabled={busy}>
            <option value="WRITE_AT_CURSOR">插入到本段之后</option>
            {Object.entries(quickTaskLabels).filter(([key]) => !ai.unavailableTasks.includes(key)).map(([key, label]) =>
              <option key={key} value={key}>{label}当前段落</option>)}
          </select>
        </label>}

        {question ?
          <label><input type="checkbox" checked={material} onChange={event => setMaterial(event.target.checked)}
                        disabled={!entry.questionRange || busy}/> 附上当前段落或选区</label>
          : <div className="flex gap-3">
            <label><input type="checkbox" checked={before} onChange={event => setBefore(event.target.checked)}
                          disabled={busy}/> 附前文</label>
            <label><input type="checkbox" checked={after} onChange={event => setAfter(event.target.checked)}
                          disabled={busy}/> 附后文</label>
          </div>}
      </details>}
      {afterParagraph && !question && !rangeTask && <div className="text-xs opacity-75">生成内容将插入到本段之后</div>}
      <div className="article-quick-ai-submit-actions grid grid-cols-[minmax(0,1fr)_minmax(0,3fr)] gap-2">
        <Button size="small" htmlType="button" aria-keyshortcuts="Control+Escape Meta+Escape" onClick={onExit}>
          {`退出 (${formatModShortcut('Esc')})`}
        </Button>
        <Button size="small" type="primary" htmlType="submit"
                disabled={!canSubmit || !instruction.trim() && !translating || busy}
                aria-keyshortcuts={slash ? 'Control+Enter Meta+Enter' : undefined}>
          {question ? (result ? '继续提问' : '提交问题') : slash && result ? '重新生成' : '生成'}
          {slash && ` (${formatModShortcut('Enter')})`}
        </Button>
      </div>
    </form>}
    {busy && <span role="status">{preview ? '正在生成建议…' : '正在处理…'}</span>}
    {!result && preview && <MarkdownText text={preview} streaming className="article-quick-ai-markdown"/>}
    {error && <div role="alert">{error}</div>}
    {result && (edited === undefined
      ? result.citations ?
        <ChatMarkdownCitations {...result.citations}>{resultMarkdown}</ChatMarkdownCitations> : resultMarkdown
      : <Input.TextArea aria-label="编辑 AI 建议" value={edited} disabled={busy} rows={4}
                        onChange={event => setEdited(event.target.value)}/>)}
    {(ai.recovery || busy || result || !slash) && <div className="flex flex-wrap gap-2">
      {ai.recovery && <Button size="small" disabled={busy} onClick={() => void ai.recover()}>核对原调用</Button>}
      {busy && <Button size="small" onClick={() => ai.close(true)}>停止生成</Button>}
      {result && <Button size="small" onClick={async () => {
        if (await ClipboardUtil.writeText(edited ?? result.text)) {
          void feedback.success('已复制到剪贴板');
        } else {
          void feedback.error('复制失败，请选择文字后手动复制。');
        }
      }}>复制</Button>}
      {canAdopt && <>
        {edited === undefined && <Button size="small" onClick={() => setEdited(result.text)}>编辑建议</Button>}
        <Button size="small" type="primary" disabled={busy || !(edited ?? result.text).trim()}
                aria-keyshortcuts={canInsertShortcut ? 'Control+Shift+Enter Meta+Shift+Enter' : undefined}
                onClick={() => void ai.apply(edited)}>
          {afterParagraph && result.proposal?.task === 'WRITE_AT_CURSOR' ? '插入到本段之后' : inserts ? '插入正文' : '替换选区'}
          {canInsertShortcut && ` (${formatModShortcut('Shift', 'Enter')})`}
        </Button>
      </>}
      {!slash && <Button size="small" onClick={ai.configuration ? openConfiguration : openSidebar}>
        {ai.configuration ? '去配置' : ai.handoff ? '在侧栏查看' : '打开 AI 侧栏'}
      </Button>}
    </div>}
  </section>, container ?? document.body);
}
