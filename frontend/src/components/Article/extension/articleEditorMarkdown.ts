import {createAtomBlockMarkdownSpec, type Editor, Extension, type JSONContent} from '@tiptap/core';
import {isAttachmentId, isAttachmentNode} from './articleAttachmentReference';

const retainedBlock = 'articleRetainedBlock';

export const ArticleRetainedBlockMarkdown = Extension.create({
  name: retainedBlock,
  ...createAtomBlockMarkdownSpec({
    nodeName: retainedBlock,
    name: 'article-block',
    requiredAttributes: ['index', 'blockType'],
    parseAttributes: source => {
      const fields = /^index="([1-9]\d*)" type="([A-Za-z]+)"$/.exec(source);
      return fields ? {index: Number(fields[1]), blockType: fields[2]} : {};
    },
    serializeAttributes: ({index, blockType}) => `index="${index}" type="${blockType}"`,
  }),
});

function attachmentReferences(node: JSONContent): string[] {
  if (isAttachmentNode(node.type) && isAttachmentId(node.attrs?.attachmentId)) {
    return [`${node.type}:${node.attrs.attachmentId}`];
  }
  return node.content?.flatMap(attachmentReferences) ?? [];
}

export function removedAttachmentReferences(before: JSONContent, after: JSONContent): number {
  const remaining = new Map<string, number>();
  for (const key of attachmentReferences(after)) remaining.set(key, (remaining.get(key) ?? 0) + 1);
  let removed = 0;
  for (const key of attachmentReferences(before)) {
    const count = remaining.get(key) ?? 0;
    if (count) remaining.set(key, count - 1);
    else removed++;
  }
  return removed;
}

/** 普通 Markdown 无法保留某块的附件时，用当前正文中的原块作为 Markdown 占位。 */
export function articleMarkdownProjection(editor: Editor) {
  const markdown = editor.markdown;
  if (!markdown) throw new Error('Markdown 转换暂不可用。');
  const doc = editor.getJSON();
  const retained = new Map<number, JSONContent>();
  const content = doc.content?.map((node, i) => {
    if (!node.content?.some(child => attachmentReferences(child).length)) return node;
    const block = {type: 'doc', content: [node]};
    const roundTrip = markdown.parse(markdown.serialize(block));
    if (!removedAttachmentReferences(block, roundTrip)) return node;
    const index = i + 1;
    retained.set(index, node);
    return {type: retainedBlock, attrs: {index, blockType: node.type}};
  });
  return {
    source: markdown.serialize({...doc, content}),
    parse(source: string): JSONContent {
      const result = markdown.parse(source);
      const used = new Set<number>();
      return {
        ...result, content: result.content?.map(node => {
          if (node.type !== retainedBlock) return node;
          const index = node.attrs?.index;
          const original = retained.get(index);
          if (!original || original.type !== node.attrs?.blockType || used.has(index)) {
            throw new Error('包含附件的内容块引用无效。');
          }
          used.add(index);
          return original;
        })
      };
    },
  };
}
