import {Editor, type JSONContent} from '@tiptap/core';
import {BlockMath, InlineMath} from '@tiptap/extension-mathematics';
import StarterKit from '@tiptap/starter-kit';
import {afterEach, describe, expect, it} from 'vitest';
import {ContentHelperExtension} from '../../extension/ContentHelper';
import {formatSelection} from './formatSelection';

const text = (value: string): JSONContent => ({type: 'text', text: value});
const paragraph = (...content: JSONContent[]): JSONContent => ({type: 'paragraph', content});
const inlineCode: JSONContent = {...text('变量  x=1'), marks: [{type: 'code'}]};
const inlineFormula: JSONContent = {type: 'inlineMath', attrs: {latex: '中.5'}};
const codeBlock: JSONContent = {
  type: 'codeBlock', attrs: {language: 'javascript'}, content: [text('let x=1;\n    let y=2;')],
};

describe('formatSelection', () => {
  let editor: Editor;

  function open(...content: JSONContent[]) {
    editor = new Editor({
      extensions: [StarterKit, ContentHelperExtension, InlineMath, BlockMath],
      content: {type: 'doc', content},
    });
    return editor;
  }

  afterEach(() => editor?.destroy());

  it('formats prose across paragraphs while preserving inline and block code', () => {
    const bold = [{type: 'bold'}];
    open(paragraph({...text('前文中文A'), marks: bold}, inlineCode), codeBlock, paragraph(text('后文B中文')));
    const before = editor.getJSON().content;
    editor.commands.setTextSelection({from: 3, to: editor.state.doc.content.size - 3});
    formatSelection(editor);
    expect(editor.getJSON().content).toEqual([
      paragraph({...text('前文中文 A'), marks: bold}, inlineCode),
      before?.[1],
      paragraph(text('后文 B中文')),
    ]);
  });

  it('treats a manual line break as multiple lines within a paragraph', () => {
    const breakNode = {type: 'hardBreak'};
    open(paragraph(text('第一行A'), inlineCode, breakNode, text('第二行B')));
    editor.commands.setTextSelection({from: 1, to: editor.state.doc.content.size - 1});
    formatSelection(editor);
    expect(editor.getJSON().content).toEqual([
      paragraph(text('第一行 A'), inlineCode, breakNode, text('第二行 B')),
    ]);
  });

  it('leaves a multiline selection inside a code block untouched', () => {
    open(codeBlock);
    editor.commands.setTextSelection({from: 1, to: editor.state.doc.content.size - 1});
    const before = editor.getJSON();
    formatSelection(editor);
    expect(editor.getJSON()).toEqual(before);
  });

  it('keeps the existing formatter for a single-line paragraph containing inline code', () => {
    open(paragraph(text('正文A'), {...text('中文B'), marks: [{type: 'code'}]}));
    editor.commands.setTextSelection({from: 1, to: editor.state.doc.content.size - 1});
    formatSelection(editor);
    expect(editor.getJSON().content).toEqual([paragraph(text('正文 A 中文 B'))]);
  });

  it('formats restored formula text with the surrounding prose in one pass', () => {
    const addition = {type: 'inlineMath', attrs: {latex: '5+6'}};
    const prose = '的永恒魅力。未来，如何在数字化浪潮中坚守笔墨精神、激活传统基因，仍是书法发展的重要课题。探索与实践，使书法';
    open(paragraph(inlineFormula, text('持续书写着中华文化'), addition, text(prose)));
    const formatted = [paragraph(text(`中。5 持续书写着中华文化 5 + 6 ${prose}`))];
    editor.commands.setTextSelection({from: 1, to: editor.state.doc.content.size - 1});
    formatSelection(editor);
    expect(editor.getJSON().content).toEqual(formatted);
    expect(editor.view.dom.querySelector('[data-type="inline-math"]')).toBeNull();
    editor.commands.setTextSelection({from: 1, to: editor.state.doc.content.size - 1});
    formatSelection(editor);
    expect(editor.getJSON().content).toEqual(formatted);
  });

  it('restores plain text when selecting only the inline formula', () => {
    open(paragraph(inlineFormula));
    editor.commands.setNodeSelection(1);
    formatSelection(editor);
    expect(editor.getJSON().content).toEqual([paragraph(text('中。5'))]);
  });

  it.each([
    ['\\frac{x}{2}', '\\frac{x}{2}'],
    ['5+6', '5 + 6'],
  ])('formats a selected single-line block formula %s as a text paragraph', (latex, formatted) => {
    open({type: 'blockMath', attrs: {latex}}, paragraph(text('后续正文')));
    editor.commands.setNodeSelection(0);
    formatSelection(editor);
    expect(editor.getJSON().content).toEqual([paragraph(text(formatted)), paragraph(text('后续正文'))]);
  });

  it('preserves inline and block formulas when the selection spans both blocks', () => {
    const formula: JSONContent = {type: 'blockMath', attrs: {latex: 'x=1'}};
    open(paragraph(inlineFormula, text('正文A')), formula, paragraph(text('后续正文')));
    editor.commands.setTextSelection({from: 1, to: editor.state.doc.child(0).nodeSize + 1});
    formatSelection(editor);
    expect(editor.getJSON().content).toEqual([
      paragraph(inlineFormula, text('正文 A')), formula, paragraph(text('后续正文')),
    ]);
  });

  it('preserves a selected block formula whose source spans multiple lines', () => {
    const formula: JSONContent = {type: 'blockMath', attrs: {latex: 'x=1\n+y'}};
    open(formula, paragraph(text('后续正文')));
    editor.commands.setNodeSelection(0);
    formatSelection(editor);
    expect(editor.getJSON().content).toEqual([formula, paragraph(text('后续正文'))]);
  });

  it('keeps the existing formatter when selecting only one line of a code block', () => {
    open(codeBlock);
    editor.commands.setTextSelection({from: 1, to: 'let x=1;'.length + 1});
    formatSelection(editor);
    expect(editor.state.doc.firstChild?.textContent).toBe('`let x=1；`\n    let y=2;');
  });
});
