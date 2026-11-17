import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {i18nText} from '@/utils/i18n';
import type {ReactNodeViewProps} from '@tiptap/react';
import {NodeViewWrapper} from '@tiptap/react';
import {DownloadIcon, EditIcon, ExternalLinkIcon, TrashIcon} from 'lucide-react';
import {type PointerEvent as ReactPointerEvent, useContext, useEffect, useRef, useState} from 'react';
import {useArticleNodeEditable} from '../articleEditorMode';
import {
  ArticleAttachmentContext,
  downloadAttachmentUrl,
  downloadRemoteMedia,
  mediaSourceUrl,
  useAttachmentUrl,
} from '../articleAttachmentMedia';
import {Button} from '@/components/ui/button';
import {resolveVideoSource, VideoPlayer} from '@/components/Video';
import {DEFAULT_VIDEO_ATTRIBUTES, type VideoAttributes, VideoInputDialog,} from './video-input-dialog';
import {calculateVideoWidthPercent, type VideoResizeSide,} from './video-resize';

const VIDEO_RESIZE_HANDLES = [
  {
    corner: 'top-left',
    side: 'left',
    label: i18nText("app.article.video.videoview.4273898e"),
    className: '-top-2 -left-2 cursor-nwse-resize',
  },
  {
    corner: 'top-right',
    side: 'right',
    label: i18nText("app.article.video.videoview.8c50b675"),
    className: '-top-2 -right-2 cursor-nesw-resize',
  },
  {
    corner: 'bottom-left',
    side: 'left',
    label: i18nText("app.article.video.videoview.206c6cb0"),
    className: '-bottom-2 -left-2 cursor-nesw-resize',
  },
  {
    corner: 'bottom-right',
    side: 'right',
    label: i18nText("app.article.video.videoview.b2b00143"),
    className: '-right-2 -bottom-2 cursor-nwse-resize',
  },
] as const satisfies readonly {
  corner: string;
  side: VideoResizeSide;
  label: string;
  className: string;
}[];

interface VideoResizeState {
  pointerId: number;
  startX: number;
  startWidth: number;
  containerWidth: number;
  side: VideoResizeSide;
  widthPercent: number;
}

export function VideoView({
                            editor,
  node,
  updateAttributes,
  deleteNode,
}: ReactNodeViewProps) {
  const editable = useArticleNodeEditable(editor);
  const [isDialogOpen, setIsDialogOpen] = useState(false);
  const [resizingWidthPercent, setResizingWidthPercent] = useState<number>();
  const resizeStateRef = useRef<VideoResizeState | undefined>(undefined);
  const attributes = node.attrs as VideoAttributes;
  const id = node.attrs.attachmentId as string | undefined;
  const attachment = useAttachmentUrl(useContext(ArticleAttachmentContext)?.load, id);
  const remoteSource = id ? undefined : mediaSourceUrl(attributes.src);
  const originalUrl = attachment.url ?? remoteSource?.href;
  const remoteFile = remoteSource && (remoteSource.protocol === 'blob:' || resolveVideoSource(remoteSource.href).provider === 'file')
    ? remoteSource : undefined;
  useEffect(() => {
    if (editable) return;
    setIsDialogOpen(false);
    resizeStateRef.current = undefined;
    setResizingWidthPercent(undefined);
  }, [editable]);
  const parsedWidthPercent = Number(attributes.widthPercent);
  const widthPercent = Number.isFinite(parsedWidthPercent)
    ? Math.min(100, Math.max(1, parsedWidthPercent))
    : DEFAULT_VIDEO_ATTRIBUTES.widthPercent;
  const displayedWidthPercent = resizingWidthPercent ?? widthPercent;

  const startResize = (
    event: ReactPointerEvent<HTMLButtonElement>,
    side: VideoResizeSide,
  ) => {
    if (!editable) return;
    event.preventDefault();
    event.stopPropagation();

    const wrapper = event.currentTarget.closest<HTMLElement>(
      '[data-node-view-wrapper]',
    );
    const containerWidth =
      wrapper?.parentElement?.getBoundingClientRect().width ?? 0;
    const startWidth = wrapper?.getBoundingClientRect().width ?? 0;
    if (!wrapper || containerWidth <= 0 || startWidth <= 0) return;

    resizeStateRef.current = {
      pointerId: event.pointerId,
      startX: event.clientX,
      startWidth,
      containerWidth,
      side,
      widthPercent,
    };
    setResizingWidthPercent(widthPercent);
    event.currentTarget.setPointerCapture(event.pointerId);
  };

  const resize = (event: ReactPointerEvent<HTMLButtonElement>) => {
    const resizeState = resizeStateRef.current;
    if (!resizeState || resizeState.pointerId !== event.pointerId) return;

    const nextWidthPercent = calculateVideoWidthPercent({
      startWidth: resizeState.startWidth,
      containerWidth: resizeState.containerWidth,
      deltaX: event.clientX - resizeState.startX,
      side: resizeState.side,
    });
    resizeState.widthPercent = nextWidthPercent;
    setResizingWidthPercent(nextWidthPercent);
  };

  const commitResize = (event: ReactPointerEvent<HTMLButtonElement>) => {
    const resizeState = resizeStateRef.current;
    if (!resizeState || resizeState.pointerId !== event.pointerId) return;

    resizeStateRef.current = undefined;
    if (editable && editor?.isEditable !== false) updateAttributes({widthPercent: resizeState.widthPercent});
    setResizingWidthPercent(undefined);
  };

  const cancelResize = (event: ReactPointerEvent<HTMLButtonElement>) => {
    if (resizeStateRef.current?.pointerId !== event.pointerId) return;

    resizeStateRef.current = undefined;
    setResizingWidthPercent(undefined);
  };

  const downloadVideo = () => {
    if (attachment.url) downloadAttachmentUrl(attachment.url, attachment.name);
    else if (remoteFile) void downloadRemoteMedia(remoteFile, 'video.mp4');
  };

  return (
    <NodeViewWrapper
      className="group relative my-3 not-prose"
      data-article-attachment={id}
      style={{width: `${displayedWidthPercent}%`}}
      onDoubleClick={() => {
        if (editable) setIsDialogOpen(true);
      }}
    >
      {id ? (attachment.url ? <ArticleTooltip title={attributes.title}>
        <video src={attachment.url} className="block w-full bg-black object-contain"
               style={{
                 aspectRatio: attributes.aspectRatio,
                 pointerEvents: resizingWidthPercent === undefined ? undefined : 'none'
               }}
               aria-label={attributes.title} poster={attributes.poster || undefined} controls={attributes.controls}
               autoPlay={attributes.autoplay} muted={attributes.muted} loop={attributes.loop}
               playsInline={attributes.playsInline}
               preload={attributes.preload} onDoubleClick={event => {
          if (!editable) return;
          event.preventDefault();
          event.stopPropagation();
          setIsDialogOpen(true);
        }}/>
      </ArticleTooltip> : <span>{attachment.loading ? '正在读取附件…' : '附件当前不可读'}</span>) : <VideoPlayer
        src={attributes.src}
        className={
          resizingWidthPercent === undefined
            ? undefined
            : 'pointer-events-none select-none'
        }
        title={attributes.title}
        poster={attributes.poster || undefined}
        controls={attributes.controls}
        autoPlay={attributes.autoplay}
        muted={attributes.muted}
        loop={attributes.loop}
        playsInline={attributes.playsInline}
        preload={attributes.preload}
        aspectRatio={attributes.aspectRatio}
        bilibiliOptions={{
          danmaku: attributes.bilibiliDanmaku,
          page: attributes.bilibiliPage ?? undefined,
          startTime: attributes.bilibiliStartTime ?? undefined,
          showPoster: attributes.bilibiliShowPoster,
        }}
      />}

      {editable &&
        VIDEO_RESIZE_HANDLES.map((handle) => (
          <ArticleTooltip key={handle.corner} label={handle.label}>
            <button
              type="button"
              data-video-resize-handle={handle.corner}
              contentEditable={false}
              className={`absolute z-20 size-4 touch-none ${handle.className}`}
              onPointerDown={(event) => startResize(event, handle.side)}
              onPointerMove={resize}
              onPointerUp={commitResize}
              onPointerCancel={cancelResize}
            />
          </ArticleTooltip>
        ))}

      {(editable || id || originalUrl) && (
        <div
          className="pointer-events-auto absolute top-1 right-5 z-10 flex gap-1"
          contentEditable={false}
          onMouseDown={(event) => event.stopPropagation()}
        >
          {editable && <ArticleTooltip label={i18nText("app.article.video.videoview.55e4160d")}>
            <Button
              type="button"
              variant="secondary"
              size="icon"
              className="size-7 cursor-pointer opacity-40 hover:opacity-100"
              onClick={() => setIsDialogOpen(true)}
            >
              <EditIcon className="size-4" strokeWidth={3}/>
            </Button>
          </ArticleTooltip>}
          {editable && <ArticleTooltip label={i18nText("app.article.video.videoview.fceb4604")}>
            <Button
              type="button"
              variant="secondary"
              size="icon"
              className="size-7 cursor-pointer opacity-40 hover:opacity-100"
              onClick={() => {
                if (editable && editor?.isEditable !== false) deleteNode();
              }}
            >
              <TrashIcon className="size-4" strokeWidth={3}/>
            </Button>
          </ArticleTooltip>}
          {(id || originalUrl) && <ArticleTooltip label={i18nText("app.article.video.videoview.36604867")} wrapTrigger>
            <Button
              type="button"
              variant="secondary"
              size="icon"
              className="size-7 cursor-pointer opacity-40 hover:opacity-100"
              disabled={!originalUrl}
              onClick={event => {
                event.stopPropagation();
                if (originalUrl) window.open(originalUrl, '_blank', 'noopener,noreferrer');
              }}
            >
              <ExternalLinkIcon className="size-4" strokeWidth={3}/>
            </Button>
          </ArticleTooltip>}
          {(id || remoteFile) && <ArticleTooltip
            label={i18nText(id ? 'app.article.video.videoview.downloadAttachment' : 'app.article.video.videoview.downloadVideo')}
            wrapTrigger
          >
            <Button
              type="button"
              variant="secondary"
              size="icon"
              className="size-7 cursor-pointer opacity-40 hover:opacity-100"
              disabled={!(attachment.url || remoteFile)}
              onClick={event => {
                event.stopPropagation();
                downloadVideo();
              }}
            >
              <DownloadIcon className="size-4" strokeWidth={3}/>
            </Button>
          </ArticleTooltip>}
        </div>
      )}

      <VideoInputDialog
        value={attributes}
        isOpen={editable && isDialogOpen}
        attachmentLabel={id ? attachment.name || '文章附件' : undefined}
        onOpenChange={setIsDialogOpen}
        onSubmit={(nextAttributes) => {
          if (editable && editor?.isEditable !== false) updateAttributes(nextAttributes);
          setIsDialogOpen(false);
        }}
      />
    </NodeViewWrapper>
  );
}
