import type {Editor, JSONContent} from '@tiptap/core';
import {EditorState} from '@tiptap/pm/state';

/** 草稿与正式正文切换时重置撤销栈，避免把上一个分支的内容撤销进当前分支。 */
export function replaceEditingBranch(editor: Editor, json: JSONContent) {
  const doc = editor.schema.nodeFromJSON(json);
  doc.check();
  editor.view.updateState(EditorState.create({doc, plugins: editor.state.plugins}));
}
