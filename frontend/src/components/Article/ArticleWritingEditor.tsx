import {articleRandomId} from '@/services/arte-article/browserCrypto';
import type {Editor, JSONContent, Range} from '@tiptap/core';
import {generateUniqueIds} from '@tiptap/extension-unique-id';
import {closeHistory} from '@tiptap/pm/history';
import type {Node as ProseMirrorNode, Slice} from '@tiptap/pm/model';
import {type EditorState, Selection, TextSelection, type Transaction} from '@tiptap/pm/state';
import {isInTable} from '@tiptap/pm/tables';
import type {EditorView} from '@tiptap/pm/view';
import {EditorContent, useEditor} from '@tiptap/react';
import {useQueryClient} from '@tanstack/react-query';
import {Alert, Button, Drawer, Dropdown, Input, Modal, Segmented, Select, Space, Tag, Typography} from 'antd';
import {
  type ClipboardEvent,
  lazy,
  Suspense,
  useCallback,
  useEffect,
  useImperativeHandle,
  useLayoutEffect,
  useMemo,
  useRef,
  useState
} from 'react';
import {
  type Attachment,
  collaborationWrite,
  copyAttachmentsForPaste,
  type Discussion,
  independentAttachmentAddress,
  readAttachment,
  readIndependentAttachment,
  uploadAttachment
} from '@/services/arte-article/collaboration';
import {resource} from '@/services/arte-article/organization';
import {readArticleNotices} from '@/services/arte-article/search';
import ArticleGovernancePanel from '@/features/article/governance/ArticleGovernancePanel';
import ArticleAiSidebar from '@/features/article/ai/ArticleAiSidebar';
import type {ArticleImageResult} from '@/features/article/ai/ArticleImageGeneration';
import ArticleQuickAiCard from '@/features/article/ai/ArticleQuickAiCard';
import {type QuickSelectionTask, quickTaskLabels} from '@/features/article/ai/articleQuickAi';
import {translationLanguage} from '@/features/article/ai/articleAiPreferences';
import {appliesQuickTranslation, type QuickAiEntry, useArticleQuickAi} from '@/features/article/ai/useArticleQuickAi';
import ArticleAiPanel, {type CapturedRange} from '@/features/article/ai/ArticleAiPanel';
import {type ChatTestConfig} from '@/features/ai/config';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {readValue, storageKey, writeValue} from '@/features/ai/storage';
import {type ArticleAiAdopted, type ArticleAiBase, transferArticleImage} from '@/services/arte-article/ai';
import {
  ArticleDiscussionDrawer,
  ArticleDiscussionPanel,
  errorText,
  useArticleDiscussions
} from './ArticleDiscussionPanel';
import {ArticleDeliveryPanel} from './ArticleDeliveryPanel';
import {ArticleExportPanel} from './ArticleExportPanel';
import {ArticleAttachmentContext, useArticleImageSources} from './extension/articleAttachmentMedia';
import {
  ArticleAttachmentClipboard,
  hasArticleAttachmentClipboard,
  readArticleAttachmentClipboard,
} from './extension/articleAttachmentClipboard';
import {
  articleAttachmentName,
  countArticleAttachmentReferences,
  isAttachmentId,
  remainingArticleAttachmentSlots,
  requireArticleAttachmentSlots
} from './extension/articleAttachmentReference';
import {ArticleAttachmentManager, ArticleAttachmentSelection} from './ArticleAttachmentRecovery';
import {
  articleMarkdownProjection,
  removedAttachmentReferences,
  removedCanvasReferences
} from './extension/articleEditorMarkdown';
import {
  ArticleCanvasWorkspaceContext,
  type CanvasClipboard,
  readCanvasClipboard,
  useArticleCanvasWorkspace,
  writeCanvasClipboard,
} from './extension/canvas/ArticleCanvasWorkspace';
import type {CanvasKind} from '@/services/arte-article/canvas';
import {whiteboardPrototypeKey} from './extension/canvas/whiteboardPrototype';
import {ArticleEditorMode} from './extension/articleEditorMode';
import {MyKeyboardShortcuts} from './extension/MyKeyboardShortcuts';
import {trackArticleUploadPosition} from './extension/articleUploadPosition';
import {
  canLocateDiscussion,
  type CommentSelection,
  selectedAnchor,
  showDiscussion
} from './extension/articleCommentAnchors';
import {
  ARTICLE_MAX_ATTACHMENT_REFERENCES,
  ARTICLE_SCHEMA,
  supportsArticleSchema
} from '@/services/arte-article/contract';
import {
  type ArticleDetail,
  type ArticleRevision,
  type DraftReceipt,
  type DraftSummary,
  getWritingArticle,
  getWritingDraft,
  getWritingDrafts,
  getWritingHistory,
  getWritingRevision,
  type RevisionSummary,
} from '@/services/arte-article/writing';
import SearchReplaceBar from './components/editor/SearchReplaceBar';
import {TableHandle} from './components/editor/menus/table-options-menu';
import {articleV1Extensions} from './extension/articleV1Extensions';
import {type ImageAttributes, ImageInputDialog, type ImportedImage} from './extension/image/image-input-dialog';
import {repairArticleLinkFormatting} from './extension/MyLink';
import {isAbsoluteHttpUrl, isArticleLinkUrl} from './extension/MyLink/linkUrl';
import {MathFormulaView} from './extension/MathFormula';
import {ArticleCanvasContext} from './extension/canvas/LazyCanvasBlockView';
import {
  articleOpeningRecovery,
  articleRecoveryEntries,
  clearConfirmedWritingEntries,
  type ComparedArticleVersion,
  documentEnvelope,
  type RecoveryEntry,
  useArticleWritingSession
} from './useArticleWritingSession';
import {replaceEditingBranch} from './articleEditingBranch';
import {ArticleOrganizationControls} from './ArticleOrganizationControls';
import {ArticleSharingPanel} from './ArticleSharingPanel';
import {ArticleRichTextLayout} from './ArticleRichTextLayout';
import {ArticleEditorDialogShortcuts, editorDialogShortcut} from './components/editor/editorDialogShortcut';
import {
  useArticleAiSlot,
  useArticleDiscussionSlot,
  useArticleNavigation,
  useArticlePropertiesSlot,
  useArticleTagsSlot,
  useArticleVersionsSlot,
  useSetCatalogTitle
} from './ArticleSidebarLayout';
import {
  createArticleSidebarPortal,
  sidebarCancelButton,
  sidebarConfirmButton,
  sidebarModalConfig
} from './components/sidebar/sidebarDialogShortcut';
import {ArticlePropertiesPanel} from './ArticlePropertiesPanel';
import {type ArticleVersionSelection, ArticleVersionView} from './ArticleVersionView';
import {type ArticleVersionAction, ArticleVersionActions} from './ArticleVersionActions';
import {ArticleDraftsPanel, draftMessage, useArticleDrafts} from './ArticleDraftsPanel';
import {ArticlePublicationVersion, useArticlePublicationVersion} from './ArticlePublicationVersion';
import {ArticleVersionsPanel, useArticleVersionHistory} from './ArticleVersionsPanel';
import {ArticleTagsPanel} from './ArticleTagsPanel';
import {ArticlePublicTagsPanel, type ArticleTagWrites} from './ArticlePublicTagsPanel';
import {type CanvasSlashCommand, getSuggestions, SlashCommand} from './extension/slash-command';
import {ArticleInlineAiPreview, showArticleInlineAiPreview} from './extension/articleInlineAiPreview';
import {ArticleSlashAiCard, setArticleSlashAiAnchor} from './extension/articleSlashAiCard';
import {exportPdf} from '@/utils/fileUtil';
import {i18nText} from '@/utils/i18n';
import type {ArticleSaveStatus, OperationMode} from '@/types/rt.type';
import {ArticleAttachmentCoverModal} from './ArticleAttachmentCover';
import editorStyles from './components/editor/RichTextArea.less';
import type {QuickTranslationOperation} from './components/editor/RichTextContext';

const ArticleWhiteboardPrototype = lazy(() => import('./extension/canvas/ArticleWhiteboardPrototype')
  .then(module => ({default: module.ArticleWhiteboardPrototype})));

export interface ArticleWritingEditorProps {
  detail: ArticleDetail;
  subjectId: string;
  loginName?: string | null;
  chatUserId?: string;
  onBackHome: () => void;
  onOpenCopy: (title: string, json: JSONContent) => Promise<void>;
  headingId?: string;
  organization?: boolean;
  publicTags?: boolean;
  collaboration?: boolean;
  canvasWriting?: boolean;
  canvasHandwriting?: boolean;
  canvasAi?: boolean;
  keywordSearch?: boolean;
  aiWriting?: boolean;
  aiSharedChat?: boolean;
  automation?: boolean;
  automationAgent?: boolean;
  governance?: boolean;
  aiConversationId?: string;
  onOpenArticle?: (articleId: string) => void;
  classicLayout?: boolean;
}

const closeNotice = {'aria-label': '关闭提示'};

function isTextInsertion(selection: Selection) {
  const node = selection.$from.parent;
  return selection.empty && node.type.name === 'paragraph' && typeof node.attrs.nodeId === 'string' &&
    node.content.content.every(child => child.isText || child.type.name === 'hardBreak');
}

type EditorAiTask = 'POLISH' | 'TRANSLATE' | 'CONTINUE';

export function ArticleWritingEditor(props: ArticleWritingEditorProps) {
  const {detail, subjectId} = props;
  const [recovery, setRecovery] = useState<RecoveryEntry>();
  const [recoveryConflict, setRecoveryConflict] = useState(false);
  const [recoveryBusy, setRecoveryBusy] = useState(false);
  const [recoveryError, setRecoveryError] = useState('');
  const recoveryRead = useRef<AbortController | null>(null);
  useEffect(() => () => recoveryRead.current?.abort(), []);
  const [skippedRecovery, setSkippedRecovery] = useState<RecoveryEntry[]>();
  const opening = useMemo(() => articleOpeningRecovery(subjectId, detail), [subjectId, detail]);
  useEffect(() => clearConfirmedWritingEntries(opening.confirmed), [opening.confirmed]);
  const entries = opening.entries.filter(({value}) => !props.classicLayout || value.dirty || value.markdown || value.pending);

  async function recover(entry: RecoveryEntry) {
    if (recoveryRead.current) return;
    const local = entry.value;
    if (props.classicLayout && local.draft) {
      const controller = new AbortController();
      const credential = currentAiCredential();
      recoveryRead.current = controller;
      setRecoveryBusy(true);
      setRecoveryError('');
      try {
        const saved = await getWritingDraft({
          scope: detail.article.scope,
          articleId: detail.article.articleId
        }, local.draft.draftId, controller.signal);
        if (controller.signal.aborted || credential !== currentAiCredential()) return;
        if (saved.draft.articleId !== detail.article.articleId || saved.draft.draftId !== local.draft.draftId
          || !supportsArticleSchema(saved.document.schemaVersion)) throw new Error('Draft unavailable');
        setRecoveryConflict(saved.draft.state !== 'EDITING' || saved.draft.draftRevision !== local.draft.draftRevision);
      } catch {
        if (controller.signal.aborted || credential !== currentAiCredential()) return;
        setRecoveryError(draftMessage('recoverFailed'));
        return;
      } finally {
        if (recoveryRead.current === controller) {
          recoveryRead.current = null;
          setRecoveryBusy(false);
        }
      }
    }
    setRecovery(entry);
  }
  if (!supportsArticleSchema(detail.document.schemaVersion)) return <div className="p-5">
    <Button onClick={props.onBackHome}>返回文章主页</Button>
    <Alert type="warning" title="此文章使用更新的正文格式，请升级编辑器后打开。"/>
  </div>;
  if (!recovery && !skippedRecovery && detail.editable && entries.length) return <div className="p-5">
    <Alert type="info" title="发现本地写作记录"
           description="恢复时会核对原操作和文章版本。选择打开服务端版本并保存成功后，本次跳过的本地正文会退出恢复列表。"/>
    {recoveryError &&
      <Alert type="warning" title={recoveryError} closable={{...closeNotice, onClose: () => setRecoveryError('')}}/>}
    <Space wrap className="mt-3">
      {entries.map(entry => <Button key={entry.key} disabled={recoveryBusy} onClick={() => void recover(entry)}>
        {entry.value.draft ? draftMessage('recoverLocal', {revision: entry.value.draft.baseRevision})
          : `恢复本地正文 · 基准 v${entry.value.articleVersion}`}
      </Button>)}
      <Button disabled={recoveryBusy} onClick={() => setSkippedRecovery(entries)}>打开服务端版本</Button>
      <Button onClick={props.onBackHome}>返回主页</Button>
    </Space>
  </div>;
  return <ArticleEditorDialogShortcuts.Provider value={true}>
    <EditorSession {...props} recovered={recovery} recoveryConflict={recoveryConflict}
                   skippedRecovery={skippedRecovery}/>
  </ArticleEditorDialogShortcuts.Provider>;
}

const labels = {
  saved: '已保存', dirty: '本地有修改', saving: '保存中', offline: '离线，仅保留本地',
  uncertain: '保存结果待确认', conflict: '版本冲突，本地修改已保留', failed: '保存失败',
} as const;
const aiRangeSyncHint = '请在已同步的富文本正文中选取资料';
const versionMessage = (key: string, values?: Record<string, number>) => i18nText(`app.article.versions.${key}`, values);

function EditorSession({
                         detail,
                         subjectId,
                         loginName,
                         chatUserId,
                         onBackHome,
                         onOpenCopy,
                         headingId,
                         recovered,
                         recoveryConflict,
                         skippedRecovery,
                         organization,
                         publicTags,
                         collaboration,
                         canvasWriting,
                         canvasHandwriting,
                         canvasAi,
                         keywordSearch,
                         aiWriting,
                         aiSharedChat,
                         automation,
                         automationAgent,
                         governance,
                         aiConversationId,
                         onOpenArticle,
                         classicLayout,
                       }:
                         ArticleWritingEditorProps & {
                         recovered?: RecoveryEntry; recoveryConflict: boolean; skippedRecovery?: RecoveryEntry[];
                       }) {
  const [confirm, modalContext] = Modal.useModal();
  const queryClient = useQueryClient();
  const editorRef = useRef<Editor | null>(null);
  const articlePageRef = useRef<HTMLDivElement>(null);
  const [derivedMarkdown, setMarkdown] = useState('');
  const [imageGeneration, setImageGeneration] = useState(0);
  const writing = useArticleWritingSession(subjectId, detail, recovered, (json, undoable) => {
    const instance = editorRef.current;
    if (instance) {
      if (undoable) {
        const next = instance.schema.nodeFromJSON(json);
        next.check();
        instance.chain().command(({tr}) => {
          closeHistory(tr);
          return true;
        }).setContent(next, {emitUpdate: false, errorOnInvalidContent: true}).run();
        instance.view.dispatch(closeHistory(instance.state.tr));
      } else {
        setImageGeneration(value => value + 1);
        replaceEditingBranch(instance, json);
      }
      setMarkdown(articleMarkdownProjection(instance).source);
    }
  }, loginName, recoveryConflict, skippedRecovery, () => repairArticleLinkFormatting(editorRef.current));
  const {model, status} = writing;
  const target = {scope: detail.article.scope, articleId: detail.article.articleId};
  const setCatalogTitle = useSetCatalogTitle();
  useEffect(() => {
    setCatalogTitle?.({target: {scope: detail.article.scope, articleId: detail.article.articleId}, title: model.title});
  }, [setCatalogTitle, detail.article.scope, detail.article.articleId, model.title]);
  useEffect(() => () => setCatalogTitle?.(undefined), [setCatalogTitle]);
  const catalogRevision = useRef(model.revisionNo);
  useEffect(() => {
    if (catalogRevision.current === model.revisionNo) return;
    catalogRevision.current = model.revisionNo;
    void queryClient.invalidateQueries({queryKey: ['article-catalog', chatUserId ?? subjectId]});
    void queryClient.invalidateQueries({queryKey: ['article-home', chatUserId ?? subjectId]});
  }, [model.revisionNo, queryClient, chatUserId, subjectId]);
  const quickContext = {userId: chatUserId ?? subjectId, scope: target.scope};
  const quickLanguageKey = storageKey(quickContext, 'article-quick-ai-language', target.scope.workspaceId);
  const [quickLanguage, setQuickLanguage] = useState(() => translationLanguage(readValue(quickLanguageKey).value));
  const quickTranslationLanguage = translationLanguage(quickLanguage);
  const [quickSidebar, setQuickSidebar] = useState<{
    conversationId?: string;
    operation?: import('@/services/arte-article/ai').ArticleAiOperation
  }>();
  const [quickSidebarFocus, setQuickSidebarFocus] = useState(0);
  const [quickConfigurationRequest, setQuickConfigurationRequest] = useState(0);
  const slashAi = useRef<(range: Range) => void>(() => undefined);
  const canOpenSlashAi = useRef<() => boolean>(() => false);
  const quickKey = useRef<(event: KeyboardEvent) => boolean>(() => false);

  const currentDetail = writing.remoteDetail.current;
  const editable = currentDetail.editable && !writing.blocked;
  const canRevise = !!collaboration && currentDetail.commentable === true;
  const highestMode: OperationMode = currentDetail.editable ? 'edit' : classicLayout && canRevise ? 'revise' : 'read';
  const [selectedMode, setMode] = useState<OperationMode>();
  const modeAllowed = selectedMode === 'read' || selectedMode === 'edit' && currentDetail.editable
    || selectedMode === 'revise' && canRevise;
  const mode = modeAllowed ? selectedMode : highestMode;
  const editing = mode === 'edit';
  const [format, setFormat] = useState<'rich' | 'markdown' | 'split'>(recovered?.value.markdown ? 'split' : 'rich');
  const [whiteboardOpen, setWhiteboardOpen] = useState(false);
  const markdown = model.markdown?.text ?? derivedMarkdown;
  const markdownDirty = !!model.markdown;
  const [history, setHistory] = useState<RevisionSummary[]>();
  const [historyBusy, setHistoryBusy] = useState(false);
  const [drafts, setDrafts] = useState<DraftSummary[]>();
  const [checkpointName, setCheckpointName] = useState<string>();
  const [media, setMedia] = useState<{ type: 'audio' | 'video' | 'link'; url: string; error?: string }>();
  const [compare, setCompare] = useState<{
    title: string; revision?: ArticleRevision; document: JSONContent; remote?: ComparedArticleVersion;
  }>();
  const [compareError, setCompareError] = useState('');
  const [confirmReload, setConfirmReload] = useState(false);
  const [compareFormat, setCompareFormat] = useState<'text' | 'structure'>('text');
  const [uiError, setUiError] = useState('');
  const [attachmentBatch, setAttachmentBatch] = useState<{
    names: string[]; slots: number; insert: (selected: ReadonlySet<number>) => Promise<void>;
  }>();
  const [choosingAttachments, setChoosingAttachments] = useState(false);
  const [attachmentManagerDoc, setAttachmentManagerDoc] = useState<ProseMirrorNode>();
  const recentAttachmentInsertion = useRef<{
    before: EditorState; after: ProseMirrorNode; nodeIds: ReadonlySet<string>;
  }>(undefined);
  const [outline, setOutline] = useState(false);
  const [governanceOpen, setGovernanceOpen] = useState(false);
  const [metadata, setMetadata] = useState<ArticleDetail['metadata']>();
  const [coverOpen, setCoverOpen] = useState(false);
  const [sharingOpen, setSharingOpen] = useState(false);
  const [fullscreen, setFullscreen] = useState(false);
  const saveRef = useRef(writing.save);
  const currentSaveOpen = useRef(false);
  const [currentSaveBusy, setCurrentSaveBusy] = useState(false);
  const pasteFiles = useRef<(files: File[], position?: number) => void>(() => undefined);
  const pasteReferences = useRef<(view: EditorView, slice: Slice, selection: Selection) => boolean>(() => false);
  const openImageAt = useRef<(range?: Range) => void>(() => undefined);
  const guardCanvasClipboard = (view: EditorView, event: Pick<ClipboardEvent, 'preventDefault'>) => {
    const {from, to} = view.state.selection;
    let containsCanvas = false;
    view.state.doc.nodesBetween(from, to, node => {
      if (node.type.name === 'canvasBlock' && node.attrs.canvasId) containsCanvas = true;
      return !containsCanvas;
    });
    if (!containsCanvas) return false;
    event.preventDefault();
    setUiError('含画布的内容请使用画布块的「复制画布」，再编辑正文。');
    return true;
  };
  const openCanvasAt = useRef<(type: CanvasKind, range?: Range) => void>(() => undefined);
  const openCanvasAiAt = useRef<(type: 'drawio' | 'mindmap', range?: Range) => void>(() => undefined);
  const openWhiteboardAt = useRef<(range?: Range) => void>(() => undefined);
  const runCanvasCommand = useRef<(command: CanvasSlashCommand, range: Range) => void>(() => undefined);
  const canvasClipboard = useRef<{
    copy: (view: EditorView, data: DataTransfer) => boolean;
    paste: (clip: CanvasClipboard) => void;
  }>(null);
  const extensions = useMemo(() => {
    const base = articleV1Extensions(!!classicLayout, true);
    if (collaboration) base.push(ArticleAttachmentClipboard.configure({source: target.scope}));
    return classicLayout ? [...base, ArticleInlineAiPreview, ArticleSlashAiCard, MyKeyboardShortcuts.configure({
      article: true,
      save: () => void saveRef.current()
    }), SlashCommand.configure({
      suggestion: getSuggestions(range => openImageAt.current(range), {
          enabled: () => canOpenSlashAi.current(), open: range => slashAi.current(range),
        }, canvasWriting ? (type, range) => openCanvasAt.current(type, range) : undefined,
        range => openWhiteboardAt.current(range), canvasHandwriting ? '手绘白板' : '手绘白板原型',
        canvasWriting && canvasAi ? (type, range) => openCanvasAiAt.current(type, range) : undefined,
        canvasWriting ? (command, range) => runCanvasCommand.current(command, range) : undefined),
    })] : base;
  }, [classicLayout, !!collaboration, !!canvasWriting, !!canvasHandwriting,
    canvasAi, target.scope.tenantId, target.scope.workspaceId]);
  const positionKey = `arte-article-position:v1:${JSON.stringify([subjectId, target.scope.tenantId,
    target.scope.workspaceId, target.articleId])}`;
  const scrollKey = `${positionKey}:scroll`;
  const editor = useEditor({
    extensions,
    content: model.json,
    editable: editable && editing && !markdownDirty,
    immediatelyRender: false,
    shouldRerenderOnTransaction: false,
    onUpdate({editor}) {
      if (!editable || !editing) return;
      writing.edit(editor.getJSON());
      if (!markdownDirty && format !== 'rich') setMarkdown(articleMarkdownProjection(editor).source);
    },
    onSelectionUpdate({editor}) {
      try {
        sessionStorage.setItem(positionKey, String(editor.state.selection.anchor));
      } catch { /* optional */
      }
    },
    editorProps: {
      handlePaste: (view, event, slice) => {
        if (canvasWriting) {
          const canvas = readCanvasClipboard(event.clipboardData);
          if (canvas) {
            canvasClipboard.current?.paste(canvas);
            return true;
          }
        }
        if (hasArticleAttachmentClipboard(event.clipboardData) && pasteReferences.current(view, slice, view.state.selection)) return true;
        const files = Array.from(event.clipboardData?.files ?? []);
        if (!collaboration || !editable || !editing || markdownDirty || !files.length) return false;
        pasteFiles.current(files);
        return true;
      },
      handleDrop: (view, event, slice, moved) => {
        if (!moved && hasArticleAttachmentClipboard(event.dataTransfer)) {
          const point = view.posAtCoords({left: event.clientX, top: event.clientY});
          if (!point || pasteReferences.current(view, slice, Selection.near(view.state.doc.resolve(point.pos)))) return true;
        }
        const files = Array.from(event.dataTransfer?.files ?? []);
        if (!collaboration || !editable || !editing || markdownDirty || moved || !files.length) return false;
        const drop = view.posAtCoords({left: event.clientX, top: event.clientY});
        if (drop) pasteFiles.current(files, drop.pos);
        else setUiError('无法定位文件的拖放位置，请重新拖入正文。');
        return true;
      },
      handleDOMEvents: {
        copy: (view, event) => {
          if (canvasWriting && event.clipboardData && canvasClipboard.current?.copy(view, event.clipboardData)) {
            event.preventDefault();
            return true;
          }
          return guardCanvasClipboard(view, event);
        },
        cut: guardCanvasClipboard,
        compositionstart: () => {
          writing.startComposition();
          return false;
        },
        compositionend: () => {
          writing.endComposition();
          return false;
        },
      },
      handleKeyDown: (_view, event) => {
        if (quickKey.current(event)) return true;
        if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 's') {
          event.preventDefault();
          if (editable && editing && !markdownDirty) void saveRef.current();
          return true;
        }
        return false;
      },
    },
  });
  editorRef.current = editor;
  useEffect(() => {
    editor?.setEditable(editable && editing && !markdownDirty, false);
  }, [editor, editable, editing, markdownDirty]);
  useEffect(() => {
    if (!editor || editor.isDestroyed) return;
    let selected: number | undefined;
    if (headingId) editor.state.doc.descendants((node, pos) => {
      if (node.isTextblock && node.attrs.nodeId === headingId) selected = pos + 1;
    });
    else {
      try {
        const saved = sessionStorage.getItem(positionKey);
        if (saved) selected = Number(saved);
      } catch { /* optional */
      }
    }
    if (selected !== undefined && Number.isInteger(selected) && selected > 0 && selected <= editor.state.doc.content.size) {
      editor.chain().setTextSelection(selected).scrollIntoView().run();
    }
    const scroll = editor.view.dom.closest<HTMLElement>('.tiptap-editor-content');
    if (headingId) {
      const heading = Array.from(editor.view.dom.querySelectorAll<HTMLElement>('[data-nodeId]'))
        .find(element => element.getAttribute('data-nodeId') === headingId);
      heading?.scrollIntoView({block: 'start'});
    } else if (scroll) {
      try {
        const saved = sessionStorage.getItem(scrollKey);
        if (saved !== null) scroll.scrollTop = Number(saved);
      } catch { /* optional */
      }
    }
    const rememberScroll = () => {
      if (!scroll?.clientHeight) return;
      try {
        sessionStorage.setItem(scrollKey, String(scroll.scrollTop));
      } catch { /* optional */
      }
    };
    scroll?.addEventListener('scroll', rememberScroll, {passive: true});
    return () => scroll?.removeEventListener('scroll', rememberScroll);
  }, [editor, headingId, positionKey, scrollKey]);

  const selectFormat = (value: typeof format) => {
    if (!editor) return;
    if (value === 'rich' && markdownDirty) {
      setUiError('请先应用或撤销 Markdown 修改。');
      return;
    }
    if (value !== 'rich' && !markdownDirty) {
      setMarkdown(articleMarkdownProjection(editor).source);
    }
    setFormat(value);
    setUiError('');
  };

  const applyMarkdown = () => {
    if (!editor?.markdown || !editable || !editing || !model.markdown) return;
    if (JSON.stringify(editor.getJSON()) !== model.markdown.base) {
      setUiError('富文本在编辑 Markdown 期间已变化。请复制 Markdown 修改后重新对比。');
      return;
    }
    try {
      const projection = articleMarkdownProjection(editor);
      const parsed = projection.parse(markdown);
      if (!parsed.content?.length) parsed.content = [{type: 'paragraph'}];
      const current = editor.getJSON();
      const before = projection.parse(projection.source);
      const next = withStableIds(current, editor.schema.nodeFromJSON(parsed).toJSON(), extensions);
      editor.schema.nodeFromJSON(next).check();
      const apply = () => {
        editor.commands.setContent(next, {emitUpdate: true, errorOnInvalidContent: true});
        writing.setMarkdownRecovery(undefined);
        setMarkdown(articleMarkdownProjection(editor).source);
        setUiError('');
      };
      const baseline = removeIds(current);
      const roundTrip = removeIds(editor.schema.nodeFromJSON(before.content?.length ? before
        : {type: 'doc', content: [{type: 'paragraph'}]}).toJSON());
      const lossy = JSON.stringify(baseline) !== JSON.stringify(roundTrip);
      const removed = removedAttachmentReferences(current, next);
      const removedCanvases = removedCanvasReferences(current, next);
      if (removed || removedCanvases || lossy)
        confirm.confirm({
          title: '确认使用 Markdown 修改',
          content: <div className="space-y-2">
            {removed > 0 && <p>应用后将从正文移除 {removed} 个私有附件引用。</p>}
            {removedCanvases > 0 && <p>应用后将从正文移除 {removedCanvases} 个画布。</p>}
            {lossy && <p>原文含 Markdown 无法完整保留的节点或样式。旧修订仍可在历史中查看。</p>}
            <p>转换后的正文预览：</p>
            <pre className="max-h-56 overflow-auto whitespace-pre-wrap break-words">{text(next)}</pre>
          </div>,
          onOk: apply,
        });
      else apply();
    } catch {
      setUiError('Markdown 无法转换为当前文章格式，正文未修改。');
    }
  };

  const showHistory = async (before?: number) => {
    setHistoryBusy(true);
    try {
      const page = await getWritingHistory(target, before);
      setHistory(previous => before === undefined ? page : [...(previous ?? []), ...page]);
    } catch {
      setUiError('无法读取版本历史');
    } finally {
      setHistoryBusy(false);
    }
  };

  const compareRevision = async (rev: RevisionSummary) => {
    try {
      const item = await getWritingRevision(target, rev.revisionNo);
      if (!supportsArticleSchema(item.document.schemaVersion)) throw new Error();
      setCompare({title: `修订 ${rev.revisionNo}`, revision: item, document: JSON.parse(item.document.canonicalJson)});
    } catch {
      setUiError('无法读取所选修订');
    }
  };

  const compareRemote = async () => {
    setCompareError('');
    setConfirmReload(false);
    try {
      const [latest, draft] = await Promise.all([
        getWritingArticle(target), model.draft && getWritingDraft(target, model.draft.draftId),
      ]);
      const document = draft?.document ?? latest.document;
      if (!supportsArticleSchema(document.schemaVersion)) throw new Error();
      setCompare({
        title: draft ? `服务端草稿 · 修订 ${draft.draft.draftRevision}` : `服务端修订 ${latest.article.revisionNo}`,
        document: JSON.parse(document.canonicalJson),
        remote: {
          instance: model.instance, generation: model.generation, markdownText: model.markdown?.text,
          articleVersion: latest.article.articleVersion, revisionNo: latest.article.revisionNo,
          draft: draft ? {draftId: draft.draft.draftId, draftRevision: draft.draft.draftRevision} : undefined,
        },
      });
    } catch {
      setUiError('无法读取远端版本，本地内容已保留');
    }
  };

  const compareBase = async () => {
    try {
      const revision = await getWritingRevision(target, model.draft?.baseRevision ?? model.revisionNo);
      if (!supportsArticleSchema(revision.document.schemaVersion)) throw new Error();
      setCompare({
        title: `编辑基准 · 修订 ${revision.summary.revisionNo}`,
        document: JSON.parse(revision.document.canonicalJson)
      });
    } catch {
      setUiError('无法读取编辑基准，本地内容已保留');
    }
  };

  const requestSave = async () => {
    if (status !== 'conflict' || model.draft || model.pending) return writing.save();
    if (!canWrite || versionOpen || currentSaveOpen.current) return false;
    currentSaveOpen.current = true;
    setCurrentSaveBusy(true);
    let opened = false;
    try {
      const credential = currentAiCredential();
      const fresh = await getWritingArticle(target);
      if (credential !== currentAiCredential()) return false;
      if (!fresh.editable || fresh.article.articleId !== target.articleId
        || fresh.article.scope.tenantId !== target.scope.tenantId || fresh.article.scope.workspaceId !== target.scope.workspaceId
        || !supportsArticleSchema(fresh.document.schemaVersion)) throw new Error('无法核对当前文章或已无编辑权限，当前内容已保留。');
      confirm.confirm({
        title: '按当前内容保存', okText: '保存当前内容', cancelText: '继续编辑',
        content: <div className="space-y-2">
          <p>将编辑器当前的标题和正文保存为新的正式修订。</p>
          <p>已核对服务端版本
            v{fresh.article.articleVersion}（修订 {fresh.article.revisionNo}）。保存后以当前内容为准，原内容仍可在版本历史中查看。</p>
          <p>如果确认期间服务端再次更新，本次保存会停止并保留当前内容。</p>
        </div>,
        onOk: () => writing.saveCurrentContent(fresh),
        afterClose: () => {
          currentSaveOpen.current = false;
          setCurrentSaveBusy(false);
        },
      });
      opened = true;
    } catch (failure) {
      setUiError(failure instanceof Error ? failure.message : '无法核对最新版本，当前内容已保留，请重试。');
    } finally {
      if (!opened) {
        currentSaveOpen.current = false;
        setCurrentSaveBusy(false);
      }
    }
    return false;
  };
  saveRef.current = requestSave;

  const showDrafts = async () => {
    try {
      setDrafts(await getWritingDrafts(target));
    } catch {
      setUiError('无法读取私有草稿列表');
    }
  };

  const openDraft = async (draftId: string) => {
    try {
      const draft = await getWritingDraft(target, draftId);
      if (!supportsArticleSchema(draft.document.schemaVersion)) {
        setUiError('草稿使用更新的正文格式，请升级编辑器后打开。');
      } else if (writing.openDraft(draft)) {
        setDrafts(undefined);
        if (editor) setMarkdown(articleMarkdownProjection(editor).source);
      } else {
        setUiError('请先处理当前修改，或重新打开文章恢复此草稿的本地记录。');
      }
    } catch {
      setUiError('无法打开所选私有草稿');
    }
  };

  const backup = () => {
    const blob = new Blob([JSON.stringify({
      document: documentEnvelope(model.json), title: model.title,
      pending: model.pending, markdown: markdownDirty ? markdown : undefined
    }, null, 2)], {type: 'application/json'});
    const url = URL.createObjectURL(blob);
    const anchor = document.createElement('a');
    anchor.href = url;
    anchor.download = 'article-recovery.json';
    anchor.click();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  };

  const navigation = useArticleNavigation();
  const publicTagWrites = useRef<ArticleTagWrites>(null);
  const leave = (proceed: () => void, dialogTitle: string) => {
    if (publicTagWrites.current?.locked()) {
      confirm.warning({
        title: dialogTitle,
        okButtonProps: sidebarConfirmButton,
        content: '标签正在更新或结果待确认，请先在标签页核对原操作。'
      });
      return;
    }
    if (!model.dirty && !model.pending && !markdownDirty) {
      proceed();
      return;
    }
    if (classicLayout && editable && !markdownDirty && status !== 'conflict' && status !== 'saving') {
      const dialog = confirm.confirm({
        title: dialogTitle, ...sidebarModalConfig,
        content: writing.storageFailure ? '浏览器无法记录修改，请先保存或导出恢复副本。' : '未完成的修改已记录在本地。',
        footer: (_, {CancelBtn, OkBtn}) => <Space wrap>
          <CancelBtn/>
          {!writing.storageFailure && <Button onClick={() => {
            dialog.destroy();
            proceed();
          }}>保留本地修改并离开</Button>}
          <OkBtn/>
        </Space>,
        okText: '保存并离开',
        onOk: async () => {
          if (!await writing.save()) throw new Error('保存未完成');
          proceed();
        },
      });
      return;
    }
    confirm.confirm({
      title: dialogTitle,
      content: writing.storageFailure ? '浏览器无法记录修改，请先导出恢复副本。' : '未完成的修改已记录在本地，可重新打开文章恢复。',
      cancelButtonProps: sidebarCancelButton,
      okButtonProps: {...sidebarConfirmButton, disabled: writing.storageFailure},
      onOk: proceed,
    });
  };
  useImperativeHandle(navigation, () => Object.assign((proceed: () => void) => leave(proceed, '切换文章'), {
    canChangeCatalog: () => !model.dirty && !model.draft && !model.pending && !markdownDirty && !writing.blocked
      && !publicTagWrites.current?.locked(),
    catalogArticleVersion: () => model.articleVersion,
    moved: (previous: number) => writing.acceptOrganizationVersion(previous, previous + 1),
  }));
  const backHome = () => leave(onBackHome, '返回文章主页');

  const clean = !model.dirty && !model.pending && !markdownDirty;
  const canWrite = editable && editing && !markdownDirty;
  const canvasAccess = useMemo(() => classicLayout ? {editable: canWrite} : null, [classicLayout, canWrite]);
  const commentBase = clean && !model.draft;
  const discussionSlot = useArticleDiscussionSlot();
  const tagsSlot = useArticleTagsSlot();
  const propertiesSlot = useArticlePropertiesSlot();
  const aiSlot = useArticleAiSlot();
  const sharedArticleAi = !!aiWriting && !!aiSharedChat && !!aiSlot;
  const registerAi = aiSlot?.register;
  useEffect(() => {
    registerAi?.(sharedArticleAi);
    return () => registerAi?.(false);
  }, [registerAi, sharedArticleAi]);
  const versionsSlot = useArticleVersionsSlot();
  const [versionSelection, setVersionSelection] = useState<ArticleVersionSelection>();
  const [versionAction, setVersionAction] = useState<ArticleVersionAction>();
  const [versionActionBusy, setVersionActionBusy] = useState(false);
  const [versionError, setVersionError] = useState<string>();
  const [restoreConflict, setRestoreConflict] = useState(false);
  const restoreRead = useRef<AbortController | null>(null);
  useEffect(() => () => restoreRead.current?.abort(), []);
  const focusBeforeVersion = useRef<HTMLElement | null>(null);
  const versionOpen = !!versionSelection;
  const showVersion = (selection?: ArticleVersionSelection) => {
    if (restoreRead.current) {
      restoreRead.current.abort();
      restoreRead.current = null;
      setVersionActionBusy(false);
    }
    if (selection && !versionOpen && document.activeElement instanceof HTMLElement) {
      focusBeforeVersion.current = document.activeElement;
    }
    setVersionError(undefined);
    setRestoreConflict(false);
    setVersionSelection(selection);
  };
  useLayoutEffect(() => {
    if (versionOpen) return;
    focusBeforeVersion.current?.focus({preventScroll: true});
    focusBeforeVersion.current = null;
  }, [versionOpen]);
  const [propertiesVisited, setPropertiesVisited] = useState(false);
  useEffect(() => {
    if (propertiesSlot?.active) setPropertiesVisited(true);
  }, [propertiesSlot?.active]);
  const aiStorageContext = {userId: subjectId, scope: target.scope};
  const modelPreferenceKey = storageKey(aiStorageContext, 'article-ai-model', target.articleId);
  const [articleModel, setArticleModel] = useState(() => {
    const preference = readValue<string>(modelPreferenceKey).value;
    if (preference !== null) return preference;
    const applied = readValue<ChatTestConfig>(storageKey(aiStorageContext, 'article-ai-config', target.articleId)).value;
    return applied ? JSON.stringify([applied.bindingId, applied.bindingVersion]) : '';
  });
  const chooseArticleModel = (key: string | undefined) => {
    setArticleModel(key ?? '');
    writeValue(modelPreferenceKey, key ?? '');
  };
  const shareTarget = useMemo(() => resource(detail.article.scope, 'article', detail.article.articleId), [detail.article]);
  const [aiOpen, setAiOpen] = useState(!!aiConversationId);
  const [aiVisited, setAiVisited] = useState(!!aiConversationId);
  useEffect(() => {
    if (aiConversationId) {
      setAiVisited(true);
      setAiOpen(true);
    }
  }, [aiConversationId]);
  const aiBase: ArticleAiBase = {
    articleVersion: model.articleVersion, revisionNo: model.revisionNo,
    ...(model.draft ? {draftId: model.draft.draftId, draftRevision: model.draft.draftRevision} : {}),
  };
  const canCaptureAiRange = !!editor && clean && format !== 'markdown';
  const captureChatSpan = () => {
    const selection = editor?.state.selection;
    if (!canCaptureAiRange || !(selection instanceof TextSelection) || selection.empty || selection.$from.sameParent(selection.$to)) {
      return undefined;
    }
    const endpoints = [selection.$from, selection.$to].map(position => {
      const node = position.parent;
      if (position.depth !== 1 || !['paragraph', 'heading'].includes(node.type.name) || typeof node.attrs.nodeId !== 'string'
        || Array.from({length: node.childCount}, (_, i) => node.child(i)).some(child => !child.isText && child.type.name !== 'hardBreak')) {
        throw new Error('跨节点选区请从正文段落或标题开始和结束。');
      }
      return {nodeId: node.attrs.nodeId as string, offset: node.textBetween(0, position.parentOffset, '', '\n').length};
    });
    const doc = selection.$from.doc;
    return {base: aiBase, start: endpoints[0], end: endpoints[1],
      text: doc.textBetween(selection.from, selection.to, '\n', '\n'),
      hasBefore: !!doc.textBetween(0, selection.from, '\n', '\n').trim(),
      hasAfter: !!doc.textBetween(selection.to, doc.content.size, '\n', '\n').trim()};
  };
  const captureChatCursor = () => {
    const selection = editor?.state.selection;
    if (!canCaptureAiRange || !(selection instanceof TextSelection) || !selection.empty) return undefined;
    const {$from} = selection;
    const node = $from.parent;
    if (!['paragraph', 'heading'].includes(node.type.name) || typeof node.attrs.nodeId !== 'string') return undefined;
    for (let index = 0; index < node.childCount; index++) {
      const child = node.child(index);
      if (!child.isText && child.type.name !== 'hardBreak') return undefined;
    }
    const offset = node.textBetween(0, $from.parentOffset, '', '\n').length;
    const textBefore = selection.$from.doc.textBetween(0, $from.pos, '\n', '\n');
    const textAfter = selection.$from.doc.textBetween($from.pos, selection.$from.doc.content.size, '\n', '\n');
    return {base: aiBase, insertion: {nodeId: node.attrs.nodeId, offset},
      hasBefore: !!textBefore.trim(), hasAfter: !!textAfter.trim()};
  };
  const captureAiRange = (wholeBlock = false, atInsertPoint = false, synchronized = true): CapturedRange => {
    if (!editor || synchronized && !canCaptureAiRange) throw new Error(aiRangeSyncHint);
    const {$from, $to} = editor.state.selection;
    const node = $from.parent;
    if (!$from.sameParent($to) || !['paragraph', 'heading'].includes(node.type.name) || typeof node.attrs.nodeId !== 'string') {
      throw new Error('请在同一个正文段落或标题内选择文字');
    }
    const children = Array.from({length: node.childCount}, (_, i) => node.child(i));
    if (children.some(child => !child.isText && child.type.name !== 'hardBreak')) throw new Error('此段落包含暂不支持的内联节点');
    const leaf = (child: typeof node) => child.type.name === 'hardBreak' ? '\n' : '';
    const text = node.textBetween(0, node.content.size, '', leaf);
    const from = wholeBlock || (atInsertPoint && editor.state.selection.empty) ? 0
      : node.textBetween(0, $from.parentOffset, '', leaf).length;
    const to = wholeBlock ? text.length : node.textBetween(0, $to.parentOffset, '', leaf).length;
    if (from >= to || !text.slice(from, to).trim()) {
      throw new Error(atInsertPoint ? '请将光标放在有前文的段落中，或选中需要续写的文字' : '请先在正文中选中文字');
    }
    const before = text.slice(0, from);
    const after = text.slice(to);
    let adjacentBefore: string | undefined;
    let adjacentAfter: string | undefined;
    if (!before.trim() || !after.trim()) {
      const start = $from.before();
      editor.state.doc.descendants((block, position) => {
        if (!['paragraph', 'heading'].includes(block.type.name) || typeof block.attrs.nodeId !== 'string') return true;
        if (position === start || (position > start && adjacentAfter) ||
          Array.from({length: block.childCount}, (_, index) => block.child(index))
            .some(child => !child.isText && child.type.name !== 'hardBreak')) return false;
        const body = block.textBetween(0, block.content.size, '', leaf);
        if (body.trim()) {
          if (position < start) adjacentBefore = body;
          else adjacentAfter = body;
        }
        return false;
      });
    }
    return {
      range: {nodeId: node.attrs.nodeId, from, to}, base: aiBase,
      text: text.slice(from, to), before, after, adjacentBefore, adjacentAfter
    };
  };
  const [summaryRefresh, setSummaryRefresh] = useState<{ value: ArticleAiAdopted; base?: ArticleAiBase }>();
  const [summaryRefreshing, setSummaryRefreshing] = useState(false);
  const [pendingAiAdoptions, setPendingAiAdoptions] = useState(0);
  const onAiAdoptionPendingChange = (pending: boolean) => {
    setPendingAiAdoptions(count => count + (pending ? 1 : -1));
  };
  const refreshAdoptedSummary = async (value: ArticleAiAdopted, base?: ArticleAiBase) => {
    setSummaryRefreshing(true);
    try {
      const synchronized = await writing.acceptAiAdoption(value, base, true);
      setSummaryRefresh(undefined);
      if (!synchronized) setUiError('摘要已保存。编辑内容已保留，请核对当前正文版本。');
    } catch {
      setSummaryRefresh({value, base});
    } finally {
      setSummaryRefreshing(false);
    }
  };
  const applyAiAdoption = async (value: ArticleAiAdopted, base?: ArticleAiBase, metadataOnly?: boolean) => {
    if (value.destination === 'NEW_ARTICLE' || value.destination === 'EXISTING_ARTICLE') {
      leave(() => onOpenArticle?.(value.target.articleId), '打开采纳后的文章');
    } else if (metadataOnly) {
      await refreshAdoptedSummary(value, base);
    } else if (value.destination !== 'PRIVATE_DRAFT') {
      if (!await writing.acceptAiAdoption(value, base)) {
        throw new Error('正文同步未完成，请核对当前编辑状态后重试。');
      }
      setUiError('');
    }
  };
  const [sharedAiVisited, setSharedAiVisited] = useState(false);
  const openArticleAi = aiSlot?.open;
  useEffect(() => {
    if (sharedArticleAi && aiConversationId) {
      setSharedAiVisited(true);
      openArticleAi?.();
    }
  }, [sharedArticleAi, aiConversationId, openArticleAi]);
  useEffect(() => {
    if (aiSlot?.active) setSharedAiVisited(true);
  }, [aiSlot?.active]);
  const [taskPreset, setTaskPreset] = useState<{
    task: EditorAiTask | 'SUMMARIZE';
    range?: CapturedRange;
    revision: number
  }>();
  const [editorAction, setEditorAction] = useState<
    { task: EditorAiTask; range: CapturedRange } | { task: 'SUMMARIZE'; modelKey: string }
  >();
  const quickAllowed = !!classicLayout && !!aiWriting && canWrite && !versionOpen && format !== 'markdown';
  const quickTargetMatches = (entry: QuickAiEntry, doc: Editor['state']['doc']) => {
    if (model.draft?.draftId !== entry.draftId) return false;
    const nodeId = entry.selection.range?.nodeId ?? entry.selection.insertion?.nodeId;
    const nodeText = entry.nodeText;
    if (!nodeId || nodeText === undefined) return true;
    let unchanged = false;
    doc.descendants(node => {
      if (node.attrs.nodeId !== nodeId) return !unchanged;
      unchanged = node.isTextblock && node.textBetween(0, node.content.size, '', '\n') === nodeText;
      return false;
    });
    return unchanged;
  };
  const quick = useArticleQuickAi({
    target,
    context: quickContext,
    instance: model.instance,
    title: model.title,
    shared: sharedArticleAi,
    enabled: quickAllowed,
    savedBase: () => quickAllowed ? writing.savedAiBase() : undefined,
    async synchronize(entry, signal) {
      if (!quickAllowed || !editor || editor.isDestroyed) throw new Error('当前正文无法执行 AI 任务。');
      if (entry.selection.material === 'NONE') return entry.selection;
      const doc = editor.state.doc;
      if (!writing.savedAiBase() && !await writing.syncForAi(signal))
        throw new Error('正文尚未同步，请核对保存状态后重试。');
      const base = writing.savedAiBase();
      if (!base || editor.isDestroyed || !editor.isEditable || editor.state.doc !== doc || base.draftId !== entry.draftId)
        throw new Error('正文或写作分支已变化，请重新选择目标。');
      if (!quickTargetMatches(entry, doc)) throw new Error('原选区或插入位置已变化，请重新选择。');
      return {...entry.selection, base};
    },
    onAdopt: applyAiAdoption,
    onAdopting: onAiAdoptionPendingChange,
  });
  const canQuickAsk = sharedArticleAi && !quick.unavailableTasks.includes('QUESTION');
  const canQuickWrite = !quick.unavailableTasks.includes('WRITE_AT_CURSOR');
  const translating = quick.busy && appliesQuickTranslation(quick.entry);
  canOpenSlashAi.current = () => !!editor?.isEditable && quickAllowed && !translating && (canQuickWrite || canQuickAsk) &&
    editor.state.selection.$from.depth === 1 && isTextInsertion(editor.state.selection);
  const slashAnchorId = quickAllowed && quick.entry?.task === 'WRITE_AT_CURSOR' ? quick.entry.selection.insertion?.nodeId : undefined;
  const compactAnchor = quickAllowed && quick.entry?.task !== 'WRITE_AT_CURSOR' && quick.entry?.task !== 'QUESTION' &&
    quick.configuration !== 'sidebar' &&
    (appliesQuickTranslation(quick.entry) || quick.configuration === 'prompt');
  const quickAnchorId = compactAnchor ? quick.entry?.selection.range?.nodeId ??
    quick.entry?.selection.insertion?.nodeId ?? quick.entry?.questionRange?.nodeId : slashAnchorId;
  const [quickCardHost, setQuickCardHost] = useState<HTMLElement>();
  useLayoutEffect(() => {
    if (!editor || !quickAnchorId) {
      setQuickCardHost(undefined);
      return;
    }
    const host = document.createElement('div');
    const refreshHost = () => setQuickCardHost(editor.view.dom.contains(host) ? host : undefined);
    const onTransaction = ({transaction}: { transaction: Transaction }) => {
      if (transaction.docChanged) refreshHost();
    };
    setArticleSlashAiAnchor(editor, {nodeId: quickAnchorId, host, allowNested: compactAnchor});
    refreshHost();
    editor.on('transaction', onTransaction);
    return () => {
      editor.off('transaction', onTransaction);
      setArticleSlashAiAnchor(editor, null);
    };
  }, [editor, quickAnchorId, compactAnchor]);
  useLayoutEffect(() => {
    const pending = quick.entry;
    if (!editor || !pending || !quick.canContinueTranslation) return;
    const check = () => {
      if (!quickTargetMatches(pending, editor.state.doc)) quick.close();
    };
    const onTransaction = ({transaction}: { transaction: Transaction }) => {
      if (transaction.docChanged) check();
    };
    check();
    editor.on('transaction', onTransaction);
    return () => {
      editor.off('transaction', onTransaction);
    };
  }, [editor, quick.entry, quick.canContinueTranslation, quick.close, quickTargetMatches]);

  function quickRect() {
    if (!editor) return {top: 80, left: 16};
    try {
      const coords = editor.view.coordsAtPos(editor.state.selection.to);
      return {top: coords.bottom + 8, left: coords.left};
    } catch {
      return {top: 80, left: 16};
    }
  }

  function openQuickSelection(task: QuickSelectionTask | 'QUESTION') {
    if (!quickAllowed || quick.unavailableTasks.includes(task)) return;
    try {
      const selection = captureAiRange(false, task === 'CONTINUE', false);
      const entry: QuickAiEntry = {
        task, rect: quickRect(), draftId: model.draft?.draftId, excerpt: selection.text,
        nodeText: selection.before + selection.text + selection.after,
        selection: {material: 'RANGE', range: selection.range},
        questionRange: selection.range,
      };
      if (task === 'QUESTION') quick.open(entry);
      else void quick.execute(entry, task === 'TRANSLATE' ? '目标语言：' + quickTranslationLanguage
        : task === 'REWRITE' ? '保留原意和事实，使文字表达清楚自然。' : '');
    } catch (failure) {
      setUiError(errorText(failure));
    }
  }

  function quickTranslate(operation: QuickTranslationOperation) {
    if (!quickAllowed || quick.busy || quick.unavailableTasks.includes('TRANSLATE')) return;
    try {
      const wholeBlock = operation === 'paragraph' || operation === 'replaceParagraph' || operation === 'quoteParagraph';
      const selection = captureAiRange(wholeBlock, false, false);
      const translationMode = operation === 'selection' || operation === 'paragraph' ? 'PREVIEW'
        : operation === 'appendSelection' ? 'APPEND_INLINE'
          : operation === 'quoteParagraph' ? 'INSERT_QUOTE' : 'REPLACE';
      setUiError('');
      void quick.execute({
        task: 'TRANSLATE', translationMode, rect: quickRect(), draftId: model.draft?.draftId,
        excerpt: selection.text, nodeText: selection.before + selection.text + selection.after,
        selection: {material: 'RANGE', range: selection.range}, questionRange: selection.range,
      }, '目标语言：' + quickTranslationLanguage);
    } catch (failure) {
      setUiError(errorText(failure));
    }
  }

  function captureQuickInsertion(task: 'WRITE_AT_CURSOR' | 'INLINE_COMPLETE'): QuickAiEntry | undefined {
    if (!editor?.isEditable || !quickAllowed) return;
    const {selection} = editor.state;
    const {$from} = selection;
    const node = $from.parent;
    if (!isTextInsertion(selection)) return;
    if (task === 'WRITE_AT_CURSOR' && $from.depth !== 1) return;
    const text = node.textBetween(0, node.content.size, '', '\n');
    if (task === 'INLINE_COMPLETE' && ($from.parentOffset !== node.content.size || !text.trim())) return;
    // 生成正文插入到本段之后，编辑光标仍停在输入斜杠的位置。
    const offset = text.length;
    return {
      task, rect: quickRect(), draftId: model.draft?.draftId, excerpt: text, nodeText: text,
      selection: {
        material: 'INSERTION', insertion: {nodeId: node.attrs.nodeId, offset},
        ...(task === 'INLINE_COMPLETE' ? {before: false, after: false} : {})
      },
      ...(text.trim() ? {questionRange: {nodeId: node.attrs.nodeId, from: 0, to: text.length}} : {}),
    };
  }

  slashAi.current = range => {
    if (!editor || !canOpenSlashAi.current()) return;
    editor.chain().deleteRange(range).setTextSelection(range.from).run();
    const entry = captureQuickInsertion('WRITE_AT_CURSOR');
    if (entry) quick.open(entry);
  };
  const inlinePosition = useRef<{ doc: Editor['state']['doc']; pos: number } | undefined>(undefined);
  quickKey.current = event => {
    if (!quickAllowed || translating || !editor?.isEditable || editor.view.composing || event.isComposing ||
      event.ctrlKey || event.metaKey || event.altKey || event.shiftKey) return false;
    if (quick.entry?.task === 'INLINE_COMPLETE') {
      if (event.key === 'Escape') {
        quick.close(true);
        return true;
      }
      if ((event.key === 'Tab' || event.key === 'Enter') && quick.result && !quick.busy &&
        inlinePosition.current?.doc === editor.state.doc && inlinePosition.current.pos === editor.state.selection.from) {
        void quick.apply();
        return true;
      }
    }
    if (event.key !== '/' || event.repeat || isInTable(editor.state) ||
      quick.unavailableTasks.includes('INLINE_COMPLETE')) return false;
    const {$from} = editor.state.selection;
    const node = $from.parent;
    if (!isTextInsertion(editor.state.selection) || $from.parentOffset !== node.content.size) return false;
    const prefix = node.textBetween(0, $from.parentOffset, '', '\n');
    if (!prefix.endsWith('/') || /[:/]\/$/.test(prefix) || !prefix.slice(0, -1).trim() ||
      $from.marks().some(mark => mark.type.name === 'link' || mark.type.name === 'code')) return false;
    editor.commands.deleteRange({from: $from.pos - 1, to: $from.pos});
    const entry = captureQuickInsertion('INLINE_COMPLETE');
    if (!entry) return false;
    inlinePosition.current = {doc: editor.state.doc, pos: editor.state.selection.from};
    void quick.execute(entry, '');
    return true;
  };
  useEffect(() => {
    if (!editor) return;
    const inline = quick.entry?.task === 'INLINE_COMPLETE';
    const atAnchor = () => inlinePosition.current?.doc === editor.state.doc &&
      inlinePosition.current.pos === editor.state.selection.from && editor.state.selection.empty;
    if (classicLayout) {
      const visible = inline && atAnchor();
      showArticleInlineAiPreview(editor, visible ? quick.result?.text ?? quick.preview : '',
        !!quick.result, visible && quick.busy);
    }
    if (!inline) return;
    const clear = () => {
      if (!atAnchor()) quick.close();
    };
    clear();
    editor.on('transaction', clear);
    return () => {
      editor.off('transaction', clear);
    };
  }, [editor, classicLayout, quick.entry?.task, quick.preview, quick.result, quick.busy]);

  function openQuickSidebar() {
    setQuickSidebar(quick.handoff);
    if (sharedArticleAi) {
      setQuickSidebarFocus(request => request + 1);
      openArticleAi?.();
    } else {
      setAiVisited(true);
      setAiOpen(true);
    }
  }

  function openQuickConfiguration() {
    if (sharedArticleAi && !openArticleAi) return;
    setQuickConfigurationRequest(request => request + 1);
    if (quick.entry?.task === 'TRANSLATE') quick.configureInSidebar();
    else quick.close();
    if (sharedArticleAi) openArticleAi?.();
    else {
      setAiVisited(true);
      setAiOpen(true);
    }
  }

  const continueQuickTranslation = quick.canContinueTranslation ? () => {
    if (sharedArticleAi) aiSlot?.closeDrawer();
    else setAiOpen(false);
    quick.retryTranslation();
  } : undefined;

  function rememberQuickLanguage(value: string) {
    setQuickLanguage(value);
    writeValue(quickLanguageKey, translationLanguage(value));
  }
  const [panel, setPanel] = useState<'discussion' | 'export' | 'publication' | 'sharing/links'>();
  const [commentSelection, setCommentSelection] = useState<CommentSelection>();
  const [selectedThreadId, setSelectedThreadId] = useState('');
  const [pendingLocation, setPendingLocation] = useState<Discussion>();
  const captureRequest = useRef(0);
  const [uploading, setUploading] = useState(false);
  const uploadInFlight = useRef(false);
  const [imageInsert, setImageInsert] = useState<{ doc: Editor['state']['doc']; range: Range }>();
  const canInsertImage = canWrite && !!editor && format !== 'markdown' && !versionOpen;
  const currentCanInsertImage = useRef(false);
  currentCanInsertImage.current = canInsertImage && !!collaboration;
  useEffect(() => {
    if (!canInsertImage) setImageInsert(undefined);
  }, [canInsertImage]);
  const localFiles = useRef(new Map<string, { file: Blob; revision: number; draftId?: string }>());
  const {tenantId, workspaceId} = target.scope;
  const articleId = target.articleId;
  const readRevision = model.draft?.draftRevision ?? model.revisionNo;
  const draftId = model.draft?.draftId;
  const attachmentRevision = useRef(readRevision);
  attachmentRevision.current = readRevision;
  const canvasWorkspace = useArticleCanvasWorkspace({
    editor,
    enabled: !!canvasWriting,
    aiEnabled: !!canvasAi,
    editable: !!canvasWriting && canWrite && format !== 'markdown' && !versionOpen,
    subjectId, target, articleVersion: model.articleVersion,
    branch: draftId ? {kind: 'DRAFT', draftId, revisionNo: readRevision} : {kind: 'FORMAL', revisionNo: readRevision},
    reserve: writing.acquireCanvasWrite, applied: writing.acceptCanvasCommit,
  });
  openCanvasAt.current = (type, range) => {
    if (!canvasWorkspace.context.editable || !editor?.isEditable) return;
    if (range) editor.chain().focus().deleteRange(range).run();
    canvasWorkspace.openNew(type);
  };
  openCanvasAiAt.current = (type, range) => {
    if (!canvasWorkspace.context.editable || !editor?.isEditable || !canvasAi) return;
    if (range) editor.chain().focus().deleteRange(range).run();
    canvasWorkspace.openNew(type, true);
  };
  openWhiteboardAt.current = range => {
    if (!canWrite || format === 'markdown' || versionOpen || !editor?.isEditable) return;
    if (range) editor.chain().focus().deleteRange(range).run();
    if (canvasHandwriting && canvasWriting) canvasWorkspace.openNew('whiteboard');
    else setWhiteboardOpen(true);
  };
  runCanvasCommand.current = (command, range) => {
    if (!canvasWorkspace.context.editable || !editor?.isEditable) return;
    if (editor.chain().focus().deleteRange(range).run()) void canvasWorkspace[command]();
  };
  canvasClipboard.current = {
    copy(view, data) {
      const selected = view.state.selection.content().content;
      const node = selected.childCount === 1 ? selected.firstChild : undefined;
      if (node?.type.name !== 'canvasBlock' || !node.attrs.canvasId || !node.attrs.nodeId) return false;
      writeCanvasClipboard(data, {
        title: node.attrs.title || '画布',
        location: {...canvasWorkspace.context.location, nodeId: node.attrs.nodeId}
      });
      return true;
    },
    paste: clip => void canvasWorkspace.paste(clip),
  };
  const attachmentLoader = useCallback(async (id: string, signal: AbortSignal) => {
    const readRevision = attachmentRevision.current;
    const local = localFiles.current.get(id);
    if (local && local.revision === readRevision && local.draftId === draftId) return local.file;
    const scope = {tenantId, workspaceId};
    try {
      return await readAttachment({scope, articleId}, id, readRevision, draftId, signal);
    } catch (failure) {
      if (signal.aborted) throw failure;
      // 粘贴的附件在下一次保存前尚无正文引用，仍可用独立读取权限预览。
      return readIndependentAttachment(scope, id, signal);
    }
  }, [tenantId, workspaceId, articleId, draftId]);
  const attachmentAddress = useCallback((id: string) =>
      new URL(independentAttachmentAddress({tenantId, workspaceId}, id), window.location.origin).href,
    [tenantId, workspaceId]);
  const discussions = useArticleDiscussions(editor, target, model.revisionNo, !!collaboration, commentBase, selectedThreadId);
  const [remoteRevision, setRemoteRevision] = useState<number>();
  const [noticeError, setNoticeError] = useState('');
  const [noticeAttempt, setNoticeAttempt] = useState(0);
  const remoteLoad = useRef<AbortController | null>(null);
  const [loadingRemote, setLoadingRemote] = useState(false);
  useEffect(() => () => remoteLoad.current?.abort(), []);
  const refreshArticle = async (signal: AbortSignal, minimumRevision?: number, compared?: ComparedArticleVersion) => {
    await writing.refreshArticle(signal, minimumRevision, compared);
    setUiError('');
    const refreshedRevision = writing.remoteDetail.current.article.revisionNo;
    setRemoteRevision(previous => previous !== undefined && previous > refreshedRevision ? previous : undefined);
  };
  const loadRemoteRevision = async (revision: number, compared?: ComparedArticleVersion) => {
    if (remoteLoad.current || !editor || uploadInFlight.current) return;
    const controller = new AbortController();
    remoteLoad.current = controller;
    setLoadingRemote(true);
    try {
      await refreshArticle(controller.signal, revision, compared);
      if (compared) {
        setCompare(undefined);
        setAttachmentBatch(undefined);
        setChoosingAttachments(false);
        recentAttachmentInsertion.current = undefined;
      }
    } catch (failure) {
      if (!controller.signal.aborted) {
        const message = `无法加载远端版本。${errorText(failure)}`;
        if (compared) setCompareError(message);
        else setUiError(message);
      }
    } finally {
      remoteLoad.current = null;
      if (!controller.signal.aborted) setLoadingRemote(false);
    }
  };
  const knownRevision = Math.max(currentDetail.article.revisionNo, remoteRevision ?? 0);
  const historyState = useArticleVersionHistory(target, subjectId, knownRevision,
    !!classicLayout && (!!versionsSlot?.active || versionOpen));
  const versionHistory = noticeError ? {
    ...historyState, accessLost: true, revisions: [],
    retryAccess: () => setNoticeAttempt(value => value + 1),
  } : historyState;
  const imageScope = JSON.stringify([subjectId, tenantId, workspaceId, articleId, draftId, imageGeneration]);
  const loadMedia = collaboration && !versionHistory.accessLost ? attachmentLoader : undefined;
  const imageSources = useArticleImageSources(loadMedia, imageScope);
  const mediaAccess = useMemo(() => ({
    load: loadMedia,
    imageSources,
    editable: canInsertImage,
    address: attachmentAddress,
  }), [loadMedia, imageSources, canInsertImage, attachmentAddress]);
  const versionPermission = currentDetail.editable && !model.draft && !versionHistory.accessLost;
  const draftQuery = useArticleDrafts(target, subjectId, !!classicLayout && !!versionsSlot?.active
    && currentDetail.editable && !versionHistory.accessLost);
  const [draftBusy, setDraftBusy] = useState(false);
  const [draftError, setDraftError] = useState<string>();
  const draftRead = useRef<AbortController | null>(null);
  useEffect(() => () => draftRead.current?.abort(), []);
  const refetchDrafts = draftQuery.refetch;
  const {draftReceipt} = writing;
  const {draftCommitResult, draftCommitConflict} = writing;
  const [commitConflict, setCommitConflict] = useState<string>();
  const [migrationDraftId, setMigrationDraftId] = useState<string>();
  const publication = useArticlePublicationVersion(shareTarget, subjectId, !!classicLayout && !!collaboration
    && !!versionsSlot?.active && !versionHistory.accessLost);
  const refetchPublication = publication.refetch;
  const [commitConfirmation, setCommitConfirmation] = useState(false);
  const [commitBusy, setCommitBusy] = useState(false);
  useEffect(() => {
    if (classicLayout && draftReceipt) void refetchDrafts();
  }, [classicLayout, draftReceipt, refetchDrafts]);
  useEffect(() => {
    if (!classicLayout || !model.draft) return;
    setMode('edit');
    versionsSlot?.open();
  }, [classicLayout, model.draft?.draftId, versionsSlot?.open]);
  const versionBlocked = !versionPermission || !clean || versionActionBusy || draftBusy;
  const latestFormal = Math.max(knownRevision, versionHistory.revisions[0]?.revisionNo ?? 0);
  const draftOperationPending = model.pending?.kind.startsWith('draft');
  const maySwitchDraft = currentDetail.editable && !versionHistory.accessLost && !model.pending
    && !versionActionBusy && !uploading && !publicTagWrites.current?.locked();
  const mayEnterDraft = maySwitchDraft && !model.draft && clean;
  const localDraftIds = new Set(versionsSlot?.active ? articleRecoveryEntries(subjectId, target).flatMap(({value}) =>
    value.draft && (value.dirty || value.markdown || value.pending) ? [value.draft.draftId] : []) : []);
  const draftStatus = markdownDirty ? draftMessage('markdownPending') : status === 'saved' ? draftMessage('synced') : labels[status];
  const draftSubmission = versionSelection?.kind === 'draft' ? versionSelection.submission : undefined;
  const currentDraft = model.draft;
  const mayCommitDraft = !!currentDraft && maySwitchDraft && clean && (status !== 'conflict' || !!commitConflict);
  const submissionConflict = draftSubmission && (commitConflict ||
    (latestFormal > draftSubmission.latest ? draftMessage('commitConflict') : undefined));
  const draftCommitBlocked = !mayCommitDraft || draftBusy || commitBusy;
  const canSubmitDraft = !!currentDraft && versionSelection?.kind === 'draft'
    && versionSelection.revision === currentDraft.draftRevision && versionSelection.draftId === currentDraft.draftId;
  const draftCommitNotice = draftCommitResult && draftMessage(draftCommitResult.noChange ? 'commitNoChange' : 'commitSuccess',
    {revision: draftCommitResult.revisionNo});

  async function withDraftRead(action: (signal: AbortSignal, isCurrent: () => boolean) => Promise<void>) {
    if (draftRead.current) return;
    const controller = new AbortController();
    const credential = currentAiCredential();
    const isCurrent = () => !controller.signal.aborted && credential === currentAiCredential();
    draftRead.current = controller;
    setDraftBusy(true);
    setDraftError(undefined);
    try {
      await action(controller.signal, isCurrent);
    } catch {
      if (isCurrent()) setDraftError(draftMessage('actionFailed'));
    } finally {
      if (draftRead.current === controller) {
        draftRead.current = null;
        setDraftBusy(false);
      }
    }
  }

  function enterDraft() {
    showVersion();
    setMode('edit');
    setEditorAction(undefined);
    setCommitConflict(undefined);
  }

  function createPrivateDraft() {
    if (!mayEnterDraft) return;
    void withDraftRead(async (signal, isCurrent) => {
      const formal = await getWritingArticle(target, signal);
      if (!isCurrent()) return;
      if (await writing.createDraft(formal)) enterDraft();
      else if (isCurrent()) setDraftError(draftMessage('createFailed'));
    });
  }

  function openPrivateDraft(draft: DraftReceipt, recoverLocal: boolean) {
    if (!mayEnterDraft) return;
    void withDraftRead(async (signal, isCurrent) => {
      const fresh = await getWritingDraft(target, draft.draftId, signal);
      if (!isCurrent()) return;
      if (fresh.draft.draftId === draft.draftId && writing.openDraft(fresh, recoverLocal)) {
        enterDraft();
        if (recoverLocal) setFormat('split');
      } else setDraftError(draftMessage('recoverFailed'));
    });
  }

  function comparePrivateDraft(id: string) {
    void withDraftRead(async (signal, isCurrent) => {
      const fresh = await getWritingDraft(target, id, signal);
      if (!isCurrent()) return;
      if (fresh.draft.articleId !== articleId || fresh.draft.draftId !== id || fresh.draft.state !== 'EDITING'
        || !supportsArticleSchema(fresh.document.schemaVersion) || JSON.parse(fresh.document.canonicalJson)?.type !== 'doc') {
        setDraftError(draftMessage('actionFailed'));
        return;
      }
      showVersion({
        kind: 'draft', base: fresh.draft.baseRevision, draftId: id,
        revision: fresh.draft.draftRevision, document: fresh.document
      });
    });
  }

  function prepareDraftCommit() {
    if (!mayCommitDraft || !currentDraft) return;
    void withDraftRead(async (signal, isCurrent) => {
      const [formal, fresh] = await Promise.all([
        getWritingArticle(target, signal), getWritingDraft(target, currentDraft.draftId, signal),
      ]);
      if (!isCurrent()) return;
      if (!formal.editable || formal.article.articleId !== articleId || formal.article.scope.tenantId !== tenantId
        || formal.article.scope.workspaceId !== workspaceId || fresh.draft.articleId !== articleId || fresh.draft.draftId !== currentDraft.draftId
        || fresh.draft.state !== 'EDITING' || !supportsArticleSchema(fresh.document.schemaVersion)
        || JSON.parse(fresh.document.canonicalJson)?.type !== 'doc') {
        setDraftError(draftMessage('commitUnavailable'));
        return;
      }
      const staleDraft = fresh.draft.draftRevision !== currentDraft.draftRevision;
      const staleBase = fresh.draft.baseArticleVersion !== formal.article.articleVersion
        || fresh.draft.baseRevision !== formal.article.revisionNo;
      setCommitConflict(staleBase ? draftMessage('commitConflict') : staleDraft ? draftMessage('commitDraftChanged') : undefined);
      setRemoteRevision(previous => Math.max(formal.article.revisionNo, previous ?? 0));
      showVersion({
        kind: 'draft', base: fresh.draft.baseRevision, draftId: fresh.draft.draftId,
        revision: fresh.draft.draftRevision, document: fresh.document,
        submission: {latest: formal.article.revisionNo, left: 'latest'}
      });
    });
  }

  async function submitDraftCommit() {
    if (draftCommitBlocked || !canSubmitDraft || draftSubmission?.left !== 'latest' || submissionConflict || !currentDraft) return;
    setCommitConfirmation(false);
    setDraftError(undefined);
    setCommitBusy(true);
    try {
      if (!(await writing.finishDraft(true, currentDraft))) setDraftError(draftMessage('commitFailed'));
    } finally {
      setCommitBusy(false);
    }
  }

  function draftFromLatest() {
    if (!currentDraft || !maySwitchDraft || versionSelection?.kind !== 'draft') return;
    const source = versionSelection;
    void withDraftRead(async (signal, isCurrent) => {
      const formal = await getWritingArticle(target, signal);
      if (!isCurrent()) return;
      if (!formal.editable) {
        setDraftError(draftMessage('createFailed'));
        return;
      }
      if (!writing.leaveDraft(formal, true)) {
        setDraftError(draftMessage('returnFailed'));
        return;
      }
      setCommitConflict(undefined);
      showVersion();
      const created = await writing.createDraft(formal);
      if (!isCurrent()) return;
      if (created) {
        setMigrationDraftId(source.draftId);
        enterDraft();
      } else setDraftError(draftMessage('createFailed'));
    });
  }

  function leavePrivateDraft(keepLocal: boolean) {
    if (!maySwitchDraft || !model.draft) return;
    void withDraftRead(async (signal, isCurrent) => {
      if (!keepLocal && !clean && !(await writing.save())) {
        if (isCurrent()) setDraftError(draftMessage('syncFailed'));
        return;
      }
      if (!isCurrent()) return;
      const fresh = await getWritingArticle(target, signal);
      if (!isCurrent()) return;
      if (!writing.leaveDraft(fresh, keepLocal)) {
        setDraftError(draftMessage('returnFailed'));
        return;
      }
      showVersion();
      setEditorAction(undefined);
    });
  }

  function confirmDiscardDraft(draft: DraftReceipt) {
    if (!maySwitchDraft) return;
    const active = model.draft?.draftId === draft.draftId;
    confirm.confirm({
      title: draftMessage('discardTitle'), content: draftMessage('discardDescription'),
      okText: draftMessage('discard'),
      okButtonProps: {...sidebarConfirmButton, danger: true},
      cancelText: versionMessage('cancelAction'),
      cancelButtonProps: sidebarCancelButton,
      onOk: async () => {
        setDraftError(undefined);
        if (!active && articleRecoveryEntries(subjectId, target).some(({value}) =>
          value.draft?.draftId === draft.draftId && !!value.pending)) {
          setDraftError(draftMessage('resolveLocalFirst'));
          return;
        }
        const confirmed = active ? await writing.finishDraft(false, draft) : await writing.discardDraft(draft);
        if (!confirmed) setDraftError(draftMessage('discardFailed'));
        else if (active) {
          showVersion();
          setEditorAction(undefined);
        }
      },
    });
  }

  const {versionReceipt} = writing;
  const refetchVersionHistory = versionHistory.history.refetch;
  useEffect(() => {
    if (!classicLayout || !draftCommitResult) return;
    setVersionSelection(undefined);
    setCommitConfirmation(false);
    setCommitConflict(undefined);
    setMigrationDraftId(undefined);
    setDraftError(undefined);
    setEditorAction(undefined);
    void refetchVersionHistory();
    if (collaboration) void refetchPublication({cancelRefetch: false});
  }, [classicLayout, collaboration, draftCommitResult, refetchPublication, refetchVersionHistory]);
  useEffect(() => {
    if (!classicLayout || !draftCommitConflict) return;
    setCommitConflict(draftMessage('commitConflict'));
    void refetchVersionHistory();
    void refetchDrafts();
  }, [classicLayout, draftCommitConflict, refetchDrafts, refetchVersionHistory]);
  useEffect(() => {
    if (publication.isEnabled && knownRevision > 0) void refetchPublication({cancelRefetch: false});
  }, [knownRevision, publication.isEnabled, refetchPublication]);
  useEffect(() => {
    if (!classicLayout || !versionReceipt) return;
    setVersionAction(undefined);
    setVersionError(undefined);
    setRestoreConflict(false);
    if (versionReceipt.kind === 'restore') setVersionSelection(undefined);
    void refetchVersionHistory();
  }, [classicLayout, refetchVersionHistory, versionReceipt]);
  const versionNotice = versionReceipt && versionMessage(versionReceipt.kind === 'checkpoint' ? 'namedSuccess' : 'restoredSuccess',
    {revision: versionReceipt.value.revisionNo});
  const pendingVersionAction = model.pending?.kind === 'checkpoint' || model.pending?.kind === 'restore';
  const versionRecovery = (pendingVersionAction || model.pending?.kind === 'draftCommit') && status !== 'saving' && !versionAction ? <>
    {versionMessage('receiptUncertain')}{' '}
    <Button size="small" onClick={() => void writing.retry()}>{versionMessage('checkReceipt')}</Button>
  </> : undefined;
  const versionFeedback = versionRecovery ?? (!versionAction &&
    (restoreConflict ? versionMessage('restoreConflict') : versionError || draftCommitNotice || versionNotice));

  async function prepareVersionRestore(source: number) {
    if (versionBlocked || restoreRead.current) return;
    const controller = new AbortController();
    const credential = currentAiCredential();
    restoreRead.current = controller;
    setVersionAction(undefined);
    setVersionError(undefined);
    setVersionActionBusy(true);
    try {
      const fresh = await getWritingArticle(target, controller.signal);
      if (controller.signal.aborted || credential !== currentAiCredential()) return;
      const {revisionNo, articleVersion} = fresh.article;
      if (!fresh.editable || !supportsArticleSchema(fresh.document.schemaVersion)
        || fresh.article.articleId !== articleId || fresh.article.scope.tenantId !== tenantId
        || fresh.article.scope.workspaceId !== workspaceId || revisionNo <= source) {
        setVersionError(versionMessage('restoreUnavailable'));
        return;
      }
      setRemoteRevision(previous => Math.max(revisionNo, previous ?? 0));
      restoreRead.current = null;
      setVersionActionBusy(false);
      showVersion({kind: 'restore', source, base: {revision: revisionNo, version: articleVersion}});
    } catch {
      if (!controller.signal.aborted && credential === currentAiCredential()) setVersionError(versionMessage('restoreReadFailed'));
    } finally {
      if (restoreRead.current === controller) {
        restoreRead.current = null;
        setVersionActionBusy(false);
      }
    }
  }

  async function submitVersionAction(action: ArticleVersionAction) {
    if (versionActionBusy || status === 'saving') return;
    const retry = model.pending?.kind === action.kind;
    if (!retry && versionBlocked) return;
    if (!retry && action.kind === 'restore' && latestFormal > action.base.revision) {
      setRestoreConflict(true);
      return;
    }
    setVersionError(undefined);
    setVersionActionBusy(true);
    try {
      const saved = retry ? await writing.retry() : action.kind === 'restore'
        ? await writing.restore(action.source, action.base.version)
        : await writing.checkpoint(action.name, action.revision);
      if (!saved) setVersionError(versionMessage(action.kind === 'restore' ? 'restoreFailed' : 'nameFailed'));
    } finally {
      setVersionActionBusy(false);
    }
  }

  const {restoreConflictKey} = writing;
  useEffect(() => {
    if (!classicLayout || !restoreConflictKey) return;
    setRestoreConflict(true);
    void refetchVersionHistory();
  }, [classicLayout, refetchVersionHistory, restoreConflictKey]);
  const currentRevision = useRef(model.revisionNo);
  currentRevision.current = model.revisionNo;
  const reloadDiscussions = useRef(discussions.reload);
  reloadDiscussions.current = discussions.reload;
  useEffect(() => {
    if (!keywordSearch) return;
    const controller = new AbortController();
    const currentTarget = {scope: {tenantId, workspaceId}, articleId};
    const credential = currentAiCredential();
    let stopped = false;
    let after: number | undefined;
    let timer: number | undefined;
    const poll = async () => {
      if (controller.signal.aborted || credential !== currentAiCredential()) return;
      try {
        const page = await readArticleNotices(currentTarget, after, controller.signal);
        if (controller.signal.aborted || credential !== currentAiCredential()) return;
        if (page.items.some(item => item.kind === 'COMMENT')) await reloadDiscussions.current();
        if (after === undefined || page.items.some(item => item.kind === 'REVISION' || item.kind === 'LIFECYCLE')) {
          const latest = await getWritingArticle(currentTarget, controller.signal);
          if (!controller.signal.aborted && credential === currentAiCredential() && latest.article.revisionNo > currentRevision.current) {
            setRemoteRevision(previous => Math.max(latest.article.revisionNo, previous ?? 0));
          }
        }
        if (controller.signal.aborted || credential !== currentAiCredential()) return;
        setNoticeError('');
        after = page.next;
      } catch (failure) {
        if (controller.signal.aborted || credential !== currentAiCredential()) return;
        if (failure instanceof AiApiError && [401, 403, 404].includes(failure.httpStatus)) {
          stopped = true;
          setVersionSelection(undefined);
          setNoticeError(failure.httpStatus === 401
            ? '登录状态已失效，已暂停文章变更通知。请重新登录后重新打开文章。'
            : '无法继续读取文章变更通知，请确认文章仍存在且当前账号有读取权限。');
        }
      } finally {
        if (!stopped && !controller.signal.aborted && credential === currentAiCredential()) timer = window.setTimeout(() => void poll(), 5000);
      }
    };
    void poll();
    return () => {
      controller.abort();
      window.clearTimeout(timer);
    };
  }, [keywordSearch, tenantId, workspaceId, articleId, noticeAttempt]);
  const rememberAttachmentInsertion = (before: EditorState, after: ProseMirrorNode) => {
    const previous = new Set<string>();
    const added = new Set<string>();
    before.doc.descendants(node => {
      if (isAttachmentId(node.attrs.attachmentId) && typeof node.attrs.nodeId === 'string') previous.add(node.attrs.nodeId);
    });
    after.descendants(node => {
      if (isAttachmentId(node.attrs.attachmentId) && typeof node.attrs.nodeId === 'string'
        && !previous.has(node.attrs.nodeId)) added.add(node.attrs.nodeId);
    });
    if (added.size) recentAttachmentInsertion.current = {before, after, nodeIds: added};
  };

  const upload = async (files: File[], position?: number | Range) => {
    if (!editor || !canWrite || uploadInFlight.current) return false;
    const requireSlots = () => requireArticleAttachmentSlots(editor.state.doc, files.length,
      position === undefined ? editor.state.selection.content().content : undefined);
    requireSlots();
    const anchor = typeof position === 'number' ? trackArticleUploadPosition(editor, position) : undefined;
    const replace = typeof position === 'object' ? {doc: editor.state.doc, range: position} : undefined;
    uploadInFlight.current = true;
    setUploading(true);
    try {
      const nodes: JSONContent[] = [];
      for (const file of files) {
        const attachment = await uploadAttachment(target.scope, file);
        if (editor.isDestroyed || !editor.isEditable) return false;
        if (anchor && anchor.position() === undefined) throw new Error('附件插入位置已删除，请重新拖入正文。');
        const blob = new File([file], attachment.name, {type: attachment.mediaType});
        localFiles.current.set(attachment.id, {file: blob, revision: readRevision, draftId});
        const type = attachment.mediaType === 'application/octet-stream' ? 'fileAttachment' : attachment.mediaType.split('/')[0];
        nodes.push({
          type, attrs: {
            nodeId: articleRandomId(), attachmentId: attachment.id,
            ...(type === 'image' ? {alt: attachment.name} : {}),
            ...(type === 'fileAttachment' ? {name: attachment.name} : {})
          }
        });
      }
      if (replace && editor.state.doc !== replace.doc) {
        throw new Error('正文已变更，请关闭弹窗后重新选择插入位置。');
      }
      requireSlots();
      const insertion = replace?.range ?? anchor?.position();
      const before = editor.state;
      const inserted = position === undefined
        ? editor.chain().focus().insertContent(nodes).run()
        : insertion !== undefined && editor.commands.insertContentAt(insertion, nodes, {updateSelection: false});
      if (!inserted) throw new Error('无法在当前位置插入附件。');
      rememberAttachmentInsertion(before, editor.state.doc);
      setUiError('');
      return true;
    } finally {
      anchor?.stop();
      uploadInFlight.current = false;
      setUploading(false);
    }
  };
  pasteFiles.current = (files, position) => {
    if (!editor?.isEditable || !canWrite || uploadInFlight.current || !files.length) return;
    const {doc, selection} = editor.state;
    const replaced = position === undefined ? selection.content().content : undefined;
    const slots = remainingArticleAttachmentSlots(doc, replaced);
    if (files.length > slots) {
      setAttachmentBatch({
        names: files.map(file => file.name), slots, insert: async selected => {
          if (editor.isDestroyed || !editor.isEditable || editor.state.doc !== doc) {
            throw new Error('正文已变化，请在目标位置重新选择文件。');
          }
          if (position === undefined) editor.view.dispatch(editor.state.tr.setSelection(selection));
          if (!await upload(files.filter((_, index) => selected.has(index)), position)) {
            throw new Error('当前无法上传附件，请稍后重试。');
          }
        }
      });
      return;
    }
    setAttachmentBatch(undefined);
    void upload(files, position).catch(failure => setUiError(errorText(failure)));
  };
  pasteReferences.current = (view, slice, selection) => {
    try {
      const clip = readArticleAttachmentClipboard(slice);
      if (!clip) return false;
      if (!collaboration || !canWrite || !editor?.isEditable) return true;
      const original = view.state.doc;
      const replaced = selection.content().content;
      const slots = remainingArticleAttachmentSlots(original, replaced);
      const insert = async (selected?: ReadonlySet<number>) => {
        const requireOriginal = () => {
          if (view.isDestroyed || editor.isDestroyed || !editor.isEditable || view.state.doc !== original) {
            throw new Error('正文已变化，请在目标位置重新粘贴。');
          }
        };
        requireOriginal();
        const refs = selected ? clip.references.filter((_, index) => selected.has(index)) : clip.references;
        requireArticleAttachmentSlots(original, refs.length, replaced);
        const mapping = await copyAttachmentsForPaste(clip.source, target, [...new Set(refs.map(item => item.id))]);
        requireOriginal();
        const before = view.state;
        const transaction = before.tr.setSelection(selection).replaceSelection(clip.restore(mapping, selected));
        transaction.doc.check();
        if (!transaction.docChanged) throw new Error('无法在当前位置粘贴文章附件。');
        const references = countArticleAttachmentReferences(transaction.doc);
        if (references > ARTICLE_MAX_ATTACHMENT_REFERENCES) {
          throw new Error(`粘贴后将引用 ${references} 个附件，每版正文最多引用 ${ARTICLE_MAX_ATTACHMENT_REFERENCES} 个。`);
        }
        view.dispatch(transaction.setMeta('paste', true).setMeta('uiEvent', 'paste').scrollIntoView());
        rememberAttachmentInsertion(before, view.state.doc);
        setUiError('');
      };
      if (clip.references.length > slots) {
        setAttachmentBatch({
          names: clip.references.map(item => articleAttachmentName(item.type, item.attrs)),
          slots,
          insert
        });
        return true;
      }
      setAttachmentBatch(undefined);
      void insert().catch(failure => {
        if (!view.isDestroyed) setUiError(`无法粘贴文章附件。${errorText(failure)}`);
      });
    } catch (failure) {
      setUiError(errorText(failure));
    }
    return true;
  };
  const pasteMarkdownFiles = (event: ClipboardEvent<HTMLTextAreaElement>) => {
    if (!collaboration || !canWrite || !event.clipboardData.files.length) return;
    event.preventDefault();
    selectFormat('split');
    pasteFiles.current(Array.from(event.clipboardData.files));
  };
  const importRemoteImage = async (url: string): Promise<ImportedImage> => {
    if (!canInsertImage || !editor?.isEditable) throw new Error('当前无法插入图片。');
    if (uploadInFlight.current) throw new Error('请等待当前附件上传完成。');
    requireArticleAttachmentSlots(editor.state.doc, 1);
    uploadInFlight.current = true;
    setUploading(true);
    try {
      const {value} = await collaborationWrite<Attachment>('attachments/importRemoteImage', {scope: target.scope, url});
      const file = await readIndependentAttachment(target.scope, value.id);
      const address = attachmentAddress(value.id);
      return {id: value.id, address, file};
    } finally {
      uploadInFlight.current = false;
      setUploading(false);
    }
  };
  openImageAt.current = range => {
    if (!editor || !canInsertImage || editor.isDestroyed || !editor.isEditable) return;
    const {doc, selection} = editor.state;
    setImageInsert({doc, range: range ?? {from: selection.from, to: selection.from}});
  };
  const insertImage = (attributes: ImageAttributes, imported?: ImportedImage) => {
    if (!imageInsert || !editor || !canInsertImage || editor.isDestroyed || !editor.isEditable) {
      throw new Error('当前无法插入图片。');
    }
    if (editor.state.doc !== imageInsert.doc) throw new Error('正文已变更，请关闭弹窗后重新选择插入位置。');
    if (imported) {
      requireArticleAttachmentSlots(editor.state.doc, 1);
      localFiles.current.set(imported.id, {file: imported.file, revision: readRevision, draftId});
    }
    const before = editor.state;
    const inserted = editor.chain().focus().insertContentAt(imageInsert.range, {
      type: 'image',
      attrs: {...attributes, nodeId: articleRandomId(), ...(imported ? {attachmentId: imported.id} : {})},
    }).run();
    if (!inserted) {
      if (imported) localFiles.current.delete(imported.id);
      throw new Error('无法在当前位置插入图片。');
    }
    if (imported) rememberAttachmentInsertion(before, editor.state.doc);
    setImageInsert(undefined);
  };
  async function insertGeneratedImage({conversationId, invocationId, artifact}: ArticleImageResult) {
    if (!editor || editor.isDestroyed || !editor.isEditable || !currentCanInsertImage.current || uploadInFlight.current) {
      throw new Error('请进入富文本编辑并等待当前的附件操作结束。');
    }
    const alreadyInserted = () => {
      let found = false;
      editor.state.doc.descendants(node => {
        if (node.type.name === 'image' && node.attrs.nodeId === artifact.artifactId) {
          found = true;
        }
      });
      return found;
    };
    if (alreadyInserted()) {
      return;
    }
    requireArticleAttachmentSlots(editor.state.doc, 1);
    const anchor = trackArticleUploadPosition(editor, editor.state.selection.from);
    const credential = currentAiCredential();
    uploadInFlight.current = true;
    setUploading(true);
    try {
      const {body: {data: attachment}} = await transferArticleImage(target, conversationId, invocationId);
      if (!currentCanInsertImage.current || editor.isDestroyed || !editor.isEditable || credential !== currentAiCredential()) {
        throw new Error('当前文章已不可编辑，请重新打开文章确认权限。');
      }
      if (alreadyInserted()) {
        return;
      }
      const position = anchor.position();
      if (position === undefined) {
        throw new Error('原插图位置已失效，请在正文重新选择位置后重试。');
      }
      requireArticleAttachmentSlots(editor.state.doc, 1);
      const before = editor.state;
      if (attachment.mediaType !== 'image/png' || !editor.commands.insertContentAt(position, {
        type: 'image', attrs: {nodeId: artifact.artifactId, attachmentId: attachment.id, alt: 'AI 生成插图'},
      }, {updateSelection: false})) {
        throw new Error('无法在当前位置插入图片。');
      }
      rememberAttachmentInsertion(before, editor.state.doc);
      setUiError('');
    } catch (failure) {
      if (failure instanceof AiApiError && failure.httpStatus === 403) {
        throw new Error('插入插图需要文章编辑和附件创建权限。');
      }
      throw failure;
    } finally {
      anchor.stop();
      uploadInFlight.current = false;
      setUploading(false);
    }
  }
  const captureCommentSelection = async () => {
    if (!editor || format === 'markdown' || editor.state.selection.empty) {
      throw new Error('请在已保存的富文本正文中选中文字。');
    }
    const {doc, selection} = editor.state;
    const {from, to} = selection;
    let revision = writing.savedFormalRevision();
    if (revision === undefined) {
      if (!canWrite || model.draft) throw new Error('请先保存正式正文，再添加批注。');
      if (!await writing.save()) throw new Error('正文尚未保存，请保留选中文字后重试。');
      if (editor.isDestroyed || editor.state.doc !== doc) throw new Error('正文已变化，请重新选择批注位置。');
      revision = writing.savedFormalRevision();
      if (revision === undefined) throw new Error('正文还有未保存的修改，请在保存后重试。');
    }
    const captured = await selectedAnchor(editor, revision, {from, to});
    if (editor.isDestroyed || editor.state.doc !== doc) throw new Error('正文已变化，请重新选择批注位置。');
    return captured;
  };
  const showDiscussions = () => {
    if (classicLayout && discussionSlot) discussionSlot.open();
    else setPanel('discussion');
  };
  const openDiscussions = async () => {
    showDiscussions();
    const request = ++captureRequest.current;
    if (editor && format !== 'markdown' && !editor.state.selection.empty) {
      try {
        const selection = await captureCommentSelection();
        if (request === captureRequest.current && !editor.isDestroyed) {
          setCommentSelection(selection);
          setUiError('');
        }
      } catch (failure) {
        if (request === captureRequest.current) {
          setUiError(errorText(failure));
        }
      }
    }
  };
  const locateDiscussion = (discussion: Discussion) => {
    if (!commentBase || !editor || !canLocateDiscussion(discussion, model.revisionNo)) return;
    if (!classicLayout || !discussionSlot) setPanel(undefined);
    if (classicLayout && format === 'markdown') {
      selectFormat('split');
      setPendingLocation(discussion);
    } else {
      showDiscussion(editor, discussion);
    }
  };
  useEffect(() => {
    if (!pendingLocation || format === 'markdown') return;
    setPendingLocation(undefined);
    if (editor && commentBase && canLocateDiscussion(pendingLocation, model.revisionNo)) {
      showDiscussion(editor, pendingLocation);
    }
  }, [pendingLocation, format, editor, commentBase, model.revisionNo]);
  const discussionProps = {
    target, subjectId, loginName, state: discussions, selection: commentSelection,
    clearSelection: () => {
      captureRequest.current++;
      setCommentSelection(undefined);
    },
    captureSelection: captureCommentSelection, clean: commentBase, revision: model.revisionNo,
    canComment: canRevise, canEditArticle: currentDetail.editable, selectedThreadId,
    onSelectThread: setSelectedThreadId, onLocate: locateDiscussion, governance,
  };
  const setMarkdownText = (value: string) => {
    if (!editor || !editable || !editing) return;
    writing.setMarkdownRecovery({text: value, base: model.markdown?.base ?? JSON.stringify(editor.getJSON())});
  };
  const resetMarkdown = () => {
    if (!editor) return;
    setMarkdown(articleMarkdownProjection(editor).source);
    writing.setMarkdownRecovery(undefined);
    setUiError('');
  };
  const exportArticle = async (value: 'markdown' | 'pdf') => {
    if (!editor || !currentDetail.exportable) return;
    if (!clean) {
      setUiError('请先保存文章，再导出。');
      return;
    }
    setUiError('');
    if (value === 'markdown') {
      setPanel('export');
      return;
    }
    try {
      const source = editor.state.doc;
      const title = model.title;
      const latest = await getWritingArticle(target);
      if (editor.isDestroyed) return;
      if (!latest.exportable) throw new Error('当前没有导出权限。');
      if (latest.article.revisionNo !== model.revisionNo || !source.eq(editor.state.doc) || latest.article.title !== title) {
        throw new Error('文章内容已更新，请重新打开或保存后导出。');
      }
      if (format === 'markdown') selectFormat('rich');
      await exportPdf(title, editor.view.dom);
    } catch (failure) {
      if (!editor.isDestroyed) setUiError(errorText(failure));
    }
  };
  const showRecovery = ['conflict', 'failed', 'offline', 'uncertain'].includes(status);
  const headings = (model.json.content ?? []).filter(node => node.type === 'heading');
  const aiChapters = headings.flatMap(node => typeof node.attrs?.nodeId === 'string'
    ? [{id: node.attrs.nodeId, title: text(node) || '未命名章节', level: Number(node.attrs.level) || 1}] : []);
  const insertMenu = !classicLayout && editor ? [
    {key: 'ordered', label: '有序列表', onClick: () => editor.chain().focus().toggleOrderedList().run()},
    {key: 'task', label: '任务列表', onClick: () => editor.chain().focus().toggleTaskList().run()},
    {key: 'quote', label: '引用', onClick: () => editor.chain().focus().toggleBlockquote().run()},
    {key: 'code', label: '代码块', onClick: () => editor.chain().focus().toggleCodeBlock().run()},
    {key: 'rule', label: '分隔线', onClick: () => editor.chain().focus().setHorizontalRule().run()},
    {
      key: 'formula', label: '数学公式', onClick: () => editor.chain().focus()
        .insertContent({type: 'blockMath', attrs: {latex: 'x^2'}}).run()
    },
    {
      key: 'mermaid', label: 'Mermaid 图', onClick: () => editor.chain().focus()
        .setMermaid({code: 'flowchart TD\n  A --> B'}).run()
    },
    ...(canvasWriting ? [
      {key: 'drawio', label: 'Draw.io', onClick: () => openCanvasAt.current('drawio')},
      {key: 'mindmap', label: '思维导图', onClick: () => openCanvasAt.current('mindmap')},
      ...(canvasAi ? [
        {key: 'drawio-ai', label: 'Draw.io AI 绘图', onClick: () => openCanvasAiAt.current('drawio')},
        {key: 'mindmap-ai', label: '思维导图 AI 绘图', onClick: () => openCanvasAiAt.current('mindmap')},
      ] : []),
      {key: 'canvas-recovery', label: '导入画布或恢复副本', onClick: canvasWorkspace.importSource},
      {key: 'canvas-drafts', label: '画布草稿', onClick: () => void canvasWorkspace.openDrafts()},
      {key: 'canvas-paste', label: '粘贴画布副本', onClick: () => void canvasWorkspace.paste()},
    ] : [{
      key: 'canvas',
      label: '画布数据',
      onClick: () => editor.chain().focus().insertCanvasBlock({canvasType: 'drawio'}).run()
    }]),
    {
      key: 'whiteboard-prototype',
      label: canvasHandwriting ? '手绘白板' : '手绘白板原型',
      onClick: () => openWhiteboardAt.current()
    },
    {key: 'image', label: '插入图片', onClick: () => openImageAt.current()},
    ...(['audio', 'video', 'link'] as const).map((type, index) =>
      ({
        key: type,
        label: ['音频链接', '视频链接', '文字链接'][index],
        onClick: () => setMedia({type, url: ''})
      })),
  ] : [];

  const renderEditorBody = (showScrollbar: boolean) => <div
    className={`h-full min-h-0 min-w-0 flex-1 ${editorStyles.richTextArea}`}>
    <div ref={articlePageRef}
         className={showScrollbar ? 'tiptap-editor-content tiny-scrollbar' : 'tiptap-editor-content'}
         onClick={event => {
      if (!(event.target instanceof Element) || !editor?.state.selection.empty) return;
      const threadId = event.target.closest('[data-comment-thread]')?.getAttribute('data-comment-thread');
      if (!threadId) return;
      setSelectedThreadId(threadId);
      showDiscussions();
    }}>
      <ArticleEditorMode.Provider value={canWrite}>
        <ArticleAttachmentContext.Provider value={mediaAccess}>
          <ArticleCanvasContext.Provider value={canvasAccess}>
            <ArticleCanvasWorkspaceContext.Provider value={canvasWorkspace.context}>
            <EditorContent editor={editor} className="prose max-w-none px-6 dark:prose-invert"/>
            </ArticleCanvasWorkspaceContext.Provider>
          </ArticleCanvasContext.Provider>
        </ArticleAttachmentContext.Provider>
        <MathFormulaView editor={editor} editable={canWrite}/>
      </ArticleEditorMode.Provider>
      {editor && <SearchReplaceBar editor={editor} enabled={format !== 'markdown'} canReplace={canWrite}/>}
      {editor && <TableHandle editor={editor} editable={canWrite}/>}
    </div>
  </div>;
  const warning = uiError || (!writing.attachmentLimitRejected && writing.error);
  const attachmentDoc = collaboration ? editor?.state.doc : undefined;
  const {attachmentCount, attachmentIds} = useMemo(() => {
    const attachmentIds = new Set<string>();
    const attachmentCount = attachmentDoc ? countArticleAttachmentReferences(attachmentDoc, attachmentIds) : 0;
    return {attachmentCount, attachmentIds};
  }, [attachmentDoc]);
  useEffect(() => {
    imageSources?.retain(attachmentIds);
    if (uploading) return;
    for (const [id, local] of localFiles.current) {
      if (!attachmentIds.has(id) || local.revision !== readRevision || local.draftId !== draftId || !imageSources) {
        localFiles.current.delete(id);
      }
    }
  }, [attachmentIds, imageSources, readRevision, draftId, uploading]);
  const excessAttachments = attachmentCount - ARTICLE_MAX_ATTACHMENT_REFERENCES;
  const attachmentWarning = excessAttachments > 0 || writing.attachmentLimitRejected;
  const canManageAttachments = !!editor?.isEditable && canWrite && !uploading && !versionOpen;
  const latestInsertion = recentAttachmentInsertion.current;
  const previousAttachmentCount = latestInsertion && latestInsertion.after === attachmentDoc
    ? countArticleAttachmentReferences(latestInsertion.before.doc) : undefined;
  const canUndoAttachmentInsertion = canManageAttachments && previousAttachmentCount !== undefined
    && previousAttachmentCount < attachmentCount && previousAttachmentCount <= ARTICLE_MAX_ATTACHMENT_REFERENCES;
  const undoAttachmentInsertion = () => {
    if (!editor?.isEditable || uploadInFlight.current || !latestInsertion || editor.state.doc !== latestInsertion.after) return;
    const transaction = closeHistory(editor.state.tr.replaceWith(0, editor.state.doc.content.size, latestInsertion.before.doc.content));
    const selection = latestInsertion.before.selection.getBookmark().resolve(transaction.doc);
    editor.view.dispatch(transaction.setSelection(selection).scrollIntoView());
    recentAttachmentInsertion.current = undefined;
    setUiError('');
  };
  const removeAttachmentReferences = (references: { position: number; node: ProseMirrorNode }[]) => {
    if (!editor?.isEditable || uploadInFlight.current || editor.state.doc !== attachmentManagerDoc) {
      throw new Error('正文已变化，请重新打开附件列表后选择。');
    }
    const transaction = closeHistory(editor.state.tr);
    for (const {position, node} of references.toSorted((left, right) => right.position - left.position)) {
      if (transaction.doc.nodeAt(position) !== node) throw new Error('所选附件的位置已变化，请重新选择。');
      transaction.delete(position, position + node.nodeSize);
    }
    transaction.doc.check();
    if (countArticleAttachmentReferences(transaction.doc) !== attachmentCount - references.length) {
      throw new Error('无法单独移除这些引用，请定位附件后在正文中编辑。');
    }
    editor.view.dispatch(transaction);
    setAttachmentManagerDoc(undefined);
    setAttachmentBatch(undefined);
    setUiError('');
  };
  const highlightArticlePosition = (position: number) => {
    if (!editor || editor.isDestroyed) return;
    const dom = editor.view.nodeDOM(position);
    const element = dom instanceof HTMLElement ? dom : dom?.parentElement;
    element?.scrollIntoView({behavior: 'smooth', block: 'center'});
    element?.animate?.([{backgroundColor: 'var(--ant-color-warning-bg)'}, {backgroundColor: 'transparent'}], 1600);
  };
  const locateAttachment = (position: number) => {
    if (!editor || editor.isDestroyed) return;
    if (editor.state.doc !== attachmentManagerDoc) {
      setUiError('正文已变化，请重新打开附件列表后定位。');
    } else {
      if (format === 'markdown') selectFormat('split');
      requestAnimationFrame(() => {
        if (!editor.isDestroyed && editor.state.doc === attachmentManagerDoc) highlightArticlePosition(position);
      });
    }
    setAttachmentManagerDoc(undefined);
  };
  const canLocateIssue = !uiError && !!writing.documentIssuePath && !!editor && format !== 'markdown' && !versionOpen;
  const locateDocumentIssue = () => {
    if (!editor || editor.isDestroyed || !writing.documentIssuePath) return;
    let node = editor.state.doc;
    let position = -1;
    for (const index of writing.documentIssuePath) {
      if (index > node.childCount) return;
      position += 1;
      for (let sibling = 0; sibling < index - 1; sibling++) position += node.child(sibling).nodeSize;
      node = node.child(index - 1);
    }
    highlightArticlePosition(position);
  };
  const feedback = <>
    {noticeError && <Alert type="warning" title={noticeError} showIcon
                           action={<Button size="small" onClick={() => setNoticeAttempt(value => value + 1)}>
                             {versionMessage('retry')}
                           </Button>}/>}
    {classicLayout && model.draft &&
      <Alert key={`draft-${model.draft.draftId}`} type="info" showIcon closable={closeNotice}
                                            title={draftMessage('branch', {revision: model.draft.baseRevision})}
                                            description={draftStatus}
                                            action={versionsSlot && <Button size="small"
                                                                            onClick={versionsSlot.open}>{draftMessage('manage')}</Button>}/>}
    {classicLayout && draftError && !versionsSlot?.active &&
      <Alert key={`draft-error-${draftError}`} type="warning" title={draftError} closable={closeNotice}/>}
    {classicLayout && !versionsSlot?.active && (draftCommitNotice || versionNotice) && !model.pending &&
      <Alert key={`receipt-${draftCommitNotice || versionNotice}`} type="success" role="status"
             title={draftCommitNotice || versionNotice} closable={closeNotice}/>}
    {!pendingAiAdoptions && !summaryRefreshing && remoteRevision !== undefined && remoteRevision > model.revisionNo &&
      <Alert key={`remote-${remoteRevision}`} type="info" showIcon title={`服务端已有正式修订 ${remoteRevision}`}
             closable={closeNotice}
             action={<Space size={8} wrap>
               <Button size="small" onClick={() => void compareRemote()}>查看远端版本</Button>
               {clean && <Button size="small" type="primary" loading={loadingRemote} disabled={!editor || uploading}
                                 onClick={() => void loadRemoteRevision(remoteRevision)}>直接加载</Button>}
             </Space>}/>}
    {attachmentWarning && <Alert type="warning" title="正文附件超限" showIcon
                                 description={excessAttachments > 0
                                   ? `当前引用 ${attachmentCount} 个附件，上限为 ${ARTICLE_MAX_ATTACHMENT_REFERENCES} 个。请至少移除 ${excessAttachments} 个，其他编辑已保留。`
                                   : writing.error}
                                 action={canManageAttachments && <Space wrap>
                                   <Button size="small" type="primary"
                                           onClick={() => setAttachmentManagerDoc(attachmentDoc)}>管理正文附件</Button>
                                   {canUndoAttachmentInsertion &&
                                     <Button size="small" onClick={undoAttachmentInsertion}>撤销本次插入</Button>}
                                 </Space>}/>}
    {attachmentBatch && <Alert type="warning" showIcon title="本次插入超过附件名额"
                               description={`本次要插入 ${attachmentBatch.names.length} 个，还能插入 ${attachmentBatch.slots} 个。`}
                               closable={{...closeNotice, onClose: () => setAttachmentBatch(undefined)}}
                               action={canManageAttachments && <Space wrap>
                                 {attachmentBatch.slots > 0
                                   ? <Button size="small" type="primary"
                                             onClick={() => setChoosingAttachments(true)}>选择要插入的附件</Button>
                                   : !attachmentWarning && <Button size="small"
                                                                   onClick={() => setAttachmentManagerDoc(attachmentDoc)}>管理正文附件</Button>}
                               </Space>}/>}
    {warning && <Alert key={`warning-${warning}`} type="warning" title={warning} showIcon
                       closable={{...closeNotice, onClose: () => setUiError('')}} action={canLocateIssue &&
      <Button size="small" onClick={locateDocumentIssue}>定位问题内容</Button>}/>}
    {writing.storageFailure &&
      <Alert type="warning" title="浏览器无法保存本地恢复记录，请导出副本。" showIcon closable={closeNotice}/>}
    {(showRecovery || attachmentWarning || writing.storageFailure) && <Space wrap>
      {status !== 'conflict' && (!attachmentWarning || model.pending) &&
        <Button onClick={writing.retry}>重试或核对原操作</Button>}
      {status === 'conflict' && !attachmentWarning && !model.draft && !model.pending &&
        <Button type="primary" loading={currentSaveBusy}
                                                                          disabled={!canWrite || versionOpen}
                                                                          onClick={() => void requestSave()}>按当前内容保存</Button>}
      <Button onClick={() => void compareRemote()}>对比服务端版本</Button>
      <Button onClick={() => void compareBase()}>对比编辑基准</Button>
      {status === 'conflict' && <Button
        onClick={() => void onOpenCopy(model.title, model.json).catch(() => setUiError('另存失败，本地内容已保留'))}>另存为新文章</Button>}
      <Button onClick={backup}>导出恢复副本</Button>
    </Space>}
  </>;
  const savingState: Record<keyof typeof labels, ArticleSaveStatus> = {
    saved: writing.savedChanges ? 2 : 0, saving: 1, dirty: 4, offline: 4, uncertain: 4, failed: 3, conflict: 3,
  };
  const effectivePermission = currentDetail.fullControl ? 'FULL_CONTROL' : currentDetail.editable ? 'READ_WRITE'
    : currentDetail.commentable ? 'COMMENT' : 'READ';

  return <div data-article-writing-editor
    className={`flex h-full min-h-0 w-full flex-col bg-white dark:bg-[#141414] ${classicLayout ? '' : 'gap-3 p-4'} ${fullscreen ? 'fixed inset-0 z-50' : 'relative'}`}
    onKeyDown={event => {
      if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 's' && !event.defaultPrevented) {
        event.preventDefault();
        if (canWrite && !versionOpen) void saveRef.current();
      }
    }}>
    {modalContext}
    {canvasWorkspace.ui}
    {whiteboardOpen && canWrite && format !== 'markdown' && !versionOpen && <Suspense
      fallback={<Modal open footer={null} title="手绘白板原型"
                       onCancel={() => setWhiteboardOpen(false)}>正在加载白板…</Modal>}>
      <ArticleWhiteboardPrototype key={whiteboardPrototypeKey(subjectId, tenantId, workspaceId, articleId, draftId)}
                                  draftKey={whiteboardPrototypeKey(subjectId, tenantId, workspaceId, articleId, draftId)}
                                  preferenceKey={`arte-article-whiteboard-finger:${subjectId}`}
                                  articleAnchor={editor?.view.dom}
                                  onClose={() => setWhiteboardOpen(false)}/>
    </Suspense>}
    {quickAllowed && quick.entry && (quick.entry.task !== 'WRITE_AT_CURSOR' || quickCardHost || compactAnchor) &&
      <ArticleQuickAiCard key={JSON.stringify(quick.entry)} ai={quick}
                          container={quickAnchorId ? quickCardHost : undefined}
                          articlePage={articlePageRef.current} language={quickTranslationLanguage}
                          openSidebar={openQuickSidebar}
                          openConfiguration={openQuickConfiguration}
                          onExit={() => {
                            quick.close(true);
                            editor?.commands.focus();
                          }}
                          canAsk={canQuickAsk} canWriteAtCursor={canQuickWrite}/>}
    {classicLayout ? <>
      <div className={versionOpen ? 'contents invisible' : 'contents'} inert={versionOpen} aria-hidden={versionOpen}>
        <ArticleRichTextLayout editor={editor} editorRef={editorRef} articleTitle={model.title}
                               titleReadOnly={!!model.draft}
                             onTitle={value => writing.edit(model.json, value)} mode={mode} onMode={setMode}
                             format={format} onFormat={selectFormat} markdown={markdown} markdownDirty={markdownDirty}
                             onMarkdown={setMarkdownText} onMarkdownPaste={pasteMarkdownFiles}
                             onApplyMarkdown={applyMarkdown} onResetMarkdown={resetMarkdown}
                               onLeave={backHome} onSave={() => void saveRef.current()}
                               hasCover={!!(currentDetail.metadata.cover || currentDetail.metadata.coverAttachmentId)}
                               coverDisabled={!canWrite || !clean}
                               onCover={editing && currentDetail.editable && !model.draft
                                 ? () => setCoverOpen(true) : undefined}
                             onShare={organization && currentDetail.shareable ? () => setSharingOpen(true) : undefined}
                               onComment={canRevise && !model.draft ? () => void openDiscussions() : undefined}
                               quickTasks={quickAllowed && !translating ? Object.entries(quickTaskLabels)
                                 .filter(([key]) => !quick.unavailableTasks.includes(key)).map<{
                                   key: string;
                                   label: string
                                 }>(([key, label]) => ({key, label}))
                                 .concat(canQuickAsk ? [{key: 'QUESTION', label: '提问'}] : []) : undefined}
                               onQuickTask={key => openQuickSelection(key as QuickSelectionTask | 'QUESTION')}
                               onQuickTranslate={quickAllowed ? quickTranslate : undefined}
                               translationDisabled={quick.busy || quick.unavailableTasks.includes('TRANSLATE')}
                               onExport={currentDetail.exportable && !model.draft ? value => void exportArticle(value) : undefined}
                             markdownExportable={!!collaboration}
                             editable={editable} canWrite={canWrite} saving={status === 'saving'}
                               renderRichContent={renderEditorBody} feedback={feedback}
                             meta={{
                               createBy: currentDetail.authorLoginName || currentDetail.article.author,
                               createTime: currentDetail.createdAt,
                               updateBy: currentDetail.updatedByLoginName || currentDetail.article.updatedBy,
                               updateTime: currentDetail.article.updatedAt,
                               effectivePermission,
                               characterCount: editor?.storage.characterCount.characters(),
                               savingState: markdownDirty ? 4 : savingState[status],
                               savingDetail: markdownDirty ? 'Markdown 修改待应用' : ['offline', 'uncertain', 'conflict'].includes(status) ? labels[status] : undefined
                             }}/>
      </div>
      {versionSelection && <ArticleVersionView target={target} subjectId={subjectId} selection={versionSelection}
                                               onSelect={setVersionSelection} onClose={() => showVersion()}
                                               versionHistory={versionHistory} knownRevision={knownRevision}
                                               onRestore={versionPermission ? revision => void prepareVersionRestore(revision) : undefined}
                                               onConfirmRestore={() => {
                                                 if (versionSelection.kind !== 'restore') return;
                                                 setVersionError(undefined);
                                                 setVersionAction(versionSelection);
                                               }}
                                               onRefreshRestore={() => {
                                                 if (versionSelection.kind === 'restore') void prepareVersionRestore(versionSelection.source);
                                               }}
                                               restoreBlocked={versionBlocked} restoreBusy={versionActionBusy}
                                               restoreConflict={restoreConflict}
                                               restoreNotice={versionError} pendingRecovery={versionRecovery}
                                               draftSubmission={draftSubmission && {
                                                 blocked: draftCommitBlocked, canConfirm: canSubmitDraft,
                                                 conflict: canSubmitDraft ? submissionConflict : submissionConflict ?? draftMessage('migrationHint'),
                                                 error: draftError,
                                                 onConfirm: () => setCommitConfirmation(true),
                                                 onRefresh: prepareDraftCommit, onCreateFromLatest: draftFromLatest
                                               }}/>}
      {commitConfirmation && draftSubmission && <Modal open title={draftMessage('commitTitle')}
                                                       okText={draftMessage('commit')}
                                                       cancelText={versionMessage('cancelAction')}
                                                       cancelButtonProps={sidebarCancelButton}
                                                       mask={{closable: false}}
                                                       onCancel={() => setCommitConfirmation(false)}
                                                       onOk={() => void submitDraftCommit()}
                                                       okButtonProps={{
                                                         ...sidebarConfirmButton,
                                                         'aria-label': draftMessage('commit'),
                                                         disabled: draftCommitBlocked || !canSubmitDraft || !!submissionConflict
                                                       }}>
        <p>{draftMessage('commitDescription', {revision: draftSubmission.latest})}</p>
        <p>{draftMessage('commitPublication')}</p>
        {submissionConflict && <p role="alert">{submissionConflict}</p>}
      </Modal>}
      <ArticleVersionActions action={versionAction} waiting={versionActionBusy} error={versionError}
                             blocked={versionBlocked} conflict={restoreConflict || (versionAction?.kind === 'restore'
        && latestFormal > versionAction.base.revision)} writing={writing}
                             setAction={setVersionAction}
                             onSubmit={action => void submitVersionAction(action)}
                             onRecompare={source => void prepareVersionRestore(source)}/>
      {coverOpen && <ArticleAttachmentCoverModal article={currentDetail.article} metadata={currentDetail.metadata}
                                                 disabled={!canWrite || !clean || !!model.draft}
                                                 uploadEnabled={!!collaboration}
                                                 onClose={() => setCoverOpen(false)}
                                                 onSave={async cover => {
                                                   const saved = await writing.updateMetadata({
                                                     ...writing.remoteDetail.current.metadata,
                                                     ...cover,
                                                   });
                                                   if (!saved) throw new Error('封面未保存，请处理当前保存状态后重试。');
                                                   void queryClient.invalidateQueries({queryKey: ['article-home', chatUserId ?? subjectId]});
                                                 }}/>}
      {sharingOpen && <ArticleSharingPanel target={shareTarget} editorSharing onClose={() => setSharingOpen(false)}/>}
      {discussionSlot?.target && createArticleSidebarPortal(collaboration
          ? <ArticleDiscussionPanel {...discussionProps} active={discussionSlot.active}/>
          : <div className="p-3"><Typography.Text type="secondary">当前未启用文章批注。</Typography.Text></div>,
        discussionSlot.target)}
      {!discussionSlot && collaboration && <ArticleDiscussionDrawer {...discussionProps}
                                                                    active={panel === 'discussion'}
                                                                    close={() => setPanel(undefined)}/>}
      {tagsSlot?.target && createArticleSidebarPortal(publicTags
          ? <ArticlePublicTagsPanel target={target} active={tagsSlot.active} editable={currentDetail.editable}
                                    version={model.articleVersion} accountId={chatUserId ?? subjectId}
                                    writeRef={publicTagWrites}
                                    bindingDisabled={model.draft ? '退出私有草稿后可更改文章标签。' : model.pending ? '正文操作完成后可更改文章标签。' : undefined}
                                    acquireBindingWrite={writing.acquireTagWrite}
                                    onFilter={tagsSlot.onFilter ? selection => leave(() => tagsSlot.onFilter?.(selection), '按标签筛选文章') : undefined}
                                    onChanged={async (previous, next) => {
                                      if (previous !== next) {
                                        await writing.acceptTagVersion(previous, next);
                                        tagsSlot.onChanged?.();
                                      }
                                    }}/>
          : organization ? <ArticleTagsPanel target={target} active={tagsSlot.active} editable={currentDetail.editable}
                                             clean={clean && !model.draft} version={model.articleVersion}
                                             onChanged={(previous, next) => {
                                               if (previous !== next) {
                                                 void writing.acceptTagVersion(previous, next);
                                                 tagsSlot.onChanged?.();
                                               }
                                             }}/>
            : <div className="p-3"><Typography.Text type="secondary">当前未启用文章标签。</Typography.Text></div>,
        tagsSlot.target)}
      <ArticleExportPanel key={model.revisionNo} target={target} articleTitle={model.title}
                          revisionNo={model.revisionNo}
                          open={panel === 'export'} close={() => setPanel(undefined)} fixedFormat="MARKDOWN"/>
      {propertiesSlot?.target && (propertiesSlot.active || propertiesVisited) && createArticleSidebarPortal(
        <ArticlePropertiesPanel detail={currentDetail} active={propertiesSlot.active} organization={organization}
                                aiWriting={aiWriting} characterCount={editor?.storage.characterCount.characters() ?? 0}
                                ready={clean && !model.draft && status !== 'conflict'}
                                modelKey={articleModel || undefined}
                                pendingSummary={model.pending?.kind === 'metadata' && status !== 'saving'}
                                onModelChange={chooseArticleModel}
                                onSaveSummary={summary => writing.updateMetadata({...currentDetail.metadata, summary})}
                                onRetrySave={writing.retry}
                                summaryRefreshPending={!!summaryRefresh}
                                summaryRefreshing={summaryRefreshing}
                                onRefreshSummary={() => summaryRefresh && void refreshAdoptedSummary(summaryRefresh.value, summaryRefresh.base)}
                                onGenerateSummary={modelKey => {
                                  if (sharedArticleAi) {
                                    setTaskPreset(previous => ({
                                      task: 'SUMMARIZE',
                                      revision: (previous?.revision ?? 0) + 1
                                    }));
                                    openArticleAi?.();
                                  } else if (modelKey) setEditorAction({task: 'SUMMARIZE', modelKey});
                                }} sharedAi={sharedArticleAi}/>,
        propertiesSlot.target)}
      {versionsSlot?.active && versionsSlot.target && createArticleSidebarPortal(
        <ArticleVersionsPanel versionHistory={versionHistory}
                              onPreview={revision => showVersion({kind: 'preview', revision})}
                              onCompare={(left, right) => showVersion({
                                kind: 'compare',
                                left,
                                right,
                                latestAtOpen: right
                              })}
                              onCheckpoint={versionPermission ? revision => {
                                setVersionError(undefined);
                                setRestoreConflict(false);
                                setVersionAction({kind: 'checkpoint', revision, name: ''});
                              } : undefined}
                              onRestore={versionPermission ? revision => void prepareVersionRestore(revision) : undefined}
                              blocked={versionBlocked} notice={versionOpen ? undefined : versionFeedback}
                              publication={collaboration && !versionHistory.accessLost &&
                                <ArticlePublicationVersion query={publication} source={shareTarget}
                                                           latest={latestFormal}/>}
                              drafts={currentDetail.editable && !versionHistory.accessLost &&
                                <ArticleDraftsPanel drafts={draftQuery} current={model.draft} receipt={draftReceipt}
                                                    localDrafts={localDraftIds} latest={latestFormal}
                                                    latestVersion={currentDetail.article.articleVersion}
                                                    status={draftStatus}
                                                    busy={draftBusy || !!draftOperationPending} error={draftError}
                                                    pending={!!draftOperationPending && status !== 'saving' &&
                                                      (!versionOpen || model.pending?.kind !== 'draftCommit')}
                                                    onRetry={() => void writing.retry()}
                                                    canEnter={mayEnterDraft}
                                                    canDiscard={maySwitchDraft && (clean || !!model.draft)}
                                                    activeActions={<>
                                                      {currentDraft &&
                                                        <Button type="text" size="small" disabled={draftCommitBlocked}
                                                                onClick={prepareDraftCommit}>{draftMessage('commitPreview')}</Button>}
                                                      {migrationDraftId && currentDraft?.draftId !== migrationDraftId &&
                                                        <Button type="text" size="small"
                                                                onClick={() => comparePrivateDraft(migrationDraftId)}>
                                                          {draftMessage('comparePrevious')}
                                                        </Button>}
                                                      {!clean && !markdownDirty && status !== 'conflict' && !model.pending &&
                                                        <Button type="text" size="small"
                                                                disabled={!maySwitchDraft || draftBusy}
                                                                onClick={() => void writing.save()}>{draftMessage('syncNow')}</Button>}
                                                      {!markdownDirty && status !== 'conflict' &&
                                                        <Button type="text" size="small"
                                                                disabled={!maySwitchDraft || draftBusy}
                                                                onClick={() => leavePrivateDraft(false)}>
                                                          {draftMessage('saveAndReturn')}
                                                        </Button>}
                                                      {!clean && <Button type="text" size="small"
                                                                         disabled={!maySwitchDraft || draftBusy}
                                                                         onClick={() => leavePrivateDraft(true)}>{draftMessage('keepLocalAndReturn')}</Button>}
                                                    </>}
                                                    onCreate={createPrivateDraft} onOpen={openPrivateDraft}
                                                    onCompare={draft => comparePrivateDraft(draft.draftId)}
                                                    onDiscard={confirmDiscardDraft}/>}/>,
        versionsSlot.target)}
      {editorAction && aiWriting && !sharedArticleAi &&
        <ArticleAiPanel key={editorAction.task} open close={() => setEditorAction(undefined)} target={target}
                        subjectId={subjectId}
                        chatUserId={chatUserId} title={model.title} base={aiBase}
                        editorAction={editorAction.task === 'SUMMARIZE' ? undefined : editorAction}
                        summaryAction={editorAction.task === 'SUMMARIZE' ? {currentSummary: currentDetail.metadata.summary} : undefined}
                        preferredModelKey={editorAction.task === 'SUMMARIZE' ? editorAction.modelKey : articleModel || undefined}
                        instance={model.instance}
                        documentBytes={0} chapters={aiChapters} clean={clean && status !== 'conflict'}
                        editable={editorAction.task === 'SUMMARIZE' ? editable : canWrite}
                        governance={editorAction.task === 'SUMMARIZE' ? governance : undefined} capture={captureAiRange}
                        onRefreshArticle={refreshArticle} onAdoptionPendingChange={onAiAdoptionPendingChange}
                        onAdopt={applyAiAdoption}/>}
    </> : <>
    <Space wrap>
      <Button onClick={backHome}>返回主页</Button>
      <Button onClick={() => setFullscreen(value => !value)}>{fullscreen ? '退出全屏' : '全屏'}</Button>
      <Button onClick={() => setOutline(value => !value)}>大纲</Button>
      {aiWriting && <Button onMouseDown={event => event.preventDefault()}
                            onClick={() => {
                              setAiVisited(true);
                              setAiOpen(true);
                            }}>文章 AI</Button>}
      {governance && <Button onClick={() => setGovernanceOpen(true)}>知识治理</Button>}
      <Button onClick={() => void showHistory()} loading={historyBusy}>历史版本</Button>
      {detail.editable &&
        <Button disabled={writing.blocked || markdownDirty} onClick={() => setMode(editing ? 'read' : 'edit')}>
          {editing ? '阅读模式' : '编辑模式'}
        </Button>}
      {detail.editable &&
        <Button type="primary" loading={status === 'saving' || currentSaveBusy} disabled={markdownDirty}
                onClick={() => void saveRef.current()}>立即保存</Button>}
    </Space>
    <Input value={model.title} aria-label="文章标题" placeholder="未命名文章" maxLength={500}
           readOnly={!canWrite || !!model.draft} onChange={event => writing.edit(model.json, event.target.value)}/>
    <Space wrap>
      <Tag>{model.draft ? '私有草稿 · 仅本人可见' : `正式修订 ${model.revisionNo}`}</Tag>
      <span role="status">{markdownDirty ? 'Markdown 修改待应用' : labels[status]}</span>
      <span className="text-xs text-gray-500">最近修改人 {writing.remoteDetail.current.article.updatedBy}</span>
      <Button size="small"
              onClick={() => setMetadata(writing.remoteDetail.current.metadata)}>{detail.editable ? '文章属性' : '查看属性'}</Button>
      {detail.editable && !model.draft && <Button size="small" disabled={!clean}
                                                  onClick={() => void writing.createDraft()}>创建私有草稿</Button>}
      {detail.editable && !model.draft && <Button size="small" disabled={!clean}
                                                  onClick={() => void showDrafts()}>我的私有草稿</Button>}
      {model.draft && <>
        <Button size="small" disabled={!clean} onClick={() => confirm.confirm({
          title: '将私有草稿提交为正式正文', content: '基准版本匹配时，现有授权读者可以看到新正文。',
          onOk: () => writing.finishDraft(true),
        })}>提交为正式正文</Button>
        <Button size="small" disabled={!!model.pending || markdownDirty} onClick={() => confirm.confirm({
          title: '丢弃私有草稿？', onOk: () => writing.finishDraft(false),
        })}>丢弃分支</Button>
      </>}
    </Space>
    {organization && onOpenArticle && <ArticleOrganizationControls target={target} title={model.title}
                                                                   version={model.articleVersion}
                                                                   revision={model.revisionNo}
                                                                   editable={detail.editable}
                                                                   clean={clean && !model.draft} onOpen={onOpenArticle}
                                                                   onChanged={writing.acceptOrganizationVersion}/>}
    {collaboration && <>
      <Space wrap>
        <Button size="small" onMouseDown={event => event.preventDefault()}
                onClick={() => void openDiscussions()}>批注</Button>
        <Button size="small" onClick={() => setPanel('export')}>导出</Button>
        <Button size="small" disabled={!clean || !!model.draft}
                onClick={() => setPanel('publication')}>公开发布</Button>
        <Button size="small" disabled={!clean || !!model.draft}
                onClick={() => setPanel('sharing/links')}>免登录链接</Button>
        <Button size="small" danger disabled={!clean || !!model.draft} onClick={() => confirm.confirm({
          title: '将文章移入回收站？', content: '公开发布和免登录链接会撤销。正文及历史修订会保留。',
          onOk: async () => {
            try {
              await collaborationWrite('articles/trash', {
                scope: target.scope,
                items: [{articleId, expectedVersion: model.articleVersion}]
              });
              onBackHome();
            } catch (failure) {
              setUiError(errorText(failure));
            }
          },
        })}>移入回收站</Button>
      </Space>
      <ArticleDiscussionDrawer {...discussionProps} active={panel === 'discussion'} close={() => setPanel(undefined)}/>
      <ArticleExportPanel key={model.revisionNo} target={target} articleTitle={model.title}
                          revisionNo={model.revisionNo} open={panel === 'export'}
                          close={() => setPanel(undefined)}/>
      {(panel === 'publication' || panel === 'sharing/links') &&
        <ArticleDeliveryPanel key={panel} source={resource(target.scope, 'article', target.articleId)} channel={panel}
                              revisionNo={model.revisionNo} open close={() => setPanel(undefined)}/>}
    </>}
    {governance && governanceOpen &&
      <ArticleGovernancePanel target={target} subjectId={subjectId} revisionNo={model.revisionNo}
                              editable={detail.editable} clean={clean && !model.draft}
                              onClose={() => setGovernanceOpen(false)} onOpenArticle={onOpenArticle}/>}
      {feedback}
    <Space wrap>
      <Segmented value={format} options={[{value: 'rich', label: '富文本'},
        {value: 'markdown', label: 'Markdown'}, {value: 'split', label: '分屏'}]}
                 onChange={selectFormat}/>
      {canWrite && editor && format !== 'markdown' && <>
        <Button size="small" onClick={() => editor.chain().focus().toggleBold().run()}>粗体</Button>
        <Button size="small" onClick={() => editor.chain().focus().toggleHeading({level: 2}).run()}>标题</Button>
        <Button size="small" onClick={() => editor.chain().focus().toggleBulletList().run()}>列表</Button>
        <Button size="small" onClick={() => editor.chain().focus().insertTable({rows: 2, cols: 2}).run()}>表格</Button>
        <Dropdown menu={{items: insertMenu}} trigger={['click']}><Button size="small">插入</Button></Dropdown>
        <Button size="small" onClick={() => editor.chain().focus().undo().run()}>撤销</Button>
        <Button size="small" onClick={() => editor.chain().focus().redo().run()}>重做</Button>
      </>}
      {markdownDirty && <>
        <Button onClick={applyMarkdown} disabled={!editable || !editing}>应用 Markdown</Button>
        <Button onClick={resetMarkdown}>撤销 Markdown 修改</Button>
        <Button onClick={backup}>导出恢复副本</Button>
      </>}
    </Space>
    <div className={`flex min-h-0 flex-1 gap-4 overflow-hidden ${format === 'split' ? 'flex-col md:flex-row' : ''}`}>
      {outline && <nav className="max-h-32 w-48 shrink-0 overflow-y-auto md:max-h-none" aria-label="文章大纲">
        {headings.map(node => <Button key={node.attrs?.nodeId} type="link" onClick={() => {
          editor?.state.doc.descendants((item, pos) => {
            if (item.attrs.nodeId === node.attrs?.nodeId) editor.chain().setTextSelection(pos + 1).scrollIntoView().run();
          });
        }}>{text(node) || '未命名章节'}</Button>)}
      </nav>}
      <div className="min-h-0 min-w-0 flex-1 overflow-y-auto"
           style={{display: format === 'markdown' ? 'none' : undefined}}>
        {renderEditorBody(false)}
      </div>
      {format !== 'rich' && <Input.TextArea value={markdown} aria-label="Markdown 正文"
                                            readOnly={!editable || !editing}
                                            className="min-h-0 min-w-0 flex-1 font-mono"
                                            onChange={event => setMarkdownText(event.target.value)}/>}
    </div>
    <Drawer open={!!history} title="历史版本" onClose={() => setHistory(undefined)}>
      {detail.editable && !model.draft && <Button className="mb-3" disabled={!clean}
                                                  onClick={() => setCheckpointName('')}>命名当前修订</Button>}
      {history?.map(revision => <div key={revision.revisionNo} className="mb-3">
        <Button type="link" onClick={() => void compareRevision(revision)}>
          修订 {revision.revisionNo} · {revision.title || '未命名文章'}
        </Button>
        {revision.checkpointNames.map((name, index) => <Tag key={`${index}:${name}`}>{name}</Tag>)}
        <div
          className="text-xs">{revision.createdBy} · {revision.origin} · {new Date(revision.createdAt).toLocaleString()}</div>
      </div>)}
      {history && history.length >= 50 && history.length % 50 === 0 &&
        <Button loading={historyBusy}
                onClick={() => void showHistory(history.at(-1)?.revisionNo)}>加载更早版本</Button>}
    </Drawer>
    <Modal open={!!drafts} title="我的私有草稿" footer={null} onCancel={() => setDrafts(undefined)}>
      {!drafts?.length && <Typography.Text>没有已同步的私有草稿。</Typography.Text>}
      {drafts?.map(item => <div key={item.draft.draftId}>
        <Button type="link" disabled={!clean || !!model.draft} onClick={() => void openDraft(item.draft.draftId)}>
          草稿修订 {item.draft.draftRevision} ·
          基准修订 {item.draft.baseRevision} · {new Date(item.updatedAt).toLocaleString()}
        </Button>
      </div>)}
    </Modal>
    <Modal open={checkpointName !== undefined} title="命名当前修订"
           onCancel={() => setCheckpointName(undefined)} okButtonProps={{disabled: !checkpointName?.trim() || !clean}}
           onOk={async () => {
             if (!checkpointName?.trim()) return;
             if (await writing.checkpoint(checkpointName)) {
               setCheckpointName(undefined);
               void showHistory();
             }
           }}>
      <Input aria-label="修订名称" maxLength={100} value={checkpointName}
             onChange={event => setCheckpointName(event.target.value)}/>
    </Modal>
      <Modal {...editorDialogShortcut} open={!!media} title="插入链接" onCancel={() => setMedia(undefined)}
             okButtonProps={{...editorDialogShortcut.okButtonProps, disabled: !media?.url.trim() || !canWrite}}
           onOk={() => {
             if (!media || !editor || !canWrite) return;
             const value = media.url.trim();
             const valid = media.type === 'link' ? isArticleLinkUrl(value)
               : /^https:/i.test(value) && isAbsoluteHttpUrl(value);
             if (!valid) {
               setMedia({
                 ...media, error: media.type === 'link'
                   ? '请输入有效的 HTTP(S) 地址、站内路径或锚点。' : '请输入有效的 HTTPS 地址。'
               });
               return;
             }
             if (media.type === 'link') {
               if (editor.state.selection.empty) {
                 editor.chain().focus().insertContent({
                   type: 'text', text: value,
                   marks: [{type: 'link', attrs: {href: value}}]
                 }).run();
               } else editor.chain().focus().setLink({href: value}).run();
             } else editor.chain().focus().insertContent({type: media.type, attrs: {src: value}}).run();
             setMedia(undefined);
             setUiError('');
           }}>
      <Input aria-label={media?.type === 'link' ? '链接地址' : 'HTTPS 地址'} maxLength={2048} value={media?.url}
             status={media?.error ? 'error' : undefined}
             onChange={event => setMedia(current => current && {
               ...current,
               url: event.target.value,
               error: undefined
             })}/>
      {media?.error && <div role="alert" className="mt-2 text-red-600">{media.error}</div>}
    </Modal>
    </>}
    {aiWriting && aiVisited && !sharedArticleAi &&
      <ArticleAiPanel governance={governance} automation={automation} automationAgent={automationAgent}
                      quickOperation={quickSidebar?.operation} onQuickModel={quick.onModel}
                      quickConfigurationRequest={quickConfigurationRequest}
                      onContinueTranslation={continueQuickTranslation}
                      translationLanguage={quickLanguage} onTranslationLanguage={rememberQuickLanguage}
                      open={aiOpen} close={() => setAiOpen(false)} target={target}
                      subjectId={subjectId} chatUserId={chatUserId} title={model.title}
                      initialConversationId={aiConversationId} base={aiBase} instance={model.instance}
                      clean={clean} editable={editable} capture={captureAiRange} chapters={aiChapters}
                      documentBytes={new TextEncoder().encode(JSON.stringify(model.json)).length}
                      onRefreshArticle={refreshArticle} onAdoptionPendingChange={onAiAdoptionPendingChange}
                      onAdopt={applyAiAdoption}/>}
    {sharedArticleAi && aiSlot?.target && sharedAiVisited && createArticleSidebarPortal(
      <ArticleAiSidebar active={aiSlot.active} focusRequest={quickSidebarFocus}
                        target={target} subjectId={subjectId} chatUserId={chatUserId}
                        title={model.title} initialConversationId={quickSidebar?.conversationId ?? aiConversationId}
                        base={aiBase}
                        savedArticleRevision={currentDetail.article.revisionNo}
                        captureChatCursor={captureChatCursor}
                        captureChatSpan={captureChatSpan}
                        quickOperation={quickSidebar?.operation} onQuickModel={quick.onModel}
                        quickConfigurationRequest={quickConfigurationRequest}
                        onContinueTranslation={continueQuickTranslation}
                        translationLanguage={quickLanguage} onTranslationLanguage={rememberQuickLanguage}
                        instance={model.instance}
                        taskPreset={taskPreset} currentSummary={currentDetail.metadata.summary}
                        clean={clean && status !== 'conflict'} editable={editable} capture={captureAiRange}
                        chapters={aiChapters}
                        governance={governance} automation={automation} automationAgent={automationAgent}
                        documentBytes={new TextEncoder().encode(JSON.stringify(model.json)).length}
                        onNavigate={(proceed, description) => leave(proceed, description ?? '打开 AI 聊天')}
                        onRefreshArticle={refreshArticle} onAdoptionPendingChange={onAiAdoptionPendingChange}
                        onAdopt={applyAiAdoption} canInsertImage={canInsertImage && !!collaboration}
                        onInsertImage={collaboration ? insertGeneratedImage : undefined}/>, aiSlot.target)}
    {attachmentManagerDoc && <ArticleAttachmentManager doc={attachmentManagerDoc}
                                                       recentNodeIds={latestInsertion?.nodeIds ?? new Set()}
                                                       onClose={() => setAttachmentManagerDoc(undefined)}
                                                       onLocate={locateAttachment}
                                                       onRemove={removeAttachmentReferences}/>}
    {choosingAttachments && attachmentBatch && <ArticleAttachmentSelection names={attachmentBatch.names}
                                                                           slots={attachmentBatch.slots}
                                                                           onClose={() => setChoosingAttachments(false)}
                                                                           onInsert={async selected => {
                                                                             await attachmentBatch.insert(selected);
                                                                             setChoosingAttachments(false);
                                                                             setAttachmentBatch(undefined);
                                                                           }}/>}
    <Modal open={!!compare} title={compare?.title} width={900} onCancel={() => {
      if (loadingRemote) return;
      setCompare(undefined);
      setCompareError('');
      setConfirmReload(false);
    }} footer={compare?.remote ? <Space wrap>
      {!clean && <Button onClick={backup}>导出恢复副本</Button>}
      {confirmReload && <Button disabled={loadingRemote} onClick={() => setConfirmReload(false)}>继续编辑</Button>}
      <Button type={confirmReload ? 'primary' : 'default'} danger={confirmReload} loading={loadingRemote}
              disabled={!editor || uploading || !!model.pending || status === 'saving'} onClick={async () => {
        const remote = compare.remote;
        if (!remote) return;
        if (!clean && !confirmReload) {
          setConfirmReload(true);
          return;
        }
        setCompareError('');
        await loadRemoteRevision(remote.revisionNo, remote);
        setConfirmReload(false);
      }}>{confirmReload ? '放弃修改并加载' : '重新加载服务端版本'}</Button>
    </Space> : compare?.revision && detail.editable ? <Button type="primary" disabled={!clean || !!model.draft}
                                                                  onClick={() => {
                                                                    const rev = compare.revision?.summary.revisionNo;
                                                                    if (!rev) return;
                                                                    confirm.confirm({
                                                                      title: '将历史内容恢复为新修订？',
                                                                      onOk: async () => {
                                                                        if (await writing.restore(rev)) {
                                                                          setCompare(undefined);
                                                                          void showHistory();
                                                                        }
                                                                      }
                                                                    });
                                                                  }}>恢复为新修订</Button> : null}>
      {compare?.remote && confirmReload && <Alert type="warning" showIcon title="放弃本地修改并重新加载？"
                                                  description="当前未保存的标题、正文和 Markdown 修改将被服务端版本替换。"/>}
      {compare?.remote && compareError && <Alert type="warning" showIcon title={compareError}
                                                 action={<Button size="small"
                                                                 onClick={() => void compareRemote()}>重新对比</Button>}/>}
      <Segmented value={compareFormat} onChange={setCompareFormat}
                 options={[{label: '文字', value: 'text'}, {label: '正文结构', value: 'structure'}]}/>
      <div className="mt-3 grid max-h-[55vh] grid-cols-2 gap-3 overflow-auto">
        <div><Typography.Text strong>当前编辑内容 · {model.title || '未命名文章'}</Typography.Text>
          <pre
            className="whitespace-pre-wrap break-words">{model.markdown?.text ?? comparisonText(model.json, compareFormat)}</pre>
        </div>
        <div><Typography.Text strong>对比版本 {compare?.revision?.summary.title}</Typography.Text>
          <pre
            className="whitespace-pre-wrap break-words">{compare ? comparisonText(compare.document, compareFormat) : ''}</pre>
        </div>
      </div>
    </Modal>
    {imageInsert && canInsertImage && <ImageInputDialog isOpen httpsOnly
                                                        onOpenChange={open => !open && setImageInsert(undefined)}
                                                        onSubmit={insertImage}
                                                        onUpload={collaboration ? async file => {
                                                          if (editor?.state.doc !== imageInsert.doc) {
                                                            throw new Error('正文已变更，请关闭弹窗后重新选择插入位置。');
                                                          }
                                                          const {range} = imageInsert;
                                                          if (!await upload([file], range.from === range.to ? range.from : range)) {
                                                            throw new Error('当前无法上传图片，请稍后重试。');
                                                          }
                                                          setImageInsert(undefined);
                                                        } : undefined}
                                                        onImport={collaboration ? importRemoteImage : undefined}/>}
    <Modal open={!!metadata} title="文章属性" onCancel={() => setMetadata(undefined)}
           okButtonProps={{disabled: !clean || !detail.editable || !!model.draft}}
           onOk={() => {
             if (!metadata) return;
             void writing.updateMetadata(metadata);
             setMetadata(undefined);
           }}>
      <Space orientation="vertical" style={{width: '100%'}}>
        <Typography.Text>作者 {detail.article.author}</Typography.Text>
        <Input.TextArea aria-label="摘要" placeholder="摘要" maxLength={1000} value={metadata?.summary}
                        readOnly={!detail.editable}
                        onChange={event => setMetadata(value => value && {...value, summary: event.target.value})}/>
        <Input aria-label="封面地址" placeholder="HTTPS 封面地址，留空使用默认封面" value={metadata?.cover ?? ''}
               readOnly={!detail.editable}
               onChange={event => setMetadata(value => value && {
                 ...value,
                 cover: event.target.value || null,
                 coverAttachmentId: null
               })}/>
        <Select aria-label="文章类型" value={metadata?.articleType} disabled={!detail.editable} style={{width: '100%'}}
                onChange={articleType => setMetadata(value => value && {...value, articleType})}
                options={[{value: 'generic', label: '通用'}, {value: 'note', label: '笔记'}, {
                  value: 'blog',
                  label: '博客'
                },
                  {value: 'novel', label: '小说'}, {value: 'essay', label: '散文'}]}/>
        <Typography.Text>字数 {Array.from(text(model.json).replace(/\s/g, '')).length}</Typography.Text>
      </Space>
    </Modal>
  </div>;
}

function text(node: JSONContent): string {
  return node.text ?? (node.content ?? []).map(text).join(node.type === 'doc' ? '\n\n' : '');
}

function comparisonText(node: JSONContent, format: 'text' | 'structure'): string {
  if (format === 'text') return text(node);
  return JSON.stringify(node, (_key, value) => value && typeof value === 'object' && !Array.isArray(value)
    ? Object.fromEntries(Object.keys(value).sort().map(key => [key, value[key]])) : value, 2);
}

function removeIds(node: JSONContent): JSONContent {
  const {nodeId: _id, ...attrs} = node.attrs ?? {};
  return {...node, attrs: Object.keys(attrs).length ? attrs : undefined, content: node.content?.map(removeIds)};
}

function withStableIds(prior: JSONContent, next: JSONContent, extensions: ReturnType<typeof articleV1Extensions>): JSONContent {
  const ids = new Map<string, string[]>();
  const collect = (node: JSONContent) => {
    if (node.attrs?.nodeId) {
      const key = JSON.stringify(removeIds(node));
      ids.set(key, [...(ids.get(key) ?? []), node.attrs.nodeId]);
    }
    node.content?.forEach(collect);
  };
  collect(prior);
  const apply = (node: JSONContent): JSONContent => {
    const key = JSON.stringify(removeIds(node));
    const existing = ids.get(key)?.shift();
    const attrs = {...node.attrs};
    if (ARTICLE_SCHEMA.nodeIdTypes.includes(node.type ?? '')) attrs.nodeId = existing ?? null;
    return {...node, attrs: Object.keys(attrs).length ? attrs : undefined, content: node.content?.map(apply)};
  };
  return generateUniqueIds(apply(next), extensions);
}
