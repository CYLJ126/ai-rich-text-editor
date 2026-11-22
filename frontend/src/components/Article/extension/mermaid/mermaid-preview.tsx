import {
  articleNodeActionButtonClassName,
  articleNodeActionIconClassName,
} from '@/components/Article/components/articleNodeActionStyles';
import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {Button} from '@/components/ui/button';
import {Dialog, DialogContent, DialogTitle, DialogTrigger} from '@/components/ui/dialog';
import {cn} from '@/lib/utils';
import {i18nText} from '@/utils/i18n';
import type {Editor} from '@tiptap/core';
import type {Node} from '@tiptap/pm/model';
import {ConfigProvider} from 'antd';
import {
  ChevronLeftIcon,
  ChevronRightIcon,
  LocateFixedIcon,
  Maximize2Icon,
  MoveHorizontalIcon,
  ZoomInIcon,
  ZoomOutIcon,
} from 'lucide-react';
import {type KeyboardEvent, type PointerEvent, useEffect, useEffectEvent, useRef, useState} from 'react';
import {getMermaidCode} from './useMermaidDiagram';
import './mermaid-preview.css';

type Entry = { node: Node; position: number; block: HTMLElement | null };
type Size = { width: number; height: number };
type Point = { x: number; y: number };
type View = Point & { scale: number };

const padding = 20;
const center = {x: 0, y: 0};
const emptySize = {width: 0, height: 0};
const triggerSelector = '[data-mermaid-preview-trigger]';

function getPreviewPopupContainer(trigger?: HTMLElement) {
  return trigger?.closest<HTMLElement>('[data-mermaid-preview-dialog]') ?? document.body;
}

function getSvgSize(svg: SVGSVGElement): Size {
  const viewBox = svg.getAttribute('viewBox')?.trim().split(/[\s,]+/).map(Number);
  const width = viewBox?.[2] || Number(svg.getAttribute('width')) || 300;
  const height = viewBox?.[3] || Number(svg.getAttribute('height')) || 150;
  return {
    width: Number.isFinite(width) && width > 0 ? width : 300,
    height: Number.isFinite(height) && height > 0 ? height : 150,
  };
}

function usePreviewDiagram(entry: Entry) {
  const [result, setResult] = useState<{ entry: Entry; graph?: Size; markup?: string; error?: string }>();

  useEffect(() => {
    const block = entry.block;
    if (!block) return;
    const readDiagram = () => {
      const svg = block.querySelector<SVGSVGElement>('[data-mermaid-render] > svg');
      if (svg) {
        // The sandbox gives the copied SVG its own IDs and keeps its HTML labels intact.
        const markup = `<!doctype html><meta charset="utf-8"><style>
          html,body{margin:0;width:100%;height:100%;overflow:hidden}
          body>svg{display:block;width:100%!important;height:100%!important;max-width:none!important}
        </style>${svg.outerHTML}`;
        setResult({entry, graph: getSvgSize(svg), markup});
      } else {
        const error = block.querySelector('[data-mermaid-render-error]')?.textContent ?? undefined;
        setResult({entry, error});
      }
    };
    readDiagram();
    const observer = new MutationObserver(readDiagram);
    observer.observe(block, {childList: true, subtree: true, characterData: true});
    return () => observer.disconnect();
  }, [entry]);

  return result?.entry === entry ? result : undefined;
}

function panLimit(graph: number, viewport: number) {
  return Math.max(0, (graph - viewport) / 2 + padding);
}

function constrainView(view: View, graph: Size, viewport: Size): View {
  const x = panLimit(graph.width * view.scale, viewport.width);
  const y = panLimit(graph.height * view.scale, viewport.height);
  return {...view, x: Math.max(-x, Math.min(x, view.x)), y: Math.max(-y, Math.min(y, view.y))};
}

function locateEntry(editor: Editor, entry: Entry) {
  if (editor.isDestroyed) return;

  // Resolve against the current document in case it changed while the preview was open.
  let block: HTMLElement | undefined;
  editor.state.doc.descendants((node, position) => {
    if (block || node.type.name !== 'mermaid') return;
    if (node === entry.node || (entry.node.attrs.nodeId && node.attrs.nodeId === entry.node.attrs.nodeId)) {
      const dom = editor.view.nodeDOM(position);
      if (dom instanceof HTMLElement) block = dom;
    }
  });
  if (!block) return;

  const reduceMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches;
  block.querySelector<HTMLButtonElement>(triggerSelector)?.focus({preventScroll: true});
  block.scrollIntoView({behavior: reduceMotion ? 'instant' : 'smooth', block: 'center'});
  if (!reduceMotion) {
    block.animate?.([
      {boxShadow: '0 0 0 3px var(--ant-color-primary, #1677ff)'},
      {boxShadow: '0 0 0 3px transparent'},
    ], {duration: 1200});
  }
}

export function MermaidPreview({editor, getPos, ready}: {
  editor: Editor;
  getPos: () => number | undefined;
  ready: boolean;
}) {
  const [open, setOpen] = useState(false);
  const [session, setSession] = useState<{ entries: Entry[]; initialIndex: number }>();
  const locateOnClose = useRef<Entry | null>(null);
  const label = i18nText('app.article.mermaid.preview.open');

  return (
    <Dialog
      open={open}
      onOpenChange={(nextOpen) => {
        if (nextOpen) {
          const position = getPos();
          if (position === undefined) return;
          const entries: Entry[] = [];
          editor.state.doc.descendants((node, pos) => {
            if (node.type.name !== 'mermaid') return;
            const dom = editor.view.nodeDOM(pos);
            entries.push({node, position: pos, block: dom instanceof HTMLElement ? dom : null});
          });
          const initialIndex = entries.findIndex(entry => entry.position === position);
          if (initialIndex < 0) return;
          setSession({entries, initialIndex});
        }
        setOpen(nextOpen);
      }}
      onOpenChangeComplete={(visible) => {
        if (visible) return;
        const entry = locateOnClose.current;
        locateOnClose.current = null;
        setSession(undefined);
        if (entry) requestAnimationFrame(() => locateEntry(editor, entry));
      }}
    >
      <ArticleTooltip label={label} wrapTrigger>
        <DialogTrigger
          data-mermaid-preview-trigger
          disabled={!ready}
          render={<Button variant="secondary" size="icon" className={articleNodeActionButtonClassName}/>}
        >
          <Maximize2Icon className={articleNodeActionIconClassName} strokeWidth={3}/>
        </DialogTrigger>
      </ArticleTooltip>
      {session && (
        <ConfigProvider getPopupContainer={getPreviewPopupContainer}>
          <MermaidPreviewContent
            {...session}
            onLocate={(entry) => {
              locateOnClose.current = entry;
              setOpen(false);
            }}
          />
        </ConfigProvider>
      )}
    </Dialog>
  );
}

function MermaidPreviewContent({entries, initialIndex, onLocate}: {
  entries: Entry[];
  initialIndex: number;
  onLocate: (entry: Entry) => void;
}) {
  const [index, setIndex] = useState(initialIndex);
  const [fit, setFit] = useState<'whole' | 'width'>('whole');
  const [manualView, setManualView] = useState<View>();
  const [viewport, setViewport] = useState(emptySize);
  const [dragging, setDragging] = useState(false);
  const [viewportElement, setViewportElement] = useState<HTMLDivElement | null>(null);
  const dragRef = useRef<(Point & { pointerId: number }) | null>(null);
  const entry = entries[index];
  const code = getMermaidCode(entry.node);
  const {markup, error, graph = emptySize} = usePreviewDiagram(entry) ?? {};

  useEffect(() => {
    if (!viewportElement) return;
    const measure = () => setViewport({width: viewportElement.clientWidth, height: viewportElement.clientHeight});
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(viewportElement);
    return () => observer.disconnect();
  }, [viewportElement]);

  const ready = !!markup && viewport.width > padding * 2 && viewport.height > padding * 2;
  const widthScale = ready ? (viewport.width - padding * 2) / graph.width : 1;
  const wholeScale = ready ? Math.min(1, widthScale, (viewport.height - padding * 2) / graph.height) : 1;
  const minScale = wholeScale / 4;
  const maxScale = Math.max(5, widthScale);

  function fittedView(): View {
    return fit === 'whole' ? {...center, scale: wholeScale} : {
      x: 0, y: panLimit(graph.height * widthScale, viewport.height), scale: widthScale,
    };
  }

  const view = constrainView(manualView ?? fittedView(), graph, viewport);
  const canPan = ready && (
    panLimit(graph.width * view.scale, viewport.width) > 0 ||
    panLimit(graph.height * view.scale, viewport.height) > 0
  );

  function applyFit(mode: typeof fit) {
    setManualView(undefined);
    setFit(mode);
  }

  function zoom(factor: number, anchor = center) {
    if (!ready) return;
    setManualView(previous => {
      const current = constrainView(previous ?? fittedView(), graph, viewport);
      const scale = Math.max(minScale, Math.min(maxScale, current.scale * factor));
      const ratio = scale / current.scale;
      return constrainView({
        scale,
        x: anchor.x + (current.x - anchor.x) * ratio,
        y: anchor.y + (current.y - anchor.y) * ratio,
      }, graph, viewport);
    });
  }

  const handleWheel = useEffectEvent((event: WheelEvent, element: HTMLDivElement) => {
    event.preventDefault();
    const rect = element.getBoundingClientRect();
    const delta = event.deltaMode === 0 ? event.deltaY : event.deltaY * 16;
    const step = Math.max(-0.35, Math.min(0.35, -delta * 0.0025));
    zoom(Math.exp(step), {
      x: event.clientX - rect.left - rect.width / 2,
      y: event.clientY - rect.top - rect.height / 2,
    });
  });

  useEffect(() => {
    if (!viewportElement || !ready) return;
    const listener = (event: WheelEvent) => handleWheel(event, viewportElement);
    viewportElement.addEventListener('wheel', listener, {passive: false});
    return () => viewportElement.removeEventListener('wheel', listener);
  }, [ready, viewportElement]);

  function turnPage(step: number) {
    if (entries.length <= 1) return;
    dragRef.current = null;
    setDragging(false);
    applyFit('whole');
    setIndex(current => (current + step + entries.length) % entries.length);
  }

  function handleKeyDown(event: KeyboardEvent) {
    if (event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey) return;
    switch (event.key) {
      case 'ArrowLeft':
        turnPage(-1);
        break;
      case 'ArrowRight':
        turnPage(1);
        break;
      case '=':
      case '+':
        zoom(1.2);
        break;
      case '-':
        zoom(1 / 1.2);
        break;
      case '0':
        applyFit('whole');
        break;
      default:
        return;
    }
    event.preventDefault();
    event.stopPropagation();
  }

  function startDrag(event: PointerEvent<HTMLDivElement>) {
    if (!canPan || dragRef.current || event.button !== 0) return;
    event.preventDefault();
    event.currentTarget.setPointerCapture(event.pointerId);
    dragRef.current = {pointerId: event.pointerId, x: event.clientX, y: event.clientY};
    setDragging(true);
  }

  function moveDrag(event: PointerEvent<HTMLDivElement>) {
    const previous = dragRef.current;
    if (!previous || event.pointerId !== previous.pointerId) return;
    const deltaX = event.clientX - previous.x;
    const deltaY = event.clientY - previous.y;
    dragRef.current = {pointerId: event.pointerId, x: event.clientX, y: event.clientY};
    setManualView(current => {
      const view = constrainView(current ?? fittedView(), graph, viewport);
      return constrainView({...view, x: view.x + deltaX, y: view.y + deltaY}, graph, viewport);
    });
  }

  function endDrag(event: PointerEvent<HTMLDivElement>) {
    if (dragRef.current?.pointerId !== event.pointerId) return;
    dragRef.current = null;
    setDragging(false);
  }

  const fitWholeLabel = i18nText('app.article.mermaid.preview.fitWhole');
  const fitWidthLabel = i18nText('app.article.mermaid.preview.fitWidth');
  const zoomInLabel = i18nText('app.article.mermaid.preview.zoomIn');
  const zoomOutLabel = i18nText('app.article.mermaid.preview.zoomOut');
  const previousLabel = i18nText('app.article.mermaid.preview.previous');
  const nextLabel = i18nText('app.article.mermaid.preview.next');
  const locateLabel = i18nText('app.article.mermaid.preview.locate');

  return (
    <DialogContent
      data-mermaid-preview-dialog
      className="top-0 left-0 z-1200 flex h-dvh w-dvw max-w-none translate-x-0 translate-y-0 flex-col gap-2 rounded-none bg-neutral-950 p-3 text-white ring-0 sm:max-w-none data-open:animate-none data-closed:animate-none [&_[data-slot=dialog-close]]:text-white"
      overlayClassName="z-1199"
      onKeyDown={handleKeyDown}
    >
      <DialogTitle className="min-h-8 pr-12 leading-8">
        {i18nText('app.article.mermaid.preview.title')}
      </DialogTitle>
      <div
        ref={setViewportElement}
        className={cn(
          'relative grid min-h-0 flex-1 touch-none place-items-center overflow-hidden overscroll-contain rounded-md bg-neutral-900',
          dragging ? 'cursor-grabbing' : canPan && 'cursor-grab',
        )}
        onPointerDown={startDrag}
        onPointerMove={moveDrag}
        onPointerUp={endDrag}
        onPointerCancel={endDrag}
        onLostPointerCapture={endDrag}
      >
        {markup ? (
          <div
            role="img"
            aria-label={i18nText('app.article.mermaid.preview.title')}
            className="pointer-events-none absolute top-1/2 left-1/2 -translate-1/2 select-none overflow-hidden bg-white"
            style={{
              width: graph.width * view.scale,
              height: graph.height * view.scale,
              marginLeft: view.x,
              marginTop: view.y,
            }}
          >
            <iframe
              title={i18nText('app.article.mermaid.preview.title')}
              aria-hidden="true"
              tabIndex={-1}
              inert
              sandbox=""
              srcDoc={markup}
              className="block size-full border-0"
            />
          </div>
        ) : (
          <div role="status" className="max-w-full px-4 text-center text-sm wrap-anywhere">
            {error !== undefined ? (
              <>{i18nText('app.article.mermaid.mermaidview.043407b5')}<p
                className="mt-2 text-neutral-300">{error}</p></>
            ) : i18nText(code.trim() ? 'app.article.mermaid.preview.loading' : 'app.article.mermaid.preview.empty')}
          </div>
        )}
      </div>
      <div
        className="mx-auto flex max-w-full flex-wrap items-center justify-center gap-1 [&_button:hover]:bg-white/15 [&_button:hover]:text-white [&_button[aria-pressed=true]]:bg-white/15">
        {entries.length > 1 && (
          <>
            <ArticleTooltip label={previousLabel} title={`${previousLabel} (←)`}>
              <Button variant="ghost" size="icon-sm" aria-keyshortcuts="ArrowLeft" onClick={() => turnPage(-1)}>
                <ChevronLeftIcon/>
              </Button>
            </ArticleTooltip>
            <span className="min-w-12 text-center text-sm tabular-nums" aria-live="polite">
              {index + 1} / {entries.length}
            </span>
            <ArticleTooltip label={nextLabel} title={`${nextLabel} (→)`}>
              <Button variant="ghost" size="icon-sm" aria-keyshortcuts="ArrowRight" onClick={() => turnPage(1)}>
                <ChevronRightIcon/>
              </Button>
            </ArticleTooltip>
          </>
        )}
        <ArticleTooltip label={zoomOutLabel} title={`${zoomOutLabel} (-)`} wrapTrigger>
          <Button variant="ghost" size="icon-sm" aria-keyshortcuts="-" disabled={!ready || view.scale <= minScale}
                  onClick={() => zoom(1 / 1.2)}>
            <ZoomOutIcon/>
          </Button>
        </ArticleTooltip>
        <ArticleTooltip label={fitWholeLabel} title={`${fitWholeLabel} (0)`} wrapTrigger>
          <Button variant="ghost" size="sm" className="min-w-14 tabular-nums" aria-keyshortcuts="0" disabled={!ready}
                  aria-pressed={ready && !manualView && fit === 'whole'} onClick={() => applyFit('whole')}>
            {ready ? `${Math.round(view.scale * 100)}%` : '—'}
          </Button>
        </ArticleTooltip>
        <ArticleTooltip label={zoomInLabel} title={`${zoomInLabel} (+)`} wrapTrigger>
          <Button variant="ghost" size="icon-sm" aria-keyshortcuts="Plus" disabled={!ready || view.scale >= maxScale}
                  onClick={() => zoom(1.2)}>
            <ZoomInIcon/>
          </Button>
        </ArticleTooltip>
        <ArticleTooltip label={fitWidthLabel} wrapTrigger>
          <Button variant="ghost" size="icon-sm" aria-pressed={ready && !manualView && fit === 'width'}
                  disabled={!ready} onClick={() => applyFit('width')}>
            <MoveHorizontalIcon/>
          </Button>
        </ArticleTooltip>
        <Button variant="ghost" size="sm" onClick={() => onLocate(entry)}>
          <LocateFixedIcon/>{locateLabel}
        </Button>
      </div>
    </DialogContent>
  );
}
