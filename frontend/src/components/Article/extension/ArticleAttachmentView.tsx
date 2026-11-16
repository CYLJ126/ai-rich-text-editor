import {type NodeViewProps, NodeViewWrapper} from '@tiptap/react';
import {createContext, useContext, useEffect, useRef, useState} from 'react';
import {AudioView} from './audio/audio-view';
import type {ImageAttributes} from './image/image-input-dialog';
import {ImageView} from './image/image-view';
import {VideoView} from './video/video-view';

type LoadAttachment = (id: string, signal: AbortSignal) => Promise<Blob>;
export const ArticleAttachmentContext = createContext<LoadAttachment | null>(null);

export function ArticleAttachmentView(props: NodeViewProps) {
  const ref = useRef<HTMLElement | null>(null);
  const id: string | null = props.node.attrs.attachmentId;
  if (props.node.type.name === 'fileAttachment') {
    return <NodeViewWrapper contentEditable={false} data-article-attachment={id}>
      <ArticleFileDownload id={id} name={props.node.attrs.name}/>
    </NodeViewWrapper>;
  }
  if (id) return <ReferencedMedia id={id} type={props.node.type.name}
                                  attributes={props.node.attrs as ImageAttributes}/>;
  switch (props.node.type.name) {
    case 'audio':
      return <AudioView {...props} ref={ref}/>;
    case 'video':
      return <VideoView {...props} ref={ref}/>;
    default:
      return <ImageView {...props} ref={ref}/>;
  }
}

export function ArticleFileDownload({id, name}: { id: string | null | undefined; name: string }) {
  const load = useContext(ArticleAttachmentContext);
  const request = useRef<AbortController>(null);
  const [busy, setBusy] = useState(false);
  const [failed, setFailed] = useState(false);
  useEffect(() => () => request.current?.abort(), [id, load]);

  const download = async () => {
    if (!load || !id || busy) return;
    const controller = new AbortController();
    request.current = controller;
    setFailed(false);
    setBusy(true);
    try {
      const blob = await load(id, controller.signal);
      if (controller.signal.aborted) return;
      const url = URL.createObjectURL(blob);
      const link = document.createElement('a');
      link.href = url;
      link.download = name;
      link.click();
      setTimeout(() => URL.revokeObjectURL(url), 1000);
    } catch {
      if (!controller.signal.aborted) setFailed(true);
    } finally {
      if (request.current === controller) {
        request.current = null;
        setBusy(false);
      }
    }
  };

  return <span>
    {load && id ? <button type="button" className="cursor-pointer underline disabled:cursor-wait" disabled={busy}
                          aria-label={`下载 ${name}`}
                          onClick={() => void download()}>{name}</button> : `［附件：${name}］`}
    {failed && <span role="alert"> · 附件当前不可下载</span>}
  </span>;
}

function ReferencedMedia({id, type, attributes}: { id: string; type: string; attributes: ImageAttributes }) {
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
      : type === 'image' ? <img src={url} alt={attributes.alt ?? '文章附件'} title={attributes.title ?? undefined}
                                width={attributes.width ?? undefined} height={attributes.height ?? undefined}
                                className="max-w-full"
                                style={attributes.width && attributes.height ? {
                                  aspectRatio: `${attributes.width} / ${attributes.height}`, height: 'auto'
                                } : undefined}/>
        : type === 'audio' ? <audio src={url} controls preload="metadata"/>
          : <video src={url} controls preload="metadata" className="max-w-full"/>}
  </NodeViewWrapper>;
}
