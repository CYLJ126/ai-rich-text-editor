import {Dropdown} from 'antd';
import {AlignCenter, AlignLeft, AlignRight, CopyIcon, EditIcon, Maximize2Icon, TrashIcon} from 'lucide-react';
import {useState} from 'react';
import ArticleTooltip from '@/components/Article/components/ArticleTooltip';
import {
  articleBlockToolbarButtonClassName,
  articleBlockToolbarClassName,
  articleBlockToolbarIconClassName,
} from '@/components/Article/components/articleNodeActionStyles';
import {Button} from '@/components/ui/button';
import {i18nText} from '@/utils/i18n';
import {type ImageAlignment, imageAlignments, isImageAlignment} from './image-alignment';
import {useImageClipboard} from './useImageClipboard';

const alignmentIcons = {left: AlignLeft, center: AlignCenter, right: AlignRight};

interface ImageActionsProps {
  src: string;
  alignment: ImageAlignment;
  onAlign: (alignment: ImageAlignment) => void;
  onPreview: () => void;
  onEdit: () => void;
  onDelete: () => void;
}

export function ImageActions({src, alignment, onAlign, onPreview, onEdit, onDelete}: ImageActionsProps) {
  const {copying, copyImage} = useImageClipboard();
  const [alignmentOpen, setAlignmentOpen] = useState(false);
  const AlignmentIcon = alignmentIcons[alignment];
  const actions = [
    {key: 'preview', label: i18nText('app.article.image.actions.preview'), Icon: Maximize2Icon, onClick: onPreview},
    {
      key: 'copy', label: i18nText('app.article.image.imagepreview.539ae68a'), Icon: CopyIcon,
      onClick: () => void copyImage(src), disabled: copying
    },
    {key: 'edit', label: i18nText('app.article.image.imageinputdialog.aba31061'), Icon: EditIcon, onClick: onEdit},
    {
      key: 'delete',
      label: i18nText('app.article.image.actions.delete'),
      Icon: TrashIcon,
      onClick: onDelete,
      destructive: true
    },
  ];

  return <div className={`pointer-events-none absolute inset-x-0 bottom-full z-30 flex ${
    alignment === 'left' ? 'justify-end-safe' : 'justify-end'
  } ${alignmentOpen ? 'visible' : 'invisible group-hover/image:visible group-focus-visible/image:visible group-has-[:focus-visible]/image:visible'}`}
              contentEditable={false}>
    <div className="pointer-events-auto pb-[5px]">
      <div role="toolbar" aria-label={i18nText('app.article.image.actions.toolbar')}
           className={articleBlockToolbarClassName}
           onMouseDown={(event) => event.preventDefault()}>
        <Dropdown
          onOpenChange={setAlignmentOpen}
          trigger={['hover', 'click']}
          placement="topRight"
          menu={{
            items: imageAlignments.map(key => {
              const Icon = alignmentIcons[key];
              return {key, label: i18nText(`app.article.image.alignment.${key}`), icon: <Icon className="size-4"/>};
            }),
            selectable: true,
            selectedKeys: [alignment],
            onClick: ({key}) => {
              if (isImageAlignment(key)) onAlign(key);
            },
          }}
        >
          <Button type="button" variant="secondary" size="icon" aria-haspopup="menu"
                  aria-label={i18nText('app.article.image.alignment.title')}
                  className={articleBlockToolbarButtonClassName}>
            <AlignmentIcon className={articleBlockToolbarIconClassName} strokeWidth={3} aria-hidden="true"/>
          </Button>
        </Dropdown>
        {actions.map(({key, label, Icon, onClick, disabled, destructive}) => (
          <ArticleTooltip key={key} label={label} placement="top">
            <Button type="button" variant={destructive ? 'destructive' : 'secondary'} size="icon"
                    className={articleBlockToolbarButtonClassName} disabled={disabled} onClick={onClick}>
              <Icon className={articleBlockToolbarIconClassName} strokeWidth={3} aria-hidden="true"/>
            </Button>
          </ArticleTooltip>
        ))}
      </div>
    </div>
  </div>;
}
