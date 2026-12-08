import {canvasModalScrollbars} from './canvasScrollbars';
import {type NodeViewProps, NodeViewWrapper} from '@tiptap/react';
import {Alert, Button, Modal, Space} from 'antd';
import {useContext, useEffect, useLayoutEffect, useRef, useState} from 'react';
import {AiApiError} from '@/services/arte-ai/request';
import {
  type FixedCanvas,
  getCanvas,
  type PreviewSize,
  readCanvasPreview,
  readCanvasSource
} from '@/services/arte-article/canvas';
import {ArticleCanvasWorkspaceContext} from './ArticleCanvasWorkspace';
import {LazyCanvasBlockView} from './LazyCanvasBlockView';
import {saveCanvasFile} from './articleCanvasRecovery';

function usePreview(fixed: FixedCanvas, page: number, size: PreviewSize, show: boolean, retry: number) {
  const {
    nodeId, canvasId, canvasVersionId, articleId, scope: {tenantId, workspaceId},
    branch: {kind, revisionNo, draftId}
  } = fixed;
  const [state, setState] = useState<{ url?: string; error?: string }>({});
  const currentRevision = useRef(revisionNo);
  currentRevision.current = revisionNo;
  useEffect(() => {
    setState({});
    if (!show) return;
    const controller = new AbortController();
    let timer: number | undefined;
    let url: string | undefined;
    let attempts = 0;

    async function load() {
      try {
        const file = await readCanvasPreview({
          articleId, scope: {tenantId, workspaceId}, branch: {kind, revisionNo: currentRevision.current, draftId},
          nodeId, canvasId, canvasVersionId
        }, page, size, controller.signal);
        if (controller.signal.aborted) return;
        if (file) {
          url = URL.createObjectURL(file);
          setState({url});
        } else if (attempts++ < 7) {
          timer = window.setTimeout(load, 3000);
        } else {
          setState({error: '预览尚未就绪，请稍后重新查看。'});
        }
      } catch (failure) {
        if (controller.signal.aborted) return;
        const failed = failure instanceof AiApiError && failure.code === 'CANVAS_PREVIEW_FAILED';
        if (retry > 0 && failed && attempts++ < 7) {
          timer = window.setTimeout(load, 3000);
        } else {
          setState({error: failed ? '画布已保存，预览生成失败。' : '画布预览暂不可用。'});
        }
      }
    }

    void load();
    return () => {
      controller.abort();
      window.clearTimeout(timer);
      if (url) URL.revokeObjectURL(url);
    };
  }, [nodeId, canvasId, canvasVersionId, articleId, tenantId, workspaceId, kind, draftId, page, size, show, retry]);
  return state;
}

export function FixedCanvasCard({fixed, title, type, edit, retry, copy, download = true}: {
  fixed: FixedCanvas;
  title: string;
  type: 'drawio' | 'mindmap' | 'whiteboard';
  edit?: () => void;
  retry?: (page: number) => void;
  copy?: () => void;
  download?: boolean;
}) {
  const card = useRef<HTMLDivElement>(null);
  const scroll = useRef<HTMLDivElement>(null);
  const picture = useRef<HTMLImageElement>(null);
  const pointers = useRef(new Map<number, { x: number; y: number }>());
  const nextScroll = useRef<{ left: number; top: number; zoom: number } | undefined>(undefined);
  const [visible, setVisible] = useState(false);
  const [open, setOpen] = useState(false);
  const [page, setPage] = useState(1);
  const [cover, setCover] = useState(1);
  const [pages, setPages] = useState<string[]>([]);
  const [zoom, setZoom] = useState(1);
  const [fit, setFit] = useState(true);
  const [attempt, setAttempt] = useState(0);
  const [error, setError] = useState('');
  useLayoutEffect(() => {
    const target = nextScroll.current;
    if (scroll.current && target?.zoom === zoom && !fit) {
      scroll.current.scrollTo(target.left, target.top);
      nextScroll.current = undefined;
    }
  }, [zoom, fit]);
  const root = useRef(fixed);
  root.current = fixed;
  useEffect(() => {
    const element = card.current;
    if (!element || typeof IntersectionObserver === 'undefined') {
      setVisible(true);
      return;
    }
    const observer = new IntersectionObserver(entries => {
      if (entries.some(entry => entry.isIntersecting)) {
        setVisible(true);
        observer.disconnect();
      }
    }, {rootMargin: '180px'});
    observer.observe(element);
    return () => observer.disconnect();
  }, []);

  const {articleId, nodeId, canvasId, canvasVersionId, scope: {tenantId, workspaceId}, branch: {kind, draftId}} = fixed;
  useEffect(() => {
    if (!visible && !open) return;
    const controller = new AbortController();
    void getCanvas(root.current, controller.signal).then(detail => {
      if (controller.signal.aborted || !detail.version) return;
      setCover(detail.version.coverPage);
      setPage(detail.version.coverPage);
      setPages(detail.version.pages);
    }).catch(() => { /* The binary endpoint presents its own availability state. */
    });
    return () => controller.abort();
  }, [visible, articleId, tenantId, workspaceId, nodeId, canvasId, canvasVersionId, kind, draftId]);

  const thumbnail = usePreview(fixed, cover, 'thumbnail', visible, attempt);
  const large = usePreview(fixed, page, 'large', open, attempt);
  const showTitle = title || (type === 'drawio' ? 'Draw.io 画布' : type === 'whiteboard' ? '手绘白板' : '思维导图');
  const retryPage = (number: number) => {
    retry?.(number);
    setAttempt(value => value + 1);
  };

  async function downloadSource() {
    setError('');
    try {
      const source = await readCanvasSource(fixed, undefined, 'native');
      saveCanvasFile(new Blob([source]), showTitle + (type === 'drawio' ? '.drawio' : type === 'whiteboard' ? '.excalidraw' : '.json'));
    } catch {
      setError('画布源文件暂不可下载。');
    }
  }

  return <div ref={card} className="not-prose my-3 rounded-md border border-solid border-[var(--ant-color-border)] p-3">
    <div className="mb-2 flex flex-wrap items-center justify-between gap-2">
      <strong>{showTitle}</strong>
      <Space wrap>
        {pages.length > 1 && <span>{pages.length} 页</span>}
        <Button size="small" onClick={() => setOpen(true)}>查看大图</Button>
        {edit && <Button size="small" onClick={edit}>编辑</Button>}
        {copy && <Button size="small" onClick={copy}>复制画布</Button>}
      </Space>
    </div>
    <div className="grid min-h-32 place-items-center overflow-hidden rounded-md bg-white" style={{height: 180}}>
      {thumbnail.url ?
        <button type="button" className="size-full" aria-label={`查看 ${showTitle} 大图`} onClick={() => setOpen(true)}>
          <img src={thumbnail.url} alt={showTitle} className="mx-auto object-contain"
               style={{maxWidth: '100%', maxHeight: '100%', width: 'auto', height: 'auto'}}/>
        </button> :
        <span role="status" className="p-3 text-gray-600">{thumbnail.error ?? '画布已保存，正在生成预览。'}</span>}
    </div>
    {thumbnail.error && retry &&
      <Button size="small" className="mt-2" onClick={() => retryPage(cover)}>重试预览</Button>}
    {open &&
      <Modal classNames={canvasModalScrollbars} open title={showTitle} width="min(1120px, 98vw)" onCancel={() => {
      pointers.current.clear();
      nextScroll.current = undefined;
      setOpen(false);
    }} footer={null}>
      {error && <Alert type="warning" title={error}/>}
      <Space wrap className="mb-2">
        <Button onClick={() => {
          setFit(true);
          setZoom(1);
        }}>适合宽度</Button>
        <Button onClick={() => {
          setFit(false);
          setZoom(1);
        }}>原始大小</Button>
        <Button aria-label="放大画布" onClick={() => {
          setFit(false);
          setZoom(value => Math.min(4, value + 0.25));
        }}>＋</Button>
        <Button aria-label="缩小画布" onClick={() => {
          setFit(false);
          setZoom(value => Math.max(0.1, value - 0.1));
        }}>－</Button>
        {pages.length > 1 && <>
          <Button disabled={page <= 1} onClick={() => setPage(page - 1)}>上一页</Button>
          <span aria-live="polite">{page} / {pages.length}</span>
          <Button disabled={page >= pages.length} onClick={() => setPage(page + 1)}>下一页</Button>
        </>}
        {download && <Button onClick={() => void downloadSource()}>下载源文件</Button>}
        {large.error && retry && <Button onClick={() => retryPage(page)}>重试预览</Button>}
      </Space>
      <div ref={scroll} aria-label="画布预览滚动区域" tabIndex={0}
           style={{height: '65vh', touchAction: 'none'}}
           className="tiny-scrollbar overflow-auto rounded-md border border-solid border-gray-200 bg-white"
           onPointerDown={event => {
             if (event.button !== 0 || pointers.current.size >= 2) return;
             pointers.current.set(event.pointerId, {x: event.clientX, y: event.clientY});
             event.currentTarget.setPointerCapture(event.pointerId);
           }}
           onPointerMove={event => {
             const from = pointers.current.get(event.pointerId);
             if (!from) return;
             const area = event.currentTarget;
             const other = Array.from(pointers.current.entries()).find(([id]) => id !== event.pointerId)?.[1];
             pointers.current.set(event.pointerId, {x: event.clientX, y: event.clientY});
             if (!other) {
               area.scrollLeft += from.x - event.clientX;
               area.scrollTop += from.y - event.clientY;
               return;
             }
             const priorDistance = Math.hypot(from.x - other.x, from.y - other.y);
             const image = picture.current;
             if (priorDistance < 1 || !image?.naturalWidth) return;
             const base = nextScroll.current?.zoom ?? image.getBoundingClientRect().width / image.naturalWidth;
             const ratio = Math.hypot(event.clientX - other.x, event.clientY - other.y) / priorDistance;
             const scale = Math.min(4, Math.max(0.05, base * ratio));
             if (scale !== base) {
               const bounds = area.getBoundingClientRect();
               const x = (from.x + other.x) / 2 - bounds.left;
               const y = (from.y + other.y) / 2 - bounds.top;
               nextScroll.current = {
                 zoom: scale,
                 left: ((nextScroll.current?.left ?? area.scrollLeft) + x) * scale / base - x,
                 top: ((nextScroll.current?.top ?? area.scrollTop) + y) * scale / base - y
               };
               setFit(false);
               setZoom(scale);
             }
           }}
           onLostPointerCapture={event => {
             pointers.current.delete(event.pointerId);
           }}>
        {large.url ? <img ref={picture} src={large.url} draggable={false} alt={`${showTitle}，第 ${page} 页`}
                          style={fit ? {
                            width: 'auto',
                            maxWidth: '100%',
                            maxHeight: '100%',
                            objectFit: 'contain'
                          } : {maxWidth: 'none', zoom}}/>
          : <p role="status" className="p-4 text-gray-600">{large.error ?? '正在加载画布预览…'}</p>}
      </div>
    </Modal>}
  </div>;
}

export function ArticleFixedCanvasView(props: NodeViewProps) {
  const context = useContext(ArticleCanvasWorkspaceContext);
  const {node} = props;
  const {nodeId, canvasId, canvasVersionId, title, canvasType} = node.attrs;
  // 旧内嵌源继续生成正文预览；只有显式保存才迁移为固定版本。
  if (!canvasId && !canvasVersionId && (canvasType !== 'whiteboard' || !context?.enabled || !nodeId)) {
    return <LazyCanvasBlockView {...props}
                                onEdit={context?.enabled && context.editable && nodeId ? () => context.open(nodeId) : undefined}/>;
  }
  if (!canvasId || !canvasVersionId || !context || !nodeId) return <NodeViewWrapper contentEditable={false}>
    <strong>{title || '画布'}</strong>
    {context?.editable && <Button size="small" onClick={() => context.open(nodeId)}>编辑画布</Button>}
  </NodeViewWrapper>;
  const fixed = {...context.location, nodeId, canvasId, canvasVersionId};
  return <NodeViewWrapper contentEditable={false} className="not-prose">
    <FixedCanvasCard key={canvasVersionId} fixed={fixed} title={title} type={canvasType}
                     edit={context.editable ? () => context.open(nodeId) : undefined}
                     retry={context.editable ? page => context.retry(fixed, page) : undefined}
                     copy={context.enabled ? () => context.copy({
                       location: {...context.location, nodeId},
                       title
                     }) : undefined}/>
  </NodeViewWrapper>;
}
