import type {JSONContent} from '@tiptap/core';
import {useCallback, useEffect, useRef, useState} from 'react';
import type {ArticleAiAdopted, ArticleAiBase} from '@/services/arte-article/ai';
import {AiApiError, currentAiCredential} from '@/services/arte-ai/request';
import {ARTICLE_SCHEMA, articleRecoveryKey} from '@/services/arte-article/contract';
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
type Status = 'saved' | 'dirty' | 'saving' | 'offline' | 'uncertain' | 'conflict' | 'failed';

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
}

export const documentEnvelope = (json: JSONContent) => ({schemaVersion: ARTICLE_SCHEMA.schemaVersion, json});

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
        if (value.pending && !matchesTarget(value.pending, target)) {
          value.pending = undefined;
          value.dirty = true;
        }
        if (value.dirty || value.pending || value.draft || value.markdown) entries.push({key, value});
      } catch {
        // Skip only the unreadable entry.
      }
    }
  } catch {
    // The editor reports local persistence failure on the next attempted write.
  }
  return entries;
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

const frozenTransition = (pending?: Pending) => pending && !['save', 'draftSave'].includes(pending.kind);

export function useArticleWritingSession(
  subjectId: string, detail: ArticleDetail, recovered: RecoveryEntry | undefined,
  loadDocument: (json: JSONContent, undoable?: boolean) => void,
  loginName?: string | null,
) {
  const target: ArticleTarget = {scope: detail.article.scope, articleId: detail.article.articleId};
  const credential = useRef(currentAiCredential());
  const journal = useRef<Journal | undefined>(undefined);
  if (!journal.current) {
    journal.current = recovered?.value ?? {
      instance: crypto.randomUUID(),
      json: JSON.parse(detail.document.canonicalJson),
      title: detail.article.title,
      articleVersion: detail.article.articleVersion,
      revisionNo: detail.article.revisionNo,
      generation: 0,
      dirty: false,
    };
  }
  const state = journal.current;
  const lastKey = useRef<string | undefined>(recovered?.key);
  const [status, setStatus] = useState<Status>(state.pending ? 'uncertain'
    : state.dirty && !state.draft && detail.article.articleVersion !== state.articleVersion ? 'conflict'
      : state.dirty ? 'dirty' : 'saved');
  const [savedChanges, setSavedChanges] = useState(false);
  const [error, setError] = useState('');
  const [storageFailure, setStorageFailure] = useState(false);
  const [model, setModel] = useState({...state});
  const inFlight = useRef(false);
  const tagWriteInFlight = useRef(false);
  const mounted = useRef(true);
  const lastAttempt = useRef(0);
  const firstDirty = useRef(state.dirty ? Date.now() : 0);
  const lastEdit = useRef(Date.now());
  const composition = useRef(false);
  const remoteDetail = useRef(detail);
  const isCurrent = () => mounted.current && credential.current === currentAiCredential();

  const publish = (persist = true) => {
    if (persist && credential.current === currentAiCredential()) {
      const key = articleRecoveryKey(subjectId, target.scope, target.articleId, state.instance, state.draft?.draftId);
      try {
        if (state.dirty || state.pending || state.draft || state.markdown) localStorage.setItem(key, JSON.stringify(state));
        else localStorage.removeItem(key);
        if (lastKey.current && lastKey.current !== key) localStorage.removeItem(lastKey.current);
        lastKey.current = key;
        if (mounted.current) setStorageFailure(false);
      } catch {
        if (mounted.current) setStorageFailure(true);
      }
    }
    if (mounted.current) setModel({...state});
  };

  const edit = (json: JSONContent, title = state.title) => {
    if (!isCurrent() || frozenTransition(state.pending)) return;
    state.json = json;
    state.title = title;
    state.generation++;
    state.dirty = true;
    lastEdit.current = Date.now();
    if (!firstDirty.current) firstDirty.current = lastEdit.current;
    if (status === 'saved' || status === 'dirty' || status === 'offline')
      setStatus(navigator.onLine ? 'dirty' : 'offline');
    publish();
  };

  const setMarkdownRecovery = (value: Journal['markdown']) => {
    if (!isCurrent() || frozenTransition(state.pending)) return;
    state.markdown = value;
    publish();
  };

  const finish = async (pending: Pending, result: WriteResult, completedAt: string | null) => {
    if (!isCurrent()) return;
    if (result.articleId !== target.articleId) throw new Error('保存回执的文章范围不匹配');
    if (pending.kind === 'draftCreate' || pending.kind === 'draftSave') {
      state.draft = result as DraftReceipt;
    } else if (pending.kind === 'draftCommit' || pending.kind === 'draftDiscard' || pending.kind === 'restore'
      || pending.kind === 'metadata') {
      const fresh = await getWritingArticle(target);
      if (!isCurrent()) return;
      remoteDetail.current = fresh;
      state.draft = undefined;
      state.json = JSON.parse(fresh.document.canonicalJson);
      state.title = fresh.article.title;
      state.articleVersion = fresh.article.articleVersion;
      state.revisionNo = fresh.article.revisionNo;
      loadDocument(state.json);
      setSavedChanges(true);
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
    state.pending = undefined;
    state.dirty = state.generation !== pending.generation;
    firstDirty.current = state.dirty ? lastEdit.current : 0;
    setStatus(state.dirty ? 'dirty' : 'saved');
    publish();
  };

  const send = async (pending: Pending, lookup: boolean): Promise<boolean> => {
    if (!isCurrent() || inFlight.current || tagWriteInFlight.current || composition.current) return false;
    if (!navigator.onLine) {
      setStatus('offline');
      return false;
    }
    state.pending = pending;
    inFlight.current = true;
    lastAttempt.current = Date.now();
    setStatus('saving');
    setError('');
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
      await finish(pending, receipt.value, receipt.completedAt);
      return isCurrent();
    } catch (failure) {
      if (!isCurrent()) return false;
      const business = !accepted && failure instanceof AiApiError && failure.httpStatus >= 400 && failure.httpStatus < 500
        && failure.httpStatus !== 429;
      const conflict = business && failure.httpStatus === 409;
      if (business) state.pending = undefined;
      setStatus(conflict ? 'conflict' : business ? 'failed' : navigator.onLine ? 'uncertain' : 'offline');
      setError(failure instanceof Error ? failure.message : '保存请求未完成');
      publish();
      return false;
    } finally {
      inFlight.current = false;
    }
  };

  const command = (kind: Kind, body: object) => {
    const [path, type] = operations[kind];
    return send({kind, path, type, body, key: crypto.randomUUID(), generation: state.generation}, false);
  };

  const save = async (manual = true) => {
    if (!detail.editable || inFlight.current || composition.current) return;
    if (state.pending) return send(state.pending, true);
    if (status === 'conflict' || state.markdown) return false;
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

  const tick = useRef<() => void>(() => undefined);
  tick.current = () => {
    if (inFlight.current || composition.current || !state.dirty || status !== 'dirty') return;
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

  const createDraft = () => {
    if (inFlight.current || state.pending || state.draft || state.markdown || status === 'conflict') return;
    return command('draftCreate', {
      target, editorInstance: state.instance, baseArticleVersion: state.articleVersion,
      baseRevision: state.revisionNo, document: documentEnvelope(state.json),
    });
  };

  const finishDraft = (commit: boolean) => {
    if (!state.draft || state.pending || inFlight.current || state.markdown || (commit && state.dirty)) return;
    return command(commit ? 'draftCommit' : 'draftDiscard', {
      target, draftId: state.draft.draftId, expectedDraftRevision: state.draft.draftRevision,
      expectedArticleVersion: state.draft.baseArticleVersion,
    });
  };

  const openDraft = (draft: ArticleDraft) => {
    if (!detail.editable || !isCurrent() || state.draft || state.dirty || state.pending || state.markdown || inFlight.current
      || draft.draft.articleId !== target.articleId || draft.draft.state !== 'EDITING') return false;
    const cached = articleRecoveryEntries(subjectId, target).find(entry => entry.value.draft?.draftId === draft.draft.draftId);
    if (cached && (cached.value.dirty || cached.value.pending || cached.value.markdown)) return false;
    state.instance = draft.editorInstance;
    state.draft = draft.draft;
    state.articleVersion = draft.draft.baseArticleVersion;
    state.revisionNo = draft.draft.baseRevision;
    state.json = JSON.parse(draft.document.canonicalJson);
    loadDocument(state.json);
    setStatus('saved');
    setError('');
    publish();
    return true;
  };

  const restore = (revisionNo: number) => {
    if (state.draft || state.dirty || state.pending || state.markdown || inFlight.current) return;
    return command('restore', {
      target, revisionNo, expectedVersion: state.articleVersion,
    });
  };

  const updateMetadata = (metadata: ArticleDetail['metadata']) => {
    if (state.draft || state.dirty || state.pending || state.markdown || inFlight.current) return;
    return command('metadata', {
      target, title: state.title, metadata, expectedVersion: state.articleVersion,
    });
  };

  const checkpoint = (name: string) => {
    if (state.draft || state.dirty || state.pending || state.markdown || inFlight.current) return;
    return command('checkpoint', {target, revisionNo: state.revisionNo, name});
  };

  const startComposition = useCallback(() => {
    composition.current = true;
  }, []);
  const endComposition = useCallback(() => {
    composition.current = false;
  }, []);
  const retry = () => {
    if (status === 'offline' && !state.pending) resume.current();
    else void save();
  };

  const acceptAiAdoption = async (value: ArticleAiAdopted, base?: ArticleAiBase) => {
    const unchanged = () => isCurrent() && !state.dirty && !state.pending && !state.markdown && !inFlight.current
      && (!base || state.articleVersion === base.articleVersion && state.revisionNo === base.revisionNo
        && state.draft?.draftId === base.draftId && state.draft?.draftRevision === base.draftRevision);
    if (!unchanged()) return false;
    const [fresh, draft] = await Promise.all([
      getWritingArticle(target), value.draftId ? getWritingDraft(target, value.draftId) : Promise.resolve(undefined),
    ]);
    if (!unchanged() || (draft ? draft.draft.draftRevision !== value.draftRevision
      : fresh.article.articleVersion !== value.articleVersion || fresh.article.revisionNo !== value.revisionNo)) return false;
    const next = JSON.parse((draft ?? fresh).document.canonicalJson) as JSONContent;
    loadDocument(next, value.destination === 'EDITOR');
    remoteDetail.current = fresh;
    state.json = next;
    state.title = fresh.article.title;
    state.draft = draft?.draft;
    state.instance = draft?.editorInstance ?? state.instance;
    state.articleVersion = value.articleVersion;
    state.revisionNo = value.revisionNo;
    state.generation++;
    setStatus('saved');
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

  function acquireTagWrite() {
    if (!isCurrent() || inFlight.current || tagWriteInFlight.current || state.pending || state.draft) return;
    tagWriteInFlight.current = true;
    return () => {
      tagWriteInFlight.current = false;
    };
  }

  return {
    model, status, savedChanges, error, storageFailure, blocked: !!frozenTransition(model.pending), edit, save,
    retry, createDraft, openDraft, finishDraft, restore, updateMetadata, checkpoint, setMarkdownRecovery,
    remoteDetail,
    startComposition,
    endComposition,
    acceptOrganizationVersion,
    acceptTagVersion,
    acquireTagWrite,
    acceptAiAdoption,
  };
}
