import type {Editor} from '@tiptap/core';

export type MathFormulaType = 'inline' | 'block';

export interface ModalBridgeHandler {
  openModal: (
    type: MathFormulaType,
    currentLatex: string,
    onUpdate: (newLatex: string, newType: MathFormulaType) => void,
  ) => void;
}

const articleHandlers = new WeakMap<Editor, ModalBridgeHandler>();

declare global {
  interface Window {
    __mathFormulaModalBridge__: ModalBridgeHandler | null;
  }
}

if (typeof window !== 'undefined') {
  window.__mathFormulaModalBridge__ = null;
}

const modalBridge = {
  forEditor(editor: Editor) {
    return articleHandlers.get(editor) ?? this.handler;
  },
  register(editor: Editor, handler: ModalBridgeHandler) {
    articleHandlers.set(editor, handler);
    return () => {
      articleHandlers.delete(editor);
    };
  },
  get handler(): ModalBridgeHandler | null {
    return typeof window !== 'undefined' ? window.__mathFormulaModalBridge__ : null;
  },
  set handler(val: ModalBridgeHandler | null) {
    if (typeof window !== 'undefined') {
      window.__mathFormulaModalBridge__ = val;
    }
  },
};

export default modalBridge;
