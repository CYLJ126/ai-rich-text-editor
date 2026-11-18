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

/** 同源 Draw.io 文档单独应用宿主 tiny-scrollbar，复用尺寸、主题色与圆角规则。 */
export function applyCanvasFrameScrollbars(frame: HTMLIFrameElement) {
  const document = frame.contentDocument;
  if (!document?.head) return;
  const styles: string[] = [];
  for (const sheet of Array.from(frame.ownerDocument.styleSheets)) {
    try {
      for (const rule of Array.from(sheet.cssRules)) {
        if (rule.cssText.includes('.tiny-scrollbar')) styles.push(rule.cssText);
      }
    } catch {
      // 不读取其他域加载的样式表。
    }
  }
  document.documentElement.classList.add('tiny-scrollbar-scope');
  const color = getComputedStyle(frame).getPropertyValue('--tiny-scrollbar-color').trim();
  if (color) document.documentElement.style.setProperty('--tiny-scrollbar-color', color);
  const style = document.querySelector<HTMLStyleElement>('style[data-article-canvas-scrollbars]')
    ?? document.createElement('style');
  style.dataset.articleCanvasScrollbars = '';
  style.textContent = styles.join('\n');
  document.head.append(style);
}
