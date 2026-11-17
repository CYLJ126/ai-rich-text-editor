import {createContext, useContext} from 'react';
import type {Editor} from '@tiptap/core';
import {useEditorStore} from '../stores/editorStore';

export const ArticleEditorMode = createContext<boolean | undefined>(undefined);

export function useArticleNodeEditable(editor?: Editor) {
  const editable = useContext(ArticleEditorMode);
  const legacyMode = useEditorStore(state => state.operationMode);
  return editable ?? (legacyMode === 'edit' && editor?.isEditable !== false);
}
