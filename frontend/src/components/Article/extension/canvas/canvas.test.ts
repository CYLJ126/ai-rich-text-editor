import {Editor} from '@tiptap/core';
import Document from '@tiptap/extension-document';
import Paragraph from '@tiptap/extension-paragraph';
import Text from '@tiptap/extension-text';
import {Markdown} from '@tiptap/markdown';
import {afterEach, describe, expect, it, vi} from 'vitest';
import {CanvasBlock} from './canvas';

vi.mock('./canvas-block-view', () => ({CanvasBlockView: () => null}));

describe('canvas source persistence', () => {
  let editor: Editor;
  afterEach(() => editor?.destroy());

  it('retains canvas source through JSON and Markdown reloads', () => {
    const extensions = [Document, Paragraph, Text, Markdown, CanvasBlock];
    editor = new Editor({extensions, content: '<p></p>'});
    const canvasAttrs = {canvasType: 'drawio' as const, title: '流程图', sourceUrl: '/source.drawio'};
    editor.commands.insertCanvasBlock(canvasAttrs);
    const json = editor.getJSON();
    const markdown = editor.getMarkdown();
    expect(json.content?.find(node => node.type === 'canvasBlock')?.attrs).toMatchObject(canvasAttrs);
    editor.commands.setContent(markdown, {contentType: 'markdown'});
    expect(editor.getJSON().content?.find(node => node.type === 'canvasBlock')?.attrs).toMatchObject(canvasAttrs);
    editor.commands.setContent(json);
    expect(editor.getJSON().content?.find(node => node.type === 'canvasBlock')?.attrs?.sourceUrl).toBe('/source.drawio');
    expect(editor.getJSON().content?.find(node => node.type === 'canvasBlock')?.attrs).toMatchObject(canvasAttrs);
  });

  it('contains only the supported canvas attributes', () => {
    editor = new Editor({extensions: [Document, Paragraph, Text, CanvasBlock],
      content: {type: 'doc', content: [{type: 'canvasBlock', attrs: {canvasType: 'mindmap', sourceUrl: '/existing.json'}}]}});
    expect(editor.getJSON().content?.[0].attrs).not.toHaveProperty('aiConversationId');
    expect(editor.getJSON().content?.[0].attrs).not.toHaveProperty('aiModelId');
    expect(editor.getJSON().content?.[0].attrs).not.toHaveProperty('aiModelName');
  });
});
