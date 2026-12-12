import {type Editor, Extension} from '@tiptap/core';
import {Plugin, PluginKey} from '@tiptap/pm/state';
import {Decoration, DecorationSet} from '@tiptap/pm/view';

interface Anchor {
  nodeId: string;
  host: HTMLElement;
  allowNested?: boolean;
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
          let position: number | undefined;
          transaction.doc.descendants((node, offset, parent) => {
            if (node.isTextblock && node.attrs.nodeId === current.nodeId &&
              (current.allowNested || parent === transaction.doc)) {
              position = offset + node.nodeSize;
              return false;
            }
            return current.allowNested && position === undefined;
          });
          return {
            ...current,
            decorations: position === undefined ? DecorationSet.empty : DecorationSet.create(transaction.doc, [
              Decoration.widget(position, current.host, widgetOptions),
            ]),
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
