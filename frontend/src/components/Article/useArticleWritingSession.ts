import {articleRandomId} from '@/services/arte-article/browserCrypto';
import type {JSONContent} from '@tiptap/core';
import {isEqual} from 'lodash';
import {useCallback, useEffect, useMemo, useRef, useState} from 'react';
import sha from 'sha.js';
import type {ArticleAiAdopted, ArticleAiBase} from '@/services/arte-article/ai';
import type {CanvasCommit, CanvasPosition} from '@/services/arte-article/canvas';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {
  ARTICLE_MAX_ATTACHMENT_REFERENCES,
  articleRecoveryKey,
  documentSchema,
  sameArticleBase,
  supportsArticleSchema
} from '@/services/arte-article/contract';
import {
  type ArticleDetail,
  type ArticleDraft,
  type ArticleTarget,
  type CheckpointReceipt,
  type DraftReceipt,
  getArticleWriteReceipt,
  getWritingArticle,
  getWritingDraft,
  type PendingArticleWrite,
  type SaveReceipt,
  submitArticleWrite,
} from '@/services/arte-article/writing';
import {i18nText} from '@/utils/i18n';
import {countArticleJsonAttachments} from './extension/articleAttachmentReference';

const operations = {
  save: ['articles/save', 'article:save'],
  draftCreate: ['drafts/create', 'article:draft:create'],
  draftSave: ['drafts/save', 'article:draft:save'],
  draftCommit: ['drafts/commit', 'article:draft:commit'],
  draftDiscard: ['drafts/discard', 'article:draft:discard'],
  restore: ['revisions/restore', 'article:revision:restore'],
  metadata: ['articles/updateMetadata', 'article:metadata'],
  checkpoint: ['revisions/checkpoint', 'article:revision:checkpoint'],
} as const;
type Kind = keyof typeof operations;
type Pending = PendingArticleWrite & { kind: Kind; generation: number };
type WriteResult = SaveReceipt | DraftReceipt | CheckpointReceipt;
type VersionReceipt = { kind: 'restore'; value: SaveReceipt } | { kind: 'checkpoint'; value: CheckpointReceipt };
type Status = 'saved' | 'dirty' | 'saving' | 'offline' | 'uncertain' | 'conflict' | 'failed';

function documentIssuePath(failure: unknown): number[] | undefined {
  if (!(failure instanceof AiApiError) || failure.code !== 'INVALID_DOCUMENT') return;
  const path = (failure.body as { data?: { path?: unknown } } | null)?.data?.path;
  if (Array.isArray(path) && path.length > 0 && path.length <= 64
    && path.every(index => Number.isSafeInteger(index) && index > 0)) return path;
  return undefined;
}

interface Journal {
  instance: string;
  json: JSONContent;
  title: string;
  articleVersion: number;
  revisionNo: number;
  generation: number;
  dirty: boolean;
  markdown?: { text: string; base: string };
  draft?: DraftReceipt;
  pending?: Pending;
}

export interface RecoveryEntry {
  key: string;
  value: Journal;
  storedValue?: string;
}

type WritingContent = Pick<Journal, 'title' | 'json'>;
type SavedWriting = WritingContent & Pick<Journal, 'articleVersion' | 'revisionNo'>;
export type ComparedArticleVersion = Pick<Journal, 'instance' | 'generation' | 'articleVersion' | 'revisionNo'> & {
  draft?: Pick<DraftReceipt, 'draftId' | 'draftRevision'>;
  markdownText?: string;
};

const tooManyAttachments = (json: JSONContent) => countArticleJsonAttachments(json) > ARTICLE_MAX_ATTACHMENT_REFERENCES;

const supersededWritingKey = (key: string) => `arte-article-superseded:v1:${key}`;

function writingSnapshotDigest(raw: string) {
  const checksum = sha('sha256');
  checksum.update(new TextEncoder().encode(raw));
  return checksum.digest('hex');
}

function sameWritingContent(left: WritingContent, right: WritingContent) {
  return left.title === right.title && isEqual(left.json, right.json);
}

function submittedWriting(pending: Pending): WritingContent | undefined {
  if (pending.kind !== 'save') return undefined;
  const body = pending.body as { title?: string; document?: { json?: JSONContent } };
  const json = body?.document?.json;
  if (typeof body?.title !== 'string' || json?.type !== 'doc') return undefined;
  return {title: body.title, json};
}

export const documentEnvelope = (json: JSONContent) => ({schemaVersion: documentSchema(json), json});

export function mergeCanvasCommit(doc: JSONContent, value: CanvasCommit, target: CanvasPosition): JSONContent | undefined {
  const node: JSONContent = {
    type: 'canvasBlock', attrs: {
      nodeId: value.nodeId, canvasType: value.version.canvasType, title: value.version.title,
      canvasId: value.version.canvasId, canvasVersionId: value.version.canvasVersionId,
    }
  };
  if (target.kind === 'INSERT_EMPTY') {
    const first = doc.content?.[0];
    if (!first || (doc.content?.length === 1 && first.type === 'paragraph' && !first.content?.length)) {
      return {...doc, content: [node]};
    }
    return undefined;
  }
  const id = target.kind === 'REPLACE' ? target.nodeId : target.anchorNodeId;
  const visit = (parent: JSONContent): JSONContent | undefined => {
    const content = parent.content;
    if (!content) return undefined;
    const index = content.findIndex(child => child.attrs?.nodeId === id);
    if (index >= 0) {
      const prior = content[index];
      if (target.kind === 'REPLACE' && (prior.type !== 'canvasBlock'
        || (prior.attrs?.canvasVersionId ?? undefined) !== (target.previousCanvasVersionId ?? undefined))) return undefined;
      const next = [...content];
      next.splice(index + (target.kind === 'INSERT_AFTER' ? 1 : 0), target.kind === 'REPLACE' ? 1 : 0, node);
      return {...parent, content: next};
    }
    for (const [childIndex, child] of content.entries()) {
      const next = visit(child);
      if (next) return {...parent, content: content.map((value, i) => i === childIndex ? next : value)};
    }
    return undefined;
  };
  return visit(doc);
}

export function articleRecoveryEntries(subjectId: string, target: ArticleTarget): RecoveryEntry[] {
  const entries: RecoveryEntry[] = [];
  try {
    for (let i = 0; i < localStorage.length; i++) {
      const key = localStorage.key(i);
      if (!key?.startsWith('arte-article:v1:')) continue;
      try {
        const raw = localStorage.getItem(key);
        if (!raw) continue;
        const value = JSON.parse(raw) as Journal;
        if (value.json?.type !== 'doc' || typeof value.instance !== 'string'
          || !Number.isSafeInteger(value.articleVersion) || typeof value.title !== 'string'
          || key !== articleRecoveryKey(subjectId, target.scope, target.articleId, value.instance, value.draft?.draftId)
          || (value.draft && value.draft.articleId !== target.articleId)) continue;
        const superseded = localStorage.getItem(supersededWritingKey(key));
        if (superseded && superseded === writingSnapshotDigest(raw)) continue;
        if (value.pending && !matchesTarget(value.pending, target)) {
          value.pending = undefined;
          value.dirty = true;
        }
        if (value.dirty || value.pending || value.draft || value.markdown) entries.push({key, value, storedValue: raw});
      } catch {
        // Skip only the unreadable entry.
      }
    }
  } catch {
    // The editor reports local persistence failure on the next attempted write.
  }
  return entries;
}

function confirmedWritingEntries(entries: RecoveryEntry[], saved: SavedWriting) {
  return entries.filter(({value}) => {
    if (value.draft || value.markdown || value.articleVersion > saved.articleVersion
      || !Number.isSafeInteger(value.revisionNo) || value.revisionNo > saved.revisionNo
      || !sameWritingContent(value, saved)) return false;
    if (!value.pending) return true;
    // A pending write for a different snapshot or another operation still needs recovery.
    const submitted = submittedWriting(value.pending);
    return !!submitted && sameWritingContent(submitted, saved);
  });
}

export function articleOpeningRecovery(subjectId: string, detail: ArticleDetail) {
  const entries = articleRecoveryEntries(subjectId, detail.article);
  if (!entries.length || !supportsArticleSchema(detail.document.schemaVersion)) return {entries, confirmed: []};
  let json: JSONContent;
  try {
    json = JSON.parse(detail.document.canonicalJson);
  } catch {
    return {entries, confirmed: []};
  }
  const confirmed = confirmedWritingEntries(entries, {...detail.article, json});
  return {entries: entries.filter(entry => !confirmed.includes(entry)), confirmed};
}

export function clearConfirmedWritingEntries(entries: RecoveryEntry[]) {
  for (const {key, value} of entries) {
    try {
      if (localStorage.getItem(key) === JSON.stringify(value)) localStorage.removeItem(key);
    } catch {
      // The snapshot can still be recognized as saved on the next open.
    }
  }
}

function supersedeSkippedWritingEntries(entries: readonly RecoveryEntry[], articleVersion: number): RecoveryEntry[] {
  const retry: RecoveryEntry[] = [];
  for (const entry of entries) {
    const {key, value, storedValue} = entry;
    if (value.draft || value.articleVersion > articleVersion) continue;
    try {
      const raw = localStorage.getItem(key);
      // Another tab may have changed this branch since the user chose the server version.
      if (!raw || raw !== (storedValue ?? JSON.stringify(value))) continue;
      localStorage.setItem(supersededWritingKey(key), writingSnapshotDigest(raw));
    } catch {
      retry.push(entry);
    }
  }
  return retry;
}

function matchesTarget(pending: Pending, target: ArticleTarget) {
  if (!Object.hasOwn(operations, pending.kind)) return false;
  const [path, type] = operations[pending.kind];
  const body = pending.body as Partial<ArticleTarget> & { target?: ArticleTarget };
  const stored = pending.kind === 'save' ? body : body?.target;
  return pending.path === path && pending.type === type && typeof pending.key === 'string'
    && stored?.articleId === target.articleId && stored.scope?.tenantId === target.scope.tenantId
    && stored.scope?.workspaceId === target.scope.workspaceId;
}

function clearDiscardedDraftRecords(subjectId: string, target: ArticleTarget, draftId: string) {
  for (const {key, value} of articleRecoveryEntries(subjectId, target)) {
    if (value.draft?.draftId !== draftId) continue;
    try {
      localStorage.removeItem(key);
    } catch {
      // The confirmed server state still prevents resuming this draft.
    }
  }
}

const frozenTransition = (pending?: Pending) => pending && !['save', 'draftSave'].includes(pending.kind);

export function useArticleWritingSession(
  subjectId: string, detail: ArticleDetail, recovered: RecoveryEntry | undefined,
  loadDocument: (json: JSONContent, undoable?: boolean) => void,
  loginName?: string | null,
  draftRecoveryConflict = false,
  skippedRecovery: readonly RecoveryEntry[] = [],
  repairLinksForSave?: () => JSONContent | undefined,
) {
  const target: ArticleTarget = {scope: detail.article.scope, articleId: detail.article.articleId};
  const credential = useRef(currentAiCredential());
  const journal = useRef<Journal | undefined>(undefined);
  if (!journal.current) {
    journal.current = recovered?.value ?? {
      instance: articleRandomId(),
      json: JSON.parse(detail.document.canonicalJson),
      title: detail.article.title,
      articleVersion: detail.article.articleVersion,
      revisionNo: detail.article.revisionNo,
      generation: 0,
      dirty: false,
    };
  }
  const state = journal.current;
  const skippedWriting = useRef(skippedRecovery);
  const lastKey = useRef<string | undefined>(recovered?.key);
  const [status, setStatus] = useState<Status>(state.pending ? 'uncertain'
    : draftRecoveryConflict || state.dirty && !state.draft && detail.article.articleVersion !== state.articleVersion ? 'conflict'
      : state.dirty ? 'dirty' : 'saved');
  const [savedChanges, setSavedChanges] = useState(false);
  const [versionReceipt, setVersionReceipt] = useState<VersionReceipt>();
  const [restoreConflictKey, setRestoreConflictKey] = useState<string>();
  const [draftReceipt, setDraftReceipt] = useState<{ draft: DraftReceipt; updatedAt: string | null }>();
  const [draftCommitResult, setDraftCommitResult] = useState<SaveReceipt>();
  const [draftCommitConflict, setDraftCommitConflict] = useState<string>();
  const [error, setError] = useState(() => draftRecoveryConflict && !state.pending ? i18nText('app.article.drafts.localConflict') : '');
  const [documentIssue, setDocumentIssue] = useState<{ generation: number; path: number[] }>();
  const [attachmentLimitRejected, setAttachmentLimitRejected] = useState(false);
  const [storageFailure, setStorageFailure] = useState(false);
  const [model, setModel] = useState({...state});
  const attachmentOverflow = useMemo(() => tooManyAttachments(model.json), [model.json]);
  const inFlight = useRef(false);
  const writeSettled = useRef<Promise<boolean> | undefined>(undefined);
  const tagWriteInFlight = useRef(false);
  const mounted = useRef(true);
  const lastAttempt = useRef(0);
  const firstDirty = useRef(state.dirty ? Date.now() : 0);
  const lastEdit = useRef(Date.now());
  const composition = useRef(false);
  const remoteDetail = useRef(detail);
  const isCurrent = () => mounted.current && credential.current === currentAiCredential();

  const publish = (persist = true) => {
    let stored = false;
    if (persist && credential.current === currentAiCredential()) {
      const key = articleRecoveryKey(subjectId, target.scope, target.articleId, state.instance, state.draft?.draftId);
      try {
        if (state.dirty || state.pending || state.draft || state.markdown) localStorage.setItem(key, JSON.stringify(state));
        else localStorage.removeItem(key);
        if (lastKey.current && lastKey.current !== key) localStorage.removeItem(lastKey.current);
        lastKey.current = key;
        stored = true;
        if (mounted.current) setStorageFailure(false);
      } catch {
        if (mounted.current) setStorageFailure(true);
      }
    }
    if (mounted.current) setModel({...state});
    return stored;
  };

  const edit = (json: JSONContent, title = state.title) => {
    if (!isCurrent() || frozenTransition(state.pending)) return;
    const attachmentRecovery = status === 'failed' && attachmentLimitRejected
      && !tooManyAttachments(json) && countArticleJsonAttachments(json) < countArticleJsonAttachments(state.json);
    state.json = json;
    state.title = title;
    state.generation++;
    state.dirty = true;
    lastEdit.current = Date.now();
    if (!firstDirty.current) firstDirty.current = lastEdit.current;
    if (attachmentRecovery) {
      setAttachmentLimitRejected(false);
      setError('');
      setStatus(navigator.onLine ? 'dirty' : 'offline');
    } else if (status === 'saved' || status === 'dirty' || status === 'offline')
      setStatus(navigator.onLine ? 'dirty' : 'offline');
    publish();
  };

  const setMarkdownRecovery = (value: Journal['markdown']) => {
    if (!isCurrent() || frozenTransition(state.pending)) return;
    state.markdown = value;
    publish();
  };

  function isCurrentArticle(fresh: ArticleDetail) {
    const article = fresh.article;
    return article.articleId === target.articleId && article.scope.tenantId === target.scope.tenantId
      && article.scope.workspaceId === target.scope.workspaceId && supportsArticleSchema(fresh.document.schemaVersion);
  }

  function loadFormal(fresh: ArticleDetail) {
    if (!isCurrentArticle(fresh)) throw new Error('无法打开当前正式正文');
    const article = fresh.article;
    const json = JSON.parse(fresh.document.canonicalJson) as JSONContent;
    loadDocument(json);
    remoteDetail.current = fresh;
    Object.assign(state, {
      draft: undefined, json, title: article.title, articleVersion: article.articleVersion,
      revisionNo: article.revisionNo, markdown: undefined
    });
  }

  const finish = async (pending: Pending, result: WriteResult, completedAt: string | null) => {
    if (!isCurrent()) return;
    if (result.articleId !== target.articleId) throw new Error('保存回执的文章范围不匹配');
    if (pending.kind === 'draftDiscard') clearDiscardedDraftRecords(subjectId, target, (result as DraftReceipt).draftId);
    if (pending.kind === 'draftCreate' || pending.kind === 'draftSave') {
      state.draft = result as DraftReceipt;
      setDraftReceipt({draft: state.draft, updatedAt: completedAt});
    } else if (pending.kind === 'draftDiscard' && state.draft?.draftId !== (result as DraftReceipt).draftId) {
      setDraftReceipt({draft: result as DraftReceipt, updatedAt: completedAt});
    } else if (pending.kind === 'draftCommit' || pending.kind === 'draftDiscard' || pending.kind === 'restore'
      || pending.kind === 'metadata') {
      const fresh = await getWritingArticle(target);
      if (!isCurrent()) return;
      const draft = state.draft;
      loadFormal(fresh);
      if (pending.kind === 'draftCommit' && draft) {
        setDraftReceipt({draft: {...draft, state: 'COMMITTED'}, updatedAt: completedAt});
        setDraftCommitResult(result as SaveReceipt);
      }
      if (pending.kind === 'draftDiscard') setDraftReceipt({draft: result as DraftReceipt, updatedAt: completedAt});
      else setSavedChanges(true);
    } else if (pending.kind === 'save') {
      const saved = result as SaveReceipt;
      state.articleVersion = saved.articleVersion;
      state.revisionNo = saved.revisionNo;
      if (!saved.noChange) {
        remoteDetail.current = {
          ...remoteDetail.current,
          updatedByLoginName: loginName || (remoteDetail.current.article.updatedBy === subjectId
            ? remoteDetail.current.updatedByLoginName : null),
          article: {
            ...remoteDetail.current.article, updatedBy: subjectId, articleVersion: saved.articleVersion,
            updatedAt: completedAt ?? remoteDetail.current.article.updatedAt,
            revisionNo: saved.revisionNo,
          }
        };
        setSavedChanges(true);
      }
    }
    const submitted = submittedWriting(pending);
    state.pending = undefined;
    state.dirty = state.generation !== pending.generation && (!submitted || !sameWritingContent(state, submitted));
    firstDirty.current = state.dirty ? lastEdit.current : 0;
    setStatus(state.dirty ? 'dirty' : 'saved');
    if (pending.kind === 'checkpoint') setVersionReceipt({kind: 'checkpoint', value: result as CheckpointReceipt});
    if (pending.kind === 'restore') setVersionReceipt({kind: 'restore', value: result as SaveReceipt});
    publish();
    if (submitted) {
      const {articleVersion, revisionNo} = result as SaveReceipt;
      if (skippedWriting.current.length) {
        skippedWriting.current = supersedeSkippedWritingEntries(skippedWriting.current, articleVersion);
        if (skippedWriting.current.length) setStorageFailure(true);
      }
      clearConfirmedWritingEntries(confirmedWritingEntries(articleRecoveryEntries(subjectId, target),
        {...submitted, articleVersion, revisionNo}));
    }
  };

  const send = async (pending: Pending, lookup: boolean): Promise<boolean> => {
    if (!isCurrent() || inFlight.current || tagWriteInFlight.current || composition.current) return false;
    if (!navigator.onLine) {
      setStatus('offline');
      return false;
    }
    state.pending = pending;
    inFlight.current = true;
    let complete: (succeeded: boolean) => void = () => undefined;
    writeSettled.current = new Promise(resolve => {
      complete = resolve;
    });
    let succeeded = false;
    lastAttempt.current = Date.now();
    setStatus('saving');
    setError('');
    setDocumentIssue(undefined);
    setAttachmentLimitRejected(false);
    publish();
    let accepted = false;
    try {
      let receipt;
      if (lookup) {
        try {
          receipt = await getArticleWriteReceipt<WriteResult>(target.scope, pending);
        } catch (error) {
          if (!(error instanceof AiApiError) || error.httpStatus !== 404) throw error;
        }
      }
      if (!isCurrent()) return false;
      receipt ??= await submitArticleWrite<WriteResult>(pending);
      accepted = true;
      if (pending.kind === 'save' && receipt.status !== 1) throw new Error('保存结果待确认');
      await finish(pending, receipt.value, receipt.completedAt);
      succeeded = isCurrent();
      return succeeded;
    } catch (failure) {
      if (!isCurrent()) return false;
      const business = !accepted && failure instanceof AiApiError && failure.httpStatus >= 400 && failure.httpStatus < 500
        && failure.httpStatus !== 429;
      const conflict = business && failure.httpStatus === 409;
      if (business) state.pending = undefined;
      if (pending.kind === 'restore' && conflict) setRestoreConflictKey(pending.key);
      if (pending.kind === 'draftCommit' && conflict) setDraftCommitConflict(pending.key);
      setStatus(conflict ? 'conflict' : business ? 'failed' : navigator.onLine ? 'uncertain' : 'offline');
      setError(failure instanceof Error ? failure.message : '保存请求未完成');
      if (pending.kind === 'save' || pending.kind === 'draftSave' || pending.kind === 'draftCreate') {
        if (business && failure.code === 'ATTACHMENT_REFERENCE_LIMIT') {
          setAttachmentLimitRejected(true);
          const sent = (pending.body as { document?: { json?: JSONContent } }).document?.json;
          if (sent && pending.generation !== state.generation && !tooManyAttachments(state.json)
            && countArticleJsonAttachments(state.json) < countArticleJsonAttachments(sent)) {
            setAttachmentLimitRejected(false);
            setError('');
            setStatus(navigator.onLine ? 'dirty' : 'offline');
          }
        }
        const path = documentIssuePath(failure);
        if (path && pending.generation === state.generation) setDocumentIssue({generation: state.generation, path});
      }
      publish();
      return false;
    } finally {
      inFlight.current = false;
      writeSettled.current = undefined;
      complete(succeeded);
    }
  };

  const command = (kind: Kind, body: object) => {
    if ((kind === 'save' || kind === 'draftSave' || kind === 'draftCreate')
      && (tooManyAttachments(state.json) || status === 'failed' && attachmentLimitRejected)) {
      return Promise.resolve(false);
    }
    const [path, type] = operations[kind];
    return send({kind, path, type, body, key: articleRandomId(), generation: state.generation}, false);
  };

  const repairLinkFormatting = () => {
    const repaired = repairLinksForSave?.();
    if (repaired) edit(repaired);
  };

  const save = async (manual = true) => {
    if (!isCurrent() || !detail.editable || inFlight.current || tagWriteInFlight.current || composition.current) return;
    if (state.pending) return send(state.pending, true);
    if (status === 'conflict' || state.markdown) return false;
    repairLinkFormatting();
    if (!state.dirty) return true;
    if (state.draft) {
      return command('draftSave', {
        target, draftId: state.draft.draftId, editorInstance: state.instance,
        expectedDraftRevision: state.draft.draftRevision, baseArticleVersion: state.draft.baseArticleVersion,
        baseRevision: state.draft.baseRevision, document: documentEnvelope(state.json),
      });
    }
    return command('save', {
      ...target, expectedVersion: state.articleVersion, reason: manual ? 'MANUAL_SAVE' : 'AUTO_SAVE',
      title: state.title, document: documentEnvelope(state.json),
    });
  };

  /** 用户确认使用当前内容后，以刚核对的正式版本提交；并发变化仍由服务端 CAS 拒绝。 */
  const saveCurrentContent = (fresh: ArticleDetail) => {
    if (!isCurrent() || !detail.editable || state.draft || state.pending || state.markdown || tooManyAttachments(state.json)
      || inFlight.current || tagWriteInFlight.current || composition.current) return Promise.resolve(false);
    if (!isCurrentArticle(fresh) || !fresh.editable || fresh.article.articleVersion < state.articleVersion) {
      setError('无法使用此版本保存当前内容，请重新核对文章版本和编辑权限。');
      return Promise.resolve(false);
    }
    if (!navigator.onLine) {
      setStatus('offline');
      setError('当前离线，内容已保留，请联网后重新核对并保存。');
      return Promise.resolve(false);
    }
    // 只更新提交基准，正文、标题和尚未提交的附件／画布引用保持当前编辑内容。
    remoteDetail.current = fresh;
    state.articleVersion = fresh.article.articleVersion;
    state.revisionNo = fresh.article.revisionNo;
    state.dirty = true;
    repairLinkFormatting();
    return command('save', {
      ...target, expectedVersion: state.articleVersion, reason: 'MANUAL_SAVE',
      title: state.title, document: documentEnvelope(state.json),
    });
  };

  const tick = useRef<() => void>(() => undefined);
  tick.current = () => {
    if (inFlight.current || composition.current || !state.dirty || status !== 'dirty' || attachmentOverflow) return;
    const now = Date.now();
    if (now - lastAttempt.current >= 5000 && (now - lastEdit.current >= 2000 || now - firstDirty.current >= 10000))
      void save(false);
  };

  const resume = useRef<() => void>(() => undefined);
  resume.current = () => {
    if (!detail.editable || !isCurrent() || inFlight.current) return;
    if (state.pending) {
      void send(state.pending, true);
    } else if (state.dirty && status === 'offline') {
      const verify = async () => {
        try {
          const fresh = await getWritingArticle(target);
          if (!isCurrent() || state.pending || inFlight.current) return;
          remoteDetail.current = fresh;
          setStatus(state.draft || fresh.article.articleVersion === state.articleVersion ? 'dirty' : 'conflict');
        } catch {
          if (isCurrent()) setError('联网后无法确认远端版本，请重试');
        }
      };
      void verify();
    }
  };

  useEffect(() => {
    mounted.current = true;
    const timer = window.setInterval(() => tick.current(), 500);
    const beforeUnload = (event: BeforeUnloadEvent) => {
      if (state.dirty || state.pending || state.markdown) event.preventDefault();
    };
    const online = () => resume.current();
    const offline = () => {
      if (state.dirty || state.pending) setStatus('offline');
    };
    window.addEventListener('beforeunload', beforeUnload);
    window.addEventListener('online', online);
    window.addEventListener('offline', offline);
    if (state.pending && navigator.onLine) resume.current();
    return () => {
      mounted.current = false;
      window.clearInterval(timer);
      window.removeEventListener('beforeunload', beforeUnload);
      window.removeEventListener('online', online);
      window.removeEventListener('offline', offline);
    };
  }, [state]);

  const createDraft = (fresh?: ArticleDetail) => {
    if (!isCurrent() || tagWriteInFlight.current || composition.current) return undefined;
    if (fresh) {
      if (!canWriteVersion() || !fresh.editable || !navigator.onLine) return undefined;
      loadFormal(fresh);
    } else if (inFlight.current || state.pending || state.draft || state.markdown || status === 'conflict') return undefined;
    repairLinkFormatting();
    return command('draftCreate', {
      target, editorInstance: state.instance, baseArticleVersion: state.articleVersion,
      baseRevision: state.revisionNo, document: documentEnvelope(state.json),
    });
  };

  const finishDraft = (commit: boolean, shownDraft?: DraftReceipt) => {
    if (!state.draft || state.pending || inFlight.current || (state.markdown && (commit || !shownDraft))
      || (commit && state.dirty)) return;
    if (shownDraft && (!remoteDetail.current.editable || !isCurrent() || composition.current || tagWriteInFlight.current)) return;
    if (shownDraft && (state.draft.draftId !== shownDraft.draftId || state.draft.draftRevision !== shownDraft.draftRevision)) return;
    return command(commit ? 'draftCommit' : 'draftDiscard', {
      target, draftId: state.draft.draftId, expectedDraftRevision: state.draft.draftRevision,
      expectedArticleVersion: state.draft.baseArticleVersion,
    });
  };

  const openDraft = (draft: ArticleDraft, recoverLocal = false) => {
    if (!canWriteVersion() || draft.draft.articleId !== target.articleId || draft.draft.state !== 'EDITING'
      || !supportsArticleSchema(draft.document.schemaVersion)) return false;
    const cached = articleRecoveryEntries(subjectId, target).find(entry => entry.value.draft?.draftId === draft.draft.draftId);
    const local = cached && (cached.value.dirty || cached.value.pending || cached.value.markdown) ? cached : undefined;
    if (local && !recoverLocal) return false;
    if (local) {
      const conflict = local.value.draft?.draftRevision !== draft.draft.draftRevision;
      Object.assign(state, local.value, {pending: local.value.pending, markdown: local.value.markdown});
      lastKey.current = local.key;
      lastEdit.current = Date.now();
      firstDirty.current = state.dirty ? lastEdit.current : 0;
      loadDocument(state.json);
      setError(conflict && !state.pending ? i18nText('app.article.drafts.localConflict') : '');
      setStatus(state.pending ? 'uncertain' : conflict ? 'conflict' : state.dirty ? 'dirty' : 'saved');
      publish();
      return true;
    }
    const json = JSON.parse(draft.document.canonicalJson);
    loadDocument(json);
    state.instance = draft.editorInstance;
    state.draft = draft.draft;
    state.articleVersion = draft.draft.baseArticleVersion;
    state.revisionNo = draft.draft.baseRevision;
    state.json = json;
    setStatus('saved');
    setError('');
    publish();
    return true;
  };

  const leaveDraft = (fresh: ArticleDetail, keepLocal: boolean) => {
    if (!state.draft || !isCurrent() || state.pending || inFlight.current || composition.current) return false;
    const unsynced = state.dirty || !!state.markdown;
    if (unsynced && (!keepLocal || !publish())) return false;
    loadFormal(fresh);
    if (unsynced) lastKey.current = undefined;
    state.instance = articleRandomId();
    state.dirty = false;
    firstDirty.current = 0;
    setSavedChanges(false);
    setError('');
    setStatus('saved');
    publish();
    return true;
  };

  const discardDraft = (draft: DraftReceipt) => {
    if (!canWriteVersion() || draft.articleId !== target.articleId || draft.state !== 'EDITING') return undefined;
    return command('draftDiscard', {target, draftId: draft.draftId, expectedDraftRevision: draft.draftRevision});
  };

  const canWriteVersion = () => remoteDetail.current.editable && isCurrent()
    && !state.draft && !state.dirty && !state.pending && !state.markdown && !inFlight.current
    && !tagWriteInFlight.current && !composition.current;

  const restore = (revisionNo: number, expectedVersion = state.articleVersion) => {
    if (!canWriteVersion()) return;
    return command('restore', {
      target, revisionNo, expectedVersion,
    });
  };

  const updateMetadata = (metadata: ArticleDetail['metadata']) => {
    if (state.draft || state.dirty || state.pending || state.markdown || inFlight.current) return;
    return command('metadata', {
      target, title: state.title, metadata, expectedVersion: state.articleVersion,
    });
  };

  const checkpoint = (name: string, revisionNo = state.revisionNo) => {
    const trimmed = name.trim();
    if (!canWriteVersion() || !trimmed || trimmed.length > 100) return;
    return command('checkpoint', {target, revisionNo, name: trimmed});
  };

  const startComposition = useCallback(() => {
    composition.current = true;
  }, []);
  const endComposition = useCallback(() => {
    composition.current = false;
  }, []);
  const retry = () => {
    if (status !== 'offline' || state.pending) return save();
    return resume.current();
  };

  const canReplaceDocument = (compared?: ComparedArticleVersion) => isCurrent() && !state.pending && !inFlight.current
    && !tagWriteInFlight.current && !composition.current && (compared
      ? compared.generation === state.generation && compared.instance === state.instance
      && compared.draft?.draftId === state.draft?.draftId && compared.markdownText === state.markdown?.text
      : !state.dirty && !state.markdown);

  const refreshArticle = async (signal: AbortSignal, minimumRevision?: number, compared?: ComparedArticleVersion) => {
    const unavailable = compared ? '当前编辑内容或保存状态已变化，请重新对比后再加载。'
      : '当前有未同步的修改或操作，请先处理后再刷新。';
    if (!canReplaceDocument(compared)) throw new Error(unavailable);
    const {generation, articleVersion, revisionNo, draft: currentDraft, instance} = state;
    const [fresh, draft] = await Promise.all([
      getWritingArticle(target, signal),
      currentDraft && getWritingDraft(target, currentDraft.draftId, signal).catch(failure => {
        if (failure instanceof AiApiError && failure.code === 'NOT_FOUND') return undefined;
        throw failure;
      }),
    ]);
    signal.throwIfAborted();
    if (!canReplaceDocument(compared) || state.generation !== generation || state.instance !== instance
      || state.draft !== currentDraft || state.articleVersion !== articleVersion || state.revisionNo !== revisionNo) {
      throw new Error(unavailable);
    }
    if (fresh.article.articleVersion < remoteDetail.current.article.articleVersion ||
      fresh.article.revisionNo < Math.max(remoteDetail.current.article.revisionNo, minimumRevision ?? 0)) {
      throw new Error('暂未读到最新文章版本，请重试。');
    }
    if (compared && (compared.articleVersion !== fresh.article.articleVersion || compared.revisionNo !== fresh.article.revisionNo
      || compared.draft && (draft?.draft.state !== 'EDITING' || compared.draft.draftId !== draft.draft.draftId
        || compared.draft.draftRevision !== draft.draft.draftRevision))) {
      throw new Error('服务端版本已变化，请重新对比后再加载。');
    }
    if (currentDraft && draft?.draft.state === 'EDITING' && (compared ||
      draft.draft.baseArticleVersion === fresh.article.articleVersion && draft.draft.baseRevision === fresh.article.revisionNo)) {
      const head = draft.draft;
      if (!isCurrentArticle(fresh) || head.articleId !== target.articleId || head.draftId !== currentDraft.draftId ||
        head.draftRevision < currentDraft.draftRevision || !supportsArticleSchema(draft.document.schemaVersion)) {
        throw new Error('无法打开当前草稿正文');
      }
      const json = JSON.parse(draft.document.canonicalJson) as JSONContent;
      loadDocument(json);
      remoteDetail.current = fresh;
      Object.assign(state, {
        json, draft: head, title: fresh.article.title, instance: draft.editorInstance,
        articleVersion: head.baseArticleVersion, revisionNo: head.baseRevision
      });
      setDraftReceipt({draft: head, updatedAt: null});
    } else {
      loadFormal(fresh);
      if (currentDraft) {
        // 草稿已结束或已落后于正式版本，回到正式正文继续选取资料。
        state.instance = articleRandomId();
        setDraftReceipt(undefined);
      }
    }
    state.generation++;
    if (compared) {
      state.dirty = false;
      state.markdown = undefined;
      firstDirty.current = 0;
      setSavedChanges(false);
    }
    setRestoreConflictKey(undefined);
    setDraftCommitConflict(undefined);
    setError('');
    setDocumentIssue(undefined);
    setAttachmentLimitRejected(false);
    setStatus('saved');
    publish();
  };

  const acceptAiAdoption = async (value: ArticleAiAdopted, base?: ArticleAiBase, metadataOnly = false) => {
    if (value.target.articleId !== target.articleId || value.target.scope.tenantId !== target.scope.tenantId ||
      value.target.scope.workspaceId !== target.scope.workspaceId) return false;
    const unchanged = () => canReplaceDocument() && (!metadataOnly || !state.draft)
      && (!base || sameArticleBase(base, {
        articleVersion: state.articleVersion, revisionNo: state.revisionNo,
        draftId: state.draft?.draftId, draftRevision: state.draft?.draftRevision,
      }));
    const alreadyApplied = () => isCurrent() && (value.draftId
      ? value.draftRevision !== null && state.draft?.draftId === value.draftId && state.draft.draftRevision >= value.draftRevision
      : !state.draft && state.articleVersion >= value.articleVersion && state.revisionNo >= value.revisionNo);
    if (!isCurrent()) return false;
    if (!metadataOnly && !unchanged()) return alreadyApplied();
    const [fresh, draft] = await Promise.all([
      getWritingArticle(target), value.draftId ? getWritingDraft(target, value.draftId) : Promise.resolve(undefined),
    ]);
    if (!isCurrent() || !isCurrentArticle(fresh)) return false;
    if (fresh.article.articleVersion < value.articleVersion || fresh.article.revisionNo < value.revisionNo ||
      fresh.article.articleVersion < remoteDetail.current.article.articleVersion) return alreadyApplied();
    if (value.draftId && (!draft || draft.draft.articleId !== target.articleId || draft.draft.draftId !== value.draftId ||
      draft.draft.state !== 'EDITING' || value.draftRevision === null || draft.draft.draftRevision < value.draftRevision ||
      !supportsArticleSchema(draft.document.schemaVersion))) return alreadyApplied();
    if (!unchanged()) {
      if (metadataOnly) {
        remoteDetail.current = fresh;
        publish();
      }
      return alreadyApplied();
    }
    const sameBody = metadataOnly && !draft && (fresh.article.revisionNo === state.revisionNo ||
      (base && fresh.article.revisionNo === value.revisionNo));
    if (!sameBody) {
      const next = JSON.parse((draft ?? fresh).document.canonicalJson) as JSONContent;
      loadDocument(next, value.destination === 'EDITOR');
      state.json = next;
    }
    remoteDetail.current = fresh;
    state.title = fresh.article.title;
    state.draft = draft?.draft;
    if (draft) setDraftReceipt({draft: draft.draft, updatedAt: null});
    state.instance = draft?.editorInstance ?? state.instance;
    state.articleVersion = draft?.draft.baseArticleVersion ?? fresh.article.articleVersion;
    state.revisionNo = draft?.draft.baseRevision ?? fresh.article.revisionNo;
    state.generation++;
    setStatus('saved');
    setSavedChanges(true);
    setError('');
    publish();
    return true;
  };

  const acceptOrganizationVersion = (previous: number, next: number) => {
    if (next === previous) return;
    if (state.pending || state.draft || state.articleVersion !== previous) {
      setStatus('conflict');
      setError('文章版本已变化，请比较远端版本或重新打开文章。');
      return;
    }
    state.articleVersion = next;
    remoteDetail.current = {...remoteDetail.current, article: {...remoteDetail.current.article, articleVersion: next}};
    publish();
  };

  const acceptTagVersion = async (previous: number, next: number) => {
    if (state.articleVersion === previous || state.pending || state.draft) {
      acceptOrganizationVersion(previous, next);
      return;
    }
    const base = state.articleVersion;
    try {
      const fresh = await getWritingArticle(target);
      if (!isCurrent() || state.articleVersion !== base || state.pending || state.draft) return;
      if (fresh.article.revisionNo === state.revisionNo && fresh.article.articleVersion >= next) {
        remoteDetail.current = fresh;
        state.articleVersion = fresh.article.articleVersion;
        publish();
        return;
      }
    } catch {
      if (!isCurrent() || state.articleVersion !== base || state.pending || state.draft) return;
    }
    setStatus('conflict');
    setError('标签已保存。正文版本需核对，请比较远端版本或重新打开文章。');
  };

  function acquireSideWrite(allowDraft = false) {
    if (!isCurrent() || inFlight.current || tagWriteInFlight.current || state.pending || state.markdown || (!allowDraft && state.draft)) return;
    tagWriteInFlight.current = true;
    return () => {
      tagWriteInFlight.current = false;
    };
  }

  const acceptCanvasCommit = async (value: CanvasCommit, position: CanvasPosition) => {
    if (!isCurrent() || state.pending || (state.draft?.draftId ?? null) !== (value.draftId ?? null)) return false;
    if (value.unchanged) return true;
    const fresh = await getWritingArticle(target);
    if (!isCurrent() || !isCurrentArticle(fresh)) return false;
    const draft = value.draftId ? await getWritingDraft(target, value.draftId) : undefined;
    if (!isCurrent() || state.pending || (state.draft?.draftId ?? null) !== (value.draftId ?? null)) return false;
    if ((value.draftId && !draft) || (draft && draft.draft.draftRevision < (value.draftRevision ?? 0))
      || fresh.article.revisionNo < value.revisionNo) return false;
    const singleRevision = draft
      ? draft.draft.draftRevision === state.draft!.draftRevision + 1 && draft.draft.draftRevision === value.draftRevision
      : fresh.article.revisionNo === state.revisionNo + 1 && fresh.article.revisionNo === value.revisionNo;
    const next = state.dirty ? singleRevision && mergeCanvasCommit(state.json, value, position)
      : JSON.parse((draft ?? fresh).document.canonicalJson) as JSONContent;
    if (!next) {
      setStatus('conflict');
      setError('画布已保存。正文还有并发修改，请比较远端版本后处理本地内容。');
      remoteDetail.current = fresh;
      publish();
      return false;
    }
    loadDocument(next, true);
    remoteDetail.current = fresh;
    Object.assign(state, {
      json: next, articleVersion: draft?.draft.baseArticleVersion ?? fresh.article.articleVersion,
      revisionNo: draft?.draft.baseRevision ?? fresh.article.revisionNo, draft: draft?.draft,
      title: state.dirty ? state.title : fresh.article.title, generation: state.generation + 1,
    });
    if (draft) setDraftReceipt({draft: draft.draft, updatedAt: null});
    setSavedChanges(true);
    setError('');
    setStatus(state.dirty ? 'dirty' : 'saved');
    publish();
    return true;
  };

  return {
    async syncForAi(signal: AbortSignal) {
      const pending = writeSettled.current;
      if (pending && !await pending) return false;
      signal.throwIfAborted();
      return isCurrent() && await save(false);
    },
    savedAiBase: () => isCurrent() && !state.dirty && !state.pending && !state.markdown
      ? {
        articleVersion: state.articleVersion, revisionNo: state.revisionNo,
        ...(state.draft ? {draftId: state.draft.draftId, draftRevision: state.draft.draftRevision} : {})
      } : undefined,
    savedFormalRevision: () => isCurrent() && !state.draft && !state.dirty && !state.pending && !state.markdown
      ? state.revisionNo : undefined,
    model,
    status,
    savedChanges,
    error,
    attachmentLimitRejected: status === 'failed' && attachmentLimitRejected,
    storageFailure,
    blocked: !!frozenTransition(model.pending),
    edit,
    save,
    saveCurrentContent,
    documentIssuePath: status === 'failed' && documentIssue?.generation === model.generation ? documentIssue.path : undefined,
    retry,
    createDraft,
    openDraft,
    leaveDraft,
    discardDraft,
    finishDraft,
    draftReceipt,
    draftCommitResult,
    draftCommitConflict,
    restore,
    updateMetadata,
    checkpoint,
    versionReceipt,
    restoreConflictKey,
    setMarkdownRecovery,
    remoteDetail,
    startComposition,
    endComposition,
    acceptOrganizationVersion,
    acceptTagVersion,
    acquireTagWrite: () => acquireSideWrite(),
    acquireCanvasWrite: () => acquireSideWrite(true),
    acceptCanvasCommit,
    refreshArticle,
    acceptAiAdoption,
  };
}
