import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {i18nText} from '@/utils/i18n';
import type {ReactNodeViewProps} from '@tiptap/react';
import {NodeViewWrapper} from '@tiptap/react';
import {DownloadIcon, EditIcon, TrashIcon} from 'lucide-react';
import {type AudioHTMLAttributes, useContext, useEffect, useState} from 'react';
import {useArticleNodeEditable} from '../articleEditorMode';
import {
  ArticleAttachmentContext,
  downloadAttachmentUrl,
  downloadRemoteMedia,
  mediaSourceUrl,
  useAttachmentUrl,
} from '../articleAttachmentMedia';
import {Button} from '@/components/ui/button';
import {type AudioAttributes, AudioInputDialog} from './audio-input-dialog';

export function AudioView({
                            editor,
  node,
  updateAttributes,
  deleteNode,
}: ReactNodeViewProps) {
  const editable = useArticleNodeEditable(editor);
  const [isDialogOpen, setIsDialogOpen] = useState(false);
  const attributes = node.attrs as AudioAttributes;
  const id = node.attrs.attachmentId as string | undefined;
  const attachment = useAttachmentUrl(useContext(ArticleAttachmentContext)?.load, id);
  const remoteSource = id ? undefined : mediaSourceUrl(attributes.src);
  useEffect(() => {
    if (!editable) setIsDialogOpen(false);
  }, [editable]);
  const remotePlaybackAttributes: AudioHTMLAttributes<HTMLAudioElement> & {
    disableRemotePlayback: boolean;
  } = {
    disableRemotePlayback: attributes.disableremoteplayback,
  };

  const downloadAudio = () => {
    if (id) {
      if (attachment.url) downloadAttachmentUrl(attachment.url, attachment.name);
    } else if (remoteSource) {
      void downloadRemoteMedia(remoteSource, 'audio.mp3', attributes.crossorigin === 'use-credentials' ? 'include' : 'same-origin');
    }
  };

  return (
    <NodeViewWrapper className="group relative my-3 w-full" data-article-attachment={id}>
      {id && !attachment.url ? <span>{attachment.loading ? '正在读取附件…' : '附件当前不可读'}</span> : <audio
        {...remotePlaybackAttributes}
        className="block w-full max-w-4xl"
        src={id ? attachment.url : attributes.src}
        controls
        autoPlay={attributes.autoplay}
        loop={attributes.loop}
        muted={attributes.muted}
        preload={attributes.preload ?? undefined}
        controlsList={attributes.controlslist}
        crossOrigin={id ? undefined : attributes.crossorigin || undefined}
        onDoubleClick={() => {
          if (editable) setIsDialogOpen(true);
        }}
      />}

      <div
        className="pointer-events-auto absolute top-1 right-1 z-10 flex gap-1"
        contentEditable={false}
        onMouseDown={(event) => event.stopPropagation()}
      >
        {editable && <ArticleTooltip label={i18nText("app.article.audio.audioview.e60337a9")}>
          <Button
            type="button"
            variant="secondary"
            size="icon"
            className="size-7 cursor-pointer opacity-40 hover:opacity-100"
            onClick={() => setIsDialogOpen(true)}
          >
            <EditIcon className="size-4" strokeWidth={3} />
          </Button>
        </ArticleTooltip>}
        <ArticleTooltip label={i18nText("app.article.audio.audioview.97917f5f")} wrapTrigger>
          <Button
            type="button"
            variant="secondary"
            size="icon"
            className="size-7 cursor-pointer opacity-40 hover:opacity-100"
            disabled={!(attachment.url || remoteSource)}
            onClick={downloadAudio}
          >
            <DownloadIcon className="size-4" strokeWidth={3} />
          </Button>
        </ArticleTooltip>
        {editable && <ArticleTooltip label={i18nText("app.article.audio.audioview.49f91be4")}>
          <Button
            type="button"
            variant="secondary"
            size="icon"
            className="size-7 cursor-pointer opacity-40 hover:opacity-100"
            onClick={() => {
              if (editable && editor?.isEditable !== false) deleteNode();
            }}
          >
            <TrashIcon className="size-4" strokeWidth={3} />
          </Button>
        </ArticleTooltip>}
      </div>

      <AudioInputDialog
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
