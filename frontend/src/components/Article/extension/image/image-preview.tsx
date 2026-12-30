import {i18nText} from '@/utils/i18n';
import {
  AimOutlined,
  CopyOutlined,
  LeftOutlined,
  RightOutlined,
  ZoomInOutlined,
  ZoomOutOutlined,
} from '@ant-design/icons';
import type {Editor} from '@tiptap/core';
import {Button, Modal} from 'antd';
import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import React, {useCallback, useContext, useEffect, useLayoutEffect, useRef, useState} from 'react';
import {ArticleAttachmentContext, useAttachmentUrl} from '../articleAttachmentMedia';
import styles from './image-preview.less';
import {useImageClipboard} from './useImageClipboard';

interface PreviewImage {
  src?: string;
  attachmentId?: string;
  alt: string;
  position: number;
}

interface ImagePreviewProps {
  editor: Editor;
  open: boolean;
  initialPosition?: number;
  onClose: () => void;
}

const MIN_SCALE = 0.1;
const MAX_SCALE = 5;
const SCALE_STEP = 0.1;
const LOADING_FEEDBACK_MS = 180;
const PRELOAD_DELAY_MS = 80;
const message = (key: string, number?: number) => i18nText('app.article.image.imagepreview.' + key, {number});

type DecodedImage = { src: string; width: number; height: number };
type SlideResult = DecodedImage | 'error';

interface GallerySelection {
  requested: number;
  displayed?: DecodedImage & { index: number };
  failed: boolean;
  attempts: Record<number, number>;
}

function collectImages(editor: Editor): PreviewImage[] {
  const images: PreviewImage[] = [];
  editor.state.doc.descendants((node, position) => {
    if (node.type.name !== 'image' || (!node.attrs.src && !node.attrs.attachmentId)) return;
    images.push({
      src: node.attrs.src,
      attachmentId: node.attrs.attachmentId,
      alt: node.attrs.alt ?? '',
      position,
    });
  });
  return images;
}

function normalizeScale(value: number) {
  return Math.min(MAX_SCALE, Math.max(MIN_SCALE, value));
}

function offsetIndex(index: number, step: number, length: number) {
  return (index + step + length) % length;
}

interface ImageSlideProps {
  image: PreviewImage;
  index: number;
  attempt: number;
  requested: boolean;
  visible: boolean;
  width?: number;
  height?: number;
  onResult: (index: number, attempt: number, result: SlideResult) => void;
}

function ImageSlide({image, index, attempt, requested, visible, width, height, onResult}: ImageSlideProps) {
  const media = useContext(ArticleAttachmentContext);
  const attachment = useAttachmentUrl(media?.imageSources && media.load, image.attachmentId, media?.imageSources,
    requested ? 'preview' : 'preload');
  const src = image.attachmentId ? attachment.url : image.src;
  const ref = useRef<HTMLImageElement>(null);
  const [decoded, setDecoded] = useState<{ src: string; result: SlideResult }>();

  useEffect(() => {
    const element = ref.current;
    if (!src || !element) return;
    let current = true;
    void element.decode().then(() => {
      if (current) {
        attachment.measured(element);
        setDecoded({src, result: {src, width: element.naturalWidth, height: element.naturalHeight}});
      }
    }, () => {
      if (current) {
        attachment.invalidate(src);
        setDecoded({src, result: 'error'});
      }
    });
    return () => {
      current = false;
    };
  }, [src, attachment.invalidate, attachment.measured]);

  useEffect(() => {
    if (!requested) return;
    if (!src && !attachment.loading) onResult(index, attempt, 'error');
    if (src && decoded?.src === src) onResult(index, attempt, decoded.result);
  }, [attachment.loading, attempt, decoded, index, onResult, requested, src]);

  if (!src) return null;
  return <img ref={ref} src={src} alt={image.alt} draggable={false}
              aria-hidden={visible ? undefined : true}
              fetchPriority={requested ? 'high' : 'low'}
              className={styles.previewImage}
              style={visible ? {width, height} : {display: 'none'}}/>;
}

export function ImagePreview({
  editor,
  open,
  initialPosition,
  onClose,
}: ImagePreviewProps) {
  const imageScope = useContext(ArticleAttachmentContext)?.imageSources?.scope;
  return <Modal
    open={open}
    onCancel={onClose}
    footer={null}
    width="100vw"
    centered
    style={{maxWidth: '100vw'}}
    styles={{
      container: {
        height: '100vh',
        padding: '14px 16px 10px',
        boxSizing: 'border-box',
        background: 'rgba(18, 18, 18, 0.9)',
        backdropFilter: 'blur(12px)',
        borderRadius: 0,
        boxShadow: 'none',
      },
      body: {
        display: 'flex',
        height: '100%',
        flexDirection: 'column',
        overflow: 'hidden',
        background: 'transparent',
      },
      mask: {background: 'rgba(0, 0, 0, 0.38)'},
    }}
    classNames={{close: styles.closeButton}}
  >
    {open &&
      <ImagePreviewGallery key={imageScope} editor={editor} initialPosition={initialPosition} onClose={onClose}/>}
  </Modal>;
}

function ImagePreviewGallery({editor, initialPosition, onClose}: Omit<ImagePreviewProps, 'open'>) {
  const {copying, copyImage} = useImageClipboard();
  const [images] = useState(() => collectImages(editor));
  const [selection, setSelection] = useState<GallerySelection>(() => ({
    requested: Math.max(0, images.findIndex(image => image.position === initialPosition)),
    failed: false,
    attempts: {},
  }));
  const {requested, displayed, failed, attempts} = selection;
  const [scale, setScale] = useState(1);
  const [fitScale, setFitScale] = useState(1);
  const [loadingHint, setLoadingHint] = useState<GallerySelection>();
  const [preloadAround, setPreloadAround] = useState<number>();
  const [dragging, setDragging] = useState(false);
  const viewportRef = useRef<HTMLDivElement>(null);
  const panRef = useRef<
    | {
        pointerId: number;
        x: number;
        y: number;
        left: number;
        top: number;
      }
    | undefined
  >(undefined);
  const activeImage = displayed && images[displayed.index];
  const activeSrc = displayed?.src;
  const slides = new Set([requested]);
  if (displayed) slides.add(displayed.index);
  if (displayed?.index === requested && preloadAround === requested && images.length > 1) {
    slides.add(offsetIndex(requested, -1, images.length));
    slides.add(offsetIndex(requested, 1, images.length));
  }

  useEffect(() => {
    if (failed || displayed?.index === requested || !images.length) return;
    const timer = window.setTimeout(() => setLoadingHint(selection), LOADING_FEEDBACK_MS);
    return () => window.clearTimeout(timer);
  }, [displayed, failed, images.length, requested, selection]);

  useEffect(() => {
    if (displayed?.index !== requested || images.length <= 1) return;
    const timer = window.setTimeout(() => setPreloadAround(requested), PRELOAD_DELAY_MS);
    return () => window.clearTimeout(timer);
  }, [displayed, images.length, requested]);

  const onSlideResult = useCallback((index: number, attempt: number, result: SlideResult) => {
    setSelection(current => {
      if (current.requested !== index || (current.attempts[index] ?? 0) !== attempt
        || current.displayed?.index === index || current.failed) return current;
      return result === 'error' ? {...current, failed: true}
        : {...current, displayed: {...result, index}};
    });
  }, []);

  useLayoutEffect(() => {
    const viewport = viewportRef.current;
    if (!viewport || !displayed) return;
    const fit = () => {
      if (!viewport.clientWidth || !viewport.clientHeight) return false;
      const nextScale = Math.max(0.01, Math.min(
        1, (viewport.clientWidth - 40) / displayed.width, (viewport.clientHeight - 40) / displayed.height,
      ));
      setFitScale(nextScale);
      setScale(nextScale);
      viewport.scrollTo(0, 0);
      return true;
    };
    if (fit()) return;
    const observer = new ResizeObserver(() => {
      if (fit()) observer.disconnect();
    });
    observer.observe(viewport);
    return () => observer.disconnect();
  }, [displayed]);

  const changeScale = (delta: number) => {
    setScale((current) => normalizeScale(current + delta));
  };

  const turnPage = useCallback((step: number) => {
    setSelection(current => ({
      ...current,
      failed: false,
      requested: offsetIndex(current.requested, step, images.length)
    }));
  }, [images.length]);

  useEffect(() => {
    if (images.length <= 1) return;
    const handleKeyDown = (event: KeyboardEvent) => {
      if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return;
      event.preventDefault();
      turnPage(event.key === 'ArrowLeft' ? -1 : 1);
    };
    window.addEventListener('keydown', handleKeyDown);
    return () => window.removeEventListener('keydown', handleKeyDown);
  }, [images.length, turnPage]);

  const retry = () => setSelection(current => ({
    ...current,
    failed: false,
    attempts: {...current.attempts, [current.requested]: (current.attempts[current.requested] ?? 0) + 1},
  }));

  const startPan = (event: React.PointerEvent<HTMLDivElement>) => {
    if (event.button !== 0 || !viewportRef.current) return;
    event.preventDefault();
    panRef.current = {
      pointerId: event.pointerId,
      x: event.clientX,
      y: event.clientY,
      left: viewportRef.current.scrollLeft,
      top: viewportRef.current.scrollTop,
    };
    event.currentTarget.setPointerCapture(event.pointerId);
    setDragging(true);
  };

  const movePan = (event: React.PointerEvent<HTMLDivElement>) => {
    const pan = panRef.current;
    if (!pan || pan.pointerId !== event.pointerId || !viewportRef.current)
      return;
    viewportRef.current.scrollLeft = pan.left - (event.clientX - pan.x);
    viewportRef.current.scrollTop = pan.top - (event.clientY - pan.y);
  };

  const stopPan = (event: React.PointerEvent<HTMLDivElement>) => {
    if (panRef.current?.pointerId !== event.pointerId) return;
    panRef.current = undefined;
    setDragging(false);
  };

  const locateImage = () => {
    if (!activeImage) return;
    const nodeDom = editor.view.nodeDOM(activeImage.position);
    const element =
      nodeDom instanceof HTMLElement ? nodeDom : nodeDom?.parentElement;
    onClose();
    window.setTimeout(() => {
      element?.scrollIntoView({ behavior: 'smooth', block: 'center' });
      element?.animate?.(
        [
          { boxShadow: '0 0 0 3px rgba(22, 119, 255, 0.9)' },
          { boxShadow: '0 0 0 3px rgba(22, 119, 255, 0)' },
        ],
        { duration: 1200 },
      );
    }, 150);
  };

  return (
    <>
      <div className={styles.stage}>
        <div
          ref={viewportRef}
          className={`${styles.viewport} ${dragging ? styles.dragging : ''}`}
          onPointerDown={startPan}
          onPointerMove={movePan}
          onPointerUp={stopPan}
          onPointerCancel={stopPan}
          onWheel={(event) => {
            event.preventDefault();
            if (displayed) changeScale(event.deltaY < 0 ? SCALE_STEP : -SCALE_STEP);
          }}
        >
          <div className={styles.canvas}>
            {[...slides].map(index => images[index] && <ImageSlide key={`${index}:${attempts[index] ?? 0}`}
                                                                   image={images[index]} index={index}
                                                                   attempt={attempts[index] ?? 0}
                                                                   visible={index === displayed?.index}
                                                                   requested={index === requested}
                                                                   width={(displayed?.width ?? 0) * scale || undefined}
                                                                   height={(displayed?.height ?? 0) * scale || undefined}
                                                                   onResult={onSlideResult}/>)}
          </div>
        </div>
        {(failed || loadingHint === selection) && <div className={styles.feedback}>
          <span role="status">{message(failed ? 'loadFailed' : 'loading', requested + 1)}</span>
          {failed && <Button type="text" size="small" onClick={retry}>{message('retry')}</Button>}
        </div>}
      </div>

      <div className={styles.toolbar}>
        <ArticleTooltip title={i18nText("app.article.image.imagepreview.fd0a862b")}>
          <Button
            type="text"
            icon={<LeftOutlined />}
            aria-label={i18nText("app.article.image.imagepreview.fd0a862b")}
            disabled={images.length <= 1}
            onClick={() => turnPage(-1)}
          />
        </ArticleTooltip>
        <span className={styles.counter}>
          {`${displayed ? displayed.index + 1 : '–'} / ${images.length}`}
        </span>
        <ArticleTooltip title={i18nText("app.article.image.imagepreview.a4eef18f")}>
          <Button
            type="text"
            icon={<RightOutlined />}
            aria-label={i18nText("app.article.image.imagepreview.a4eef18f")}
            disabled={images.length <= 1}
            onClick={() => turnPage(1)}
          />
        </ArticleTooltip>
        <span className={styles.divider} />
        <ArticleTooltip title={i18nText("app.article.image.imagepreview.21216d85")}>
          <Button
            type="text"
            icon={<ZoomOutOutlined />}
            disabled={!displayed || scale <= MIN_SCALE}
            onClick={() => changeScale(-SCALE_STEP)}
          />
        </ArticleTooltip>
        <ArticleTooltip title={i18nText("app.article.image.imagepreview.0ac68cec")}>
          <Button type="text" disabled={!displayed} onClick={() => setScale(fitScale)}>
            {Math.round(scale * 100)}%
          </Button>
        </ArticleTooltip>
        <ArticleTooltip title={i18nText("app.article.image.imagepreview.3f7c93c4")}>
          <Button
            type="text"
            icon={<ZoomInOutlined />}
            disabled={!displayed || scale >= MAX_SCALE}
            onClick={() => changeScale(SCALE_STEP)}
          />
        </ArticleTooltip>
        <span className={styles.divider} />
        <ArticleTooltip title={i18nText("app.article.image.imagepreview.539ae68a")}>
          <Button
            type="text"
            icon={<CopyOutlined />}
            disabled={!activeSrc}
            loading={copying}
            onClick={() => activeSrc && void copyImage(activeSrc)}
          />
        </ArticleTooltip>
        <ArticleTooltip title={i18nText("app.article.image.imagepreview.2bcaf666")}>
          <Button type="text" icon={<AimOutlined/>} disabled={!displayed}
                  aria-label={i18nText("app.article.image.imagepreview.2bcaf666")}
                  onClick={locateImage}>
            {i18nText("app.article.image.imagepreview.6825f70e")}
          </Button>
        </ArticleTooltip>
      </div>
    </>
  );
}
