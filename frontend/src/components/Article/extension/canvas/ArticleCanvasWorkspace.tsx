import {canvasModalScrollbars, canvasSelectScrollbars} from './canvasScrollbars';
import {articleRandomId} from '@/services/arte-article/browserCrypto';
import type {Editor} from '@tiptap/core';
import {Button, Input, message, Modal, Select, Space, Splitter} from 'antd';
import './articleCanvasWorkspace.css';
import {createContext, useEffect, useRef, useState} from 'react';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {
  type CanvasBranch,
  type CanvasCommit,
  type CanvasCommitRequest,
  type CanvasKind,
  type CanvasLocation,
  type CanvasPosition,
  commitCanvas,
  copyCanvas,
  type FixedCanvas,
  getCanvas,
  getCanvasReceipt,
  readCanvasAsset,
  readCanvasDraftAsset,
  readCanvasSource,
  saveCanvasPreview,
  syncCanvasDraft,
  validateCanvasSource,
} from '@/services/arte-article/canvas';
import type {ArticleTarget} from '@/services/arte-article/writing';
import {
  canvasEditorLease,
  type CanvasImport,
  canvasSource,
  type CanvasWork,
  canvasWorkKey,
  createCanvasRecovery,
  localCanvasWork,
  persistCanvasWork,
  readCanvasImport,
  removeCanvasWork,
  repairCanvasAsset,
  saveCanvasFile,
} from './articleCanvasRecovery';
import {
  ArticleNativeCanvas,
  canvasPng,
  drawioPages,
  emptyDiagram,
  emptyMindMap,
  type NativeCanvasHandle
} from './ArticleNativeCanvas';
import {canonicalWhiteboard, hydrateWhiteboard, parseWhiteboardSource, uploadWhiteboard} from './whiteboardSource';
import {emptyWhiteboard, whiteboardDraft, whiteboardPrototypeKey} from './whiteboardPrototype';
import {ArticleCanvasAiPanel} from './ArticleCanvasAiPanel';
import type {CanvasAiAdoption} from '@/services/arte-article/canvasAi';

export interface CanvasRender {
  fixed: FixedCanvas;
  kind: CanvasKind;
  source: string;
  cover: number;
  pages: number[];
}

export interface CanvasClipboard {
  location: CanvasLocation;
  title: string;
}

export const CANVAS_CLIPBOARD = 'application/x-arte-article-canvas';
const canvasTextPrefix = 'arte-article-canvas:';
type CanvasWorkOrigin = 'ARTICLE' | 'DRAFT';
type CanvasDraftChoice = { value: string; label: string; local?: CanvasWork; remoteId?: string };

export function writeCanvasClipboard(data: DataTransfer, value: CanvasClipboard) {
  const raw = JSON.stringify(value);
  data.setData(CANVAS_CLIPBOARD, raw);
  data.setData('text/plain', canvasTextPrefix + raw);
}

export function readCanvasClipboard(data: DataTransfer | null): CanvasClipboard | undefined {
  const text = data?.getData?.('text/plain') || '';
  const raw = data?.getData?.(CANVAS_CLIPBOARD) || (text.startsWith(canvasTextPrefix) ? text.slice(canvasTextPrefix.length) : '');
  if (!raw || raw.length > 4096) return undefined;
  try {
    const copy = JSON.parse(raw) as CanvasClipboard;
    const value = copy.location;
    if (typeof copy.title !== 'string' || !value || !value.nodeId || !value.articleId || !value.scope?.tenantId
      || !value.scope.workspaceId || !['FORMAL', 'DRAFT'].includes(value.branch?.kind)
      || !Number.isSafeInteger(value.branch.revisionNo)) return undefined;
    return copy;
  } catch {
    return undefined;
  }
}

export const ArticleCanvasWorkspaceContext = createContext<{
  enabled: boolean;
  editable: boolean;
  location: CanvasLocation;
  open: (nodeId: string) => void;
  retry: (fixed: FixedCanvas, page: number) => void;
  copy: (source: CanvasClipboard) => void;
} | null>(null);

interface Props {
  editor: Editor | null;
  enabled: boolean;
  aiEnabled?: boolean;
  editable: boolean;
  subjectId: string;
  target: ArticleTarget;
  branch: CanvasBranch;
  articleVersion: number;
  reserve: () => (() => void) | undefined;
  applied: (receipt: CanvasCommit, position: CanvasPosition) => Promise<boolean>;
}

let copiedCanvas: { credential: string | null; source: CanvasClipboard } | undefined;

function errorText(error: unknown) {
  return error instanceof Error ? error.message : '画布操作未完成。';
}

export function branchFromCanvas(receipt: CanvasCommit): CanvasBranch {
  return receipt.draftId ? {kind: 'DRAFT', revisionNo: receipt.draftRevision!, draftId: receipt.draftId}
    : {kind: 'FORMAL', revisionNo: receipt.revisionNo};
}

export function useArticleCanvasWorkspace(props: Props) {
  const [messageApi, messageContext] = message.useMessage();
  const [work, setWork] = useState<CanvasWork>();
  const [workOrigin, setWorkOrigin] = useState<CanvasWorkOrigin>('DRAFT');
  const [renders, setRenders] = useState<CanvasRender[]>([]);
  const [library, setLibrary] = useState<{
    local: CanvasWork[];
    remote: Awaited<ReturnType<typeof getCanvas>>['drafts'];
  }>();
  const [repair, setRepair] = useState<{ imported: CanvasImport; original?: CanvasPosition }>();
  const [compare, setCompare] = useState<{ imported: CanvasImport; original?: CanvasPosition; current?: string }>();
  const [error, setError] = useState('');
  useEffect(() => {
    if (error) void messageApi.error({key: 'canvas-workspace-error', content: error, duration: 6});
  }, [error, messageApi]);
  const current = useRef(props);
  current.current = props;
  const alive = useRef(true);
  const credential = useRef(currentAiCredential());
  useEffect(() => {
    alive.current = true;
    return () => {
      alive.current = false;
    };
  }, []);
  const active = () => alive.current && currentAiCredential() === credential.current;
  const location = {...props.target, branch: props.branch};
  const status = (failure: unknown) => {
    if (active()) setError(errorText(failure));
  };
  const inProgress = useRef(false);
  const addRender = (job: CanvasRender) => setRenders(queue => queue.some(item =>
    item.fixed.canvasVersionId === job.fixed.canvasVersionId && item.pages.includes(job.cover)) ? queue : [...queue, job]);

  const preparePosition = async (): Promise<CanvasPosition> => {
    const editor = current.current.editor;
    if (!editor) throw new Error('文章编辑器尚未就绪。');
    const {$from} = editor.state.selection;
    // Anchor to a top-level block so the canvas is inserted at a valid block boundary.
    const anchor = $from.depth >= 1 ? $from.node(1) : $from.nodeBefore ?? $from.nodeAfter;
    const id = anchor?.attrs.nodeId;
    if (editor.state.doc.childCount === 1 && editor.state.doc.firstChild?.type.name === 'paragraph'
      && !editor.state.doc.firstChild.textContent) return {kind: 'INSERT_EMPTY'};
    if (typeof id !== 'string') throw new Error('请先保存插入位置所在的正文段落。');
    const at = await getCanvas({...current.current.target, branch: current.current.branch, nodeId: id});
    if (!at.targetNode) throw new Error('请先保存插入位置所在的正文段落。');
    if (at.targetNode.kind === 'REPLACE') return {
      kind: 'INSERT_AFTER',
      anchorNodeId: id,
      anchorDigest: at.targetNode.nodeDigest
    };
    return at.targetNode;
  };

  function newWork(type: CanvasKind, position: CanvasPosition, source?: string, title?: string, coverPage = 1,
                   branch = current.current.branch, instance: string = articleRandomId()): CanvasWork {
    const target = current.current.target;
    return {
      ...target,
      branch,
      position,
      editorInstance: instance,
      key: canvasWorkKey(props.subjectId, target, branch, instance),
      canvasType: type,
      source: source ?? (type === 'drawio' ? emptyDiagram : type === 'whiteboard' ? canonicalWhiteboard(emptyWhiteboard()) : emptyMindMap),
      title: title || (type === 'drawio' ? '流程图' : type === 'whiteboard' ? '手绘白板' : '思维导图'),
      coverPage,
      updatedAt: Date.now()
    };
  }

  async function launch(load: () => Promise<CanvasWork | undefined>, origin: CanvasWorkOrigin = 'DRAFT') {
    if (!current.current.editable || !active() || inProgress.current) return;
    inProgress.current = true;
    setError('');
    try {
      const value = await load();
      if (active() && value) {
        setWorkOrigin(origin);
        setWork(value);
      }
    } catch (failure) {
      status(failure);
    } finally {
      inProgress.current = false;
    }
  }

  const loadArticleVersion = async (nodeId: string): Promise<CanvasWork> => {
    const detail = await getCanvas({...location, nodeId});
    if (!detail.editable || detail.targetNode?.kind !== 'REPLACE') throw new Error('当前画布不可编辑。');
    const source = detail.version
      ? await readCanvasSource({...location, nodeId, ...detail.version})
      : detail.source?.source;
    const type = detail.version?.canvasType ?? detail.source?.canvasType;
    if (!type || !source) throw new Error('原画布源文件不可用。可以从恢复副本导入。');
    const live = newWork(type, detail.targetNode, source, detail.version?.title ?? detail.source?.title, detail.version?.coverPage ?? 1);
    if (type === 'whiteboard' && detail.version) {
      live.whiteboardFiles = (await hydrateWhiteboard(source, {}, asset => readCanvasAsset({
        ...location,
        nodeId, ...detail.version!
      }, asset.fileId))).files;
    }
    return live;
  };
  const open = (nodeId: string) => void launch(() => loadArticleVersion(nodeId), 'ARTICLE');

  const openNew = (kind: CanvasKind, ai = false) => void launch(async () => {
    const work = newWork(kind, await preparePosition());
    work.openAi = ai;
    if (kind === 'whiteboard') {
      const migrationKey = whiteboardPrototypeKey(props.subjectId, props.target.scope.tenantId,
        props.target.scope.workspaceId, props.target.articleId, props.branch.draftId);
      const local = await whiteboardDraft(migrationKey).catch(() => undefined);
      if (local?.document.elements.length) {
        work.source = await uploadWhiteboard(work.scope, local.document);
        work.whiteboardFiles = local.document.files;
        work.whiteboardView = local.view;
        work.prototypeMigrationKey = migrationKey;
        void messageApi.info('已取回原型的本机草稿，保存并返回文章后才会显示在正文中。');
      }
    }
    return work;
  });

  const openDrafts = async () => {
    if (!props.editable) return;
    try {
      const [local, remote] = await Promise.all([
        localCanvasWork(props.subjectId, props.target, props.branch).catch(() => []),
        navigator.onLine ? getCanvas(location) : Promise.resolve(undefined),
      ]);
      if (active()) setLibrary({
        local, remote: (remote?.drafts ?? []).filter(draft =>
          !local.some(item => item.receipt?.canvasDraftId === draft.receipt.canvasDraftId))
      });
    } catch (failure) {
      status(failure);
    }
  };

  const loadRemoteDraft = async (id: string): Promise<CanvasWork> => {
    const detail = await getCanvas({...location, canvasDraftId: id});
    if (!detail.editable || !detail.source || !detail.draft || !detail.targetNode || !detail.draftEditorInstance) {
      throw new Error('画布草稿不可读取。');
    }
    const saved = newWork(detail.source.canvasType, detail.targetNode, detail.source.source, detail.source.title, detail.source.coverPage,
      {...props.branch, revisionNo: detail.draft.baseRevision}, detail.draftEditorInstance);
    return {...saved, receipt: detail.draft.receipt};
  };
  const openRemote = (id: string) => void launch(() => loadRemoteDraft(id));

  const importFile = async (file: File, original?: CanvasPosition) => {
    try {
      const imported = await readCanvasImport(file);
      if (!active()) return;
      if (imported.missing.length) setRepair({imported, original});
      else importCanvas(imported, original);
    } catch (failure) {
      status(failure);
    }
  };

  const importCanvas = (imported: CanvasImport, original?: CanvasPosition, insert = false) => void launch(async () => {
    const origin = imported.origin;
    let position = original;
    if (!insert && origin?.targetNode?.kind === 'REPLACE' && origin?.branch?.draftId === props.branch.draftId
      && origin.articleId === props.target.articleId && origin.scope?.tenantId === props.target.scope.tenantId
      && origin.scope?.workspaceId === props.target.scope.workspaceId) {
      const originNode = origin.targetNode;
      const head = await getCanvas({...location, nodeId: originNode.nodeId}).catch(failure => {
        if (failure instanceof AiApiError && ['CANVAS_TARGET_MISSING', 'NOT_FOUND'].includes(failure.code ?? '')) return undefined;
        throw failure;
      });
      if (head?.targetNode?.kind === 'REPLACE' && head.targetNode.nodeDigest === originNode.nodeDigest) {
        const existing = await localCanvasWork(props.subjectId, props.target, props.branch).catch(() => []);
        if (existing.some(draft => draft.position.kind === 'REPLACE' && draft.position.nodeId === originNode.nodeId)
          && !window.confirm('原画布已有一份未提交草稿。是否打开独立的恢复草稿？')) throw new Error('已保留原草稿。');
        position = head.targetNode;
      } else {
        const source = head?.version ? await readCanvasSource({
          ...location,
          nodeId: originNode.nodeId, ...head.version
        }) : head?.source?.source;
        setCompare({imported, original, current: source});
        return undefined;
      }
    }
    const work = newWork(imported.canvasType, (insert ? undefined : position) ?? await preparePosition(),
      imported.source, imported.title, imported.coverPage);
    work.viewPage = imported.viewPage;
    work.viewZoom = imported.viewZoom;
    if (work.canvasType === 'whiteboard') {
      const native = {
        ...parseWhiteboardSource(work.source).scene, type: 'excalidraw' as const, version: 2 as const,
        source: 'arte-article', files: imported.whiteboardFiles ?? {}
      };
      work.source = await uploadWhiteboard(work.scope, native);
      work.whiteboardFiles = native.files;
      work.whiteboardView = imported.whiteboardView;
    }
    // Parse and validate imported data on the server before it enters an embedded editor.
    const data = await canvasSource(work);
    work.receipt = (await syncCanvasDraft({
      ...props.target, branch: work.branch, targetNode: work.position,
      editorInstance: work.editorInstance, canvasDraftVersion: 0, data
    }, articleRandomId())).value;
    if (work.receipt?.canonicalSource) work.source = work.receipt.canonicalSource;
    return work;
  });

  const retry = async (fixed: FixedCanvas, page: number) => {
    if (!current.current.editable) return;
    try {
      const detail = await getCanvas(fixed);
      if (!detail.version) throw new Error('预览版本不可用。');
      const source = await readCanvasSource(fixed);
      if (active()) addRender({fixed, kind: detail.version.canvasType, source, cover: page, pages: [page]});
    } catch (failure) {
      status(failure);
    }
  };

  const copy = (source: CanvasClipboard) => {
    copiedCanvas = {source, credential: currentAiCredential()};
    setError('');
    void navigator.clipboard?.writeText(canvasTextPrefix + JSON.stringify(source)).catch(() => undefined);
  };

  const paste = async (clip?: CanvasClipboard) => {
    if (!current.current.editable || !active()) return;
    const clipboard = copiedCanvas?.credential === currentAiCredential() ? copiedCanvas?.source : undefined;
    const source = (clip ?? clipboard)?.location;
    if (!source) {
      setError('请先复制一张画布。');
      return;
    }
    if (source.scope.tenantId !== props.target.scope.tenantId || source.scope.workspaceId !== props.target.scope.workspaceId) {
      setError('第一批画布复制仅支持同一工作空间。可下载源文件后导入有权限的文章。');
      return;
    }
    let release: (() => void) | undefined;
    try {
      const position = await preparePosition();
      release = current.current.reserve();
      if (!release) throw new Error('正文正在保存，请稍后重试。');
      const detail = await getCanvas(source);
      if (!detail.version) throw new Error('来源画布版本不可用。');
      const xml = await readCanvasSource({...source, ...detail.version});
      if (!active() || !current.current.editable) return;
      const result = (await copyCanvas(source, {...location, targetNode: position}, articleRandomId())).value;
      await accept(result, position, xml);
    } catch (failure) {
      status(failure);
    } finally {
      release?.();
    }
  };

  async function accept(receipt: CanvasCommit, position: CanvasPosition, source: string) {
    if (!active()) return;
    try {
      const applied = await current.current.applied(receipt, position);
      if (!active()) return;
      if (!applied) {
        setError('画布已保存。请核对正文版本，未解决的正文修改仍保留在本地。');
      } else {
        void messageApi.success(receipt.draftId ? '画布已保存到文章草稿' : '画布已保存到文章');
        requestAnimationFrame(() => {
          const editor = current.current.editor;
          if (!active() || !editor || editor.isDestroyed) return;
          editor.state.doc.descendants((node, offset) => {
            if (node.attrs.nodeId === receipt.nodeId) {
              const element = editor.view.nodeDOM(offset);
              if (element instanceof HTMLElement) element.scrollIntoView({block: 'nearest'});
              return false;
            }
            return true;
          });
        });
      }
    } catch {
      if (active()) setError('画布已保存。正文尚未刷新，请重新打开文章核对。');
    }
    if (!receipt.unchanged && active()) {
      const version = receipt.version;
      addRender({
        fixed: {...props.target, nodeId: receipt.nodeId, branch: branchFromCanvas(receipt), ...version},
        kind: version.canvasType, source, cover: version.coverPage, pages: version.pages.map((_, i) => i + 1),
      });
    }
  }

  const importInput = useRef<HTMLInputElement>(null);
  return {
    context: {enabled: props.enabled, editable: props.editable, location, open, retry, copy},
    openNew, openDrafts, importSource: () => importInput.current?.click(), paste,
    ui: <>
      {messageContext}
      <input type="file" hidden ref={importInput} accept=".drawio,.json,.excalidraw,.zip" onChange={event => {
        const file = event.currentTarget.files?.[0];
        if (file) importFile(file);
        event.currentTarget.value = '';
      }}/>
      {library && <Modal classNames={canvasModalScrollbars} open title="画布草稿" footer={null}
                         onCancel={() => setLibrary(undefined)}>
        {!library.local.length && !library.remote.length && <p>此文章暂无画布草稿。</p>}
        <Space orientation="vertical">
          {library.local.map(draft => <Button key={draft.key} onClick={() => {
            setLibrary(undefined);
            setWorkOrigin('DRAFT');
            setWork(draft);
          }}>
            恢复 {draft.title} · {new Date(draft.updatedAt).toLocaleString()}
          </Button>)}
          {library.remote.map(draft => <Button key={draft.receipt.canvasDraftId} onClick={() => {
            setLibrary(undefined);
            openRemote(draft.receipt.canvasDraftId);
          }}>恢复 {draft.title} · 已同步</Button>)}
        </Space>
      </Modal>}
      {repair &&
        <Modal classNames={canvasModalScrollbars} open title="恢复包缺少素材" onCancel={() => setRepair(undefined)}
                        okText="恢复到草稿" okButtonProps={{disabled: repair.imported.missing.length > 0}}
                        onOk={() => {
                          importCanvas(repair.imported, repair.original);
                          setRepair(undefined);
                        }}>
        {repair.imported.missing.map(asset => <label key={asset.ref} className="block py-2">
          补选 {asset.name}<input type="file" accept={asset.mediaType} onChange={event => {
          const file = event.currentTarget.files?.[0];
          if (file) void repairCanvasAsset(repair.imported, asset, file)
            .then(imported => {
              if (active()) setRepair({imported, original: repair.original});
            }).catch(status);
        }}/>
        </label>)}
      </Modal>}
      {compare && <Modal classNames={canvasModalScrollbars} open title="原画布已变化" width={900}
                         onCancel={() => setCompare(undefined)}
                         okText="作为新画布恢复" cancelText="保留恢复包" onOk={() => {
        importCanvas(compare.imported, compare.original, true);
        setCompare(undefined);
      }}>
        <div className="grid grid-cols-2 gap-3">
          <div><h3>文章当前版本</h3>
            <pre className="tiny-scrollbar max-h-64 overflow-auto whitespace-pre-wrap">
            {compare.current ?? '原画布已删除。'}</pre>
          </div>
          <div><h3>恢复包中的草稿</h3>
            <pre className="tiny-scrollbar max-h-64 overflow-auto whitespace-pre-wrap">{compare.imported.source}</pre>
          </div>
        </div>
      </Modal>}
      {work &&
        <CanvasWorkspace key={work.key} work={work} origin={workOrigin}
                         loadArticleVersion={loadArticleVersion} loadRemoteDraft={loadRemoteDraft}
                         replaceWork={(next, origin) => {
                           if (active()) {
                             setWorkOrigin(origin);
                             setWork(next);
                           }
                         }} articleVersion={props.articleVersion} editable={props.editable}
                         subjectId={props.subjectId}
                         aiEnabled={!!props.aiEnabled} newPosition={preparePosition}
                         applyNew={async (value, position) => {
                           const next = newWork(work.canvasType, position, value.source, work.title, 1, work.branch, value.editorInstance);
                           next.receipt = {
                             canvasDraftId: value.canvasDraftId, canvasDraftVersion: value.canvasDraftVersion,
                             sourceDigest: value.sourceDigest, updatedAt: new Date().toISOString()
                           };
                           next.ai = {adoption: value};
                           next.openAi = true;
                           await persistCanvasWork(next);
                           if (active()) {
                             setWorkOrigin('DRAFT');
                             setWork(next);
                           }
                         }}
                         close={() => setWork(undefined)} reserve={props.reserve} accept={accept}
                         reposition={old => launch(async () => newWork(old.canvasType, await preparePosition(),
                           old.source, old.title, old.coverPage))}
                         importFile={file => importFile(file, work.position)}/>}
      {renders[0] && <RenderCanvases key={renders[0].fixed.canvasVersionId + ':' + renders[0].cover}
                                     job={renders[0]} done={() => setRenders(queue => queue.slice(1))}/>}
    </>,
  };
}

function CanvasWorkspace({
                           work: initial,
                           origin, loadArticleVersion, loadRemoteDraft, replaceWork,
                           editable,
                           articleVersion,
                           close,
                           reserve,
                           accept,
                           importFile,
                           reposition,
                           aiEnabled,
                           newPosition,
                           applyNew,
                           subjectId
                         }: {
  work: CanvasWork; origin: CanvasWorkOrigin; editable: boolean; articleVersion: number; close: () => void;
  loadArticleVersion: (nodeId: string) => Promise<CanvasWork>;
  loadRemoteDraft: (id: string) => Promise<CanvasWork>;
  replaceWork: (work: CanvasWork, origin: CanvasWorkOrigin) => void;
  subjectId: string;
  aiEnabled: boolean; newPosition: () => Promise<CanvasPosition>;
  applyNew: (value: CanvasAiAdoption, position: CanvasPosition) => Promise<void>;
  reserve: Props['reserve']; accept: (value: CanvasCommit, target: CanvasPosition, source: string) => Promise<void>;
  importFile: (file: File) => void;
  reposition: (old: CanvasWork) => Promise<void>;
}) {
  const native = useRef<NativeCanvasHandle>(null);
  const fileInput = useRef<HTMLInputElement>(null);
  const latest = useRef(initial);
  const [messageApi, messageContext] = message.useMessage();
  const [source, setSource] = useState(initial.source);
  const [editorView, setEditorView] = useState({page: initial.viewPage, zoom: initial.viewZoom});
  const [mount, setMount] = useState(0);
  const [title, setTitle] = useState(initial.title);
  const [error, setError] = useState('');
  useEffect(() => {
    if (error && !leaving.current) void messageApi.error({key: 'canvas-workspace-error', content: error, duration: 6});
  }, [error, messageApi]);
  const [closing, setClosing] = useState(false);
  const [exiting, setExiting] = useState(false);
  const [saving, setSaving] = useState(false);
  const [saveAsNew, setSaveAsNew] = useState(false);
  const [syncing, setSyncing] = useState(false);
  const splitCanvas = initial.canvasType === 'mindmap' || initial.canvasType === 'drawio';
  const [editorPercent, setEditorPercent] = useState(80);
  const [aiOpen, setAiOpen] = useState(splitCanvas && aiEnabled || !!initial.openAi || !!initial.ai?.pending);
  const [aiStarted, setAiStarted] = useState(splitCanvas && aiEnabled || !!initial.openAi || !!initial.ai);
  const [aiFrozen, setAiFrozen] = useState(initial.ai?.pending?.kind === 'adopt' || initial.ai?.pending?.kind === 'undo');
  const [paste, setPaste] = useState<string>();
  const [draftChoices, setDraftChoices] = useState<CanvasDraftChoice[]>([]);
  const [draftsLoading, setDraftsLoading] = useState(false);
  const [switchingDraft, setSwitchingDraft] = useState(false);
  const draftRead = useRef(0);
  const [coverPage, setCoverPage] = useState(initial.coverPage);
  const [pages, setPages] = useState(() => initial.canvasType === 'drawio' ? drawioPages(initial.source) : []);
  const [modal, modalContext] = Modal.useModal();
  const touched = useRef(false);
  const busy = useRef(false);
  const leaving = useRef(false);
  const localWrites = useRef(new Set<Promise<unknown>>());
  const timer = useRef<number | undefined>(undefined);
  const localTimer = useRef<number | undefined>(undefined);
  const writing = useRef<Promise<unknown> | undefined>(undefined);
  const resume = useRef<() => void>(() => undefined);
  const actor = useRef(currentAiCredential());
  const leaseOwner = useRef(articleRandomId());
  const leased = useRef(false);
  const [leaseReady, setLeaseReady] = useState(false);
  const canUse = () => !leaving.current && editable && leased.current && currentAiCredential() === actor.current;
  const renewLease = async () => {
    const granted = await canvasEditorLease(initial.key, leaseOwner.current);
    leased.current = granted;
    setLeaseReady(granted);
    if (!granted || currentAiCredential() !== actor.current) throw new Error('此草稿正在其他标签页编辑，请回到原标签页或打开独立草稿。');
  };
  const persistWork = async (work: CanvasWork) => {
    if (leaving.current) throw new Error('已退出当前画布。');
    await renewLease();
    if (leaving.current) throw new Error('已退出当前画布。');
    const write = persistCanvasWork(work);
    localWrites.current.add(write);
    try {
      await write;
      if (leaving.current) throw new Error('已退出当前画布。');
    } finally {
      localWrites.current.delete(write);
    }
  };

  useEffect(() => {
    let active = true;
    const renew = () => canvasEditorLease(initial.key, leaseOwner.current).then(value => {
      if (active) {
        leased.current = value;
        setLeaseReady(value);
        if (!value) setError('此草稿正在其他标签页编辑，请回到原标签页或打开独立草稿。');
      }
    }).catch(failure => {
      if (active) {
        leased.current = false;
        setLeaseReady(false);
        setError(errorText(failure));
      }
    });
    void renew();
    const heartbeat = window.setInterval(() => void renew(), 10000);
    return () => {
      active = false;
      leased.current = false;
      window.clearInterval(heartbeat);
      void canvasEditorLease(initial.key, leaseOwner.current, true).catch(() => undefined);
    };
  }, []);

  const persist = async (work: CanvasWork) => {
    await persistWork(work);
  };

  const sync = async (work: CanvasWork): Promise<CanvasWork> => {
    if (leaving.current) return work;
    await renewLease();
    if (leaving.current) return work;
    if (!canUse()) throw new Error('权限已变化，请重新打开文章。');
    if (!navigator.onLine) throw new Error('当前处于离线状态，请下载恢复副本。');
    let pending = work.pendingSync;
    if (!pending) {
      const data = await canvasSource(work);
      if (leaving.current) return work;
      pending = {
        key: articleRandomId(), request: {
          scope: work.scope, articleId: work.articleId, branch: work.branch,
          targetNode: work.position, editorInstance: work.editorInstance, canvasDraftId: work.receipt?.canvasDraftId,
          canvasDraftVersion: work.receipt?.canvasDraftVersion ?? 0, data
        }
      };
      latest.current = {...latest.current, pendingSync: pending};
      await persistWork(latest.current);
    }
    let receipt;
    try {
      if (leaving.current) return work;
      receipt = (await syncCanvasDraft(pending.request, pending.key)).value;
    } catch (failure) {
      if (leaving.current) return work;
      if (failure instanceof AiApiError && failure.httpStatus > 0 && failure.httpStatus < 500 && failure.httpStatus !== 429) {
        latest.current = {...latest.current, pendingSync: undefined};
        await persistWork(latest.current);
      }
      throw failure;
    }
    if (leaving.current) return work;
    latest.current = {
      ...latest.current, receipt, pendingSync: undefined,
      ...(receipt.canonicalSource && latest.current.source === pending.request.data.source ? {source: receipt.canonicalSource} : {})
    };
    await persistWork(latest.current);
    if (pending.request.data.source !== work.source || pending.request.data.title !== work.title
      || pending.request.data.coverPage !== work.coverPage) return sync(latest.current);
    return latest.current;
  };

  function syncInBackground(manual = false) {
    if (!canUse() || busy.current || aiFrozen || latest.current.ai?.pending || latest.current.pending || writing.current) return;
    if (!navigator.onLine && !manual) return;
    if (manual) setError('');
    setSyncing(true);
    writing.current = sync(latest.current).catch(failure => {
      if (!leaving.current) setError(errorText(failure));
    })
      .finally(() => {
        setSyncing(false);
        writing.current = undefined;
      });
  }

  function scheduleSync() {
    if (leaving.current) return;
    window.clearTimeout(timer.current);
    timer.current = window.setTimeout(() => {
      if (writing.current && !busy.current) scheduleSync();
      else syncInBackground();
    }, 2500);
  }

  function changed(update: Partial<CanvasWork>) {
    if (!canUse() || aiFrozen || latest.current.pending) return;
    const before = latest.current;
    if (Object.entries(update).every(([key, value]) => before[key as keyof CanvasWork] === value)) return;
    const next = {...before, ...update, updatedAt: Date.now()};
    latest.current = next;
    touched.current = true;
    if (update.source && next.canvasType === 'drawio') {
      const sheets = drawioPages(update.source);
      setPages(sheets);
      if (next.coverPage > Math.max(1, sheets.length)) {
        next.coverPage = 1;
        setCoverPage(1);
      }
    }
    if (localTimer.current === undefined) {
      localTimer.current = window.setTimeout(() => {
        localTimer.current = undefined;
        if (!canUse() || busy.current || latest.current.pending) return;
        void persist(latest.current).catch(() => setError('本地草稿保存失败，请下载恢复副本。'));
      }, 240);
    }
    scheduleSync();
  }

  useEffect(() => {
    const unload = (event: BeforeUnloadEvent) => {
      if (touched.current || latest.current.pending) event.preventDefault();
    };
    window.addEventListener('beforeunload', unload);
    const online = () => resume.current();
    window.addEventListener('online', online);
    return () => {
      window.removeEventListener('beforeunload', unload);
      window.removeEventListener('online', online);
      window.clearTimeout(timer.current);
      window.clearTimeout(localTimer.current);
    };
  }, []);

  const snapshot = async () => {
    if (!canUse() || !native.current) throw new Error('当前画布不可编辑。');
    const value = await native.current.snapshot();
    changed({source: value});
    return latest.current;
  };

  const download = async (packaged: boolean, cached = false) => {
    try {
      if (currentAiCredential() !== actor.current) throw new Error('账号已变化，请重新打开文章。');
      const useCache = cached || !leased.current;
      if (!useCache && initial.canvasType === 'whiteboard' && native.current?.whiteboardDraft) {
        const document = await native.current.whiteboardDraft();
        latest.current = {...latest.current, whiteboardNative: document, whiteboardFiles: document.files};
      }
      const work = useCache || initial.canvasType === 'whiteboard' ? latest.current : await snapshot();
      if (packaged) {
        saveCanvasFile(await createCanvasRecovery(work), `${work.title}.arte-canvas.zip`);
      } else {
        const contents = work.canvasType === 'whiteboard' && work.whiteboardNative
          ? JSON.stringify(work.whiteboardNative) : work.canvasType === 'whiteboard'
            ? JSON.stringify(await hydrateWhiteboard(work.source, work.whiteboardFiles ?? {}, asset => readCanvasDraftAsset({
              ...work, branch: work.branch, canvasDraftId: work.receipt?.canvasDraftId,
            }, asset.fileId))) : work.source;
        saveCanvasFile(new Blob([contents]), work.title + (work.canvasType === 'drawio' ? '.drawio' : work.canvasType === 'whiteboard' ? '.excalidraw' : '.json'));
      }
    } catch (failure) {
      setError(errorText(failure));
      if (!cached && canUse()) modal.confirm({
        title: '使用已缓存的画布副本？', content: '副本可能缺少编辑器中尚未采集的修改。',
        okText: '下载已缓存副本', cancelText: '继续编辑', onOk: () => download(packaged, true)
      });
    }
  };

  const save = async () => {
    if (busy.current || latest.current.ai?.pending) return;
    busy.current = true;
    setSaving(true);
    setError('');
    setSaveAsNew(false);
    let release: (() => void) | undefined;
    try {
      if (!canUse()) throw new Error('权限已变化。');
      release = reserve();
      if (!release) throw new Error('正文正在完成其他写入，请稍后重试。');
      window.clearTimeout(timer.current);
      await writing.current;
      let work = latest.current;
      let pending = work.pending;
      let result: CanvasCommit | undefined;
      if (pending) {
        result = (await getCanvasReceipt(work.scope, pending.key).catch(failure => {
          if (failure instanceof AiApiError && failure.httpStatus === 404) return undefined;
          throw failure;
        }))?.value;
      } else {
        work = await snapshot();
        if (!touched.current && initial.position.kind === 'REPLACE' && initial.position.canvasId && !initial.receipt) {
          close();
          return;
        }
        work = await sync(work);
        const request: CanvasCommitRequest = {
          scope: work.scope, articleId: work.articleId, branch: work.branch, targetNode: work.position,
          canvasDraftId: work.receipt!.canvasDraftId, canvasDraftVersion: work.receipt!.canvasDraftVersion,
          ...(work.branch.draftId ? {expectedDraftRevision: work.branch.revisionNo} : {expectedArticleVersion: articleVersion}),
        };
        pending = {key: articleRandomId(), request};
        latest.current = {...work, pending};
        await persistWork(latest.current);
      }
      if (!result) result = (await commitCanvas(pending.request, pending.key)).value;
      if (currentAiCredential() !== actor.current) return;
      await accept(result, pending.request.targetNode, work.source);
      if (work.prototypeMigrationKey) await whiteboardDraft(work.prototypeMigrationKey, {
        document: emptyWhiteboard(), view: {zoom: 1, panX: 0, panY: 0}, savedAt: Date.now()
      }).catch(() => undefined);
      await removeCanvasWork(work.key).catch(() => undefined);
      close();
    } catch (failure) {
      if (latest.current.pending && failure instanceof AiApiError && failure.httpStatus > 0
        && failure.httpStatus < 500 && failure.httpStatus !== 429) {
        latest.current = {...latest.current, pending: undefined};
        await persistWork(latest.current).catch(() => undefined);
      }
      setError(latest.current.pending ? '正在确认是否已保存。请重新点击保存以核对原操作。' : errorText(failure));
      if (!latest.current.pending && failure instanceof AiApiError
        && ['CANVAS_CONFLICT', 'CANVAS_TARGET_MISSING', 'DRAFT_CONFLICT'].includes(failure.code ?? '')) setSaveAsNew(true);
    } finally {
      release?.();
      busy.current = false;
      setSaving(false);
    }
  };

  const keep = async () => {
    try {
      if (!latest.current.pending) {
        if (initial.canvasType === 'whiteboard' && native.current?.whiteboardDraft) {
          const document = await native.current.whiteboardDraft();
          latest.current = {...latest.current, whiteboardNative: document, whiteboardFiles: document.files};
        } else await snapshot();
      }
      await persistWork(latest.current);
      close();
    } catch (failure) {
      setError(errorText(failure));
    }
  };

  const exitWithoutSaving = async () => {
    if (busy.current) return;
    busy.current = true;
    leaving.current = true;
    setExiting(true);
    window.clearTimeout(timer.current);
    window.clearTimeout(localTimer.current);
    localTimer.current = undefined;
    try {
      if (currentAiCredential() !== actor.current) throw new Error('账号已变化，请重新打开文章。');
      // 不清理由其他标签页持有的草稿；这里只关闭当前副本。
      if (leased.current) {
        await renewLease();
        // 仅等待已经开始的本机写入，不等待或撤销已发出的远程同步。
        await Promise.allSettled([...localWrites.current]);
        if (latest.current.prototypeMigrationKey) await whiteboardDraft(latest.current.prototypeMigrationKey, {
          document: emptyWhiteboard(), view: {zoom: 1, panX: 0, panY: 0}, savedAt: Date.now()
        });
        await removeCanvasWork(initial.key);
      }
      close();
    } catch (failure) {
      leaving.current = false;
      busy.current = false;
      setExiting(false);
      setError('未能清理本机草稿，当前画布仍保留。' + errorText(failure));
      if (canUse() && touched.current) scheduleSync();
    }
  };
  resume.current = () => {
    if (!canUse()) return;
    if (latest.current.pending) void save();
    else if (touched.current || latest.current.pendingSync) scheduleSync();
  };

  const refreshDraftChoices = async () => {
    const read = ++draftRead.current;
    setDraftsLoading(true);
    try {
      const position = initial.position;
      const [local, detail] = await Promise.all([
        localCanvasWork(subjectId, initial, initial.branch),
        navigator.onLine ? getCanvas({
          ...initial,
          nodeId: position.kind === 'REPLACE' ? position.nodeId : undefined
        }) : Promise.resolve(undefined),
      ]);
      const matches = (node: CanvasPosition, kind: CanvasKind) => kind === initial.canvasType && position.kind === 'REPLACE'
        && node.kind === 'REPLACE' && node.nodeId === position.nodeId;
      const own = local.filter(item => item.articleId === initial.articleId
        && item.scope.tenantId === initial.scope.tenantId && item.scope.workspaceId === initial.scope.workspaceId
        && item.branch.kind === initial.branch.kind && item.branch.draftId === initial.branch.draftId
        && matches(item.position, item.canvasType));
      const remote = (detail?.drafts ?? []).filter(item => matches(item.targetNode, item.canvasType)
        && !own.some(local => local.receipt?.canvasDraftId === item.receipt.canvasDraftId));
      if (read !== draftRead.current || currentAiCredential() !== actor.current) return;
      setDraftChoices([
        ...own.map(item => ({
          value: `local:${item.key}`,
          label: `${item.title} · ${new Date(item.updatedAt).toLocaleString()} · 本机`,
          local: item
        })),
        ...remote.map(item => ({
          value: `remote:${item.receipt.canvasDraftId}`,
          label: `${item.title} · ${new Date(item.receipt.updatedAt).toLocaleString()} · 已同步 v${item.receipt.canvasDraftVersion}`,
          remoteId: item.receipt.canvasDraftId
        })),
      ]);
    } catch (failure) {
      if (read === draftRead.current) setError('无法读取画布草稿：' + errorText(failure));
    } finally {
      if (read === draftRead.current) setDraftsLoading(false);
    }
  };
  useEffect(() => {
    void refreshDraftChoices();
    return () => {
      draftRead.current++;
    };
  }, []);

  const switchDraft = async (value: string) => {
    if (value === 'current' || busy.current || switchingDraft || !canUse()) return;
    if (aiFrozen || latest.current.pending || latest.current.ai?.pending) {
      setError('请先核对当前保存或 AI 操作，再切换草稿版本。');
      return;
    }
    const choice = draftChoices.find(item => item.value === value);
    if (choice?.local?.key === initial.key || choice?.remoteId && choice.remoteId === latest.current.receipt?.canvasDraftId) return;
    busy.current = true;
    setSwitchingDraft(true);
    setError('');
    window.clearTimeout(timer.current);
    window.clearTimeout(localTimer.current);
    localTimer.current = undefined;
    let replaced = false;
    try {
      await writing.current;
      await snapshot();
      await persistWork(latest.current);
      const next = value === 'article' && initial.position.kind === 'REPLACE'
        ? await loadArticleVersion(initial.position.nodeId)
        : choice?.local ? (await localCanvasWork(subjectId, initial, initial.branch)).find(item => item.key === choice.local!.key)
          : choice?.remoteId ? await loadRemoteDraft(choice.remoteId) : undefined;
      if (!next) throw new Error('所选草稿已不可用，请重新展开列表。');
      if (next.articleId !== initial.articleId || next.scope.tenantId !== initial.scope.tenantId
        || next.scope.workspaceId !== initial.scope.workspaceId || next.canvasType !== initial.canvasType
        || initial.position.kind === 'REPLACE' && (next.position.kind !== 'REPLACE' || next.position.nodeId !== initial.position.nodeId)) {
        throw new Error('所选草稿与当前画布不匹配，请重新展开列表。');
      }
      if (!canUse()) throw new Error('账号或编辑资格已变化，请重新打开文章。');
      // 加载失败时保留原工作区；切换前再次保留期间到达的 AI 回执。
      await persistWork(latest.current);
      replaceWork(next, value === 'article' ? 'ARTICLE' : 'DRAFT');
      replaced = true;
    } catch (failure) {
      setError('未切换草稿，当前编辑内容仍保留。' + errorText(failure));
    } finally {
      busy.current = false;
      setSwitchingDraft(false);
      if (!replaced && canUse() && touched.current) scheduleSync();
    }
  };

  const frozen = saving || exiting || switchingDraft || aiFrozen || !leaseReady || !!latest.current.pending || !editable;

  const aiVisible = aiEnabled && aiOpen;
  const editorPane = <div className={splitCanvas ? 'article-canvas-workspace-editor' : undefined}
                          style={{pointerEvents: frozen ? 'none' : undefined}} inert={frozen}>
      <ArticleNativeCanvas key={mount} ref={native} kind={initial.canvasType} source={source}
                           fillContainer={splitCanvas} scope={initial.scope} whiteboardFiles={initial.whiteboardFiles}
                           whiteboardView={initial.whiteboardView} whiteboardNative={initial.whiteboardNative}
                           whiteboardPreferenceKey={`arte-article-whiteboard-finger:${subjectId}`}
                           readAsset={asset => readCanvasDraftAsset({
                             ...latest.current,
                             canvasDraftId: latest.current.receipt?.canvasDraftId
                           }, asset.fileId)}
                           onWhiteboardCache={(files, view, native) => {
                             if (!canUse()) return;
                             latest.current = {
                               ...latest.current,
                               whiteboardFiles: files,
                               whiteboardView: view,
                               whiteboardNative: native
                             };
                             void persistWork(latest.current).catch(() => setError('本机草稿保存失败，请下载恢复副本。'));
                           }}
                           page={editorView.page} zoom={editorView.zoom} onChange={source => changed({source})}
                           onView={(page, zoom) => {
                             if (canUse() && !latest.current.pending) {
                               latest.current = {
                                 ...latest.current,
                                 viewPage: page,
                                 viewZoom: zoom ?? latest.current.viewZoom
                               };
                             }
                           }}/>
  </div>;
  const aiPane = aiEnabled && aiStarted && leaseReady && initial.canvasType !== 'whiteboard' &&
    <ArticleCanvasAiPanel embedded={splitCanvas} work={latest.current} open={aiOpen}
                            close={() => setAiOpen(false)} freeze={value => {
        setAiFrozen(value);
        window.clearTimeout(timer.current);
      }}
                            newPosition={newPosition} applyNew={applyNew}
                            persist={async ai => {
                              latest.current = {...latest.current, ai};
                              await persistWork(latest.current);
                            }}
                            getDraft={async () => {
                              window.clearTimeout(timer.current);
                              await writing.current;
                              await snapshot();
                              const work = latest.current;
                              const digest = (await canvasSource(work)).sourceDigest;
                              const synced = work.receipt?.sourceDigest === digest && !work.pendingSync ? work : await sync(work);
                              return {
                                work: synced, draft: {
                                  canvasDraftId: synced.receipt!.canvasDraftId,
                                  canvasDraftVersion: synced.receipt!.canvasDraftVersion,
                                  editorInstance: synced.editorInstance,
                                  sourceDigest: synced.receipt!.sourceDigest,
                                  targetNode: synced.position
                                }
                              };
                            }}
                            apply={async value => {
                              if (!canUse()) throw new Error('账号或权限已变化，请重新打开文章。');
                              const adoptedPages = initial.canvasType === 'drawio' ? drawioPages(value.source) : [];
                              const nextCover = Math.min(latest.current.coverPage, Math.max(1, adoptedPages.length));
                              latest.current = {
                                ...latest.current, source: value.source, pendingSync: undefined, coverPage: nextCover,
                                ...(initial.canvasType === 'drawio' ? {viewPage: 1, viewZoom: 1} : {}),
                                receipt: {
                                  canvasDraftId: value.canvasDraftId, canvasDraftVersion: value.canvasDraftVersion,
                                  sourceDigest: value.sourceDigest, updatedAt: new Date().toISOString()
                                }
                              };
                              await persistWork(latest.current);
                              touched.current = true;
                              if (initial.canvasType === 'drawio') {
                                setEditorView({page: 1, zoom: 1});
                                setPages(adoptedPages);
                                setCoverPage(nextCover);
                              }
                              setSource(value.source);
                              setMount(previous => previous + 1);
                            }}/>;

  const saveActions = <>
    <Button onClick={() => void download(false)}>下载当前源文件</Button>
    <Button onClick={() => void download(true)}>下载恢复副本</Button>
    <Button type="primary" loading={saving}
            disabled={!editable || !leaseReady || switchingDraft || !!latest.current.ai?.pending}
            onClick={() => void save()}>保存并返回文章</Button>
  </>;

  return <Modal classNames={canvasModalScrollbars} open
                width={splitCanvas || initial.canvasType === 'whiteboard' ? '100vw' : 1120}
                title={splitCanvas ? undefined : '编辑画布'}
                aria-label={splitCanvas ? `${initial.canvasType === 'drawio' ? 'Draw.io' : '思维导图'}编辑工作区` : undefined}
                transitionName={splitCanvas ? '' : undefined} maskTransitionName={splitCanvas ? '' : undefined}
                className={splitCanvas ? 'article-canvas-workspace-fullscreen' : undefined}
                style={splitCanvas || initial.canvasType === 'whiteboard' ? {
                  top: 0,
                  maxWidth: '100vw',
                  paddingBottom: 0, ...(splitCanvas ? {margin: 0} : {})
                } : undefined}
                styles={splitCanvas ? {
                  container: {height: '100dvh', display: 'flex', flexDirection: 'column', borderRadius: 0},
                  header: {flexShrink: 0},
                  body: {flex: 1, minHeight: 0, display: 'flex', flexDirection: 'column', overflow: 'hidden'},
                  footer: {flexShrink: 0}
                } : {body: {minHeight: 240}}}
                onCancel={() => {
                  if (busy.current) return;
                  if (!leaseReady && !touched.current) {
                    close();
                    return;
                  }
                  if (touched.current || latest.current.pending || latest.current.ai?.inputs?.instruction || initial.receipt) setClosing(true);
                  else close();
                }}
                closable={!saving} keyboard={!saving} mask={{closable: false}}
                footer={splitCanvas ? null : <Space>{saveActions}</Space>}>
    {modalContext}
    {messageContext}
    <Space wrap className="mb-2 article-canvas-workspace-toolbar"
           style={splitCanvas ? {flexShrink: 0, paddingInlineEnd: 40} : undefined}>
      <Input aria-label="画布标题" value={title} maxLength={200} disabled={frozen}
             onChange={event => {
               setTitle(event.target.value);
               changed({title: event.target.value});
             }}/>
      {pages.length > 1 &&
        <Select {...canvasSelectScrollbars} aria-label="正文封面页" value={coverPage} disabled={frozen}
                options={pages.map((page, i) => ({value: i + 1, label: page.title}))}
                onChange={value => {
                  setCoverPage(value);
                  changed({coverPage: value});
                }}/>}
      <Select {...canvasSelectScrollbars} aria-label="草稿版本" style={{width: 260, maxWidth: '100%'}}
              value={origin === 'ARTICLE' ? 'article' : 'current'} loading={draftsLoading || switchingDraft}
              disabled={frozen || !!latest.current.ai?.pending}
              options={[
                ...(initial.position.kind === 'REPLACE' ? [{value: 'article', label: '文章中的版本'}] : []),
                ...(origin === 'DRAFT' ? [{value: 'current', label: `当前草稿 · ${initial.title}`}] : []),
                ...draftChoices,
              ]} onOpenChange={open => {
        if (open) void refreshDraftChoices();
      }}
              onChange={value => void switchDraft(value)}/>
      <Button disabled={frozen} onClick={() => fileInput.current?.click()}>导入恢复副本</Button>
      <Button disabled={frozen} onClick={() => setPaste('')}>粘贴源内容</Button>
      {aiEnabled && initial.canvasType !== 'whiteboard' &&
        <Button disabled={saving || !!latest.current.pending} onClick={() => {
          setAiStarted(true);
          setAiOpen(previous => splitCanvas ? !previous : true);
        }}>{splitCanvas && aiOpen ? '收起 AI 绘图' : 'AI 绘图'}</Button>}
      {splitCanvas && saveActions}
      {error &&
        <Button disabled={frozen} loading={syncing} onClick={() => syncInBackground(true)}>重试同步草稿</Button>}
      {saveAsNew && <Button disabled={frozen} onClick={() => void (async () => {
        try {
          const saved = await snapshot();
          await persistWork(saved);
          await reposition(saved);
        } catch (failure) {
          setError(errorText(failure));
        }
      })()}>保留草稿并作为新画布打开</Button>}
      <input hidden ref={fileInput} type="file" accept=".drawio,.json,.excalidraw,.zip" onChange={event => {
        const file = event.currentTarget.files?.[0];
        if (file) importFile(file);
        event.currentTarget.value = '';
      }}/>
    </Space>
    <div className={splitCanvas ? 'article-canvas-workspace-split-host' : undefined}>
      {splitCanvas ? <Splitter className="article-canvas-workspace-splitter" destroyOnHidden={false}
                                onResize={sizes => {
                                  const total = sizes[0] + sizes[1];
                                  if (aiVisible && total > 0) setEditorPercent(sizes[0] / total * 100);
                                }}>
        <Splitter.Panel size={aiVisible ? `${editorPercent}%` : '100%'} min="30%" resizable={aiVisible}
                        style={{minWidth: 0, overflow: 'hidden'}}>
          {editorPane}
        </Splitter.Panel>
        <Splitter.Panel size={aiVisible ? `${100 - editorPercent}%` : 0} min={aiVisible ? '15%' : 0}
                        resizable={aiVisible} style={{minWidth: 0, overflow: 'hidden'}}>
          {aiPane}
        </Splitter.Panel>
      </Splitter> : <>{editorPane}{aiPane}</>}
    </div>
    {closing && <Modal classNames={canvasModalScrollbars} open width={640} title="保留当前画布修改？" closable={!exiting}
                       mask={{closable: !exiting}} keyboard={!exiting} onCancel={() => setClosing(false)}
                       footer={<Space wrap style={{width: '100%', justifyContent: 'flex-end'}}><Button
                         disabled={exiting} onClick={() => setClosing(false)}>继续编辑</Button>
                         <Button danger loading={exiting} onClick={() => void exitWithoutSaving()}>不保存并退出</Button>
                         {leaseReady ? <Button disabled={exiting} onClick={() => void keep()}>保留草稿并退出</Button>
                           : <Button disabled={exiting} onClick={() => void download(true, true)}>下载此副本</Button>}
                         <Button type="primary" disabled={exiting} onClick={() => {
                           setClosing(false);
                           void save();
                         }}>保存并返回文章</Button></Space>}>
      <p>不保存并退出会清理当前画布的本机暂存，保留已同步的远程草稿，不更新文章。保留草稿后，可从当前文章的「画布草稿」恢复。</p>
    </Modal>}
    {paste !== undefined &&
      <Modal classNames={canvasModalScrollbars} open title="粘贴源内容" onCancel={() => setPaste(undefined)}
             onOk={() => {
      void (async () => {
        try {
          const next = {...latest.current, source: paste, coverPage: 1};
          const data = await canvasSource(next);
          // Validation is performed before mounting untrusted data in the native editor.
          await validateCanvasSource({scope: next.scope, articleId: next.articleId, branch: next.branch, data});
          if (!canUse() || latest.current.pending) return;
          changed({
            source: paste, coverPage: 1,
            ...(initial.canvasType === 'drawio' ? {viewPage: 1, viewZoom: 1} : {})
          });
          if (initial.canvasType === 'drawio') setEditorView({page: 1, zoom: 1});
          setCoverPage(1);
          setSource(paste);
          setMount(value => value + 1);
          setPaste(undefined);
        } catch (failure) {
          setError(errorText(failure));
        }
      })();
             }} okText="应用到草稿"><Input.TextArea className="tiny-scrollbar" aria-label="画布源内容" rows={8}
                                                    value={paste}
                                           onChange={event => setPaste(event.target.value)}/></Modal>}
  </Modal>;
}

function RenderCanvases({job, done}: { job: CanvasRender; done: () => void }) {
  const native = useRef<NativeCanvasHandle>(null);
  const finish = useRef(done);
  finish.current = done;
  useEffect(() => {
    const controller = new AbortController();
    const pages = [...new Set([job.cover, ...job.pages])];

    async function renderPages() {
      for (const page of pages) {
        if (controller.signal.aborted) break;
        let svg: Blob | undefined;
        for (let i = 0; i < 12 && !controller.signal.aborted; i++) {
          try {
            svg = await native.current?.capture(job.source, page);
            if (svg) break;
          } catch { /* The native editor may still be loading. */
          }
          await new Promise(resolve => window.setTimeout(resolve, 500));
        }
        for (const size of ['thumbnail', 'large'] as const) {
          if (controller.signal.aborted) break;
          const png = svg ? await canvasPng(svg, size === 'thumbnail' ? 768 : 4096).catch(() => undefined) : undefined;
          await saveCanvasPreview(job.fixed, page, size, png ?? new Blob(), controller.signal).catch(() => undefined);
        }
      }
      if (!controller.signal.aborted) finish.current();
    }

    void renderPages();
    return () => controller.abort();
  }, [job]);
  return <div aria-hidden inert style={{position: 'fixed', left: -10000, top: 0, width: 1024}}>
    <ArticleNativeCanvas ref={native} kind={job.kind} source={job.source} scope={job.fixed.scope}
                         readAsset={asset => readCanvasAsset(job.fixed, asset.fileId)} readOnly/>
  </div>;
}
