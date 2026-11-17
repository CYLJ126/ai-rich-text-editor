import {type Editor, Extension} from '@tiptap/core';
import {Plugin, PluginKey} from '@tiptap/pm/state';
import {Decoration, DecorationSet} from '@tiptap/pm/view';

interface Anchor {
  nodeId: string;
  host: HTMLElement;
}

type SlashAiCardState = (Anchor & { decorations: DecorationSet }) | undefined;

const slashAiCard = new PluginKey<SlashAiCardState>('articleSlashAiCard');
const widgetOptions = {side: -1, stopEvent: () => true, ignoreSelection: true};

export const ArticleSlashAiCard = Extension.create({
  name: 'articleSlashAiCard',
  addProseMirrorPlugins() {
    return [new Plugin<SlashAiCardState>({
      key: slashAiCard,
      state: {
        init: () => undefined,
        apply(transaction, previous) {
          const anchor = transaction.getMeta(slashAiCard) as Anchor | null | undefined;
          if (anchor === null) return undefined;
          if (!anchor && !transaction.docChanged) return previous;
          const current = anchor ?? previous;
          if (!current) return undefined;
          // 斜杠任务只能从正文顶层段落发起，卡片紧跟该段落并参与编辑区滚动。
          let position: number | undefined;
          transaction.doc.forEach((node, offset) => {
            if (node.type.name === 'paragraph' && node.attrs.nodeId === current.nodeId) {
              position = offset + node.nodeSize;
            }
          });
          if (position === undefined) return undefined;
          return {
            ...current, decorations: DecorationSet.create(transaction.doc, [
              Decoration.widget(position, current.host, widgetOptions),
            ])
          };
        },
      },
      props: {decorations: state => slashAiCard.getState(state)?.decorations},
    })];
  },
});

export function setArticleSlashAiAnchor(editor: Editor, anchor: Anchor | null) {
  if (!editor.isDestroyed) editor.view.dispatch(editor.state.tr.setMeta(slashAiCard, anchor));
}
