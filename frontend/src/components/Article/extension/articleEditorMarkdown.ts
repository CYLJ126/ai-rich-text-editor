import {createAtomBlockMarkdownSpec, type Editor, Extension, type JSONContent} from '@tiptap/core';
import {isAttachmentId, isAttachmentNode} from './articleAttachmentReference';

const retainedBlock = 'articleRetainedBlock';
const fixedCanvas = 'articleFixedCanvas';

export const ArticleFixedCanvasMarkdown = Extension.create({
  name: fixedCanvas,
  ...createAtomBlockMarkdownSpec({
    nodeName: fixedCanvas,
    name: 'article-canvas',
    parseAttributes: source => {
      const fields = /^nodeId="([A-Za-z0-9_-]+)" canvasId="([A-Za-z0-9_-]+)" versionId="([A-Za-z0-9_-]+)"$/.exec(source);
      return fields ? {nodeId: fields[1], canvasId: fields[2], canvasVersionId: fields[3]} : {};
    },
  }),
});

function canvasKey(node: JSONContent) {
  return node.attrs?.canvasVersionId && [node.attrs?.nodeId, node.attrs?.canvasId, node.attrs.canvasVersionId].join(':');
}

export function removedCanvasReferences(before: JSONContent, after: JSONContent) {
  const keys = (node: JSONContent): string[] => [
    ...(node.type === 'canvasBlock' && canvasKey(node) ? [canvasKey(node)] : []),
    ...(node.content?.flatMap(keys) ?? []),
  ];
  const kept = new Set(keys(after));
  return keys(before).filter(key => !kept.has(key)).length;
}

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
  const originals = new Map<string, JSONContent>();
  const collect = (node: JSONContent) => {
    if (node.type === 'canvasBlock' && canvasKey(node)) originals.set(canvasKey(node), node);
    node.content?.forEach(collect);
  };
  collect(doc);
  const retained = new Map<number, JSONContent>();
  const content = doc.content?.map((node, i) => {
    if (!node.content?.some(child => attachmentReferences(child).length || removedCanvasReferences(child, {type: 'doc'}))) return node;
    const block = {type: 'doc', content: [node]};
    const roundTrip = markdown.parse(markdown.serialize(block));
    if (!removedAttachmentReferences(block, roundTrip) && !removedCanvasReferences(block, roundTrip)) return node;
    const index = i + 1;
    retained.set(index, node);
    return {type: retainedBlock, attrs: {index, blockType: node.type}};
  });
  return {
    source: markdown.serialize({...doc, content}),
    parse(source: string): JSONContent {
      const result = markdown.parse(source);
      const used = new Set<number>();
      const usedCanvases = new Set<string>();
      return {
        ...result, content: result.content?.map(node => {
          if (node.type === fixedCanvas) {
            const key = canvasKey(node);
            const original = originals.get(key);
            if (!original || usedCanvases.has(key)) throw new Error('画布标记无效，请从正文重新插入。');
            usedCanvases.add(key);
            return original;
          }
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
