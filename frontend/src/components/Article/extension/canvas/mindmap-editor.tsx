import {i18nText} from '@/utils/i18n';
import MindElixir, {DARK_THEME, type MindElixirData, type MindElixirInstance, SIDE, THEME,} from 'mind-elixir';
import {en, zh_CN} from 'mind-elixir/i18n';
import 'mind-elixir/style.css';
import {forwardRef, useEffect, useImperativeHandle, useRef} from 'react';

export interface MindMapEditorHandle {
  addChild: () => Promise<void>;
  addSibling: () => Promise<void>;
  editSelected: () => Promise<void>;
  exportData: () => MindElixirData;
  exportSvg: () => Blob;
  redo: () => void;
  removeSelected: () => Promise<void>;
  undo: () => void;
}

interface MindMapEditorProps {
  data: MindElixirData;
  isDark: boolean;
  editable?: boolean;
  onChange?: (data: MindElixirData) => void;
}

function getLocale() {
  const language = navigator.languages?.[0] ?? navigator.language ?? 'zh-CN';
  return language.toLowerCase().startsWith('zh') ? zh_CN : en;
}

export const MindMapEditor = forwardRef<
  MindMapEditorHandle,
  MindMapEditorProps
>(({data, isDark, editable = true, onChange}, ref) => {
  const containerRef = useRef<HTMLDivElement>(null);
  const instanceRef = useRef<MindElixirInstance | undefined>(undefined);
  const change = useRef(onChange);
  change.current = onChange;

  useImperativeHandle(
    ref,
    () => ({
      addChild: async () => {
        if (!instanceRef.current) throw new Error(i18nText("app.article.canvas.mindmapeditor.978b1c69"));
        const mind = instanceRef.current;
        await mind.addChild(mind.currentNode ?? mind.findEle(mind.nodeData.id));
      },
      addSibling: async () => {
        if (!instanceRef.current) throw new Error(i18nText("app.article.canvas.mindmapeditor.978b1c69"));
        const mind = instanceRef.current;
        const current = mind.currentNode;
        const root = mind.findEle(mind.nodeData.id);
        if (!current || current === root) {
          await mind.addChild(root);
          return;
        }
        await mind.insertSibling('after', current);
      },
      editSelected: async () => {
        if (!instanceRef.current) throw new Error(i18nText("app.article.canvas.mindmapeditor.978b1c69"));
        const mind = instanceRef.current;
        await mind.beginEdit(
          mind.currentNode ?? mind.findEle(mind.nodeData.id),
        );
      },
      exportData: () => {
        if (!instanceRef.current) throw new Error(i18nText("app.article.canvas.mindmapeditor.978b1c69"));
        return instanceRef.current.getData();
      },
      exportSvg: () => {
        if (!instanceRef.current) throw new Error(i18nText("app.article.canvas.mindmapeditor.978b1c69"));
        const mind = instanceRef.current;
        if (isDark) mind.changeTheme(THEME);
        const svg = mind.exportSvg(false);
        if (isDark) mind.changeTheme(DARK_THEME);
        return svg;
      },
      redo: () => instanceRef.current?.redo(),
      removeSelected: async () => {
        if (!instanceRef.current) throw new Error(i18nText("app.article.canvas.mindmapeditor.978b1c69"));
        const mind = instanceRef.current;
        const current = mind.currentNode;
        if (!current || current === mind.findEle(mind.nodeData.id)) {
          throw new Error(i18nText("app.article.canvas.mindmapeditor.4013c274"));
        }
        await mind.removeNodes([current]);
      },
      undo: () => instanceRef.current?.undo(),
    }),
    [isDark],
  );

  useEffect(() => {
    if (!containerRef.current) return;

    const mind = new MindElixir({
      el: containerRef.current,
      direction: SIDE,
      editable,
      keypress: editable,
      toolBar: editable,
      contextMenu: editable ? { locale: getLocale() } : false,
      overflowHidden: false,
      theme: isDark ? DARK_THEME : THEME,
    });
    const error = mind.init({ ...data, theme: isDark ? DARK_THEME : THEME });
    mind.bus.addListener('operation', () => change.current?.(mind.getData()));
    if (error) throw error;
    instanceRef.current = mind;
    const host = containerRef.current;
    let width = host.clientWidth;
    let height = host.clientHeight;
    const frame = window.requestAnimationFrame(() => {
      mind.scaleFit();
      width = host.clientWidth;
      height = host.clientHeight;
    });
    // 分栏或视口变化只平移观看位置，不重新初始化、缩放或修改导图内容。
    const observer = new ResizeObserver(() => {
      const nextWidth = host.clientWidth;
      const nextHeight = host.clientHeight;
      if (width > 0 && height > 0 && nextWidth > 0 && nextHeight > 0) {
        mind.move((nextWidth - width) / 2, (nextHeight - height) / 2);
      }
      width = nextWidth;
      height = nextHeight;
    });
    observer.observe(host);

    return () => {
      observer.disconnect();
      window.cancelAnimationFrame(frame);
      mind.destroy();
      instanceRef.current = undefined;
    };
  }, [data, isDark, editable]);

  return <div ref={containerRef} className="size-full overflow-hidden tiny-scrollbar-scope"/>;
});

MindMapEditor.displayName = 'MindMapEditor';
