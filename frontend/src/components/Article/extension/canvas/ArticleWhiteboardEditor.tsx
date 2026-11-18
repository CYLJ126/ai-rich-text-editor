import {CaptureUpdateAction, Excalidraw, exportToBlob, restoreElements} from '@excalidraw/excalidraw';
import '@excalidraw/excalidraw/index.css';
import type {AppState, ExcalidrawImperativeAPI} from '@excalidraw/excalidraw/types';
import {forwardRef, useEffect, useImperativeHandle, useRef, useState} from 'react';
import type {CanvasEditorAdapter, CanvasEditorView} from './canvasEditorAdapter';
import {parseWhiteboard, validateWhiteboard, whiteboardNative, type WhiteboardNative} from './whiteboardPrototype';

export interface WhiteboardEditorHandle extends CanvasEditorAdapter {
  readDraft(): { document: WhiteboardNative; view: CanvasEditorView };
}

interface Props {
  initial: WhiteboardNative;
  view?: CanvasEditorView;
  fingerDrawing: boolean;
  allowAssets?: boolean;
  readOnly?: boolean;

  onReady(): void;

  onChange(): void;

  onPen(): void;

  onFingerDrawing?(value: boolean): void;

  onInterrupt(reason: string): void;
}

/** SDK 生命周期和输入策略封装在 article；不接触 SDK 私有实例。 */
export const ArticleWhiteboardEditor = forwardRef<WhiteboardEditorHandle, Props>(function ArticleWhiteboardEditor(props, ref) {
  const host = useRef<HTMLDivElement>(null);
  const api = useRef<ExcalidrawImperativeAPI | null>(null);
  const latest = useRef(props);
  latest.current = props;
  const pen = useRef<PointerEvent | undefined>(undefined);
  const touches = useRef(new Map<number, { x: number; y: number }>());
  const disposed = useRef(false);
  const frames = useRef(new Set<number>());
  const release = useRef<(() => void) | undefined>(undefined);
  const [initial] = useState(() => ({
    elements: restoreElements(props.initial.elements, null),
    files: props.initial.files,
    appState: {
      ...props.initial.appState, penMode: !props.fingerDrawing, penDetected: true,
      activeTool: {
        type: viewTool(props.view?.activeTool) ?? 'freedraw',
        customType: null,
        locked: true,
        lastActiveTool: null
      },
      selectedElementIds: props.view?.selection ?? {},
      ...(props.view ? {
        scrollX: props.view.panX,
        scrollY: props.view.panY,
        zoom: {value: props.view.zoom as AppState['zoom']['value']}
      } : {})
    },
  }));

  function instance() {
    if (!api.current || disposed.current) throw new Error('白板尚未就绪，请稍后重试。');
    return api.current;
  }

  function finishInput() {
    const event = pen.current;
    pen.current = undefined;
    touches.current.clear();
    if (event) window.dispatchEvent(new PointerEvent('pointerup', {
      pointerId: event.pointerId, pointerType: event.pointerType,
      clientX: event.clientX, clientY: event.clientY, button: 0, buttons: 0,
      pressure: 0, bubbles: true,
    }));
    const active = document.activeElement;
    if (active instanceof HTMLElement && host.current?.contains(active)) active.blur();
  }

  function keyboardHistory(redo: boolean) {
    finishInput();
    const target = host.current?.querySelector<HTMLElement>('.excalidraw');
    // SDK 0.18 的公开 history 只有 clear；复用编辑器自身的局部快捷键路由。
    const mac = /Mac|iPad|iPhone/.test(navigator.platform);
    target?.dispatchEvent(new KeyboardEvent('keydown', {
      key: 'z',
      code: 'KeyZ',
      ctrlKey: !mac,
      metaKey: mac,
      shiftKey: redo,
      bubbles: true
    }));
  }

  function restoreView(view: CanvasEditorView) {
    const sdk = instance();
    if (![view.zoom, view.panX, view.panY].every(Number.isFinite) || view.zoom < 0.1 || view.zoom > 30) return;
    sdk.updateScene({
      appState: {
        scrollX: view.panX, scrollY: view.panY,
        zoom: {value: view.zoom as AppState['zoom']['value']}, selectedElementIds: view.selection ?? {}
      },
      captureUpdate: CaptureUpdateAction.NEVER
    });
    const tool = viewTool(view.activeTool);
    if (tool) sdk.setActiveTool({type: tool});
    if (view.fingerDrawing !== undefined) latest.current.onFingerDrawing?.(view.fingerDrawing);
  }

  function getView(): CanvasEditorView {
    const state = instance().getAppState();
    return {
      zoom: state.zoom.value,
      panX: state.scrollX,
      panY: state.scrollY,
      selection: state.selectedElementIds,
      activeTool: state.activeTool.type,
      fingerDrawing: latest.current.fingerDrawing
    };
  }

  useImperativeHandle(ref, () => ({
    async load(source) {
      const doc = parseWhiteboard(source, props.allowAssets);
      finishInput();
      const sdk = instance();
      sdk.addFiles(Object.values(doc.files));
      sdk.updateScene({
        elements: restoreElements(doc.elements, null), appState: doc.appState,
        captureUpdate: CaptureUpdateAction.IMMEDIATELY
      });
      sdk.scrollToContent(undefined, {fitToViewport: true, maxZoom: 1});
    },
    async snapshot() {
      finishInput();
      // 让 SDK 结束当前笔画及文字输入后再取快照。
      await new Promise<void>(resolve => setTimeout(resolve, 0));
      const sdk = instance();
      return JSON.stringify(validateWhiteboard(whiteboardNative(sdk.getSceneElements(), sdk.getAppState(), sdk.getFiles()), props.allowAssets));
    },
    async exportPreview() {
      finishInput();
      await new Promise<void>(resolve => setTimeout(resolve, 0));
      const sdk = instance();
      if (!sdk.getSceneElements().length) {
        const canvas = document.createElement('canvas');
        canvas.width = 320;
        canvas.height = 120;
        const context = canvas.getContext('2d');
        if (!context) throw new Error('浏览器无法生成白板预览。');
        context.fillStyle = '#fff';
        context.fillRect(0, 0, 320, 120);
        context.fillStyle = '#64748b';
        context.font = '18px sans-serif';
        context.fillText('空白白板', 124, 65);
        return new Promise<Blob>((resolve, reject) => canvas.toBlob(blob => blob ? resolve(blob) : reject(new Error('无法生成白板预览。')), 'image/png'));
      }
      return exportToBlob({
        elements: sdk.getSceneElements(), appState: {
          ...sdk.getAppState(), exportBackground: true,
          exportWithDarkMode: false
        }, files: sdk.getFiles(), mimeType: 'image/png', maxWidthOrHeight: 2400
      });
    },
    getView,
    readDraft() {
      const sdk = instance();
      return {document: whiteboardNative(sdk.getSceneElements(), sdk.getAppState(), sdk.getFiles()), view: getView()};
    },
    restoreView,
    undo: () => keyboardHistory(false),
    redo: () => keyboardHistory(true),
    dispose() {
      release.current?.();
    },
  }));

  useEffect(() => {
    api.current?.updateScene({appState: {penMode: !props.fingerDrawing}, captureUpdate: CaptureUpdateAction.NEVER});
  }, [props.fingerDrawing]);

  useEffect(() => {
    disposed.current = false;
    const container = host.current!;
    const onCanvas = (event: PointerEvent) => event.target instanceof HTMLCanvasElement;

    function down(event: PointerEvent) {
      if (!onCanvas(event) || !api.current || latest.current.readOnly) return;
      if (event.pointerType === 'pen' || event.pointerType === 'mouse') {
        pen.current = event;
        if (event.pointerType === 'pen') latest.current.onPen();
      }
      if (event.pointerType !== 'touch' || (latest.current.fingerDrawing && !pen.current)) return;
      event.preventDefault();
      event.stopPropagation();
      touches.current.set(event.pointerId, {x: event.clientX, y: event.clientY});
      try {
        container.setPointerCapture?.(event.pointerId);
      } catch { /* 被浏览器取消的指针不能捕获。 */
      }
    }

    function move(event: PointerEvent) {
      if (pen.current?.pointerId === event.pointerId) pen.current = event;
      if (!touches.current.has(event.pointerId) || !api.current) return;
      event.preventDefault();
      event.stopPropagation();
      const before = [...touches.current.values()].slice(0, 2);
      touches.current.set(event.pointerId, {x: event.clientX, y: event.clientY});
      if (pen.current) return; // 笔活动期间，掌触既不落墨也不移动画面。
      const after = [...touches.current.values()].slice(0, 2);
      const center = (points: typeof before) => ({
        x: points.reduce((sum, p) => sum + p.x, 0) / points.length,
        y: points.reduce((sum, p) => sum + p.y, 0) / points.length
      });
      const old = center(before);
      const next = center(after);
      const state = api.current.getAppState();
      const distance = (points: typeof before) => Math.hypot(points[1].x - points[0].x, points[1].y - points[0].y);
      const factor = before.length === 2 && distance(before) > 1 ? distance(after) / distance(before) : 1;
      const zoom = Math.max(0.1, Math.min(30, state.zoom.value * factor));
      api.current.updateScene({
        appState: {
          zoom: {value: zoom as AppState['zoom']['value']},
          scrollX: state.scrollX + (next.x - state.offsetLeft) / zoom - (old.x - state.offsetLeft) / state.zoom.value,
          scrollY: state.scrollY + (next.y - state.offsetTop) / zoom - (old.y - state.offsetTop) / state.zoom.value,
        }, captureUpdate: CaptureUpdateAction.NEVER
      });
    }

    function up(event: PointerEvent) {
      if (pen.current?.pointerId === event.pointerId) pen.current = undefined;
      if (touches.current.delete(event.pointerId)) {
        event.stopPropagation();
        if (container.hasPointerCapture?.(event.pointerId)) container.releasePointerCapture(event.pointerId);
      }
    }

    function interrupt(reason: string) {
      finishInput();
      latest.current.onInterrupt(reason);
      const id = requestAnimationFrame(() => {
        frames.current.delete(id);
        api.current?.refresh();
      });
      frames.current.add(id);
    }

    const cancel = () => interrupt('输入已中断，已保留最近笔迹，可继续绘制。');
    const rotate = () => interrupt('屏幕方向已变化，已保留最近笔迹。');
    const hidden = () => {
      if (document.hidden) interrupt('已保留切换后台前的笔迹。');
    };
    container.addEventListener('pointerdown', down, {capture: true, passive: false});
    container.addEventListener('pointermove', move, {capture: true, passive: false});
    container.addEventListener('pointerup', up, true);
    container.addEventListener('pointercancel', cancel, true);
    window.addEventListener('orientationchange', rotate);
    document.addEventListener('visibilitychange', hidden);
    const cleanup = () => {
      finishInput();
      container.removeEventListener('pointerdown', down, true);
      container.removeEventListener('pointermove', move, true);
      container.removeEventListener('pointerup', up, true);
      container.removeEventListener('pointercancel', cancel, true);
      window.removeEventListener('orientationchange', rotate);
      document.removeEventListener('visibilitychange', hidden);
      for (const id of frames.current) cancelAnimationFrame(id);
      frames.current.clear();
      api.current = null;
      disposed.current = true;
    };
    release.current = cleanup;
    return cleanup;
  }, []);

  return <div ref={host} className="article-whiteboard-editor tiny-scrollbar-scope"
              style={{height: '100%', width: '100%', touchAction: 'none'}}
              onDropCapture={event => {
                const files = [...event.dataTransfer.files];
                if (files.length && (!props.allowAssets || files.some(file => !['image/png', 'image/jpeg'].includes(file.type)))) {
                  event.preventDefault();
                  event.stopPropagation();
                  props.onInterrupt(props.allowAssets ? '白板只支持 PNG／JPEG 图片。画布源文件请通过「导入恢复副本」打开。' : '请用「导入原生文件」打开 .excalidraw；图片素材将在后续接入。');
                }
              }}>
    <Excalidraw initialData={initial} langCode="zh-CN" theme="light" autoFocus={!props.readOnly}
                viewModeEnabled={props.readOnly}
                excalidrawAPI={value => {
                  api.current = value;
                  props.onReady();
                }}
                onChange={() => props.onChange()}
                onPaste={data => {
                  if (data.elements?.some(element => ['embeddable', 'iframe', 'magicframe'].includes(element.type))
                    || data.mixedContent?.some(item => item.type === 'imageUrl')
                    || data.files && Object.values(data.files).some(file => !['image/png', 'image/jpeg'].includes(file.mimeType))) {
                    props.onInterrupt('白板不支持网页嵌入和远程图片地址，请使用本地 PNG／JPEG 图片、文字或图形。');
                    return false;
                  }
                  if (!props.allowAssets && ((data.files && Object.keys(data.files).length) || data.mixedContent?.some(item => item.type === 'imageUrl')
                    || data.elements?.some(element => element.type === 'image' || element.type === 'embeddable'))) {
                    props.onInterrupt('原型暂不接入图片和网页素材，可以粘贴文字、图形或笔迹。');
                    return false;
                  }
                  return true;
                }}
                UIOptions={{
                  canvasActions: {
                    loadScene: false, saveToActiveFile: false, export: false, saveAsImage: false,
                    toggleTheme: false
                  }, tools: {image: !!props.allowAssets}
                }}/>
  </div>;
});

const viewTools = ['selection', 'freedraw', 'eraser', 'rectangle', 'ellipse', 'diamond', 'arrow', 'line', 'text', 'frame', 'hand'] as const;

function viewTool(value?: string): typeof viewTools[number] | undefined {
  return viewTools.find(tool => tool === value);
}
