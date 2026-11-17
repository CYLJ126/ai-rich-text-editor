import {type Editor, Extension} from '@tiptap/core';
import type {Node} from '@tiptap/pm/model';
import {Plugin, PluginKey} from '@tiptap/pm/state';
import {Decoration, DecorationSet} from '@tiptap/pm/view';
import {type Anchor, type AnchorSegment, digest, type Discussion} from '@/services/arte-article/collaboration';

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

export interface CommentSelection {
  anchor: Anchor;
  text: string;
}

export async function selectedAnchor(editor: Editor, revisionNo: number,
                                     {from, to}: {
                                       from: number;
                                       to: number
                                     } = editor.state.selection): Promise<CommentSelection> {
  const selected: { nodeId: string; start: number; text: string }[] = [];
  if (from < to) editor.state.doc.nodesBetween(from, to, (node, pos) => {
    if (!node.isTextblock || !node.attrs.nodeId) return;
    const first = Math.max(0, from - pos - 1);
    const last = Math.min(node.content.size, to - pos - 1);
    if (first >= last) return false;
    const text = node.textBetween(first, last, '', leafText);
    if (text) selected.push({nodeId: node.attrs.nodeId, start: node.textBetween(0, first, '', leafText).length, text});
    return false;
  });
  if (!selected.length) throw new Error('请选中正文中的文字');
  const [first, ...rest] = await Promise.all(selected.map(async ({nodeId, start, text}) => ({
    nodeId, start, end: start + text.length, selectedTextDigest: await digest(new TextEncoder().encode(text).buffer),
  })));
  return {
    anchor: {revisionNo, ...first, ...(rest.length ? {additionalSegments: rest} : {})},
    text: selected.map(segment => segment.text).join('\n'),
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

export function canLocateDiscussion(discussion: Discussion, revision: number) {
  return discussion.checkedRevisionNo === revision && locatedSegments(discussion).length > 0;
}

function locatedSegments(discussion: Discussion): AnchorSegment[] {
  const {anchor, anchorNeedsConfirmation} = discussion.thread;
  const {validSegments} = discussion;
  const positions = [anchor, ...(anchor.additionalSegments ?? [])];
  if (!validSegments) return anchorNeedsConfirmation ? [] : positions;
  const valid = new Set(validSegments);
  return positions.filter((_segment, i) => valid.has(i));
}

export function discussionLocationCount(discussion: Discussion) {
  return locatedSegments(discussion).length;
}

export function markDiscussions(editor: Editor, discussions: Discussion[], revision: number, selectedThreadId?: string) {
  if (editor.isDestroyed) return;
  const active = new Map<string, { threadId: string; segment: AnchorSegment }[]>();
  for (const discussion of discussions) {
    const {thread, checkedRevisionNo} = discussion;
    if (checkedRevisionNo !== revision || (thread.state !== 'OPEN' && thread.id !== selectedThreadId)) continue;
    for (const segment of locatedSegments(discussion)) {
      const matches = active.get(segment.nodeId);
      const location = {threadId: thread.id, segment};
      if (matches) matches.push(location);
      else active.set(segment.nodeId, [location]);
    }
  }
  const decorations: Decoration[] = [];
  editor.state.doc.descendants((node, pos) => {
    if (!node.isTextblock) return;
    for (const {threadId, segment} of active.get(node.attrs.nodeId) ?? []) {
      const start = position(node, segment.start);
      const end = position(node, segment.end);
      if (start !== undefined && end !== undefined && start < end) {
        decorations.push(Decoration.inline(pos + 1 + start, pos + 1 + end, {
          'data-comment-thread': threadId,
          style: `cursor: pointer; background: color-mix(in srgb, #eab308 ${threadId === selectedThreadId ? 48 : 24}%, transparent); text-decoration: underline dotted #a16207`,
        }));
      }
    }
  });
  editor.view.dispatch(editor.state.tr.setMeta(marks, DecorationSet.create(editor.state.doc, decorations)));
}

export function showDiscussion(editor: Editor, discussion: Discussion) {
  if (editor.isDestroyed) return;
  const [anchor] = locatedSegments(discussion);
  if (!anchor) return;
  editor.state.doc.descendants((node, pos) => {
    if (!node.isTextblock || node.attrs.nodeId !== anchor.nodeId) return;
    const start = position(node, anchor.start);
    const end = position(node, anchor.end);
    if (start !== undefined && end !== undefined) {
      editor.chain().focus().setTextSelection({from: pos + 1 + start, to: pos + 1 + end}).scrollIntoView().run();
    }
  });
}
