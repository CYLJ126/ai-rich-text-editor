import './canvasScrollbars.css';

/** 下拉通过 Portal 渲染，显式携带画布滚动样式并保留虚拟列表。 */
export const canvasSelectScrollbars = {
  classNames: {
    popup: {
      root: 'article-canvas-select-popup tiny-scrollbar tiny-scrollbar-scope',
      list: 'tiny-scrollbar'
    }
  },
};

export const canvasModalScrollbars = {
  wrapper: 'tiny-scrollbar tiny-scrollbar-scope', body: 'tiny-scrollbar',
};
