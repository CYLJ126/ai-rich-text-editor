import {type Editor, getMarkRange, type Range} from '@tiptap/core';
import Link from '@tiptap/extension-link';
import type {Mark} from '@tiptap/pm/model';
import {ARTICLE_SCHEMA} from '@/services/arte-article/contract';
import {i18nText} from '@/utils/i18n';
import {showLinkEditDialog} from './LinkEditDialog';
import {createLinkHoverPlugin} from './LinkHoverPreview';

const linkFormatting = {
  class: ARTICLE_SCHEMA.marks.link.attrs.class.default,
  rel: ARTICLE_SCHEMA.marks.link.attrs.rel.default,
};

const MyLink = Link.extend({
  addProseMirrorPlugins() {
    return [
      ...(this.parent?.() ?? []),
      createLinkHoverPlugin({
        onEdit: range => {
          this.editor.commands.setTextSelection(range);
          toggleLink(this.editor);
        },
        onRemove: range => removeLink(this.editor, range),
      }),
    ];
  },
});

export const configureLink = () => {
  return [
    MyLink.configure({
      openOnClick: true,
      autolink: true,
      defaultProtocol: 'https',
      // `protocols` is only for custom schemes. linkifyjs and Tiptap already
      // support http/https, and registering them again for every editor emits
      // an initialization warning once the first editor has used linkifyjs.
      shouldAutoLink: (url: string) => {
        // 避免 linkify 将“安装.net”等中文文本误判为裸域名。
        return /^https?:\/\/\S+$/i.test(url);
      },
      HTMLAttributes: linkFormatting,
    }),
  ];
};

export function repairArticleLinkFormatting(editor: Editor | null) {
  if (!editor || editor.isDestroyed) return undefined;
  const {doc, schema, tr} = editor.state;
  const link = schema.marks.link;
  if (!link) return undefined;

  doc.descendants((node, pos) => {
    const mark = link.isInSet(node.marks);
    if (!mark || mark.attrs.class === linkFormatting.class && mark.attrs.rel === linkFormatting.rel) return;
    tr.removeMark(pos, pos + node.nodeSize, mark);
    tr.addMark(pos, pos + node.nodeSize, link.create({...mark.attrs, ...linkFormatting}));
  });
  if (!tr.docChanged) return undefined;

  // 保存会直接采用修复后的快照，避免再次触发编辑回调或单独产生一条撤销记录。
  editor.view.dispatch(tr.setMeta('preventUpdate', true).setMeta('addToHistory', false).setMeta('preventAutolink', true));
  return editor.getJSON();
}

interface LinkEditTarget {
  from: number;
  to: number;
  text: string;
  marks: readonly Mark[];
  isEditing: boolean;
}

function getLinkEditTarget(editor: Editor): LinkEditTarget {
  const {doc, selection, schema} = editor.state;
  const linkType = schema.marks.link;
  const linkRange = linkType
    ? getMarkRange(selection.$from, linkType)
    : undefined;
  const shouldEditWholeLink = editor.isActive('link') && linkRange;
  const from = shouldEditWholeLink ? linkRange.from : selection.from;
  const to = shouldEditWholeLink ? linkRange.to : selection.to;
  const $from = doc.resolve(from);

  return {
    from,
    to,
    text: doc.textBetween(from, to, ' '),
    marks: $from.nodeAfter?.marks ?? $from.marks(),
    isEditing: Boolean(shouldEditWholeLink),
  };
}

function toMarkJson(marks: readonly Mark[]) {
  return marks
    .filter((mark) => mark.type.name !== 'link')
    .map((mark) => ({type: mark.type.name, attrs: mark.attrs}));
}

function replaceLinkText(
  editor: Editor,
  target: LinkEditTarget,
  text: string,
  href?: string,
) {
  const marks = toMarkJson(target.marks);
  if (href) {
    const original = target.isEditing ? target.marks.find(mark => mark.type.name === 'link') : undefined;
    marks.push({type: 'link', attrs: {...original?.attrs, ...linkFormatting, href}});
  }

  return editor
    .chain()
    .focus()
    .insertContentAt(
      {from: target.from, to: target.to},
      {type: 'text', text, marks},
    )
    .setTextSelection(target.from + text.length)
    .run();
}

function removeLink(editor: Editor, range: Range) {
  if (editor.isDestroyed || !editor.isEditable) return false;
  return editor.chain().focus().setTextSelection(range).unsetLink().setTextSelection(range.to).run();
}

export function toggleLink(editor: Editor) {
  if (editor.isDestroyed) return;

  const target = getLinkEditTarget(editor);
  const previousUrl = target.isEditing
    ? String(editor.getAttributes('link').href ?? '')
    : '';

  showLinkEditDialog({
    initialText: target.text,
    initialUrl: previousUrl,
    isEditing: target.isEditing,
    articleShortcuts: !!editor.view.dom.closest('[data-article-writing-editor]'),
    onSubmit: ({text, url}) => {
      if (editor.isDestroyed || !editor.isEditable) return '当前正文不可编辑。';
      try {
        if (text !== target.text) {
          return replaceLinkText(editor, target, text, url)
            ? undefined
            : i18nText('app.article.mylink.bf9e0257');
        }

        const applied = editor
          .chain()
          .focus()
          .setTextSelection({from: target.from, to: target.to})
          .setLink({href: url, ...linkFormatting})
          .setTextSelection(target.to)
          .run();
        return applied ? undefined : i18nText('app.article.mylink.bf9e0257');
      } catch (error) {
        const detail = error instanceof Error ? error.message : String(error);
        return `${i18nText('app.article.mylink.bf9e0257')} ${detail}`;
      }
    },
    onRemove: () => {
      if (editor.isDestroyed || !editor.isEditable) return '当前正文不可编辑。';
      try {
        const removed = removeLink(editor, target);
        return removed ? undefined : i18nText('app.article.mylink.bf9e0257');
      } catch (error) {
        const detail = error instanceof Error ? error.message : String(error);
        return `${i18nText('app.article.mylink.bf9e0257')} ${detail}`;
      }
    },
  });
}
