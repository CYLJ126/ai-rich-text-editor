import type {Editor, JSONContent} from '@tiptap/core';
import type {Node} from '@tiptap/pm/model';
import {type CustomProperty, TextProcessor} from '@/utils/textProcessor';
import type {SelectionInfo} from '../../extension/ContentHelper';

const formatProperty: CustomProperty = {
  zhOrEn: true,
  punctuationMark: true,
  clearBreakLine: false,
  compressSpace: true,
  withSpace: true,
  pasteFromClipboard: false,
  rewriteClipboard: false,
  isHandleClipboard: false,
  handleList: false,
  handleMarkdownTable: false,
};

/**
 * 递归格式化节点
 * @param node 被选中的节点对象
 */
function formatNode(node: JSONContent): JSONContent | null {
  if (node.type === 'text' && typeof node.text === 'string') {
    const formatted = TextProcessor.handleChinese(formatProperty, node.text);
    if (formatted === '') return null;
    return {
      ...node,
      text: formatted,
    };
  }
  if (node.content && Array.isArray(node.content)) {
    return {
      ...node,
      content: node.content
        .map(formatNode)
        .filter(child => child !== null),
    };
  }
  return node;
}

function formatMultipleLines(editor: Editor) {
  const {doc, selection, schema, tr} = editor.state;
  const replacements: { from: number; to: number; content: Node[] }[] = [];

  for (const {$from, $to} of selection.ranges) {
    doc.nodesBetween($from.pos, $to.pos, (node, pos) => {
      if (node.type.spec.code || node.type.name === 'mermaid') return false;
      if (!node.isText || !node.text || node.marks.some(mark => mark.type.spec.code)) return true;

      const from = Math.max($from.pos, pos);
      const to = Math.min($to.pos, pos + node.nodeSize);
      const selected = node.text.slice(from - pos, to - pos);
      const formatted = TextProcessor.handleChinese(formatProperty, selected);
      if (formatted !== selected) {
        replacements.push({from, to, content: formatted ? [schema.text(formatted, node.marks)] : []});
      }
      return true;
    });
  }

  for (const {from, to, content} of replacements.sort((left, right) => right.from - left.from)) {
    tr.replaceWith(from, to, content);
  }
  if (tr.docChanged) editor.view.dispatch(tr);
}

/**
 * 格式化选区内容
 * @param editor 编辑器实例
 */
export function formatSelection(editor: Editor | null | undefined) {
  if (!editor || editor.state.selection.empty) return;
  const {doc, selection} = editor.state;
  const textWithBreaks = doc.textBetween(selection.from, selection.to, '\n',
    node => node.type.name === 'hardBreak' ? '\n' : node.type.spec.leafText?.(node) ?? '');
  if (selection.ranges.length > 1 || /[\r\n]/.test(textWithBreaks)) {
    formatMultipleLines(editor);
    editor.chain().focus('end');
    return;
  }

  const rawSelection = editor.commands.getSelectionInfo() as unknown as SelectionInfo;
  if (!rawSelection?.hasSelection) return;

  const contentLevel = editor.commands.getContentLevel();
  const formattedText = TextProcessor.handleChinese(
    formatProperty,
    rawSelection.text,
  );

  if (contentLevel === 'inline') {
    editor.commands.replaceSelectionInline([
      { type: 'text', text: formattedText } as JSONContent,
    ]);
  } else {
    const cleanDoc: JSONContent = {
      type: 'doc',
      content: (rawSelection.content?.content ?? []).map(formatNode).filter(node => node !== null),
    };
    editor.commands.replaceSelectionBlockMulti(cleanDoc);
  }

  // 格式化后恢复编辑器焦点和选区。
  editor.chain().focus('end');
}
