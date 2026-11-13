import {Extension} from '@tiptap/core';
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
    ArticleCommentAnchors,
    UniqueID.configure({types: ARTICLE_SCHEMA.nodeIdTypes, attributeName: 'nodeId'}),
    ArticleAttachmentRef,
  ];
}
