import {type NodeViewProps, NodeViewWrapper} from '@tiptap/react';
import {createContext, lazy, Suspense, useRef} from 'react';

export const ArticleCanvasContext = createContext<{ editable: boolean } | null>(null);

const LegacyCanvasBlockView = lazy(() => import('./canvas-block-view').then(module => ({default: module.CanvasBlockView})));

export function LazyCanvasBlockView(props: NodeViewProps) {
  const ref = useRef<HTMLElement>(null);
  return <Suspense fallback={<NodeViewWrapper role="status" contentEditable={false}>正在加载画布…</NodeViewWrapper>}>
    <LegacyCanvasBlockView {...props} ref={ref}/>
  </Suspense>;
}
