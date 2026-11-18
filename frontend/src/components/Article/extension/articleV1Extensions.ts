import {createAtomBlockMarkdownSpec, Extension, getExtensionField, Node, type NodeConfig} from '@tiptap/core';
import UniqueID from '@tiptap/extension-unique-id';
import {ReactNodeViewRenderer} from '@tiptap/react';
import {ArticleAttachmentView} from './ArticleAttachmentView';
import {ArticleCommentAnchors} from './articleCommentAnchors';
import {TiptapImage} from './image';
import ArticleCanvasNodeView from './ArticleCanvasNodeView';
import {CanvasBlock} from './canvas/canvas';
import {ArticleFixedCanvasView} from './canvas/ArticleFixedCanvasView';
import {ARTICLE_SCHEMA} from '@/services/arte-article/contract';
import {articleRandomId} from '@/services/arte-article/browserCrypto';
import {TiptapAudio} from './audio/audio';
import {defaultExtensions} from './defaultExtensions';
import {TiptapVideo} from './video/video';
import {TiptapYoutube} from './youtube';
import {attachmentPresentation, isAttachmentId, isAttachmentNode} from './articleAttachmentReference';
import {ArticleFixedCanvasMarkdown, ArticleRetainedBlockMarkdown} from './articleEditorMarkdown';

const ArticleAttachmentRef = Extension.create({
  name: 'articleAttachmentRef',
  addGlobalAttributes() {
    return [{
      types: ARTICLE_SCHEMA.attachmentTypes,
      // HTML 不能声明已受权附件。引用只通过正式 JSON 和受权上传／引用命令产生。
      attributes: {attachmentId: {default: null, rendered: false, parseHTML: () => null}},
    }];
  },
});

const ArticleCanvasBlock = CanvasBlock.extend({
  addNodeView: () => ReactNodeViewRenderer(ArticleCanvasNodeView),
});

const legacyCanvasMarkdown = getExtensionField<NonNullable<NodeConfig['renderMarkdown']>>(CanvasBlock, 'renderMarkdown');
const ArticleVersionedCanvasBlock = CanvasBlock.extend({
  addAttributes() {
    return {
      ...this.parent?.(),
      canvasId: {default: null, rendered: false, parseHTML: () => null},
      canvasVersionId: {default: null, rendered: false, parseHTML: () => null},
    };
  },
  addNodeView: () => ReactNodeViewRenderer(ArticleFixedCanvasView),
  renderMarkdown(node, helpers, context) {
    const attrs = node.attrs;
    if (attrs?.canvasId && attrs?.canvasVersionId && attrs?.nodeId) {
      return `:::article-canvas {nodeId="${attrs.nodeId}" canvasId="${attrs.canvasId}" versionId="${attrs.canvasVersionId}"} :::`;
    }
    return legacyCanvasMarkdown(node, helpers, context);
  },
});

const mediaView = () => ReactNodeViewRenderer(ArticleAttachmentView, {attrs: () => ({contentEditable: 'false'})});
const ArticleFile = Node.create({
  name: 'fileAttachment',
  group: 'block',
  atom: true,
  addAttributes() {
    return {name: {default: '附件', rendered: false}};
  },
  renderHTML({node}) {
    return ['span', {}, node.attrs.name];
  },
  markdownTokenName: 'fileAttachment',
  ...createAtomBlockMarkdownSpec({
    nodeName: 'fileAttachment',
    name: 'attachment',
    allowedAttributes: ['attachmentId', 'name'],
    requiredAttributes: ['attachmentId'],
    parseAttributes: source => {
      const fields = /^id="([A-Za-z0-9_-]{1,64})" name="([^"]*)"$/.exec(source);
      if (!fields) return {};
      try {
        return {attachmentId: fields[1], name: decodeURIComponent(fields[2])};
      } catch {
        return {};
      }
    },
    serializeAttributes: ({attachmentId, name}) => `id="${attachmentId}" name="${encodeURIComponent(name)}"`,
  }),
  addNodeView: mediaView,
});

const privateMediaMarkdown = createAtomBlockMarkdownSpec({
  nodeName: 'articlePrivateMedia',
  name: 'article-media',
  requiredAttributes: ['type', 'attachmentId'],
  parseAttributes: source => {
    const fields = /^type="(image|audio|video)" id="([A-Za-z0-9_-]{1,64})" attrs="([^"]*)"$/.exec(source);
    if (!fields) return {};
    try {
      return {type: fields[1], attachmentId: fields[2], presentation: JSON.parse(decodeURIComponent(fields[3]))};
    } catch {
      return {};
    }
  },
  serializeAttributes: ({type, attachmentId, presentation}) =>
    `type="${type}" id="${attachmentId}" attrs="${encodeURIComponent(JSON.stringify(presentation))}"`,
});

const ArticlePrivateMediaMarkdown = Extension.create({
  name: 'articlePrivateMedia',
  markdownTokenizer: privateMediaMarkdown.markdownTokenizer,
  parseMarkdown(token, helpers) {
    const {type, attachmentId, presentation} = token.attributes ?? {};
    if (!isAttachmentNode(type) || type === 'fileAttachment' || !isAttachmentId(attachmentId)) return [];
    return helpers.createNode(type, {...attachmentPresentation(type, presentation), attachmentId});
  },
});

function withArticleMedia(extension: Node) {
  const renderExternal = getExtensionField<NonNullable<NodeConfig['renderMarkdown']>>(extension, 'renderMarkdown');
  return extension.extend({
    addNodeView: mediaView,
    renderMarkdown(node, helpers, context) {
      const {type, attrs} = node;
      if (!isAttachmentNode(type) || !isAttachmentId(attrs?.attachmentId)) {
        return renderExternal?.(node, helpers, context) ?? '';
      }
      return privateMediaMarkdown.renderMarkdown({
        attrs: {
          type, attachmentId: attrs.attachmentId, presentation: attachmentPresentation(type, attrs),
        }
      });
    },
  });
}

const ArticleImage = withArticleMedia(TiptapImage);
const ArticleAudio = withArticleMedia(TiptapAudio);
const ArticleVideo = withArticleMedia(TiptapVideo);

/** 新文章编辑器使用的共享节点配置。 */
export function articleV1Extensions(interactiveCanvas = false, versionedCanvas = false) {
  return [
    ...defaultExtensions
      .filter(({name}) => name !== 'fileHandler' && name !== 'insecureImagePasteHandler')
      .map(extension => {
        if (extension.name === 'canvasBlock' && versionedCanvas) return ArticleVersionedCanvasBlock;
        if (extension.name === 'canvasBlock' && !interactiveCanvas) return ArticleCanvasBlock;
        if (extension.name === 'image') return ArticleImage;
        return extension;
      }),
    TiptapYoutube,
    ArticleAudio,
    ArticleVideo,
    ArticleFile,
    ArticlePrivateMediaMarkdown,
    ArticleRetainedBlockMarkdown,
    ...versionedCanvas ? [ArticleFixedCanvasMarkdown] : [],
    ArticleCommentAnchors,
    UniqueID.configure({types: ARTICLE_SCHEMA.nodeIdTypes, attributeName: 'nodeId', generateID: articleRandomId}),
    ArticleAttachmentRef,
  ];
}
