import {type Editor, Extension} from '@tiptap/core';
import type {Node} from '@tiptap/pm/model';
import {Plugin, PluginKey} from '@tiptap/pm/state';
import {Decoration, DecorationSet} from '@tiptap/pm/view';
import {type Anchor, digest, type Discussion} from '@/services/arte-article/collaboration';

const marks = new PluginKey<DecorationSet>('articleCommentAnchors');

export const ArticleCommentAnchors = Extension.create({
  name: 'articleCommentAnchors',
  addProseMirrorPlugins() {
    return [new Plugin<DecorationSet>({
      key: marks,
      state: {
        init: () => DecorationSet.empty,
        apply(transaction, previous) {
          return transaction.getMeta(marks) ?? (transaction.docChanged ? DecorationSet.empty : previous);
        },
      },
      props: {decorations: state => marks.getState(state)},
    })];
  },
});

const leafText = (node: Node) => node.type.name === 'hardBreak' ? '\n' : '';

export async function selectedAnchor(editor: Editor, revisionNo: number): Promise<Anchor> {
  const {from, to, $from, $to} = editor.state.selection;
  const node = $from.parent;
  if (from === to || !$from.sameParent($to) || !node.isTextblock || !node.attrs.nodeId) {
    throw new Error('请在同一个正文段落中选中文字');
  }
  const start = node.textBetween(0, $from.parentOffset, '', leafText).length;
  const text = node.textBetween($from.parentOffset, $to.parentOffset, '', leafText);
  if (!text) throw new Error('请选中正文中的文字');
  return {
    revisionNo, nodeId: node.attrs.nodeId, start, end: start + text.length,
    selectedTextDigest: await digest(new TextEncoder().encode(text).buffer)
  };
}

function position(node: Node, textOffset: number): number | undefined {
  let seen = 0;
  let result: number | undefined;
  node.forEach((child, offset) => {
    const size = child.isText ? child.text?.length ?? 0 : leafText(child).length;
    if (result === undefined && size && seen + size >= textOffset) {
      result = offset + textOffset - seen;
    }
    seen += size;
  });
  return result;
}

export function markDiscussions(editor: Editor, discussions: Discussion[]) {
  const active = discussions.filter(({thread}) => !thread.anchorNeedsConfirmation && thread.state === 'OPEN');
  const decorations: Decoration[] = [];
  editor.state.doc.descendants((node, pos) => {
    if (!node.isTextblock) return;
    for (const {thread} of active) {
      if (node.attrs.nodeId !== thread.anchor.nodeId) continue;
      const start = position(node, thread.anchor.start);
      const end = position(node, thread.anchor.end);
      if (start !== undefined && end !== undefined && start < end) {
        decorations.push(Decoration.inline(pos + 1 + start, pos + 1 + end, {
          'data-comment-thread': thread.id,
          style: 'background: color-mix(in srgb, #eab308 24%, transparent); text-decoration: underline dotted #a16207',
        }));
      }
    }
  });
  if (!editor.isDestroyed) editor.view.dispatch(editor.state.tr.setMeta(marks, DecorationSet.create(editor.state.doc, decorations)));
}

export function showDiscussion(editor: Editor, anchor: Anchor) {
  editor.state.doc.descendants((node, pos) => {
    if (!node.isTextblock || node.attrs.nodeId !== anchor.nodeId) return;
    const start = position(node, anchor.start);
    const end = position(node, anchor.end);
    if (start !== undefined && end !== undefined) {
      editor.chain().focus().setTextSelection({from: pos + 1 + start, to: pos + 1 + end}).scrollIntoView().run();
    }
  });
}
