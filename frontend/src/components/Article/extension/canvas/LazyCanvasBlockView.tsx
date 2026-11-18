import {type NodeViewProps, NodeViewWrapper} from '@tiptap/react';
import {createContext, lazy, Suspense, useContext, useRef} from 'react';

export const ArticleCanvasContext = createContext<{ editable: boolean; edit?: () => void } | null>(null);

const LegacyCanvasBlockView = lazy(() => import('./canvas-block-view').then(module => ({default: module.CanvasBlockView})));

export function LazyCanvasBlockView({onEdit, ...props}: NodeViewProps & { onEdit?: () => void }) {
  const ref = useRef<HTMLElement>(null);
  const access = useContext(ArticleCanvasContext);
  const content = <LegacyCanvasBlockView {...props} ref={ref}/>;
  return <Suspense fallback={<NodeViewWrapper role="status" contentEditable={false}>正在加载画布…</NodeViewWrapper>}>
    {onEdit && access ? <ArticleCanvasContext.Provider
      value={{...access, edit: onEdit}}>{content}</ArticleCanvasContext.Provider> : content}
  </Suspense>;
}
