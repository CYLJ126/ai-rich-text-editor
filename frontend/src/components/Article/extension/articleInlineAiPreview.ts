import {type Editor, Extension} from '@tiptap/core';
import {Plugin, PluginKey} from '@tiptap/pm/state';
import {Decoration, DecorationSet} from '@tiptap/pm/view';
import {createLoadingDecoration} from './ai-completion/decoration';
import './ai-completion/ai-completion.css';

const inlinePreview = new PluginKey<DecorationSet>('articleInlineAiPreview');

export const ArticleInlineAiPreview = Extension.create({
  name: 'articleInlineAiPreview',
  addProseMirrorPlugins() {
    return [new Plugin({
      key: inlinePreview,
      state: {
        init: () => DecorationSet.empty,
        apply(transaction, previous) {
          if (transaction.docChanged || transaction.selectionSet) return DecorationSet.empty;
          return transaction.getMeta(inlinePreview) ?? previous;
        },
      },
      props: {
        decorations(state) {
          return inlinePreview.getState(state);
        }
      },
    })];
  },
});

export function showArticleInlineAiPreview(editor: Editor, text: string, ready = false, waiting = false) {
  if (editor.isDestroyed) return;
  const position = editor.state.selection.to;
  const widget = text ? Decoration.widget(position, () => {
    const element = document.createElement('span');
    element.className = 'text-gray-500 dark:text-gray-400 whitespace-pre-wrap';
    element.contentEditable = 'false';
    element.setAttribute('role', 'status');
    element.textContent = ready ? text + '  [Tab / Enter]' : text;
    return element;
  }, {side: 1, ignoreSelection: true}) : undefined;
  const decorations = widget ? DecorationSet.create(editor.state.doc, [widget])
    : waiting ? createLoadingDecoration(position, editor.state.doc, '//') : DecorationSet.empty;
  if (decorations !== DecorationSet.empty || inlinePreview.getState(editor.state) !== DecorationSet.empty) {
    editor.view.dispatch(editor.state.tr.setMeta(inlinePreview, decorations));
  }
}
