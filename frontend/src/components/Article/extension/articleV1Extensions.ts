import {createAtomBlockMarkdownSpec, Extension, Node} from '@tiptap/core';
import UniqueID from '@tiptap/extension-unique-id';
import {ReactNodeViewRenderer} from '@tiptap/react';
import {ArticleAttachmentView} from './ArticleAttachmentView';
import {ArticleCommentAnchors} from './articleCommentAnchors';
import {TiptapImage} from './image';
import ArticleCanvasNodeView from './ArticleCanvasNodeView';
import {CanvasBlock} from './canvas/canvas';
import {ARTICLE_SCHEMA} from '@/services/arte-article/contract';
import {TiptapAudio} from './audio/audio';
import {defaultExtensions} from './defaultExtensions';
import {TiptapVideo} from './video/video';
import {TiptapYoutube} from './youtube';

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

const ArticleImage = TiptapImage.extend({addNodeView: mediaView});
const ArticleAudio = TiptapAudio.extend({addNodeView: mediaView});
const ArticleVideo = TiptapVideo.extend({addNodeView: mediaView});

/** 新文章编辑器使用的共享节点配置。 */
export function articleV1Extensions(interactiveCanvas = false) {
  return [
    ...defaultExtensions
      .filter(({name}) => name !== 'fileHandler' && name !== 'insecureImagePasteHandler')
      .map(extension => {
        if (extension.name === 'canvasBlock' && !interactiveCanvas) return ArticleCanvasBlock;
        if (extension.name === 'image') return ArticleImage;
        return extension;
      }),
    TiptapYoutube,
    ArticleAudio,
    ArticleVideo,
    ArticleFile,
    ArticleCommentAnchors,
    UniqueID.configure({types: ARTICLE_SCHEMA.nodeIdTypes, attributeName: 'nodeId'}),
    ArticleAttachmentRef,
  ];
}
