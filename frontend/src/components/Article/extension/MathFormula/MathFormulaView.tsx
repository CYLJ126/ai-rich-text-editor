import React, {useCallback, useEffect, useState} from 'react';
import type {Editor} from '@tiptap/core';
import MathFormulaModal from './MathFormulaModal';
import modalBridge, {type MathFormulaType, type ModalBridgeHandler} from './modalBridge';
import {useEditorStore} from "@/components";

interface ModalState {
  open: boolean;
  type: MathFormulaType;
  latex: string;
  onUpdate?: (newLatex: string, newType: MathFormulaType) => void;
}

const CLOSED: ModalState = { open: false, type: 'block', latex: '' };

/**
 * 只负责注册 bridge + 渲染弹窗，不渲染任何按钮
 * 放在编辑器根组件里即可，不需要传 editor
 */
const MathFormulaView: React.FC<{ editor?: Editor | null; editable?: boolean }> = ({editor, editable}) => {
  const operationMode = useEditorStore(state => state.operationMode);
  const canEdit = editable ?? operationMode === 'edit';
  const [modalState, setModalState] = useState<ModalState>(CLOSED);

  useEffect(() => {
    if (!canEdit) setModalState(CLOSED);
    const handler: ModalBridgeHandler = {
      openModal: (type, currentLatex, onUpdate) => {
        if (canEdit) setModalState({open: true, type, latex: currentLatex, onUpdate});
      },
    };
    if (editable !== undefined) return editor ? modalBridge.register(editor, handler) : undefined;
    modalBridge.handler = handler;
    return () => {
      if (modalBridge.handler === handler) modalBridge.handler = null;
    };
  }, [canEdit, editable, editor]);

  const handleModalConfirm = useCallback(
    (latex: string, type: MathFormulaType) => {
      if (canEdit && (!editor || editor.isEditable)) modalState.onUpdate?.(latex, type);
      setModalState(CLOSED);
    },
    [canEdit, editor, modalState.onUpdate],
  );

  const handleModalCancel = useCallback(() => {
    setModalState(CLOSED);
  }, []);

  return (
    <MathFormulaModal
      open={canEdit && modalState.open}
      initialLatex={modalState.latex}
      initialType={modalState.type}
      onConfirm={handleModalConfirm}
      onCancel={handleModalCancel}
    />
  );
};

export default MathFormulaView;
