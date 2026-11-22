import {Editor, getSchema} from '@tiptap/core';
import {describe, expect, it, vi} from 'vitest';
import {ARTICLE_SCHEMA, articleRecoveryKey, supportsArticleSchema} from '@/services/arte-article/contract';
import {replaceEditingBranch} from '../articleEditingBranch';
import backendSchema
  from '../../../../../backend/arte-article/src/main/resources/com/arte/article/contract/article-schema-v1.json';
import {articleV1Extensions} from './articleV1Extensions';
import {articleMarkdownProjection, removedCanvasReferences} from './articleEditorMarkdown';

// 只替换 IO／NodeView，不替换提供 Schema 的真实编辑器扩展。
vi.mock('./canvas/canvas-block-view', () => ({CanvasBlockView: () => null}));
vi.mock('./image/image-view', () => ({ImageView: () => null}));
vi.mock('./audio/audio-view', () => ({AudioView: () => null}));
vi.mock('./video/video-view', () => ({VideoView: () => null}));
vi.mock('./mermaid/mermaid-view', () => ({MermaidView: () => null}));
vi.mock('./CodeBlock/CodeBlockView', () => ({default: () => null}));

type AttributeMap = Record<string, object>;

function defaults(attrs: AttributeMap = {}) {
  return Object.fromEntries(Object.entries(attrs).map(([name, spec]) => [
    name, 'default' in spec && spec.default !== undefined ? {default: spec.default} : {},
  ]));
}

describe('BasicWriting 新文章 Schema', () => {
  it('bundles exactly the backend article schema', () => {
    expect(ARTICLE_SCHEMA).toEqual(backendSchema);
  });

  it('agrees with real node and mark definitions and excludes legacy IO extensions', () => {
    const extensions = articleV1Extensions();
    const {nodes, marks} = getSchema(extensions);
    expect(Object.keys(nodes).sort()).toEqual(Object.keys(ARTICLE_SCHEMA.nodes).sort());
    expect(Object.keys(marks).sort()).toEqual(Object.keys(ARTICLE_SCHEMA.marks).sort());
    for (const [name, item] of Object.entries(ARTICLE_SCHEMA.nodes)) {
      const spec = nodes[name].spec;
      expect({
        content: spec.content ?? '', group: spec.group ?? '', marks: spec.marks ?? null,
        inline: spec.inline ?? name === 'text', attrs: defaults(spec.attrs),
      }).toEqual({...item, attrs: defaults(item.attrs)});
    }
    for (const [name, item] of Object.entries(ARTICLE_SCHEMA.marks)) {
      const spec = marks[name].spec;
      expect({excludes: spec.excludes ?? null, attrs: defaults(spec.attrs)})
        .toEqual({...item, attrs: defaults(item.attrs)});
    }
    expect(Object.values(nodes).filter(node => node.spec.attrs?.nodeId).map(node => node.name).sort())
      .toEqual([...ARTICLE_SCHEMA.nodeIdTypes].sort());
    expect(extensions.map(ext => ext.name)).not.toContain('fileHandler');
    expect(extensions.map(ext => ext.name)).not.toContain('insecureImagePasteHandler');
    expect(nodes.aiWriter).toBeUndefined();
  });

  it('preserves selected block identities, rich text and attachment references through JSON', () => {
    const schema = getSchema(articleV1Extensions());
    const input = {
      type: 'doc',
      content: [
        {
          type: 'paragraph',
          attrs: {nodeId: 'p-1'},
          content: [{type: 'text', text: '中文与 emoji 🌿', marks: [{type: 'bold'}]}],
        },
        {type: 'image', attrs: {nodeId: 'img-1', attachmentId: 'asset-1'}},
        {
          type: 'table', attrs: {nodeId: 't-1'},
          content: [{
            type: 'tableRow', attrs: {nodeId: 'r-1'},
            content: [{
              type: 'tableCell', attrs: {nodeId: 'c-1'},
              content: [{type: 'paragraph', attrs: {nodeId: 'p-2'}}],
            }],
          }],
        },
      ],
    };
    const doc = schema.nodeFromJSON(input);
    doc.check();
    expect(doc.toJSON()).toMatchObject(input);
    expect(schema.nodeFromJSON(doc.toJSON()).eq(doc)).toBe(true);
    expect(() => schema.nodeFromJSON({type: 'doc', content: [{type: 'tableRow'}]}).check()).toThrow();
  });

  it('round trips a private file with a non-ASCII name through the Markdown editor', () => {
    const attachment = {type: 'fileAttachment', attrs: {attachmentId: 'asset-1', name: '设计稿 {v2}.pdf'}};
    const editor = new Editor({
      extensions: articleV1Extensions(),
      content: {type: 'doc', content: [attachment]},
    });
    try {
      expect(editor.markdown?.parse(editor.getMarkdown()).content?.[0]).toMatchObject(attachment);
    } finally {
      editor.destroy();
    }
  });

  it('round trips alignment for attachment and external images through the Markdown editor', () => {
    const images = [
      {type: 'image', attrs: {attachmentId: 'asset-1', alignment: 'right'}},
      {
        type: 'image',
        attrs: {src: 'https://example.test/photo.png?a=1&b=2', alt: '"照片"', width: 180, alignment: 'center'}
      },
    ];
    const editor = new Editor({extensions: articleV1Extensions(), content: {type: 'doc', content: images}});
    try {
      const projection = articleMarkdownProjection(editor);
      expect(projection.parse(projection.source).content).toMatchObject(images);
    } finally {
      editor.destroy();
    }
  });

  it('aligns the paragraphs and images in a mixed selection together', () => {
    const image = {type: 'image', attrs: {src: 'https://example.test/photo.png', width: 180}};
    const editor = new Editor({
      extensions: articleV1Extensions(),
      content: {
        type: 'doc', content: [
          {type: 'paragraph', content: [{type: 'text', text: '图片前的文字'}]},
          image,
          {type: 'paragraph', content: [{type: 'text', text: '图片后的文字'}]},
          image,
        ]
      },
    });
    try {
      const to = editor.state.doc.child(0).nodeSize + editor.state.doc.child(1).nodeSize + 3;
      editor.commands.setTextSelection({from: 2, to});
      for (const alignment of ['center', 'left', 'right']) {
        expect(editor.chain().setTextAlign(alignment).run()).toBe(true);
        const [before, selected, after, outside] = editor.getJSON().content!;
        expect(before.attrs?.textAlign).toBe(alignment);
        expect(selected.attrs).toMatchObject({...image.attrs, alignment});
        expect(selected.attrs).not.toHaveProperty('textAlign');
        expect(after.attrs?.textAlign).toBe(alignment);
        expect(outside.attrs?.alignment).toBeNull();
        expect(editor.state.selection).toMatchObject({from: 2, to});
      }
    } finally {
      editor.destroy();
    }
  });

  it('keeps new recovery scoped and does not open unknown schema versions for editing', () => {
    const scope = {tenantId: 'tenant', workspaceId: 'one'};
    expect(articleRecoveryKey('alice', scope, 'doc-1', 'tab-1'))
      .not.toBe(articleRecoveryKey('alice', {...scope, workspaceId: 'two'}, 'doc-1', 'tab-1'));
    expect(articleRecoveryKey('alice', scope, 'doc-1', 'tab-1'))
      .not.toBe(articleRecoveryKey('bob', scope, 'doc-1', 'tab-1'));
    expect(supportsArticleSchema(ARTICLE_SCHEMA.schemaVersion)).toBe(true);
    expect(supportsArticleSchema('article-tiptap-v99')).toBe(false);
  });

  it('preserves the exact canvas version when applying Markdown beside a canvas', () => {
    const canvas = {
      type: 'canvasBlock', attrs: {
        nodeId: 'canvas-node',
        canvasId: 'canvas-id',
        canvasVersionId: 'fixed-version',
        canvasType: 'drawio',
        title: '流程图',
      }
    };
    const editor = new Editor({
      extensions: articleV1Extensions(false, true),
      content: {type: 'doc', content: [{type: 'paragraph', content: [{type: 'text', text: '原正文'}]}, canvas]},
    });
    try {
      const projection = articleMarkdownProjection(editor);
      expect(projection.source).toContain('versionId="fixed-version"');
      const applied = projection.parse(projection.source.replace('原正文', '新正文'));
      expect(applied.content?.[0].content?.[0].text).toBe('新正文');
      expect(applied.content?.[1]).toMatchObject(canvas);
      expect(removedCanvasReferences(editor.getJSON(), applied)).toBe(0);
      expect(() => projection.parse(projection.source.replace('fixed-version', 'other-version'))).toThrow('画布标记无效');
      expect(removedCanvasReferences(editor.getJSON(), projection.parse('新正文'))).toBe(1);
    } finally {
      editor.destroy();
    }
  });

  it('cannot undo private draft edits into the formal branch after switching back', () => {
    const editor = new Editor({
      extensions: articleV1Extensions(),
      content: {type: 'doc', content: [{type: 'paragraph', attrs: {nodeId: 'draft'}}]}
    });
    try {
      editor.commands.insertContent('私有草稿');
      expect(editor.can().undo()).toBe(true);
      replaceEditingBranch(editor, {
        type: 'doc', content: [{
          type: 'paragraph', attrs: {nodeId: 'formal'}, content: [{type: 'text', text: '正式正文'}],
        }]
      });
      expect(editor.getText()).toBe('正式正文');
      expect(editor.can().undo()).toBe(false);
    } finally {
      editor.destroy();
    }
  });
});
