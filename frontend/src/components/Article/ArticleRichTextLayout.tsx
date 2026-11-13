import {
  AppstoreFilled,
  AppstoreOutlined,
  BookOutlined,
  CommentOutlined,
  DownloadOutlined,
  EditOutlined,
  FileUnknownOutlined,
  FileWordOutlined,
  FolderOutlined,
  HistoryOutlined,
  HomeOutlined,
  LayoutOutlined,
  MediumOutlined,
  MenuOutlined,
  MessageOutlined,
  PictureOutlined,
  SaveOutlined,
  SendOutlined,
  ShareAltOutlined,
  SplitCellsOutlined,
  TableOutlined,
  TagsOutlined,
  ThunderboltOutlined,
} from '@ant-design/icons';
import type {Editor} from '@tiptap/core';
import {Button, Checkbox, Input, Popover, Slider, Splitter} from 'antd';
import {type ClipboardEvent, type ReactNode, type RefObject, useEffect, useRef, useState} from 'react';
import MyColorPicker from '@/components/MyColorPicker';
import RightSidebar, {type SidePanel} from '@/components/RightSidebar';
import {useLayoutMenu} from '@/contexts/LayoutMenuContext';
import type {OperationMode, PasteStyleStorage, ToolbarButtonItem} from '@/types/rt.type';
import {i18nText} from '@/utils/i18n';
import ArticleMetaInfo from './components/article/ArticleMetaInfo';
import {FloatingQuickActions} from './components/editor/FloatingQuickActions';
import {BubbleToolbarButton} from './components/editor/menus/BubbleToolbarButton';
import {DropdownToolbarButton} from './components/editor/menus/DropdownToolbarButton';
import ToolbarButtonGroup from './components/editor/menus/ToolbarButtonGroup';
import {useRichTextToolbar} from './components/editor/RichTextContext';
import rawStyles from './components/editor/RawTextArea.less';
import TableOfContents from './components/sidebar/TableOfContents';
import {useInsertTable} from './extension/table/InsertTableModal';
import styles from './RichTextEditor.less';

type Format = 'rich' | 'markdown' | 'split';
const defaultArticleWidth = 1123;
const maxArticleWidth = 2000;
const fullWidthStop = 2200;
const fullWidthThreshold = (maxArticleWidth + fullWidthStop) / 2;
const title = (key: string) => i18nText(`app.article.article.richtexteditor.${key}`);
const pasteOptions = [
  ['fontFamily', 'ff88c1b3'], ['fontSize', 'dfb05fb1'], ['color', '753f5191'],
  ['backgroundColor', '5a542f71'], ['fontWeight', '063fe6cb'], ['fontStyle', '6dca2349'],
  ['textDecoration', 'b16bb3a4'],
] as const;
const viewOptions = [
  {value: 'markdown', label: title('a1f72f28')}, {value: 'split', label: title('4c0f72e8')},
  {value: 'rich', label: title('085675d0')},
];
const sidebarTabs = [
  {id: 'toc', name: i18nText('app.article.basicwriting.3b9e7e6b'), icon: <MenuOutlined/>},
  {id: 'catalog', name: i18nText('app.article.basicwriting.373c02f4'), icon: <FolderOutlined/>},
  {id: 'aiChat', name: 'AI Chat', icon: <MessageOutlined/>},
  {id: 'comments', name: i18nText('app.article.basicwriting.3ce391de'), icon: <CommentOutlined/>},
  {id: 'writeManage', name: i18nText('app.article.basicwriting.574a5bae'), icon: <FileWordOutlined/>},
  {id: 'tagManage', name: i18nText('app.article.basicwriting.01999ddb'), icon: <TagsOutlined/>},
  {id: 'versionManage', name: i18nText('app.article.basicwriting.2467722a'), icon: <HistoryOutlined/>},
];

function readPreference<T>(key: string, fallback: T): T {
  try {
    return JSON.parse(localStorage.getItem(key) ?? 'null') ?? fallback;
  } catch {
    return fallback;
  }
}

interface Props {
  editor: Editor | null;
  editorRef: RefObject<Editor | null>;
  articleTitle: string;
  onTitle: (value: string) => void;
  mode: OperationMode;
  onMode: (value: OperationMode) => void;
  format: Format;
  onFormat: (value: Format) => void;
  markdown: string;
  markdownDirty: boolean;
  onMarkdown: (value: string) => void;
  onMarkdownPaste: (event: ClipboardEvent<HTMLTextAreaElement>) => void;
  onApplyMarkdown: () => void;
  onResetMarkdown: () => void;
  onLeave: () => void;
  onSave: () => void;
  onCover?: () => void;
  coverDisabled?: boolean;
  hasCover: boolean;
  onShare?: () => void;
  onComment?: () => void;
  onTranslate?: (wholeBlock: boolean) => void;
  onContinue?: () => void;
  onExport?: (value: 'markdown' | 'pdf') => void;
  markdownExportable: boolean;
  editable: boolean;
  canWrite: boolean;
  saving: boolean;
  meta: React.ComponentProps<typeof ArticleMetaInfo>;
  richContent: ReactNode;
  feedback: ReactNode;
}

export function ArticleRichTextLayout({
                                        editor,
                                        editorRef,
                                        articleTitle,
                                        onTitle,
                                        mode,
                                        onMode,
                                        format,
                                        onFormat,
                                        markdown,
                                        markdownDirty,
                                        onMarkdown,
                                        onMarkdownPaste,
                                        onApplyMarkdown,
                                        onResetMarkdown,
                                        onLeave,
                                        onSave,
                                        onCover,
                                        coverDisabled,
                                        hasCover,
                                        onShare,
                                        onComment,
                                        onTranslate,
                                        onContinue,
                                        onExport,
                                        markdownExportable,
                                        editable,
                                        canWrite,
                                        saving,
                                        meta,
                                        richContent,
                                        feedback
                                      }: Props) {
  const {visible, toggleMenu} = useLayoutMenu();
  const containerRef = useRef<HTMLDivElement>(null);
  const [showMeta, setShowMeta] = useState(true);
  const [showScrollbar, setShowScrollbar] = useState(() => readPreference('edit-showArticleScrollbar', true));
  const [width, setWidth] = useState(() => {
    const saved = readPreference('richText-editor-width', defaultArticleWidth);
    return Number.isFinite(saved) && saved >= 0 ? Math.min(saved, maxArticleWidth) : defaultArticleWidth;
  });
  const [background, setBackground] = useState(() => readPreference('richText-editor-style', {backgroundColor: ''}));
  const [pasteStyles, setPasteStyles] = useState<string[]>(() => readPreference('paste-style-on-paste', []));
  const [splitSizes, setSplitSizes] = useState<(number | string)[]>(['50%', '50%']);
  const [sidebarCollapsed, setSidebarCollapsed] = useState(false);
  const {insertTableModal, handleOpenInsertModal} = useInsertTable(editorRef);
  const editorButtons = useRichTextToolbar(editorRef, onComment, onTranslate);
  const richEditable = canWrite && format !== 'markdown';
  const formatting = editorButtons.filter(({key}) => (key !== 'text-translate' || !!onTranslate)
    && (key !== 'add-comment' || !!onComment));
  const commentButtons = formatting.filter(({key}) => key === 'add-comment');
  const bubbleButtons = richEditable ? formatting : commentButtons;
  const modeOptions = [
    {value: 'edit', label: title('1a3b2c4c'), icon: <EditOutlined/>, disabled: !editable},
    {value: 'revise', label: title('4c5df57d'), icon: <CommentOutlined/>, disabled: !onComment},
    {value: 'read', label: title('64c78d0a'), icon: <BookOutlined/>},
  ];
  const active = modeOptions.find(option => option.value === mode) ?? modeOptions[2];

  useEffect(() => {
    if (!editor) return;
    const storage = editor.storage as { pasteStyleHandler?: PasteStyleStorage };
    storage.pasteStyleHandler?.setOptions(Object.fromEntries(pasteOptions.map(([key]) => [key, pasteStyles.includes(key)])));
  }, [editor, pasteStyles]);

  const updatePageWidth = (value: number) => {
    setWidth(value);
    localStorage.setItem('richText-editor-width', JSON.stringify(value));
  };

  const operationButtons: ToolbarButtonItem[] = [
    {
      key: 'menu', label: title(visible ? 'hideSideMenu' : 'showSideMenu'),
      icon: visible ? <AppstoreOutlined/> : <AppstoreFilled/>, onClick: toggleMenu
    },
    {key: 'home', label: title('871b7b7d'), icon: <HomeOutlined/>, onClick: onLeave},
    ...(onCover ? [{
      key: 'cover', label: title(hasCover ? '6efad4b2' : '54070f86'), icon: <PictureOutlined/>,
      disabled: coverDisabled, tooltip: coverDisabled ? '请先保存正文' : undefined, onClick: onCover
    }] : []),
    {
      key: 'view', label: title('00c51681'), renderCustom: () =>
        <DropdownToolbarButton icon={<SplitCellsOutlined/>} ariaLabel={title('00c51681')} activeValue={format}
                               options={viewOptions} onSelect={value => onFormat(value as Format)}/>
    },
    {
      key: 'width', label: title('0a8ad355'), renderCustom: () =>
        <Popover trigger={['hover', 'click']} placement="bottomLeft" title={title('0a8ad355')}
                 styles={{
                   container: {
                     width: 350,
                     height: 100,
                     maxWidth: 'calc(100vw - 16px)',
                     boxSizing: 'border-box'
                   }
                 }}
                 content={<div className={styles.pageWidthSlider} onKeyDownCapture={event => {
                   const moveToFull = width === maxArticleWidth && ['ArrowRight', 'ArrowUp'].includes(event.key);
                   const moveToFixed = width === 0 && ['ArrowLeft', 'ArrowDown'].includes(event.key);
                   if (!moveToFull && !moveToFixed) return;
                   event.preventDefault();
                   event.stopPropagation();
                   updatePageWidth(moveToFull ? 0 : maxArticleWidth);
                 }}>
                   <Slider ariaLabelForHandle={title('0a8ad355')} min={400} max={fullWidthStop}
                           value={width || fullWidthStop}
                           marks={{
                             400: '400', 794: 'A4', [defaultArticleWidth]: 'A3', 1600: '1600',
                             [maxArticleWidth]: '2000', [fullWidthStop]: 'full'
                           }}
                           ariaValueTextFormatterForHandle={value => value === fullWidthStop ? 'full' : `${value} px`}
                           tooltip={{formatter: value => value === fullWidthStop ? 'full' : value}}
                           onChange={value => updatePageWidth(value >= fullWidthThreshold ? 0 : Math.min(value, maxArticleWidth))}/>
                 </div>}
        >
          <Button size="small" icon={<LayoutOutlined/>} aria-label={title('0a8ad355')}/>
        </Popover>
    },
    {
      key: 'color', label: title('5df51bee'), renderCustom: () =>
        <Button size="small" aria-label={title('5df51bee')} icon={<MyColorPicker value={background.backgroundColor}
                                                                                 initialColorOptions={['#FFFFFF', '#F2F1E8', '#FEF7E0', '#E8F0E6', '#DBEDFA', '#F3E8F0', '#EAE4F3', '#FDF2E3']}
                                                                                 notify={backgroundColor => {
                                                                                   const next = {
                                                                                     ...background,
                                                                                     backgroundColor
                                                                                   };
                                                                                   setBackground(next);
                                                                                   localStorage.setItem('richText-editor-style', JSON.stringify(next));
                                                                                 }}/>}/>
    },
    ...(mode === 'edit' && editable ? [
      {key: 'to-markdown', label: title('02d2ccab'), icon: <MediumOutlined/>, onClick: () => onFormat('split')},
      {
        key: 'save',
        label: title('1efcfc72'),
        icon: <SaveOutlined/>,
        disabled: !canWrite,
        loading: saving,
        onClick: onSave
      },
      {
        key: 'paste', label: title('3e2a3e24'), renderCustom: () =>
          <Popover trigger={['hover', 'click']} placement="bottomLeft" title={title('3e2a3e24')}
                   content={<Checkbox.Group<string> style={{display: 'flex', flexDirection: 'column', gap: 6}}
                                                    value={pasteStyles} options={pasteOptions.map(([value, label]) => ({
                     value,
                     label: title(label)
                   }))}
                                                    onChange={values => {
                                                      setPasteStyles(values);
                                                      localStorage.setItem('paste-style-on-paste', JSON.stringify(values));
                                                    }}/>}
          >
            <Button size="small" icon={<FileUnknownOutlined/>} aria-label={title('3e2a3e24')}/>
          </Popover>
      },
      {
        key: 'to-rich', label: title('a04c4cbf'), renderCustom: () => <Button size="small" icon={<SendOutlined/>}
                                                                              aria-label={title('a04c4cbf')}
                                                                              title={title('a04c4cbf')}
                                                                              disabled={!markdownDirty}
                                                                              onClick={onApplyMarkdown}/>
      },
    ] : []),
    ...(onExport ? [{
      key: 'export', label: title('cf9fa79d'), renderCustom: () =>
        <DropdownToolbarButton icon={<DownloadOutlined/>} ariaLabel={title('cf9fa79d')}
                               options={[{
                                 value: 'markdown',
                                 label: 'Markdown',
                                 disabled: !markdownExportable
                               }, {value: 'pdf', label: 'PDF'}]}
                               onSelect={value => onExport(value as 'markdown' | 'pdf')}/>
    }] : []),
    ...(mode === 'edit' && onShare ? [{
      key: 'share',
      label: title('5911ae67'),
      icon: <ShareAltOutlined/>,
      onClick: onShare
    }] : []),
    {
      key: 'mode', label: active.label, renderCustom: () =>
        <DropdownToolbarButton icon={active.icon} label={active.label} ariaLabel={active.label} activeValue={mode}
                               options={modeOptions} onSelect={value => onMode(value as OperationMode)}/>
    },
  ];
  const paperStyle = {width: width || '100%', backgroundColor: background.backgroundColor || undefined};
  const sidebarPanels: SidePanel[] = sidebarTabs.map(tab => ({
    ...tab,
    noPadding: true,
    component: tab.id === 'toc' ? (
      <TableOfContents editor={editor} richTextVisible={format !== 'markdown'}
                       onRevealEditor={() => onFormat(markdownDirty ? 'split' : 'rich')}/>
    ) : null,
  }));

  const article = <div ref={containerRef} className={styles.classicEditor} data-show-scrollbar={showScrollbar}>
    <Splitter className={styles.classicToolbar}>
      <Splitter.Panel defaultSize="30%" min="10%" max="50%" className={styles.classicToolbarPanel}>
        <ToolbarButtonGroup buttons={operationButtons}/>
      </Splitter.Panel>
      <Splitter.Panel defaultSize="40%" min="20%"
                      className={`${styles.classicToolbarPanel} ${styles.classicTitlePanel}`}>
        <Input aria-label="文章标题" placeholder={title('9f25c632')} variant="borderless"
               className={styles.classicTitle} readOnly={!canWrite} maxLength={500} value={articleTitle}
               onChange={event => onTitle(event.target.value)}/>
      </Splitter.Panel>
      <Splitter.Panel min="20%" className={styles.classicToolbarPanel}>
        <ToolbarButtonGroup justify="safe flex-end" buttons={richEditable ? [
          {key: 'table', icon: <TableOutlined/>, label: title('bae6dd75'), onClick: handleOpenInsertModal},
          ...(onContinue ? [{
            key: 'continue',
            icon: <ThunderboltOutlined/>,
            label: 'AI 续写',
            onClick: onContinue
          }] : []),
          ...formatting,
        ] : mode === 'revise' ? commentButtons : []}/>
      </Splitter.Panel>
    </Splitter>
    {feedback}
    {markdownDirty && <div className={styles.markdownActions}>
      <Button size="small" disabled={mode !== 'edit' || !editable} onClick={onApplyMarkdown}>应用 Markdown</Button>
      <Button size="small" onClick={onResetMarkdown}>撤销 Markdown 修改</Button>
    </div>}
    <Splitter className={styles.classicBody} onResize={sizes => setSplitSizes(sizes)}>
      <Splitter.Panel size={format === 'split' ? splitSizes[0] : format === 'markdown' ? '100%' : '0%'}
                      resizable={format === 'split'} style={{overflow: 'hidden'}}>
        <div className={styles.classicPane} hidden={format === 'rich'}>
          <div className={styles.classicPaper} style={paperStyle}>
            <Input.TextArea id="raw-text" aria-label="Markdown 正文" variant="borderless"
                            className={rawStyles.rawTextArea}
                            value={markdown} readOnly={!editable || mode !== 'edit'}
                            onChange={event => onMarkdown(event.target.value)}
                            onPaste={onMarkdownPaste} style={{height: '100%', resize: 'none'}}/>
          </div>
        </div>
      </Splitter.Panel>
      <Splitter.Panel size={format === 'split' ? splitSizes[1] : format === 'rich' ? '100%' : '0%'}
                      resizable={format === 'split'} style={{overflow: 'hidden'}}>
        <div className={styles.classicPane} hidden={format === 'markdown'}>
          <div className={styles.classicPaper} style={paperStyle}>
            {richContent}
          </div>
          {editor && format !== 'markdown' && (richEditable || mode === 'revise') && !!bubbleButtons.length &&
            <BubbleToolbarButton editor={editor} editButtons={bubbleButtons} allowReadOnly={mode === 'revise'}/>}
        </div>
      </Splitter.Panel>
    </Splitter>
    {showMeta && <ArticleMetaInfo {...meta} onClose={() => setShowMeta(false)}/>}
    <FloatingQuickActions containerRef={containerRef} showScrollbar={showScrollbar}
                          onShowScrollbarChange={value => {
                            setShowScrollbar(value);
                            localStorage.setItem('edit-showArticleScrollbar', String(value));
                          }} toggleShowMetaInfo={() => setShowMeta(value => !value)}/>
    {insertTableModal}
  </div>;

  return <Splitter className="min-h-0 flex-1" onCollapse={([, collapsed]) => setSidebarCollapsed(collapsed)}>
    <Splitter.Panel defaultSize="80%" min="30%" className={styles.classicArticlePanel}>
      {article}
    </Splitter.Panel>
    <Splitter.Panel defaultSize="20%" min="10%" max="70%" style={{overflow: 'hidden', minWidth: 0}}
                    collapsible={{start: true, showCollapsibleIcon: true}}>
      <aside className="h-full" inert={sidebarCollapsed} aria-hidden={sidebarCollapsed}>
        <RightSidebar panels={sidebarPanels}/>
      </aside>
    </Splitter.Panel>
  </Splitter>;
}
