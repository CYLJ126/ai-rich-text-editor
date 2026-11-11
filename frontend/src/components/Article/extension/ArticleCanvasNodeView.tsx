import {type NodeViewProps, NodeViewWrapper} from '@tiptap/react';

/** 新文章节点使用本地数据，避免调用旧文章的画布文件、保存或 AI 接口。 */
export default function ArticleCanvasNodeView({node, editor, updateAttributes}: NodeViewProps) {
  return <NodeViewWrapper contentEditable={false} className="not-prose rounded border p-3">
    <details>
      <summary>{node.attrs.title || '画布'} · {node.attrs.canvasType}</summary>
      {editor.isEditable
        ? <textarea aria-label="画布结构数据" className="mt-2 min-h-24 w-full font-mono"
                    value={node.attrs.data} onChange={event => updateAttributes({data: event.target.value})}/>
        : <pre className="whitespace-pre-wrap">{node.attrs.data}</pre>}
    </details>
  </NodeViewWrapper>;
}
