import {
  CheckOutlined, ColumnHeightOutlined, CopyOutlined, DownOutlined, ExpandOutlined, LeftOutlined, RightOutlined,
  UpOutlined, VerticalAlignMiddleOutlined, ZoomInOutlined, ZoomOutOutlined
} from '@ant-design/icons';
import {Button, Flex, Modal, Select, Tooltip} from 'antd';
import {useEffect, useMemo, useRef, useState} from 'react';
import {useImageClipboard} from '@/components/Article/extension/image/useImageClipboard';
import type {ChatImageArtifact, ChatImageVersion} from './chatMediaHistory';
import {type ChatImageCache, useChatImageContent} from './chatImageCache';

export interface ChatImageGroup {
  turnId: string;
  source: 'generated' | 'message';
  versions: ChatImageVersion[];
}

export interface ChatImageSelection {
  turnId: string;
  source: ChatImageGroup['source'];
  versionId: string;
  artifactId: string;
  artifactVersion: string;
}

const groupKey = ({turnId, source}: Pick<ChatImageGroup, 'turnId' | 'source'>) => JSON.stringify([turnId, source]);

const selectionKey = (selection: ChatImageSelection) => JSON.stringify([
  selection.turnId, selection.source, selection.versionId, selection.artifactId, selection.artifactVersion,
]);

export function selectChatImage(group: ChatImageGroup, version: ChatImageVersion, artifact: ChatImageArtifact): ChatImageSelection {
  return {turnId: group.turnId, source: group.source, versionId: version.id, artifactId: artifact.artifactId, artifactVersion: artifact.version};
}

interface Slide {
  selection: ChatImageSelection;
  artifact: ChatImageArtifact;
}

type PreviewProps = {
  cache: ChatImageCache;
  groups: ChatImageGroup[];
  initial: ChatImageSelection;
  selectedImage?: {artifactId: string; version: number};
  onUse?: (artifact: ChatImageArtifact, selection: ChatImageSelection) => void;
  useDisabled?: boolean;
} & ({docked: true; onFullPreview: (selection: ChatImageSelection) => void} | {docked: false; onClose: () => void});

export default function ChatImagePreview(props: PreviewProps) {
  const {cache, groups, initial, docked, selectedImage, onUse, useDisabled} = props;
  const [open, setOpen] = useState(true);
  const [selection, setSelection] = useState(initial);
  const [previous, setPrevious] = useState<{slide: Slide; position: number; count: number}>();
  const [expanded, setExpanded] = useState(true);
  const [folded, setFolded] = useState(false);
  const [keyboardOpen, setKeyboardOpen] = useState(false);
  const [zoom, setZoom] = useState(1);
  const [viewport, setViewport] = useState({width: 0, height: 0});
  const stage = useRef<HTMLDivElement>(null);
  const touch = useRef<{x: number; y: number} | undefined>(undefined);
  const drag = useRef<{x: number; y: number; left: number; top: number} | undefined>(undefined);
  const moved = useRef(false);
  const surface = useRef<HTMLDivElement>(null);
  const {copyImage, copying} = useImageClipboard();
  const collapsed = docked && (folded || keyboardOpen);

  const group = groups.find(group => group.turnId === selection.turnId && group.source === selection.source);
  const selectedVersion = group?.versions.find(version => version.id === selection.versionId);
  const slides = useMemo(() => groups.flatMap(item => {
    const version = (item === group ? selectedVersion : undefined) ?? item.versions.at(-1);
    return version?.artifacts.map(artifact => ({selection: selectChatImage(item, version, artifact), artifact})) ?? [];
  }), [groups, group, selectedVersion]);
  const requestedKey = selectionKey(selection);
  const index = slides.findIndex(slide => selectionKey(slide.selection) === requestedKey);
  const requested = slides[index];
  const loading = useChatImageContent(cache, requested?.artifact);
  const prior = useChatImageContent(cache, previous?.slide.artifact);
  const displayed = requested && (loading.content ? {slide: requested, position: index + 1, count: slides.length} : previous);
  const content = loading.content ?? prior.content;
  const displayedKey = displayed && selectionKey(displayed.slide.selection);
  const hasDisplayed = !!displayed && !!content;
  const applied = displayed?.slide.artifact.artifactId === selectedImage?.artifactId &&
    Number(displayed?.slide.artifact.version) === selectedImage?.version;
  const versionGroup = displayed ? groups.find(item => groupKey(item) === groupKey(displayed.slide.selection)) : group;
  const shownVersionId = displayed?.slide.selection.versionId ?? selection.versionId;
  const latest = versionGroup?.versions.at(-1);
  const seenLatest = useRef(new Map(groups.map(item => [groupKey(item), item.versions.at(-1)?.id])));
  const previousNeighbor = slides[index - 1]?.artifact;
  const nextNeighbor = slides[index + 1]?.artifact;
  const fit = content?.width && content.height && viewport.width && viewport.height
    ? Math.max(0.01, Math.min(1, (viewport.width - 16) / content.width, (viewport.height - 16) / content.height)) : 1;
  const scale = fit * zoom;

  useEffect(() => {
    if (!requested || !loading.content) return;
    setPrevious({slide: requested, position: index + 1, count: slides.length});
  }, [requested, loading.content, index, slides.length]);

  useEffect(() => {
    if (!requested || !loading.content) return;
    const timer = window.setTimeout(() => {
      if (previousNeighbor) cache.prefetch(previousNeighbor);
      if (nextNeighbor) cache.prefetch(nextNeighbor);
    }, 180);
    return () => window.clearTimeout(timer);
  }, [cache, requested, loading.content, previousNeighbor, nextNeighbor]);

  useEffect(() => {
    setZoom(1);
    stage.current?.scrollTo(0, 0);
  }, [displayedKey]);

  useEffect(() => {
    const node = stage.current;
    if (!node || typeof ResizeObserver === 'undefined') return;
    const measure = () => setViewport({width: node.clientWidth, height: node.clientHeight});
    const observer = new ResizeObserver(measure);
    observer.observe(node);
    measure();
    return () => observer.disconnect();
  }, [collapsed]);

  useEffect(() => {
    if (!docked || !window.visualViewport) return;
    const visualViewport = window.visualViewport;
    const measure = () => setKeyboardOpen(window.innerWidth <= 700 && window.innerHeight - visualViewport.height > 140);
    visualViewport.addEventListener('resize', measure);
    measure();
    return () => visualViewport.removeEventListener('resize', measure);
  }, [docked]);

  function move(step: number) {
    const next = slides[index + step];
    if (index >= 0 && next) setSelection(next.selection);
  }

  function chooseVersion(id: string) {
    const version = versionGroup?.versions.find(item => item.id === id);
    if (versionGroup && version?.artifacts[0]) {
      if (id === latest?.id) seenLatest.current.set(groupKey(versionGroup), id);
      setSelection(selectChatImage(versionGroup, version, version.artifacts[0]));
    }
  }

  const image = hasDisplayed && <img src={content.url} alt="聊天图片" draggable={false}
    style={content.width && content.height ? {width: content.width * scale, height: content.height * scale} : undefined}/>;

  const controls = <div className="ai-image-viewer-toolbar">
    {slides.length > 1 && <>
      <Button type="text" size="small" icon={<LeftOutlined/>} aria-label="上一张图片"
              disabled={index <= 0} onClick={() => move(-1)}/>
      <span className="ai-image-viewer-position" aria-live="polite">{displayed?.position ?? '–'} / {displayed?.count ?? slides.length}</span>
      <Button type="text" size="small" icon={<RightOutlined/>} aria-label="下一张图片"
              disabled={index < 0 || index >= slides.length - 1} onClick={() => move(1)}/>
    </>}
    <Tooltip title="缩小"><Button type="text" size="small" icon={<ZoomOutOutlined/>} aria-label="缩小"
                                disabled={!hasDisplayed || zoom <= 0.5} onClick={() => setZoom(Math.max(0.5, zoom - 0.25))}/></Tooltip>
    <Tooltip title="适应窗口"><Button type="text" size="small" aria-label="适应窗口" disabled={!hasDisplayed}
                                  onClick={() => setZoom(1)}>{Math.round(scale * 100)}%</Button></Tooltip>
    <Tooltip title="放大"><Button type="text" size="small" icon={<ZoomInOutlined/>} aria-label="放大"
                                disabled={!hasDisplayed || zoom >= 6} onClick={() => setZoom(Math.min(6, zoom + 0.25))}/></Tooltip>
    <Tooltip title="复制图片"><Button type="text" size="small" icon={<CopyOutlined/>} aria-label="复制图片"
                                  disabled={!hasDisplayed} loading={copying} onClick={() => content && void copyImage(content.blob)}/></Tooltip>
    {onUse && displayed?.slide.selection.source === 'generated' && !(docked && applied) &&
      <Button size="small" disabled={useDisabled || applied || !hasDisplayed}
              onClick={() => onUse(displayed.slide.artifact, displayed.slide.selection)}>
        {applied ? '已加入本轮' : selectedImage ? '替换本轮图片' : '用于下一轮提问'}
      </Button>}
  </div>;

  const viewer = <div ref={surface} tabIndex={-1} className="ai-chat-image-preview" onKeyDown={event => {
    if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return;
    if ((event.target as HTMLElement).closest('[role="combobox"]')) return;
    event.preventDefault();
    move(event.key === 'ArrowLeft' ? -1 : 1);
  }}>
    <div className="ai-chat-image-preview-stage">
      <div ref={stage} className="ai-image-viewer-viewport" data-zoomed={zoom > 1 || undefined}
        onTouchStart={event => {
          const point = event.touches[0];
          touch.current = zoom <= 1 && event.touches.length === 1 && point ? {x: point.clientX, y: point.clientY} : undefined;
        }}
        onTouchEnd={event => {
          const start = touch.current;
          const end = event.changedTouches[0];
          touch.current = undefined;
          if (start && end && !event.touches.length) {
            const delta = end.clientX - start.x;
            if (Math.abs(delta) >= 40 && Math.abs(delta) > Math.abs(end.clientY - start.y)) {
              moved.current = true;
              move(delta > 0 ? -1 : 1);
            }
          }
        }}
        onPointerDown={event => {
          moved.current = false;
          if (zoom <= 1 || event.pointerType === 'touch' || event.button !== 0) return;
          const node = event.currentTarget;
          drag.current = {x: event.clientX, y: event.clientY, left: node.scrollLeft, top: node.scrollTop};
          const target = (event.target as HTMLElement).closest('button') ?? node;
          target.setPointerCapture(event.pointerId);
        }}
        onPointerMove={event => {
          if (!drag.current) return;
          if (Math.hypot(event.clientX - drag.current.x, event.clientY - drag.current.y) > 4) moved.current = true;
          event.currentTarget.scrollLeft = drag.current.left + drag.current.x - event.clientX;
          event.currentTarget.scrollTop = drag.current.top + drag.current.y - event.clientY;
        }}
        onLostPointerCapture={() => { drag.current = undefined; }}>
        <div className="ai-image-viewer-canvas">
          {props.docked && hasDisplayed ?
            <button type="button" className="ai-history-image-trigger" aria-label="完整预览参考图片" aria-haspopup="dialog"
                    onClick={event => {
                      if (!event.detail || !moved.current) props.onFullPreview(displayed.slide.selection);
                    }}>{image}</button> : image}
        </div>
      </div>
      {(!loading.content || !requested) && <div className="ai-image-viewer-feedback" role="status">
        {!requested ? '此图片暂不可用。' : loading.failed ? '图片暂时无法读取。' : `正在打开第 ${index + 1} 张图…`}
        {loading.failed && <Button type="link" size="small" onClick={loading.retry}>重试</Button>}
      </div>}
    </div>
    {controls}
    {versionGroup && versionGroup.versions.length > 1 && <Flex gap={8} wrap align="center" className="ai-image-viewer-versions">
      <Select size="small" aria-label="图片版本" value={shownVersionId} onChange={chooseVersion}
        popupMatchSelectWidth={false} options={versionGroup.versions.map((version, position) => ({
          value: version.id, label: `第 ${position + 1} 版 / 共 ${versionGroup.versions.length} 版`
        }))}/>
      {latest && seenLatest.current.has(groupKey(versionGroup)) && latest.id !== seenLatest.current.get(groupKey(versionGroup)) &&
        latest.id !== shownVersionId &&
        <Button type="link" size="small" onClick={() => chooseVersion(latest.id)}>新版本已生成，查看</Button>}
    </Flex>}
  </div>;

  return props.docked ? <section className="ai-image-viewer-dock" aria-label="提问参考图片"
    data-expanded={expanded && !collapsed || undefined}>
    <div className="ai-image-viewer-dock-header">
      {collapsed && hasDisplayed && <img src={content.url} alt="聊天图片"/>}
      <strong>提问参考图</strong>
      {applied && hasDisplayed && <span className="ai-image-viewer-applied"><CheckOutlined aria-hidden/>已加入本轮</span>}
      <div className="ai-image-viewer-actions">
        {!collapsed && <Button type="text" size="small" aria-expanded={expanded}
          icon={expanded ? <VerticalAlignMiddleOutlined aria-hidden/> : <ColumnHeightOutlined aria-hidden/>}
          onClick={() => setExpanded(!expanded)}>
          {expanded ? '缩小预览' : '放大预览'}
        </Button>}
        <Button type="text" size="small" icon={<ExpandOutlined aria-hidden/>} aria-haspopup="dialog"
                disabled={!hasDisplayed} onClick={() => displayed && props.onFullPreview(displayed.slide.selection)}>
          完整预览
        </Button>
        <Button type="text" size="small" icon={collapsed ? <UpOutlined aria-hidden/> : <DownOutlined aria-hidden/>}
                aria-expanded={!collapsed} disabled={keyboardOpen} onClick={() => setFolded(!folded)}>
          {collapsed ? '展开' : '收起'}
        </Button>
      </div>
    </div>
    {!collapsed && viewer}
  </section> : <Modal title="图片预览" open={open} centered width="min(1440px, calc(100vw - 24px))"
    className="ai-image-viewer-modal" footer={null} onCancel={() => setOpen(false)} afterClose={props.onClose}
    afterOpenChange={visible => { if (visible) surface.current?.focus(); }}>
    {viewer}
  </Modal>;
}
