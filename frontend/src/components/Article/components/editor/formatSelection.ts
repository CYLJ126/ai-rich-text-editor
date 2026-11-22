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

function mathSource(type: string | undefined, attrs: JSONContent['attrs']): string | undefined {
  if (type !== 'inlineMath' && type !== 'blockMath') return undefined;
  return typeof attrs?.latex === 'string' ? attrs.latex : '';
}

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

function formatInlineContent(nodes: JSONContent[]): JSONContent[] {
  const content: JSONContent[] = [];
  let text = '';

  const appendFormattedText = () => {
    if (!text) return;
    const formatted = TextProcessor.handleChinese(formatProperty, text);
    if (formatted) content.push({type: 'text', text: formatted});
    text = '';
  };

  for (const node of nodes) {
    const plainText = node.type === 'text' ? node.text ?? '' : mathSource(node.type, node.attrs);
    if (plainText !== undefined) {
      text += plainText;
    } else {
      appendFormattedText();
      content.push(node);
    }
  }
  appendFormattedText();
  return content;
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
    node => {
      if (node.type.name === 'hardBreak') return '\n';
      const latex = mathSource(node.type.name, node.attrs);
      return latex === undefined ? node.type.spec.leafText?.(node) ?? '' : (latex || '\uFFFC');
    });
  if (selection.ranges.length > 1 || /[\r\n]/.test(textWithBreaks)) {
    formatMultipleLines(editor);
    editor.chain().focus('end');
    return;
  }

  const block = doc.nodeAt(selection.from);
  if (block?.type.name === 'blockMath' && selection.to === selection.from + block.nodeSize) {
    const latex = mathSource(block.type.name, block.attrs) ?? '';
    const formatted = TextProcessor.handleChinese(formatProperty, latex);
    editor.commands.replace({from: selection.from, to: selection.to}, {
      type: 'paragraph',
      attrs: {nodeId: block.attrs.nodeId},
      content: formatted ? [{type: 'text', text: formatted}] : [],
    });
    editor.chain().focus('end');
    return;
  }

  const rawSelection = editor.commands.getSelectionInfo() as unknown as SelectionInfo;
  if (!rawSelection?.hasSelection) return;

  const contentLevel = editor.commands.getContentLevel();
  if (contentLevel === 'inline') {
    const nodes = rawSelection.content?.content ?? [];
    if (nodes.some(node => node.type !== 'text')) {
      if (nodes.some(node => node.type === 'text' || node.type === 'inlineMath')) {
        editor.commands.replaceSelectionInline(formatInlineContent(nodes));
      }
    } else {
      const formattedText = TextProcessor.handleChinese(formatProperty, rawSelection.text);
      editor.commands.replaceSelectionInline([{type: 'text', text: formattedText}]);
    }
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
