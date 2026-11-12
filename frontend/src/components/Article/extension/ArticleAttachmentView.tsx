import {type NodeViewProps, NodeViewWrapper} from '@tiptap/react';
import {createContext, useContext, useEffect, useRef, useState} from 'react';
import {AudioView} from './audio/audio-view';
import {ImageView} from './image/image-view';
import {VideoView} from './video/video-view';

type LoadAttachment = (id: string, signal: AbortSignal) => Promise<Blob>;
export const ArticleAttachmentContext = createContext<LoadAttachment | null>(null);

export function ArticleAttachmentView(props: NodeViewProps) {
  const ref = useRef<HTMLElement | null>(null);
  const id: string | null = props.node.attrs.attachmentId;
  if (id) return <ReferencedMedia id={id} type={props.node.type.name} alt={props.node.attrs.alt}/>;
  switch (props.node.type.name) {
    case 'audio':
      return <AudioView {...props} ref={ref}/>;
    case 'video':
      return <VideoView {...props} ref={ref}/>;
    default:
      return <ImageView {...props} ref={ref}/>;
  }
}

function ReferencedMedia({id, type, alt}: { id: string; type: string; alt?: string }) {
  const load = useContext(ArticleAttachmentContext);
  const [url, setUrl] = useState<string>();
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    const controller = new AbortController();
    let objectUrl: string | undefined;
    setUrl(undefined);
    setFailed(false);
    if (load) void load(id, controller.signal).then(blob => {
      if (controller.signal.aborted) return;
      objectUrl = URL.createObjectURL(blob);
      setUrl(objectUrl);
    }).catch(() => {
      if (!controller.signal.aborted) setFailed(true);
    });
    return () => {
      controller.abort();
      if (objectUrl) URL.revokeObjectURL(objectUrl);
    };
  }, [id, load]);
  return <NodeViewWrapper contentEditable={false} data-article-attachment={id}>
    {!url ? <span>{failed || !load ? '附件当前不可读' : '正在读取附件…'}</span>
      : type === 'image' ? <img src={url} alt={alt || '文章附件'}/>
        : type === 'audio' ? <audio src={url} controls preload="metadata"/>
          : <video src={url} controls preload="metadata" className="max-w-full"/>}
  </NodeViewWrapper>;
}
