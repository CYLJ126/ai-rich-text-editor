import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {i18nText} from '@/utils/i18n';
import type {ReactNodeViewProps} from '@tiptap/react';
import {NodeViewWrapper} from '@tiptap/react';
import {type PointerEvent as ReactPointerEvent, useContext, useEffect, useMemo, useRef, useState,} from 'react';
import {useEditorStore} from '@/components/Article/stores/editorStore';
import {ArticleAttachmentContext} from '../articleAttachmentMedia';
import {imagePlaceholder, useArticleImage} from './useArticleImage';
import {ImageActions} from './image-actions';
import {imageAlignmentMargins, isImageAlignment} from './image-alignment';
import {type ImageAttributes, ImageInputDialog} from './image-input-dialog';
import {ImagePreview} from './image-preview';
import {calculateImageDimensions, type ImageResizeSide} from './image-resize';

const IMAGE_RESIZE_HANDLES = [
  {
    corner: 'top-left',
    side: 'left',
    label: i18nText("app.article.image.imageview.fe15423f"),
    className: '-top-[5px] -left-2 cursor-nwse-resize',
  },
  {
    corner: 'top-right',
    side: 'right',
    label: i18nText("app.article.image.imageview.e8bd64ae"),
    className: '-top-[5px] -right-2 cursor-nesw-resize',
  },
  {
    corner: 'bottom-left',
    side: 'left',
    label: i18nText("app.article.image.imageview.0c3aba3a"),
    className: '-bottom-2 -left-2 cursor-nesw-resize',
  },
  {
    corner: 'bottom-right',
    side: 'right',
    label: i18nText("app.article.image.imageview.499b5749"),
    className: '-right-2 -bottom-2 cursor-nwse-resize',
  },
] as const satisfies readonly {
  corner: string;
  side: ImageResizeSide;
  label: string;
  className: string;
}[];

interface ImageDimensions {
  width: number;
  height: number;
}

interface ImageResizeState extends ImageDimensions {
  pointerId: number;
  startX: number;
  containerWidth: number;
  side: ImageResizeSide;
  nextDimensions: ImageDimensions;
}

function getPositiveDimension(value: unknown) {
  const dimension = Number(value);
  return Number.isFinite(dimension) && dimension > 0 ? dimension : undefined;
}

export function ImageView({
  editor,
  getPos,
  node,
  updateAttributes,
                            deleteNode,
}: ReactNodeViewProps) {
  const operationMode = useEditorStore((state) => state.operationMode);
  const media = useContext(ArticleAttachmentContext);
  const canEdit = media?.editable ?? operationMode === 'edit';
  const [isDialogOpen, setIsDialogOpen] = useState(false);
  const [isPreviewOpen, setIsPreviewOpen] = useState(false);
  const [previewPosition, setPreviewPosition] = useState<number>();
  const [resizingDimensions, setResizingDimensions] =
    useState<ImageDimensions>();
  const resizeStateRef = useRef<ImageResizeState | undefined>(undefined);
  const previewTimerRef = useRef<number | undefined>(undefined);
  const attributes = node.attrs as ImageAttributes & { attachmentId?: string | null };
  const attachmentId = attributes.attachmentId;
  const attachment = useArticleImage(attachmentId);
  const src = attachmentId ? attachment.url : attributes.src;
  const address = attachmentId ? media?.address?.(attachmentId) : undefined;
  const dialogValue = useMemo(() => ({...attributes, src: address ?? attributes.src}), [attributes, address]);
  const width = getPositiveDimension(attributes.width);
  const height = getPositiveDimension(attributes.height);
  const displayedWidth = resizingDimensions?.width ?? width;
  const displayedHeight = resizingDimensions?.height ?? height;
  const aspectRatio = displayedWidth !== undefined && displayedHeight !== undefined
    ? `${displayedWidth} / ${displayedHeight}` : undefined;
  const placeholder = !!attachmentId && !src;
  const reserved = imagePlaceholder(displayedWidth, displayedHeight, attachment.size);
  const alignment = isImageAlignment(node.attrs.alignment) ? node.attrs.alignment : 'left';

  useEffect(
    () => () => {
      if (previewTimerRef.current) window.clearTimeout(previewTimerRef.current);
    },
    [],
  );

  useEffect(() => {
    if (!canEdit) setIsDialogOpen(false);
  }, [canEdit]);

  const openPreview = () => {
    const position = getPos();
    if (typeof position !== 'number') return;
    setPreviewPosition(position);
    setIsPreviewOpen(true);
  };

  const handleImageClick = () => {
    if (previewTimerRef.current) window.clearTimeout(previewTimerRef.current);
    previewTimerRef.current = window.setTimeout(() => {
      previewTimerRef.current = undefined;
      openPreview();
    }, 220);
  };

  const handleImageDoubleClick = () => {
    if (previewTimerRef.current) window.clearTimeout(previewTimerRef.current);
    if (canEdit && editor.isEditable) {
      setIsDialogOpen(true);
    } else {
      openPreview();
    }
  };

  const startResize = (
    event: ReactPointerEvent<HTMLButtonElement>,
    side: ImageResizeSide,
  ) => {
    event.preventDefault();
    event.stopPropagation();

    const wrapper = event.currentTarget.closest<HTMLElement>(
      '[data-node-view-wrapper]',
    );
    const image = wrapper?.querySelector<HTMLImageElement>('img');
    const imageBounds = image?.getBoundingClientRect();
    const containerWidth =
      wrapper?.parentElement?.getBoundingClientRect().width ?? 0;
    if (
      !wrapper ||
      !imageBounds ||
      imageBounds.width <= 0 ||
      imageBounds.height <= 0 ||
      containerWidth <= 0
    ) {
      return;
    }

    const dimensions = {
      width: imageBounds.width,
      height: imageBounds.height,
    };
    resizeStateRef.current = {
      ...dimensions,
      pointerId: event.pointerId,
      startX: event.clientX,
      containerWidth,
      side,
      nextDimensions: dimensions,
    };
    setResizingDimensions(dimensions);
    event.currentTarget.setPointerCapture(event.pointerId);
  };

  const resize = (event: ReactPointerEvent<HTMLButtonElement>) => {
    const resizeState = resizeStateRef.current;
    if (!resizeState || resizeState.pointerId !== event.pointerId) return;

    const nextDimensions = calculateImageDimensions({
      startWidth: resizeState.width,
      startHeight: resizeState.height,
      containerWidth: resizeState.containerWidth,
      deltaX: event.clientX - resizeState.startX,
      side: resizeState.side,
    });
    resizeState.nextDimensions = nextDimensions;
    setResizingDimensions(nextDimensions);
  };

  const commitResize = (event: ReactPointerEvent<HTMLButtonElement>) => {
    const resizeState = resizeStateRef.current;
    if (!resizeState || resizeState.pointerId !== event.pointerId) return;

    resizeStateRef.current = undefined;
    if (editor.isEditable) updateAttributes(resizeState.nextDimensions);
    setResizingDimensions(undefined);
  };

  const cancelResize = (event: ReactPointerEvent<HTMLButtonElement>) => {
    if (resizeStateRef.current?.pointerId !== event.pointerId) return;

    resizeStateRef.current = undefined;
    setResizingDimensions(undefined);
  };

  return (
    <NodeViewWrapper
      data-article-attachment={attachmentId ?? undefined}
      className="group/image relative my-3 block w-fit max-w-full not-prose"
      tabIndex={canEdit && src ? 0 : undefined}
      style={{
        ...imageAlignmentMargins(alignment),
        width: placeholder ? reserved.width : displayedWidth ?? 'fit-content',
        maxWidth: '100%',
      }}
    >
      {canEdit && src && <ImageActions
        src={src}
        alignment={alignment}
        onAlign={(value) => {
          if (editor.isEditable) updateAttributes({alignment: value});
        }}
        onPreview={openPreview}
        onEdit={() => {
          if (editor.isEditable) setIsDialogOpen(true);
        }}
        onDelete={() => {
          if (editor.isEditable) deleteNode();
        }}
      />}

      <div ref={attachment.ref} className="relative"
           style={{aspectRatio: aspectRatio ?? (placeholder ? reserved.aspectRatio : undefined)}}>
        {src ? <ArticleTooltip title={attributes.title ?? undefined}>
          <img
            src={src}
            decoding="async"
            loading={attachmentId ? undefined : 'lazy'}
            onLoad={event => attachment.measured(event.currentTarget)}
            onError={event => attachment.invalidate(event.currentTarget.src)}
            alt={attributes.alt ?? (attachmentId ? '文章附件' : '')}
            width={width}
            height={height}
            draggable={false}
            className={`tiptap-img block max-w-full cursor-zoom-in rounded-md shadow-[4px_5px_10px_rgba(0,0,0,0.22)] ${
              resizingDimensions === undefined
                ? ''
                : 'pointer-events-none select-none'
            }`}
            style={{
              width: displayedWidth === undefined ? undefined : '100%',
              height: aspectRatio ? '100%' : (displayedHeight ?? 'auto'),
            }}
            onClick={handleImageClick}
            onDoubleClick={handleImageDoubleClick}
          />
        </ArticleTooltip> : attachmentId && <span className="absolute inset-0 grid place-items-center rounded-md bg-black/5">
          {attachment.outside ? null : attachment.loading ? '正在读取附件…' : <span>附件当前不可读
            {attachment.retry && <button type="button" className="ml-2 underline" onClick={attachment.retry}>
              {i18nText('app.article.image.imagepreview.retry')}
            </button>}
          </span>}
        </span>}

        {canEdit && src &&
          IMAGE_RESIZE_HANDLES.map((handle) => (
            <ArticleTooltip key={handle.corner} label={handle.label}>
              <button
                type="button"
                data-image-resize-handle={handle.corner}
                contentEditable={false}
                className={`absolute z-20 size-4 touch-none ${handle.className}`}
                onPointerDown={(event) => startResize(event, handle.side)}
                onPointerMove={resize}
                onPointerUp={commitResize}
                onPointerCancel={cancelResize}
              />
            </ArticleTooltip>
          ))}
      </div>

      <ImageInputDialog
        value={dialogValue}
        isOpen={isDialogOpen && canEdit}
        attachmentAddress={address}
        httpsOnly={!!media}
        onOpenChange={setIsDialogOpen}
        onSubmit={(nextAttributes) => {
          if (editor.isEditable) {
            updateAttributes(attachmentId && nextAttributes.src ? {
              ...nextAttributes,
              attachmentId: null
            } : nextAttributes);
          }
          setIsDialogOpen(false);
        }}
      />
      <ImagePreview
        editor={editor}
        open={isPreviewOpen}
        initialPosition={previewPosition}
        onClose={() => setIsPreviewOpen(false)}
      />
    </NodeViewWrapper>
  );
}
