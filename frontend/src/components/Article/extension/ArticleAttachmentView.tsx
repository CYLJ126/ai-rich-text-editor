import {type NodeViewProps, NodeViewWrapper} from '@tiptap/react';
import {useContext, useEffect, useRef, useState} from 'react';
import {ArticleAttachmentContext} from './articleAttachmentMedia';
import {AudioView} from './audio/audio-view';
import {ImageView} from './image/image-view';
import {VideoView} from './video/video-view';

export function ArticleAttachmentView(props: NodeViewProps) {
  const ref = useRef<HTMLElement | null>(null);
  const id: string | null = props.node.attrs.attachmentId;
  if (props.node.type.name === 'fileAttachment') {
    return <NodeViewWrapper contentEditable={false} data-article-attachment={id}>
      <ArticleFileDownload id={id} name={props.node.attrs.name}/>
    </NodeViewWrapper>;
  }
  if (props.node.type.name === 'image') return <ImageView {...props} ref={ref}/>;
  return props.node.type.name === 'audio' ? <AudioView {...props} ref={ref}/> : <VideoView {...props} ref={ref}/>;
}
export function ArticleFileDownload({id, name}: { id: string | null | undefined; name: string }) {
  const load = useContext(ArticleAttachmentContext)?.load;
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
