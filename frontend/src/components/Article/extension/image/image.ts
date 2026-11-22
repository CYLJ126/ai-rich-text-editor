import {getExtensionField, type NodeConfig} from '@tiptap/core';
import Image from '@tiptap/extension-image';
import {ReactNodeViewRenderer} from '@tiptap/react';
import {escape as escapeHtml} from 'lodash';
import {imageAlignmentMargins, isImageAlignment} from './image-alignment';
import {ImageView} from './image-view';

const renderImageMarkdown = getExtensionField<NonNullable<NodeConfig['renderMarkdown']>>(Image, 'renderMarkdown');

function alignmentHtml(alignment: unknown) {
  if (!isImageAlignment(alignment)) return {};
  const {marginLeft, marginRight} = imageAlignmentMargins(alignment);
  return {
    'data-image-align': alignment,
    style: `display:block;margin-left:${marginLeft};margin-right:${marginRight}`,
  };
}

export const TiptapImage = Image.extend({
  addAttributes() {
    return {
      ...this.parent?.(),
      alignment: {
        default: null,
        parseHTML: (element) => {
          const value = element.getAttribute('data-image-align');
          return isImageAlignment(value) ? value : null;
        },
        renderHTML: attrs => alignmentHtml(attrs.alignment),
      },
    };
  },
  renderMarkdown(node, helpers, context) {
    const {alignment, src, alt, title, width, height} = node.attrs ?? {};
    if (!isImageAlignment(alignment) || !src) return renderImageMarkdown(node, helpers, context);
    const attributes = Object.entries({src, alt, title, width, height, ...alignmentHtml(alignment)})
      .filter(([, value]) => value != null)
      .map(([name, value]) => `${name}="${escapeHtml(String(value))}"`)
      .join(' ');
    return `<img ${attributes}>`;
  },
  addNodeView() {
    return ReactNodeViewRenderer(ImageView, {
      className: 'not-prose',
      attrs: () => ({contentEditable: 'false'}),
    });
  },
}).configure({
  allowBase64: false,
  resize: false,
  HTMLAttributes: {
    class: 'tiptap-img',
  },
});
