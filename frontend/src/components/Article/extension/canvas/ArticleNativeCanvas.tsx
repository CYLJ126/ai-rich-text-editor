import {forwardRef, lazy, Suspense, useEffect, useImperativeHandle, useRef, useState} from 'react';
import type {MindElixirData} from 'mind-elixir';
import type {CanvasKind} from '@/services/arte-article/canvas';
import type {MindMapEditorHandle} from './mindmap-editor';
import type {CanvasEditorAdapter, CanvasEditorView} from './canvasEditorAdapter';
import type {BinaryFiles} from '@excalidraw/excalidraw/types';
import type {ArticleScope} from '@/services/arte-article/contract';
import type {WhiteboardAsset} from './whiteboardSource';
import type {WhiteboardNative} from './whiteboardPrototype';
import {applyCanvasFrameScrollbars} from './canvasScrollbars';

const MindMapEditor = lazy(() => import('./mindmap-editor').then(module => ({default: module.MindMapEditor})));
const Whiteboard = lazy(() => import('./ArticleWhiteboardCanvas').then(module => ({default: module.ArticleWhiteboardCanvas})));

export const emptyDiagram = '<mxGraphModel><root><mxCell id="0"/><mxCell id="1" parent="0"/></root></mxGraphModel>';
export const emptyMindMap = JSON.stringify({nodeData: {id: 'root', topic: '中心主题', root: true}});

interface NativeCanvasProps {
  kind: CanvasKind;
  source: string;
  readOnly?: boolean;
  fillContainer?: boolean;
  page?: number;
  zoom?: number;
  onChange?: (source: string) => void;
  onView?: (page: number, zoom?: number) => void;
  scope?: ArticleScope;
  whiteboardFiles?: BinaryFiles;
  whiteboardView?: CanvasEditorView;
  whiteboardNative?: WhiteboardNative;
  whiteboardPreferenceKey?: string;
  readAsset?: (asset: WhiteboardAsset) => Promise<Blob>;
  onWhiteboardCache?: (files: BinaryFiles, view: CanvasEditorView, native: WhiteboardNative) => void;
}

export interface NativeCanvasHandle extends Pick<CanvasEditorAdapter, 'snapshot' | 'exportPreview'> {
  capture: (source: string, page: number) => Promise<Blob>;
  whiteboardDraft?: () => Promise<WhiteboardNative>;
}

export function drawioPages(source: string) {
  const doc = new DOMParser().parseFromString(source, 'application/xml');
  return [...doc.querySelectorAll('mxfile > diagram')].map((page, index) => ({
    id: page.getAttribute('id') ?? undefined, title: page.getAttribute('name') || `第 ${index + 1} 页`,
  }));
}

function singlePage(source: string, page: number) {
  const doc = new DOMParser().parseFromString(source, 'application/xml');
  const diagrams = [...doc.querySelectorAll('mxfile > diagram')];
  if (!diagrams.length) return source;
  for (const [i, diagram] of diagrams.entries()) {
    if (i !== page - 1) diagram.remove();
  }
  return new XMLSerializer().serializeToString(doc);
}

export const ArticleNativeCanvas = forwardRef<NativeCanvasHandle, NativeCanvasProps>(
  function ArticleNativeCanvas({
                                 kind,
                                 source,
                                 onChange,
                                 readOnly,
                                 fillContainer,
                                 page,
                                 zoom,
                                 onView,
                                 ...whiteboard
                               }, ref) {
    const iframe = useRef<HTMLIFrameElement>(null);
    const mind = useRef<MindMapEditorHandle>(null);
    const board = useRef<NativeCanvasHandle>(null);
    const latest = useRef(source);
    const dirty = useRef(false);
    const changes = useRef(onChange);
    changes.current = onChange;
    const view = useRef(onView);
    view.current = onView;
    const request = useRef<{
      format: 'xml' | 'svg'; resolve: (data: string) => void; reject: (error: Error) => void; timer: number;
    } | undefined>(undefined);
    const [loaded, setLoaded] = useState(false);
    const [mindData] = useState<MindElixirData | undefined>(() => kind === 'mindmap' ? JSON.parse(source) : undefined);
    const drawioOrigin = window.location.origin;

    const post = (data: object) => iframe.current?.contentWindow?.postMessage(JSON.stringify(data), drawioOrigin);

    useEffect(() => {
      if (kind !== 'drawio') return;

      function message(event: MessageEvent) {
        if (event.source !== iframe.current?.contentWindow || event.origin !== drawioOrigin) return;
        let value: {
          event?: string; error?: string; format?: string; data?: unknown; xml?: unknown;
          currentPage?: number; scale?: number
        };
        try {
          value = typeof event.data === 'string' ? JSON.parse(event.data) : event.data;
        } catch {
          return;
        }
        if (!value || typeof value !== 'object') return;
        if (value.event === 'init') {
          const savedZoom = typeof zoom === 'number' && Number.isFinite(zoom) && zoom > 0 ? zoom : undefined;
          post({
            action: 'load', xml: readOnly && page ? singlePage(source, page) : source, autosave: readOnly ? 0 : 1,
            readOnly: !!readOnly, zoomEvents: !readOnly,
            ...(readOnly ? (savedZoom !== undefined ? {scale: savedZoom} : {}) : {
              scale: savedZoom ?? 1,
              scaleBorder: 24
            }),
            hidePages: false, noExitBtn: true, noSaveBtn: true
          });
        }
        if (!readOnly && value.currentPage !== undefined && Number.isSafeInteger(value.currentPage) && value.currentPage >= 0) {
          view.current?.(value.currentPage + 1, Number.isFinite(value.scale) ? value.scale : undefined);
        }
        if (value.event === 'load') setLoaded(true);
        if ((value.event === 'autosave' || value.event === 'save') && typeof value.xml === 'string') {
          dirty.current = true;
          latest.current = value.xml;
          changes.current?.(value.xml);
        }
        const pending = request.current;
        if (!pending || (!value.error && (value.event !== 'export' || value.format && value.format !== pending.format))) return;
        clearTimeout(pending.timer);
        request.current = undefined;
        if (value.error) {
          pending.reject(new Error('Draw.io 无法导出当前图。'));
          return;
        }
        const data = pending.format === 'xml' && typeof value.xml === 'string' ? value.xml : value.data;
        if (typeof data === 'string') pending.resolve(data);
        else pending.reject(new Error('Draw.io 未返回画布数据。'));
      }

      window.addEventListener('message', message);
      return () => {
        window.removeEventListener('message', message);
        if (request.current) {
          clearTimeout(request.current.timer);
          request.current.reject(new Error('画布已关闭。'));
          request.current = undefined;
        }
      };
      // A new source is loaded by remounting this adapter.
      // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [kind, source, page, zoom, readOnly, drawioOrigin]);

    const exportFromFrame = (format: 'xml' | 'svg', xml?: string) => new Promise<string>((resolve, reject) => {
      if (!loaded || request.current) {
        reject(new Error('Draw.io 正在加载或导出，请稍后重试。'));
        return;
      }
      const timer = window.setTimeout(() => {
        request.current = undefined;
        reject(new Error('获取 Draw.io 数据超时。'));
      }, 8000);
      request.current = {format, resolve, reject, timer};
      post({action: 'export', format, ...(xml ? {xml} : {}), theme: 'light', background: '#ffffff', border: 12});
    });

    const capture = async (xml: string, selectedPage: number) => {
      if (kind === 'whiteboard') {
        if (!board.current) throw new Error('白板正在加载。');
        return board.current.exportPreview();
      }
      if (kind === 'mindmap') {
        if (!mind.current) throw new Error('思维导图正在加载。');
        return mind.current.exportSvg();
      }
      const svg = await exportFromFrame('svg', singlePage(xml, selectedPage));
      return svg.startsWith('data:') ? fetch(svg).then(response => response.blob())
        : new Blob([svg], {type: 'image/svg+xml'});
    };

    useImperativeHandle(ref, () => ({
      async whiteboardDraft() {
        if (!board.current?.whiteboardDraft) throw new Error('白板正在加载。');
        return board.current.whiteboardDraft();
      },
      async snapshot() {
        if (kind === 'whiteboard') {
          if (!board.current) throw new Error('白板正在加载。');
          return board.current.snapshot();
        }
        if (kind === 'mindmap') {
          if (!mind.current) throw new Error('思维导图正在加载。');
          if (!dirty.current) return latest.current;
          return JSON.stringify(mind.current.exportData());
        }
        if (readOnly) return latest.current;
        const xml = await exportFromFrame('xml');
        const decoded = xml.startsWith('data:') ? await fetch(xml).then(response => response.text()) : xml;
        if (!decoded.trimStart().startsWith('<')) throw new Error('Draw.io 未返回有效的源文件。');
        return decoded;
      },
      capture,
      exportPreview: () => capture(latest.current, page ?? 1),
    }));

    if (kind === 'whiteboard') return <Suspense fallback={<p role="status">正在加载白板…</p>}>
      <Whiteboard ref={board} source={source} scope={whiteboard.scope!} readOnly={readOnly}
                  files={whiteboard.whiteboardFiles}
                  preferenceKey={whiteboard.whiteboardPreferenceKey}
                  view={whiteboard.whiteboardView} native={whiteboard.whiteboardNative}
                  onCache={whiteboard.onWhiteboardCache} onChange={onChange}
                  readAsset={whiteboard.readAsset ?? (async () => {
                    throw new Error('无法读取白板素材，请重新打开画布。');
                  })}/>
    </Suspense>;
    return kind === 'drawio' ? <div className="article-canvas-drawio-host tiny-scrollbar-scope"
                                    style={{
                                      position: 'relative',
                                      width: '100%',
                                      overflow: 'hidden',
                                      height: fillContainer ? '100%' : 'min(65vh, 650px)',
                                      minHeight: fillContainer ? 0 : 240
                                    }}>
      {!loaded && <p role="status" style={{
        position: 'absolute', top: 12, insetInlineStart: 12,
        zIndex: 1, pointerEvents: 'none'
      }}>正在加载 Draw.io…</p>}
      <iframe ref={iframe} title={readOnly ? 'Draw.io 预览渲染' : 'Draw.io 画布编辑器'}
              onLoad={event => applyCanvasFrameScrollbars(event.currentTarget)}
              src={`/drawio/?embed=1&proto=json&ui=atlas&noSaveBtn=1&noExitBtn=1&readOnly=${readOnly ? 1 : 0}${!readOnly && page ? `&page=${Math.max(0, page - 1)}` : ''}`}
              className="w-full border-0"
              style={{display: 'block', height: '100%'}}/>
    </div> : <div className="w-full overflow-hidden"
               style={fillContainer ? {height: '100%', minHeight: 0} : {height: 'min(65vh, 650px)', minHeight: 240}}>
      <Suspense fallback={<p role="status">正在加载思维导图…</p>}>
        <MindMapEditor ref={mind} data={mindData!} isDark={false} editable={!readOnly}
                       onChange={data => {
                         dirty.current = true;
                         changes.current?.(JSON.stringify(data));
                       }}/>
      </Suspense>
    </div>;
  });

export async function canvasPng(svg: Blob, edge: number): Promise<Blob> {
  if (svg.size > 16 * 1024 * 1024) throw new Error('画布过大，无法生成预览。');
  const image = new Image();
  // SVG data URLs keep the PNG canvas readable when the export includes foreignObject labels.
  image.src = svg.type === 'image/png' ? await new Promise<string>((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(reader.result as string);
    reader.onerror = reject;
    reader.readAsDataURL(svg);
  }) : 'data:image/svg+xml;charset=utf-8,' + encodeURIComponent(await svg.text());
  await image.decode();
  const scale = Math.min(1, edge / Math.max(image.naturalWidth, image.naturalHeight));
  const canvas = document.createElement('canvas');
  canvas.width = Math.max(1, Math.round(image.naturalWidth * scale));
  canvas.height = Math.max(1, Math.round(image.naturalHeight * scale));
  const context = canvas.getContext('2d');
  if (!context) throw new Error('浏览器无法生成画布预览。');
  context.fillStyle = '#fff';
  context.fillRect(0, 0, canvas.width, canvas.height);
  context.drawImage(image, 0, 0, canvas.width, canvas.height);
  return new Promise((resolve, reject) => canvas.toBlob(
    blob => blob ? resolve(blob) : reject(new Error('无法生成画布预览。')), 'image/png'));
}
