import {Extension} from '@tiptap/core';
import UniqueID from '@tiptap/extension-unique-id';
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

/** 供同一个 BasicWriting 编辑器采用的新内容配置；AC0 不切换页面数据或执行旧 AI。 */
export function articleV1Extensions() {
  return [
    ...defaultExtensions.filter(({name}) => name !== 'fileHandler' && name !== 'insecureImagePasteHandler'),
    TiptapYoutube,
    TiptapAudio,
    TiptapVideo,
    UniqueID.configure({types: ARTICLE_SCHEMA.nodeIdTypes, attributeName: 'nodeId'}),
    ArticleAttachmentRef,
  ];
}
