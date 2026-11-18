import {Alert, Button, Modal, Space, Switch} from 'antd';
import {lazy, Suspense, useLayoutEffect, useRef, useState} from 'react';
import {createPortal} from 'react-dom';
import type {WhiteboardEditorHandle} from './ArticleWhiteboardEditor';
import {saveCanvasFile} from './articleCanvasRecovery';
import {
  emptyWhiteboard,
  parseWhiteboard,
  validateWhiteboard,
  WHITEBOARD_LIMITS,
  whiteboardDraft,
  type WhiteboardLocalDraft,
} from './whiteboardPrototype';
import './whiteboardPrototype.css';
import {WhiteboardBoundary} from './WhiteboardBoundary';

const WhiteboardEditor = lazy(async () => {
  // 必须在 SDK 模块求值前设置，字体由应用自己的固定版本资源目录提供。
  Object.assign(window, {EXCALIDRAW_ASSET_PATH: '/article-whiteboard/0.18.1/'});
  const module = await import('./ArticleWhiteboardEditor');
  return {default: module.ArticleWhiteboardEditor};
});

interface Props {
  draftKey: string;
  preferenceKey: string;
  articleAnchor?: HTMLElement;

  onClose(): void;
}

export function ArticleWhiteboardPrototype({draftKey, preferenceKey, articleAnchor, onClose}: Props) {
  const editor = useRef<WhiteboardEditorHandle>(null);
  const dialog = useRef<HTMLDivElement>(null);
  const input = useRef<HTMLInputElement>(null);
  const last = useRef<WhiteboardLocalDraft>({
    document: emptyWhiteboard(),
    view: {zoom: 1, panX: 0, panY: 0},
    savedAt: 0
  });
  const [initial, setInitial] = useState<WhiteboardLocalDraft>();
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const [status, setStatus] = useState('正在读取本机草稿…');
  const [ready, setReady] = useState(false);
  const [busy, setBusy] = useState(false);
  const [failed, setFailed] = useState(false);
  const [finger, setFinger] = useState(() => {
    try {
      return localStorage.getItem(preferenceKey) === 'true';
    } catch {
      return false;
    }
  });
  const explicitFinger = useRef(false);
  const detectedPen = useRef(false);
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const writing = useRef<Promise<void>>(Promise.resolve());
  const alive = useRef(true);
  const canStore = useRef(true);
  const stored = useRef(false);
  const callbacks = useRef({onClose});
  callbacks.current = {onClose};

  async function persist() {
    clearTimeout(timer.current);
    timer.current = undefined;
    let current: ReturnType<WhiteboardEditorHandle['readDraft']> | undefined;
    try {
      current = editor.current?.readDraft();
    } catch {
      return;
    }
    if (!current) return;
    const value = {...current, savedAt: Date.now()};
    last.current = value;
    if (!canStore.current) return;
    // IDB 在定时任务中结构化复制；笔事件不序列化整个场景，也不生成预览。
    writing.current = writing.current.then(async () => {
      try {
        await whiteboardDraft(draftKey, value);
        stored.current = true;
        if (alive.current) {
          setStatus(`本机草稿已保存 ${new Date(value.savedAt).toLocaleTimeString()}`);
          setError(previous => previous.startsWith('本机草稿保存失败') ? '' : previous);
        }
      } catch {
        stored.current = false;
        if (alive.current) {
          setError('本机草稿保存失败，当前内容仍在工作区，请下载原生文件后再退出。');
          setStatus('本机草稿未保存');
        }
      }
    });
    await writing.current;
  }

  function schedule() {
    if (!timer.current) timer.current = setTimeout(() => {
      void persist();
    }, 250);
  }

  function changeFinger(value: boolean) {
    explicitFinger.current = true;
    setFinger(value);
    try {
      localStorage.setItem(preferenceKey, String(value));
    } catch { /* 本次会话仍生效。 */
    }
  }

  useLayoutEffect(() => {
    alive.current = true;
    const focus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const scroll: { element: HTMLElement; top: number; left: number }[] = [];
    for (const start of [articleAnchor, focus]) {
      let ancestor: HTMLElement | null = start ?? null;
      while (ancestor) {
        if (!scroll.some(item => item.element === ancestor)) scroll.push({
          element: ancestor,
          top: ancestor.scrollTop,
          left: ancestor.scrollLeft
        });
        ancestor = ancestor.parentElement;
      }
    }
    const pageX = window.scrollX;
    const pageY = window.scrollY;
    const overflow = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    dialog.current?.focus({preventScroll: true});
    void whiteboardDraft(draftKey).then(value => {
      if (!alive.current) return;
      if (value) {
        validateWhiteboard(value.document);
        last.current = value;
        setNotice('已恢复本机白板草稿。');
      }
      setInitial(last.current);
      setStatus(value ? `本机草稿已恢复 ${new Date(value.savedAt).toLocaleTimeString()}` : '尚无本机草稿');
    }).catch(() => {
      if (!alive.current) return;
      canStore.current = false;
      setError('无法读取本机草稿。本次内容可下载；为保护已有草稿，本次不覆盖本机记录。');
      setInitial(last.current);
      setStatus('本机草稿不可用，请下载文件保留内容');
    });
    const hide = () => {
      if (document.hidden) void persist();
    };
    const leave = () => {
      void persist();
    };
    document.addEventListener('visibilitychange', hide);
    window.addEventListener('pagehide', leave);
    return () => {
      alive.current = false;
      void persist();
      clearTimeout(timer.current);
      document.removeEventListener('visibilitychange', hide);
      window.removeEventListener('pagehide', leave);
      document.body.style.overflow = overflow;
      const returnFocus = focus?.isConnected && focus !== document.body ? focus : articleAnchor;
      returnFocus?.focus({preventScroll: true});
      for (const item of scroll) {
        item.element.scrollTop = item.top;
        item.element.scrollLeft = item.left;
      }
      window.scrollTo(pageX, pageY);
    };
    // 每个范围以 key 独立挂载，避免闭包写入另一篇文章。
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [draftKey]);

  async function action(work: () => Promise<void>) {
    if (busy) return;
    setBusy(true);
    setError('');
    try {
      await work();
    } catch (failure) {
      setError(failure instanceof Error ? failure.message : '操作失败，请重试或下载源文件。');
    } finally {
      if (alive.current) setBusy(false);
    }
  }

  async function download() {
    const source = editor.current ? await editor.current.snapshot() : JSON.stringify(last.current.document);
    saveCanvasFile(new Blob([source], {type: 'application/json'}), '手绘白板.excalidraw');
    setNotice('原生文件已生成，可下次导入继续编辑。');
  }

  async function close() {
    await action(async () => {
      if (editor.current) await editor.current.snapshot();
      await persist();
      if (!editor.current || (canStore.current && stored.current)) {
        callbacks.current.onClose();
        return;
      }
      Modal.confirm({
        title: '退出前保留白板', zIndex: 2200, content: '本机草稿不可用，请先下载原生文件，避免丢失本次内容。',
        okText: '下载后退出', cancelText: '继续编辑', onOk: async () => {
          await download();
          callbacks.current.onClose();
        }
      });
    });
  }

  return createPortal(<div ref={dialog} role="dialog" aria-modal="true" aria-label="手绘白板原型" tabIndex={-1}
                           className="article-whiteboard-prototype tiny-scrollbar-scope" onKeyDown={event => {
    event.stopPropagation();
    if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 's') {
      event.preventDefault();
      void action(persist);
    }
    if (event.key === 'Tab') {
      const controls = [...(dialog.current?.querySelectorAll<HTMLElement>('button:not([disabled]), input:not([disabled]), textarea, [tabindex="0"]') ?? [])]
        .filter(element => element.getClientRects().length > 0);
      const first = controls[0];
      const end = controls[controls.length - 1];
      if (event.shiftKey && (document.activeElement === first || document.activeElement === dialog.current)) {
        event.preventDefault();
        end?.focus();
      }
      if (!event.shiftKey && document.activeElement === end) {
        event.preventDefault();
        first?.focus();
      }
    }
  }}>
    <header className="article-whiteboard-header">
      <div><strong>手绘白板原型</strong>
        <div className="article-whiteboard-status" role="status">{status} · 尚未保存到文章</div>
      </div>
      <Space wrap>
        <label><Switch size="small" checked={finger} onChange={changeFinger}/> 手指绘制</label>
        <Button disabled={!ready || busy} onClick={() => editor.current?.undo()}>撤销</Button>
        <Button disabled={!ready || busy} onClick={() => editor.current?.redo()}>重做</Button>
        <Button disabled={!ready || busy} onClick={() => input.current?.click()}>导入原生文件</Button>
        <Button disabled={!initial || busy} onClick={() => void action(download)}>下载原生文件</Button>
        <Button disabled={!ready || busy} onClick={() => void action(async () => {
          saveCanvasFile(await editor.current!.exportPreview(), '手绘白板.png');
        })}>下载预览</Button>
        {failed && <Button onClick={() => location.reload()}>重新加载页面</Button>}
        <Button type="primary" disabled={busy} onClick={() => void close()}>返回文章</Button>
      </Space>
    </header>
    <p className="article-whiteboard-help">笔可直接绘制；关闭“手指绘制”时，单指移动、双指缩放。当前支持笔迹、图形和文字。</p>
    {error && <Alert type="error" showIcon title={error} closable onClose={() => setError('')}/>}
    {notice && <Alert type="info" showIcon title={notice} closable onClose={() => setNotice('')}/>}
    <input ref={input} type="file" accept=".excalidraw,application/json" hidden onChange={event => {
      const file = event.currentTarget.files?.[0];
      event.currentTarget.value = '';
      if (!file) return;
      void action(async () => {
        if (file.size > WHITEBOARD_LIMITS.bytes) throw new Error('白板源文件超过 4 MiB。');
        const source = await file.text();
        parseWhiteboard(source);
        await editor.current!.load(source);
        await new Promise(resolve => setTimeout(resolve, 0));
        await persist();
        setNotice('已导入白板，可继续编辑；原有内容可通过撤销恢复。');
      });
    }}/>
    <div className="article-whiteboard-surface">
      {initial ? <WhiteboardBoundary failed={message => {
        setError(message);
        setReady(false);
        setFailed(true);
      }}><Suspense fallback={<p role="status">正在加载白板编辑器…</p>}>
        <WhiteboardEditor ref={editor} initial={initial.document} view={initial.view} fingerDrawing={finger}
                          onReady={() => setReady(true)} onChange={schedule} onFingerDrawing={changeFinger}
                          onPen={() => {
                            if (detectedPen.current) return;
                            detectedPen.current = true;
                            let saved: string | null = null;
                            try {
                              saved = localStorage.getItem(preferenceKey);
                            } catch { /* 可使用默认笔模式。 */
                            }
                            if (!explicitFinger.current && saved === null) setFinger(false);
                          }} onInterrupt={reason => {
          setNotice(reason);
          schedule();
        }}/>
      </Suspense></WhiteboardBoundary> : <p role="status">正在读取本机草稿…</p>}
    </div>
  </div>, document.body);
}
