import {createContext, type KeyboardEvent, useContext} from 'react';
import {handleSidebarDialogShortcut, sidebarModalConfig} from '../sidebar/sidebarDialogShortcut';

export const ArticleEditorDialogShortcuts = createContext(false);

export const editorDialogShortcut = {
  ...sidebarModalConfig,
  wrapProps: {
    onKeyDownCapture: (event: KeyboardEvent) => handleSidebarDialogShortcut(event.nativeEvent),
  },
};

export function useEditorDialogShortcut() {
  return useContext(ArticleEditorDialogShortcuts) ? editorDialogShortcut : undefined;
}
