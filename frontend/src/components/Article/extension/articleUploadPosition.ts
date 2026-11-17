import type {Editor, EditorEvents} from '@tiptap/core';
import type {Transaction} from '@tiptap/pm/state';

export function trackArticleUploadPosition(editor: Editor, position: number) {
  let doc = editor.state.doc;
  let pos = position;
  let lost = false;
  const point = doc.resolve(pos);
  let block = point.parent.isTextblock ? {from: point.before(), to: point.after()} : undefined;
  const mapTransaction = (transaction: Transaction) => {
    if (!transaction.docChanged) return;
    if (transaction.before !== doc) lost = true;
    doc = transaction.doc;
    const mapped = transaction.mapping.mapResult(pos, 1);
    if (block) {
      const from = transaction.mapping.mapResult(block.from, 1);
      const to = transaction.mapping.mapResult(block.to, -1);
      if (from.deletedAfter && to.deletedBefore && (mapped.deletedAcross || from.pos >= to.pos)) lost = true;
      block = {from: from.pos, to: to.pos};
    } else if (mapped.deletedAcross) lost = true;
    pos = mapped.pos;
  };
  const map = ({transaction, appendedTransactions}: EditorEvents['transaction']) => {
    for (const step of [transaction, ...appendedTransactions]) mapTransaction(step);
  };
  editor.on('transaction', map);
  return {
    position: () => !lost && !editor.isDestroyed && editor.state.doc === doc ? pos : undefined,
    stop: () => editor.off('transaction', map),
  };
}
