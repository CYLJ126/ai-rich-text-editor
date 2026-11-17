import type {Editor} from '@tiptap/core';
import modalBridge, {type MathFormulaType} from './modalBridge';

export function openMathFormulaEditor(editor: Editor, getPos: () => number | undefined, type: MathFormulaType) {
  if (editor.isDestroyed || !editor.isEditable) return;
  const pos = getPos();
  const node = pos === undefined ? null : editor.state.doc.nodeAt(pos);
  if (node?.type.name !== `${type}Math`) return;

  modalBridge.forEditor(editor)?.openModal(type, node.attrs.latex ?? '', (latex, newType) => {
    if (editor.isDestroyed || !editor.isEditable) return;
    const currentPos = getPos();
    if (currentPos === undefined || editor.state.doc.nodeAt(currentPos) !== node) return;

    const chain = editor.chain().focus();
    if (newType !== type) {
      chain.insertContentAt(
        {from: currentPos, to: currentPos + node.nodeSize},
        {type: `${newType}Math`, attrs: {latex}},
      ).run();
    } else if (type === 'block') {
      chain.updateBlockMath({latex, pos: currentPos}).run();
    } else {
      chain.updateInlineMath({latex, pos: currentPos}).run();
    }
  });
}
