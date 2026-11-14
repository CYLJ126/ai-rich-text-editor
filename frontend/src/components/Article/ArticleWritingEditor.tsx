import type {Editor, JSONContent} from '@tiptap/core';
import {generateUniqueIds} from '@tiptap/extension-unique-id';
import {EditorContent, useEditor} from '@tiptap/react';
import {Alert, Button, Drawer, Dropdown, Input, Modal, Segmented, Select, Space, Tag, Typography} from 'antd';
import {type ClipboardEvent, useCallback, useEffect, useImperativeHandle, useMemo, useRef, useState} from 'react';
import {createPortal} from 'react-dom';
import {
  collaborationWrite,
  type Discussion,
  readAttachment,
  readIndependentAttachment,
  uploadAttachment
} from '@/services/arte-article/collaboration';
import {resource} from '@/services/arte-article/organization';
import {readArticleNotices} from '@/services/arte-article/search';
import ArticleGovernancePanel from '@/features/article/governance/ArticleGovernancePanel';
import ArticleAiPanel, {type CapturedRange} from '@/features/article/ai/ArticleAiPanel';
import {type ChatTestConfig} from '@/features/ainew/config';
import {readValue, storageKey, writeValue} from '@/features/ainew/storage';
import type {ArticleAiBase} from '@/services/arte-article/ai';
import {
  ArticleDiscussionDrawer,
  ArticleDiscussionPanel,
  errorText,
  useArticleDiscussions
} from './ArticleDiscussionPanel';
import {ArticleDeliveryPanel} from './ArticleDeliveryPanel';
import {ArticleExportPanel} from './ArticleExportPanel';
import {ArticleAttachmentContext} from './extension/ArticleAttachmentView';
import {
  canLocateDiscussion,
  type CommentSelection,
  selectedAnchor,
  showDiscussion
} from './extension/articleCommentAnchors';
import {ARTICLE_SCHEMA, supportsArticleSchema} from '@/services/arte-article/contract';
import {
  type ArticleDetail,
  type ArticleRevision,
  type DraftSummary,
  getWritingArticle,
  getWritingDraft,
  getWritingDrafts,
  getWritingHistory,
  getWritingRevision,
  type RevisionSummary,
  uploadWritingCover,
} from '@/services/arte-article/writing';
import SearchReplaceBar from './components/editor/SearchReplaceBar';
import {TableHandle} from './components/editor/menus/table-options-menu';
import {articleV1Extensions} from './extension/articleV1Extensions';
import {MathFormulaView} from './extension/MathFormula';
import {ArticleCanvasContext} from './extension/canvas/canvas-block-view';
import {
  articleRecoveryEntries,
  documentEnvelope,
  type RecoveryEntry,
  useArticleWritingSession
} from './useArticleWritingSession';
import {replaceEditingBranch} from './articleEditingBranch';
import {ArticleOrganizationControls} from './ArticleOrganizationControls';
import {ArticleSharingPanel} from './ArticleSharingPanel';
import {ArticleRichTextLayout} from './ArticleRichTextLayout';
import {
  useArticleDiscussionSlot,
  useArticleNavigation,
  useArticlePropertiesSlot,
  useArticleTagsSlot
} from './ArticleSidebarLayout';
import {ArticlePropertiesPanel} from './ArticlePropertiesPanel';
import {ArticleTagsPanel} from './ArticleTagsPanel';
import {ArticlePublicTagsPanel, type ArticleTagWrites} from './ArticlePublicTagsPanel';
import {getSuggestions, SlashCommand} from './extension/slash-command';
import {exportPdf} from '@/utils/fileUtil';
import type {ArticleSaveStatus, OperationMode} from '@/types/rt.type';
import ArticleCoverModal from './components/article/ArticleCoverModal';
import editorStyles from './components/editor/RichTextArea.less';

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
  keywordSearch?: boolean;
  aiWriting?: boolean;
  automation?: boolean;
  automationAgent?: boolean;
  governance?: boolean;
  aiConversationId?: string;
  onOpenArticle?: (articleId: string) => void;
  classicLayout?: boolean;
}

type EditorAiTask = 'POLISH' | 'TRANSLATE' | 'CONTINUE';

export function ArticleWritingEditor(props: ArticleWritingEditorProps) {
  const {detail, subjectId} = props;
  const [recovery, setRecovery] = useState<RecoveryEntry>();
  const [decided, setDecided] = useState(false);
  const entries = useMemo(() => articleRecoveryEntries(subjectId, detail.article)
      .filter(({value}) => !props.classicLayout || !value.draft && !value.pending?.kind.startsWith('draft')),
    [subjectId, detail.article, props.classicLayout]);
  if (!supportsArticleSchema(detail.document.schemaVersion)) return <div className="p-5">
    <Button onClick={props.onBackHome}>返回文章主页</Button>
    <Alert type="warning" title="此文章使用更新的正文格式，请升级编辑器后打开。"/>
  </div>;
  if (!decided && detail.editable && entries.length) return <div className="p-5">
    <Alert type="info" title="发现本地写作记录" description="恢复时会先核对原操作和文章版本。"/>
    <Space wrap className="mt-3">
      {entries.map(({key, value}) => <Button key={key} onClick={() => {
        setRecovery({key, value});
        setDecided(true);
      }}>恢复{value.draft ? '私有草稿' : '本地正文'} · 基准 v{value.articleVersion}</Button>)}
      <Button onClick={() => setDecided(true)}>打开服务端版本</Button>
      <Button onClick={props.onBackHome}>返回主页</Button>
    </Space>
  </div>;
  return <EditorSession {...props} recovered={recovery}/>;
}

const labels = {
  saved: '已保存', dirty: '本地有修改', saving: '保存中', offline: '离线，仅保留本地',
  uncertain: '保存结果待确认', conflict: '版本冲突，本地修改已保留', failed: '保存失败',
} as const;

function EditorSession({
                         detail,
                         subjectId,
                         loginName,
                         chatUserId,
                         onBackHome,
                         onOpenCopy,
                         headingId,
                         recovered,
                         organization,
                         publicTags,
                         collaboration,
                         keywordSearch,
                         aiWriting,
                         automation,
                         automationAgent,
                         governance,
                         aiConversationId,
                         onOpenArticle,
                         classicLayout,
                       }:
                         ArticleWritingEditorProps & { recovered?: RecoveryEntry }) {
  const [confirm, modalContext] = Modal.useModal();
  const editorRef = useRef<Editor | null>(null);
  const [derivedMarkdown, setMarkdown] = useState('');
  const writing = useArticleWritingSession(subjectId, detail, recovered, (json, undoable) => {
    const instance = editorRef.current;
    if (instance) {
      if (undoable) {
        const next = instance.schema.nodeFromJSON(json);
        next.check();
        instance.commands.setContent(next, {emitUpdate: false, errorOnInvalidContent: true});
      } else {
        replaceEditingBranch(instance, json);
      }
      setMarkdown(instance.getMarkdown());
    }
  }, loginName);
  const {model, status} = writing;
  const target = {scope: detail.article.scope, articleId: detail.article.articleId};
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
  const markdown = model.markdown?.text ?? derivedMarkdown;
  const markdownDirty = !!model.markdown;
  const [history, setHistory] = useState<RevisionSummary[]>();
  const [historyBusy, setHistoryBusy] = useState(false);
  const [drafts, setDrafts] = useState<DraftSummary[]>();
  const [checkpointName, setCheckpointName] = useState<string>();
  const [media, setMedia] = useState<{ type: 'image' | 'audio' | 'video' | 'link'; url: string }>();
  const [compare, setCompare] = useState<{ title: string; revision?: ArticleRevision; document: JSONContent }>();
  const [compareFormat, setCompareFormat] = useState<'text' | 'structure'>('text');
  const [uiError, setUiError] = useState('');
  const [outline, setOutline] = useState(false);
  const [governanceOpen, setGovernanceOpen] = useState(false);
  const [metadata, setMetadata] = useState<ArticleDetail['metadata']>();
  const [coverOpen, setCoverOpen] = useState(false);
  const [sharingOpen, setSharingOpen] = useState(false);
  const [fullscreen, setFullscreen] = useState(false);
  const saveRef = useRef(writing.save);
  saveRef.current = writing.save;
  const pasteFiles = useRef<(files: File[]) => void>(() => undefined);
  const extensions = useMemo(() => {
    const base = articleV1Extensions(!!classicLayout);
    return classicLayout ? [...base, SlashCommand.configure({
      suggestion: getSuggestions(false),
    })] : base;
  }, [classicLayout]);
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
      if (!markdownDirty && format !== 'rich') setMarkdown(editor.getMarkdown());
    },
    onSelectionUpdate({editor}) {
      try {
        sessionStorage.setItem(positionKey, String(editor.state.selection.anchor));
      } catch { /* optional */
      }
    },
    editorProps: {
      handlePaste: (_view, event) => {
        const files = Array.from(event.clipboardData?.files ?? []);
        if (!classicLayout || !collaboration || !editable || !editing || markdownDirty || !files.length) return false;
        pasteFiles.current(files);
        return true;
      },
      handleDrop: (view, event, _slice, moved) => {
        const files = Array.from(event.dataTransfer?.files ?? []);
        if (!classicLayout || !collaboration || !editable || !editing || markdownDirty || moved || !files.length) return false;
        const drop = view.posAtCoords({left: event.clientX, top: event.clientY});
        if (drop) editorRef.current?.commands.setTextSelection(drop.pos);
        pasteFiles.current(files);
        return true;
      },
      handleDOMEvents: {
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
      setMarkdown(editor.getMarkdown());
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
      const parsed = editor.markdown.parse(markdown);
      if (!parsed.content?.length) parsed.content = [{type: 'paragraph'}];
      const current = editor.getJSON();
      const before = editor.markdown.parse(editor.getMarkdown());
      const next = withStableIds(current, editor.schema.nodeFromJSON(parsed).toJSON(), extensions);
      editor.schema.nodeFromJSON(next).check();
      const apply = () => {
        editor.commands.setContent(next, {emitUpdate: true, errorOnInvalidContent: true});
        writing.setMarkdownRecovery(undefined);
        setMarkdown(editor.getMarkdown());
        setUiError('');
      };
      const baseline = removeIds(current);
      const roundTrip = removeIds(editor.schema.nodeFromJSON(before.content?.length ? before
        : {type: 'doc', content: [{type: 'paragraph'}]}).toJSON());
      if (JSON.stringify(baseline) !== JSON.stringify(roundTrip))
        confirm.confirm({
          title: '确认使用 Markdown 修改',
          content: <div className="space-y-2">
            <p>原文含 Markdown 无法完整保留的节点或样式。旧修订仍可在历史中查看。</p>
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
    try {
      const latest = await getWritingArticle(target);
      setCompare({
        title: `服务端修订 ${latest.article.revisionNo}`,
        document: JSON.parse(latest.document.canonicalJson)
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
        if (editor) setMarkdown(editor.getMarkdown());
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
      confirm.warning({title: dialogTitle, content: '标签正在更新或结果待确认，请先在标签页核对原操作。'});
      return;
    }
    if (!model.dirty && !model.pending && !markdownDirty) {
      proceed();
      return;
    }
    if (classicLayout && editable && !markdownDirty && status !== 'conflict' && status !== 'saving') {
      const dialog = confirm.confirm({
        title: dialogTitle,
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
      okButtonProps: {disabled: writing.storageFailure},
      onOk: proceed,
    });
  };
  useImperativeHandle(navigation, () => proceed => leave(proceed, '切换文章'));
  const backHome = () => leave(onBackHome, '返回文章主页');

  const clean = !model.dirty && !model.pending && !markdownDirty;
  const canWrite = editable && editing && !markdownDirty;
  const canvasAccess = useMemo(() => classicLayout ? {editable: canWrite} : null, [classicLayout, canWrite]);
  const commentBase = clean && !model.draft;
  const discussionSlot = useArticleDiscussionSlot();
  const tagsSlot = useArticleTagsSlot();
  const propertiesSlot = useArticlePropertiesSlot();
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
  const captureAiRange = (wholeBlock = false, atInsertPoint = false): CapturedRange => {
    if (!clean || !editor || format === 'markdown') throw new Error('请在已同步的富文本正文中选取资料');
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
    return {
      range: {nodeId: node.attrs.nodeId, from, to}, base: aiBase,
      text: text.slice(from, to), before: text.slice(0, from), after: text.slice(to)
    };
  };
  const [editorAction, setEditorAction] = useState<
    { task: EditorAiTask; range: CapturedRange } | { task: 'SUMMARIZE'; modelKey: string }
  >();
  const openEditorAction = (task: EditorAiTask, wholeBlock = false) => {
    try {
      setEditorAction({task, range: captureAiRange(wholeBlock, task === 'CONTINUE')});
      setUiError('');
    } catch (failure) {
      setUiError(errorText(failure));
    }
  };
  const [panel, setPanel] = useState<'discussion' | 'export' | 'publication' | 'sharing/links'>();
  const [commentSelection, setCommentSelection] = useState<CommentSelection>();
  const [selectedThreadId, setSelectedThreadId] = useState('');
  const [pendingLocation, setPendingLocation] = useState<Discussion>();
  const captureRequest = useRef(0);
  const [uploading, setUploading] = useState(false);
  const uploadInFlight = useRef(false);
  const [remoteUrl, setRemoteUrl] = useState<string>();
  const input = useRef<HTMLInputElement>(null);
  const localFiles = useRef(new Map<string, { file: Blob; revision: number; draftId?: string }>());
  const {tenantId, workspaceId} = target.scope;
  const articleId = target.articleId;
  const readRevision = model.draft?.draftRevision ?? model.revisionNo;
  const draftId = model.draft?.draftId;
  const attachmentLoader = useCallback((id: string, signal: AbortSignal) => {
    const local = localFiles.current.get(id);
    if (local && local.revision === readRevision && local.draftId === draftId) return Promise.resolve(local.file);
    if (local) localFiles.current.delete(id);
    return readAttachment({scope: {tenantId, workspaceId}, articleId}, id, readRevision, draftId, signal);
  }, [tenantId, workspaceId, articleId, readRevision, draftId]);
  const discussions = useArticleDiscussions(editor, target, model.revisionNo, !!collaboration, commentBase, selectedThreadId);
  const [remoteRevision, setRemoteRevision] = useState<number>();
  const currentRevision = useRef(model.revisionNo);
  currentRevision.current = model.revisionNo;
  const reloadDiscussions = useRef(discussions.reload);
  reloadDiscussions.current = discussions.reload;
  useEffect(() => {
    if (!keywordSearch) return;
    const controller = new AbortController();
    const currentTarget = {scope: {tenantId, workspaceId}, articleId};
    let after: number | undefined;
    let timer: number | undefined;
    const poll = async () => {
      try {
        const page = await readArticleNotices(currentTarget, after, controller.signal);
        if (controller.signal.aborted) return;
        if (page.items.some(item => item.kind === 'COMMENT')) await reloadDiscussions.current();
        if (after === undefined || page.items.some(item => item.kind === 'REVISION' || item.kind === 'LIFECYCLE')) {
          const latest = await getWritingArticle(currentTarget, controller.signal);
          if (!controller.signal.aborted && latest.article.revisionNo > currentRevision.current) {
            setRemoteRevision(latest.article.revisionNo);
          }
        }
        after = page.next;
      } catch {
        // The next request rechecks authority and resumes from the last received cursor.
      } finally {
        if (!controller.signal.aborted) timer = window.setTimeout(() => void poll(), 5000);
      }
    };
    void poll();
    return () => {
      controller.abort();
      window.clearTimeout(timer);
    };
  }, [keywordSearch, tenantId, workspaceId, articleId]);
  const upload = async (files: File[]) => {
    if (!editor || !canWrite || uploadInFlight.current) return;
    uploadInFlight.current = true;
    setUploading(true);
    try {
      for (const file of files) {
        const attachment = await uploadAttachment(target.scope, file);
        if (editor.isDestroyed || !editor.isEditable) return;
        localFiles.current.set(attachment.id, {file, revision: readRevision, draftId});
        const type = attachment.mediaType.split('/')[0];
        editor.chain().focus().insertContent({
          type, attrs: {
            nodeId: crypto.randomUUID(), attachmentId: attachment.id,
            ...(type === 'image' ? {alt: attachment.name} : {})
          }
        }).run();
      }
    } catch (failure) {
      setUiError(errorText(failure));
    } finally {
      uploadInFlight.current = false;
      setUploading(false);
    }
  };
  pasteFiles.current = files => void upload(files);
  const pasteMarkdownFiles = (event: ClipboardEvent<HTMLTextAreaElement>) => {
    if (!collaboration || !canWrite || !event.clipboardData.files.length) return;
    event.preventDefault();
    selectFormat('split');
    pasteFiles.current(Array.from(event.clipboardData.files));
  };
  const importRemoteImage = async () => {
    if (!editor || !canWrite || !remoteUrl?.trim() || uploadInFlight.current) return;
    uploadInFlight.current = true;
    setUploading(true);
    try {
      const receipt = await collaborationWrite<{ id: string }>('attachments/importRemoteImage', {
        scope: target.scope,
        url: remoteUrl.trim()
      });
      if (editor.isDestroyed || !editor.isEditable) return;
      const id = receipt.value.id;
      const file = await readIndependentAttachment(target.scope, id);
      if (editor.isDestroyed || !editor.isEditable) return;
      localFiles.current.set(id, {file, revision: readRevision, draftId});
      editor.chain().focus().insertContent({
        type: 'image',
        attrs: {nodeId: crypto.randomUUID(), attachmentId: id}
      }).run();
      setRemoteUrl(undefined);
    } catch (failure) {
      setUiError(errorText(failure));
    } finally {
      uploadInFlight.current = false;
      setUploading(false);
    }
  };
  const captureCommentSelection = () => {
    if (!commentBase) throw new Error('请先保存正文，再选择批注位置。');
    if (!editor || format === 'markdown' || editor.state.selection.empty) {
      throw new Error('请在已保存的富文本正文中选中文字。');
    }
    return selectedAnchor(editor, model.revisionNo);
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
          setCommentSelection(undefined);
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
      showDiscussion(editor, discussion.thread.anchor);
    }
  };
  useEffect(() => {
    if (!pendingLocation || format === 'markdown') return;
    setPendingLocation(undefined);
    if (editor && commentBase && canLocateDiscussion(pendingLocation, model.revisionNo)) {
      showDiscussion(editor, pendingLocation.thread.anchor);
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
    setMarkdown(editor.getMarkdown());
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
    if (value === 'markdown') setPanel('export');
    else try {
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
    ? [{id: node.attrs.nodeId, title: text(node) || '未命名章节'}] : []);
  const insertMenu = editor ? [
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
    {
      key: 'canvas',
      label: '画布数据',
      onClick: () => editor.chain().focus().insertCanvasBlock({canvasType: 'drawio'}).run()
    },
    ...(['image', 'audio', 'video', 'link'] as const).map((type, index) =>
      ({
        key: type,
        label: ['图片链接', '音频链接', '视频链接', '文字链接'][index],
        onClick: () => setMedia({type, url: ''})
      })),
  ] : [];

  const editorBody = <div className={`h-full min-h-0 min-w-0 flex-1 ${editorStyles.richTextArea}`}>
    <div className="tiptap-editor-content" onClick={event => {
      if (!(event.target instanceof Element) || !editor?.state.selection.empty) return;
      const threadId = event.target.closest('[data-comment-thread]')?.getAttribute('data-comment-thread');
      if (!threadId) return;
      setSelectedThreadId(threadId);
      showDiscussions();
    }}>
      <ArticleAttachmentContext.Provider value={collaboration ? attachmentLoader : null}>
        <ArticleCanvasContext.Provider value={canvasAccess}>
          <EditorContent editor={editor} className="prose max-w-none px-6 dark:prose-invert"/>
        </ArticleCanvasContext.Provider>
      </ArticleAttachmentContext.Provider>
      {editor && <SearchReplaceBar editor={editor} enabled={format !== 'markdown'} canReplace={canWrite}/>}
      {canWrite && editor && <TableHandle editor={editor}/>}
      <MathFormulaView/>
    </div>
  </div>;
  const feedback = <>
    {remoteRevision !== undefined && remoteRevision > model.revisionNo &&
      <Alert type="info" showIcon title={`服务端已有正式修订 ${remoteRevision}`}
             action={<Button size="small" onClick={() => void compareRemote()}>查看远端版本</Button>}/>}
    {(writing.error || uiError) && <Alert type="warning" title={uiError || writing.error} showIcon/>}
    {writing.storageFailure && <Alert type="warning" title="浏览器无法保存本地恢复记录，请导出副本。" showIcon/>}
    {(showRecovery || writing.storageFailure) && <Space wrap>
      {status !== 'conflict' && <Button onClick={writing.retry}>重试或核对原操作</Button>}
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

  return <div
    className={`flex h-full min-h-0 w-full flex-col bg-white dark:bg-[#141414] ${classicLayout ? '' : 'gap-3 p-4'} ${fullscreen ? 'fixed inset-0 z-50' : ''}`}
    onKeyDown={event => {
      if ((event.ctrlKey || event.metaKey) && event.key.toLowerCase() === 's' && !event.defaultPrevented) {
        event.preventDefault();
        if (canWrite) void writing.save();
      }
    }}>
    {modalContext}
    {classicLayout ? <>
      <ArticleRichTextLayout editor={editor} editorRef={editorRef} articleTitle={model.title}
                             onTitle={value => writing.edit(model.json, value)} mode={mode} onMode={setMode}
                             format={format} onFormat={selectFormat} markdown={markdown} markdownDirty={markdownDirty}
                             onMarkdown={setMarkdownText} onMarkdownPaste={pasteMarkdownFiles}
                             onApplyMarkdown={applyMarkdown} onResetMarkdown={resetMarkdown}
                             onLeave={backHome} onSave={() => void writing.save()}
                             hasCover={!!currentDetail.metadata.cover} coverDisabled={!canWrite || !clean}
                             onCover={editing && currentDetail.editable ? () => setCoverOpen(true) : undefined}
                             onShare={organization && currentDetail.shareable ? () => setSharingOpen(true) : undefined}
                             onComment={canRevise ? () => void openDiscussions() : undefined}
                             onTranslate={aiWriting ? wholeBlock => openEditorAction('TRANSLATE', wholeBlock) : undefined}
                             onContinue={aiWriting ? () => openEditorAction('CONTINUE') : undefined}
                             onPolish={aiWriting ? () => openEditorAction('POLISH') : undefined}
                             onExport={currentDetail.exportable ? value => void exportArticle(value) : undefined}
                             markdownExportable={!!collaboration}
                             editable={editable} canWrite={canWrite} saving={status === 'saving'}
                             richContent={editorBody} feedback={feedback}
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
      {coverOpen && <ArticleCoverModal visible cover={currentDetail.metadata.cover} onClose={() => setCoverOpen(false)}
                                       uploadCover={file => uploadWritingCover(target, file)}
                                       saveCover={async cover => {
                                         if (cover === (currentDetail.metadata.cover ?? '')) return;
                                         const saved = await writing.updateMetadata({
                                           ...currentDetail.metadata,
                                           cover: cover || null
                                         });
                                         if (!saved) throw new Error('封面未保存，请处理当前保存状态后重试。');
                                       }} onSuccess={() => setCoverOpen(false)}/>}
      {sharingOpen && <ArticleSharingPanel target={shareTarget} editorSharing onClose={() => setSharingOpen(false)}/>}
      {discussionSlot?.target && createPortal(collaboration
          ? <ArticleDiscussionPanel {...discussionProps} active={discussionSlot.active}/>
          : <div className="p-3"><Typography.Text type="secondary">当前未启用文章批注。</Typography.Text></div>,
        discussionSlot.target)}
      {!discussionSlot && collaboration && <ArticleDiscussionDrawer {...discussionProps}
                                                                    active={panel === 'discussion'}
                                                                    close={() => setPanel(undefined)}/>}
      {tagsSlot?.target && createPortal(publicTags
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
      {panel === 'export' && <ArticleExportPanel target={target} revisionNo={model.revisionNo} open
                                                 close={() => setPanel(undefined)} fixedFormat="MARKDOWN"/>}
      {propertiesSlot?.target && (propertiesSlot.active || propertiesVisited) && createPortal(
        <ArticlePropertiesPanel detail={currentDetail} active={propertiesSlot.active} organization={organization}
                                aiWriting={aiWriting} characterCount={editor?.storage.characterCount.characters() ?? 0}
                                ready={clean && !model.draft && status !== 'conflict'}
                                modelKey={articleModel || undefined}
                                pendingSummary={model.pending?.kind === 'metadata' && status !== 'saving'}
                                onModelChange={chooseArticleModel}
                                onSaveSummary={summary => writing.updateMetadata({...currentDetail.metadata, summary})}
                                onRetrySave={writing.retry}
                                onGenerateSummary={modelKey => setEditorAction({task: 'SUMMARIZE', modelKey})}/>,
        propertiesSlot.target)}
      {editorAction && aiWriting &&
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
                        onAdopt={async (value, base) => {
                          if (!await writing.acceptAiAdoption(value, base)) setUiError('采纳已保存，请核对远端版本后重新打开。');
                        }}/>}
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
        <Button type="primary" loading={status === 'saving'} disabled={markdownDirty || status === 'conflict'}
                onClick={() => void writing.save()}>立即保存</Button>}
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
        {canWrite &&
          <Button size="small" loading={uploading} onClick={() => input.current?.click()}>上传私有附件</Button>}
        {canWrite && <Button size="small" disabled={uploading} onClick={() => setRemoteUrl('')}>导入远程图片</Button>}
        <Modal open={remoteUrl !== undefined} title="导入远程图片" onCancel={() => setRemoteUrl(undefined)}
               onOk={() => void importRemoteImage()} confirmLoading={uploading}
               okButtonProps={{disabled: !remoteUrl?.trim()}}>
          <Input value={remoteUrl} onChange={event => setRemoteUrl(event.target.value)} maxLength={2048}
                 placeholder="https://"/>
        </Modal>
        <input ref={input} type="file" hidden accept="image/png,image/jpeg,image/gif,audio/wav,video/mp4"
               onChange={event => {
                 const file = event.target.files?.[0];
                 event.target.value = '';
                 if (file) void upload([file]);
               }}/>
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
      <ArticleExportPanel target={target} revisionNo={model.revisionNo} open={panel === 'export'}
                          close={() => setPanel(undefined)}/>
      {(panel === 'publication' || panel === 'sharing/links') &&
        <ArticleDeliveryPanel key={panel} source={resource(target.scope, 'article', target.articleId)} channel={panel}
                              revisionNo={model.revisionNo} open close={() => setPanel(undefined)}/>}
    </>}
    {governance && governanceOpen &&
      <ArticleGovernancePanel target={target} subjectId={subjectId} revisionNo={model.revisionNo}
                              editable={detail.editable} clean={clean && !model.draft}
                              onClose={() => setGovernanceOpen(false)} onOpenArticle={onOpenArticle}/>}
    {aiWriting && aiVisited &&
      <ArticleAiPanel governance={governance} automation={automation} automationAgent={automationAgent}
                      open={aiOpen} close={() => setAiOpen(false)} target={target}
                                               subjectId={subjectId} chatUserId={chatUserId} title={model.title}
                                               initialConversationId={aiConversationId} base={aiBase}
                                               instance={model.instance}
                                               clean={clean} editable={editable} capture={captureAiRange}
                      chapters={aiChapters}
                                               documentBytes={new TextEncoder().encode(JSON.stringify(model.json)).length}
                                               onAdopt={async (value, base) => {
                                                 if (value.destination === 'NEW_ARTICLE' || value.destination === 'EXISTING_ARTICLE') {
                                                   onOpenArticle?.(value.target.articleId);
                                                 } else if (value.destination !== 'PRIVATE_DRAFT' && !await writing.acceptAiAdoption(value, base)) {
                                                   setUiError('采纳已保存，编辑区有更新。请核对远端版本后再切换。');
                                                 }
                                               }}/>}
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
        {editorBody}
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
             setCheckpointName(undefined);
             await writing.checkpoint(checkpointName.trim());
             void showHistory();
           }}>
      <Input aria-label="修订名称" maxLength={255} value={checkpointName}
             onChange={event => setCheckpointName(event.target.value)}/>
    </Modal>
    <Modal open={!!media} title="插入链接" onCancel={() => setMedia(undefined)}
           okButtonProps={{disabled: !media?.url.trim() || !canWrite}}
           onOk={() => {
             if (!media || !editor || !canWrite) return;
             const value = media.url.trim();
             try {
               const url = new URL(value);
               if (url.protocol !== 'https:' || url.username || url.password) throw new Error();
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
             } catch {
               setUiError('请输入有效的 HTTPS 地址。');
             }
           }}>
      <Input aria-label="HTTPS 地址" maxLength={2048} value={media?.url}
             onChange={event => setMedia(current => current && {...current, url: event.target.value})}/>
    </Modal>
    </>}
    <Modal open={!!compare} title={compare?.title} width={900} onCancel={() => setCompare(undefined)}
           footer={compare?.revision && detail.editable ? <Button type="primary" disabled={!clean || !!model.draft}
                                                                  onClick={() => {
                                                                    const rev = compare.revision?.summary.revisionNo;
                                                                    if (!rev) return;
                                                                    confirm.confirm({
                                                                      title: '将历史内容恢复为新修订？',
                                                                      onOk: async () => {
                                                                        await writing.restore(rev);
                                                                        setCompare(undefined);
                                                                        void showHistory();
                                                                      }
                                                                    });
                                                                  }}>恢复为新修订</Button> : null}>
      <Segmented value={compareFormat} onChange={setCompareFormat}
                 options={[{label: '文字', value: 'text'}, {label: '正文结构', value: 'structure'}]}/>
      <div className="mt-3 grid max-h-[55vh] grid-cols-2 gap-3 overflow-auto">
        <div><Typography.Text strong>当前编辑内容 · {model.title || '未命名文章'}</Typography.Text>
          <pre className="whitespace-pre-wrap break-words">{comparisonText(model.json, compareFormat)}</pre>
        </div>
        <div><Typography.Text strong>对比版本 {compare?.revision?.summary.title}</Typography.Text>
          <pre
            className="whitespace-pre-wrap break-words">{compare ? comparisonText(compare.document, compareFormat) : ''}</pre>
        </div>
      </div>
    </Modal>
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
               onChange={event => setMetadata(value => value && {...value, cover: event.target.value || null})}/>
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
