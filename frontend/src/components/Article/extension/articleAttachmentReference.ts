import {ARTICLE_MAX_ATTACHMENT_REFERENCES, ARTICLE_SCHEMA} from '@/services/arte-article/contract';
import type {JSONContent} from '@tiptap/core';
import type {Fragment, Node} from '@tiptap/pm/model';
import {isAbsoluteHttpUrl} from './MyLink/linkUrl';
import {isImageAlignment} from './image/image-alignment';

export const attachmentNodeTypes = ['image', 'audio', 'video', 'fileAttachment'] as const;
export type AttachmentNodeType = typeof attachmentNodeTypes[number];

export function isAttachmentNode(type: unknown): type is AttachmentNodeType {
  return attachmentNodeTypes.some(name => name === type);
}

export function isAttachmentId(id: unknown): id is string {
  return typeof id === 'string' && /^[A-Za-z0-9_-]{1,64}$/.test(id);
}

export function countArticleAttachmentReferences(content: Node | Fragment, ids?: Set<string>): number {
  let references = 0;
  content.descendants(node => {
    if (!isAttachmentId(node.attrs.attachmentId)) return;
    ids?.add(node.attrs.attachmentId);
    references++;
  });
  return references;
}

export function countArticleJsonAttachments(node: JSONContent): number {
  return Number(isAttachmentId(node.attrs?.attachmentId))
    + (node.content?.reduce((total, child) => total + countArticleJsonAttachments(child), 0) ?? 0);
}

export function remainingArticleAttachmentSlots(doc: Node, replaced?: Fragment): number {
  return Math.max(0, ARTICLE_MAX_ATTACHMENT_REFERENCES - countArticleAttachmentReferences(doc)
    + (replaced ? countArticleAttachmentReferences(replaced) : 0));
}

export function requireArticleAttachmentSlots(doc: Node, incoming: number, replaced?: Fragment) {
  const remaining = remainingArticleAttachmentSlots(doc, replaced);
  if (incoming > remaining) {
    throw new Error(`每版正文最多引用 ${ARTICLE_MAX_ATTACHMENT_REFERENCES} 个附件，本次要插入 ${incoming} 个，还能插入 ${Math.max(0, remaining)} 个。请减少本次插入的文件或移除部分已有附件。`);
  }
}

export function articleAttachmentName(type: string, attrs: Record<string, unknown>): string {
  for (const value of [attrs.name, attrs.alt, attrs.title]) {
    if (typeof value === 'string' && value.trim()) return value;
  }
  return ({image: '图片', audio: '音频', video: '视频'} as Record<string, string>)[type] ?? '附件';
}

/** 复制和 Markdown 只传输附件节点的已知属性。内容块 ID 在目标正文中生成。 */
export function attachmentPresentation(type: AttachmentNodeType, value: unknown): Record<string, unknown> {
  if (!value || typeof value !== 'object') return {};
  const attrs = value as Record<string, unknown>;
  return Object.fromEntries(Object.entries(ARTICLE_SCHEMA.nodes[type].attrs).filter(([key, spec]) => {
    if (key === 'attachmentId' || key === 'nodeId' || !Object.hasOwn(attrs, key)) return false;
    const attr = attrs[key];
    if (attr === null) return spec.nullable;
    if (key === 'src') return attr === '';
    switch (spec.valueType) {
      case 'boolean':
        return typeof attr === 'boolean';
      case 'string':
        return typeof attr === 'string';
      case 'imageAlignment':
        return isImageAlignment(attr);
      case 'mediaUrl':
        return typeof attr === 'string' && (attr === '' || /^https:/i.test(attr) && isAbsoluteHttpUrl(attr));
      case 'positiveInteger':
        return typeof attr === 'number' && Number.isSafeInteger(attr) && attr > 0;
      case 'nonnegativeInteger':
        return typeof attr === 'number' && Number.isSafeInteger(attr) && attr >= 0;
      case 'decimal':
        return typeof attr === 'number' && attr >= 0 && attr <= 100;
      default:
        return false;
    }
  }).map(([key]) => [key, attrs[key]]));
}
