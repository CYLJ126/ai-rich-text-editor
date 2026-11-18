import {forwardRef, lazy, Suspense, useEffect, useImperativeHandle, useRef, useState} from 'react';
import type {BinaryFiles} from '@excalidraw/excalidraw/types';
import type {ArticleScope} from '@/services/arte-article/contract';
import type {NativeCanvasHandle} from './ArticleNativeCanvas';
import type {WhiteboardEditorHandle} from './ArticleWhiteboardEditor';
import type {CanvasEditorView} from './canvasEditorAdapter';
import {
  hydrateWhiteboard,
  parseWhiteboardSource,
  uploadWhiteboard,
  type WhiteboardAsset,
  type WhiteboardAssetCache
} from './whiteboardSource';
import type {WhiteboardNative} from './whiteboardPrototype';
import {WhiteboardBoundary} from './WhiteboardBoundary';
import './whiteboardPrototype.css';

const Editor = lazy(async () => {
  Object.assign(window, {EXCALIDRAW_ASSET_PATH: '/article-whiteboard/0.18.1/'});
  return {default: (await import('./ArticleWhiteboardEditor')).ArticleWhiteboardEditor};
});

export const ArticleWhiteboardCanvas = forwardRef<NativeCanvasHandle, {
  source: string;
  scope: ArticleScope;
  readOnly?: boolean;
  files?: BinaryFiles;
  view?: CanvasEditorView;
  native?: WhiteboardNative;
  preferenceKey?: string;
  readAsset: (asset: WhiteboardAsset) => Promise<Blob>;
  onChange?: (source: string) => void;
  onCache?: (files: BinaryFiles, view: CanvasEditorView, native: WhiteboardNative) => void;
}>(function ArticleWhiteboardCanvas(props, ref) {
  const editor = useRef<WhiteboardEditorHandle>(null);
  const current = useRef(props);
  current.current = props;
  const [initial, setInitial] = useState<WhiteboardNative>();
  const [error, setError] = useState('');
  const [finger, setFinger] = useState(() => {
    try {
      const stored = props.preferenceKey ? localStorage.getItem(props.preferenceKey) : null;
      if (stored === 'true' || stored === 'false') return stored === 'true';
    } catch { /* 本机会话仍可绘制。 */
    }
    return props.view?.fingerDrawing ?? false;
  });
  const changeFinger = (value: boolean) => {
    setFinger(value);
    try {
      if (props.preferenceKey) localStorage.setItem(props.preferenceKey, String(value));
    } catch { /* 偏好未保存不影响当前笔迹。 */
    }
  };
  const timer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const serial = useRef(Promise.resolve());
  const active = useRef(true);
  const source = useRef(props.source);
  const version = useRef(0);
  const assets = useRef<WhiteboardAssetCache>(new Map());
  const pending = useRef<ReturnType<WhiteboardEditorHandle['readDraft']> | undefined>(undefined);
  const draining = useRef(false);

  async function captureChange() {
    const sdk = editor.current;
    if (!sdk || !active.current || current.current.readOnly) return;
    const draft = sdk.readDraft();
    current.current.onCache?.(draft.document.files, draft.view, draft.document);
    pending.current = draft;
    if (draining.current) return serial.current;
    draining.current = true;
    serial.current = (async () => {
      while (pending.current && active.current) {
        const next = pending.current;
        pending.current = undefined;
        const own = version.current;
        const canonical = await uploadWhiteboard(current.current.scope, next.document, parseWhiteboardSource(source.current).assets, assets.current);
        if (!active.current || own !== version.current) continue;
        if (source.current !== canonical) {
          source.current = canonical;
          current.current.onChange?.(canonical);
        }
      }
      if (active.current) setError('');
    })().catch(failure => {
      if (active.current) setError(failure instanceof Error ? failure.message : '白板草稿采集失败，请下载原生文件。');
    })
      .finally(() => {
        draining.current = false;
      });
    await serial.current;
  }

  useEffect(() => {
    active.current = true;
    void (props.native ? Promise.resolve(props.native) : hydrateWhiteboard(props.source, props.files ?? {}, props.readAsset)).then(value => {
      if (active.current) setInitial(value);
    })
      .catch(failure => {
        if (active.current) setError(failure instanceof Error ? failure.message : '白板素材加载失败');
      });
    return () => {
      active.current = false;
      clearTimeout(timer.current);
    };
  }, []);

  useImperativeHandle(ref, () => ({
    async whiteboardDraft() {
      if (!editor.current) throw new Error('白板正在加载。');
      const native = JSON.parse(await editor.current.snapshot()) as WhiteboardNative;
      current.current.onCache?.(native.files, editor.current.getView(), native);
      return native;
    },
    async snapshot() {
      if (!editor.current) throw new Error('白板正在加载。');
      clearTimeout(timer.current);
      version.current++;
      await serial.current;
      const native = JSON.parse(await editor.current.snapshot()) as WhiteboardNative;
      current.current.onCache?.(native.files, editor.current.getView(), native);
      const next = await uploadWhiteboard(current.current.scope, native, parseWhiteboardSource(source.current).assets, assets.current);
      source.current = next;
      return next;
    },
    async capture() {
      if (!editor.current) throw new Error('白板正在加载。');
      return editor.current.exportPreview();
    },
    async exportPreview() {
      if (!editor.current) throw new Error('白板正在加载。');
      return editor.current.exportPreview();
    },
  }));

  return <div style={{height: props.readOnly ? 'min(70vh, 900px)' : 'calc(100dvh - 240px)', minHeight: 320}}>
    {error && <p role="alert">{error}</p>}
    {!props.readOnly && <label><input type="checkbox" checked={finger}
                                      onChange={event => changeFinger(event.target.checked)}/> 手指绘制（关闭时单指移动、双指缩放）</label>}
    {initial &&
      <WhiteboardBoundary failed={setError}><Suspense fallback={<p role="status">正在加载白板…</p>}><Editor ref={editor}
                                                                                                            initial={initial}
                                                                                                            view={props.view ? {
                                                                                                              ...props.view,
                                                                                                              fingerDrawing: finger
                                                                                                            } : undefined}
                                                                                                            allowAssets
                                                                                                            readOnly={props.readOnly}
                                                                                                            fingerDrawing={finger}
                                                                                                            onFingerDrawing={changeFinger}
                                                                                                            onReady={() => undefined}
                                                                                                            onPen={() => undefined}
                                                                                                            onInterrupt={message => {
                                                                                                              setError(message);
                                                                                                              void captureChange();
                                                                                                            }}
                                                                                                            onChange={() => {
                                                                                                              if (!timer.current) timer.current = setTimeout(() => {
                                                                                                                timer.current = undefined;
                                                                                                                void captureChange();
                                                                                                              }, 250);
                                                                                                            }}/></Suspense></WhiteboardBoundary>}
  </div>;
});
