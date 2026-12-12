import {Extension} from '@tiptap/core';
import type {PastedAttachments} from '@/services/arte-article/collaboration';
import type {ArticleScope} from '@/services/arte-article/contract';
import {DOMParser, DOMSerializer, Fragment, type Node, type Schema, Slice} from '@tiptap/pm/model';
import {Plugin} from '@tiptap/pm/state';
import {
  type AttachmentNodeType,
  attachmentNodeTypes,
  attachmentPresentation,
  isAttachmentId,
  isAttachmentNode
} from './articleAttachmentReference';

const clipboardAttribute = 'data-arte-article-attachment';
const marker = '\uFFFCarticle-attachment:';

interface ClipboardReference {
  source: ArticleScope;
  type: AttachmentNodeType;
  id: string;
  attrs: Record<string, unknown>;
}

/** 使用 ProseMirror 的剪贴板 HTML 保留附件在段落、列表或表格中的位置。 */
function clipboardProps(schema: Schema, source: ArticleScope) {
  const serializer = DOMSerializer.fromSchema(schema);
  const nodes = {...serializer.nodes};
  for (const type of attachmentNodeTypes) {
    nodes[type] = node => {
      const id = node.attrs.attachmentId;
      if (!isAttachmentId(id)) return serializer.nodes[type](node);
      const reference: ClipboardReference = {source, type, id, attrs: attachmentPresentation(type, node.attrs)};
      return ['p', {[clipboardAttribute]: JSON.stringify(reference)}, node.attrs.name || node.attrs.alt || '文章附件'];
    };
  }
  return {
    clipboardSerializer: new DOMSerializer(nodes, serializer.marks),
    clipboardParser: new DOMParser(schema, [{
      tag: `p[${clipboardAttribute}]`, node: 'paragraph',
      getContent: element => Fragment.from(schema.text(marker + (element as HTMLElement).getAttribute(clipboardAttribute))),
    }, ...DOMParser.fromSchema(schema).rules]),
  };
}

export const ArticleAttachmentClipboard = Extension.create<{ source?: ArticleScope }>({
  name: 'articleAttachmentClipboard',
  addOptions: () => ({}),
  addProseMirrorPlugins() {
    const source = this.options.source;
    return source ? [new Plugin({props: clipboardProps(this.editor.schema, source)})] : [];
  },
});

function reference(node: Node): ClipboardReference | undefined {
  if (!node.isTextblock || !node.textContent.startsWith(marker)) return undefined;
  const data = JSON.parse(node.textContent.slice(marker.length));
  if (!isAttachmentNode(data?.type) || !isAttachmentId(data.id)
    || typeof data.source?.tenantId !== 'string' || typeof data.source.workspaceId !== 'string') {
    throw new Error('剪贴板中的文章附件引用无效。');
  }
  return data;
}

function restoreFragment(content: Fragment, mapping: PastedAttachments): Fragment {
  const restored: Node[] = [];
  content.forEach(node => {
    const item = reference(node);
    if (item) {
      const attachment = Object.hasOwn(mapping, item.id) ? mapping[item.id] : undefined;
      if (!isAttachmentId(attachment?.id)) throw new Error('有文章附件无法粘贴。');
      const type = attachment.mediaType === 'application/octet-stream' ? 'fileAttachment' : attachment.mediaType.split('/')[0];
      if (type !== item.type) throw new Error('剪贴板中的附件类型与原附件不一致。');
      restored.push(node.type.schema.nodes[item.type].create({
        ...attachmentPresentation(item.type, item.attrs), attachmentId: attachment.id,
      }));
    } else {
      restored.push(node.isLeaf ? node : node.copy(restoreFragment(node.content, mapping)));
    }
  });
  return Fragment.fromArray(restored);
}

export function hasArticleAttachmentClipboard(data: DataTransfer | null): boolean {
  return !!data?.getData?.('text/html')?.includes(clipboardAttribute);
}

export function readArticleAttachmentClipboard(slice: Slice) {
  const refs: ClipboardReference[] = [];
  slice.content.descendants(node => {
    const item = reference(node);
    if (item) refs.push(item);
  });
  if (!refs.length) return undefined;
  const {source} = refs[0];
  if (refs.some(item => item.source.tenantId !== source.tenantId
    || item.source.workspaceId !== source.workspaceId)) throw new Error('剪贴板中的文章附件范围无效。');
  return {
    source,
    ids: [...new Set(refs.map(item => item.id))],
    referenceCount: refs.length,
    restore: (mapping: PastedAttachments) => new Slice(restoreFragment(slice.content, mapping), slice.openStart, slice.openEnd),
  };
}

