import {act, cleanup, renderHook, waitFor} from '@testing-library/react';
import {webcrypto} from 'node:crypto';
import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';
import {AiApiError} from '@/services/arte-ai/request';
import {articleRecoveryKey} from '@/services/arte-article/contract';
import type {CommandReceipt} from '@/services/platform/workspaceTypes';
import {
  type ArticleDetail,
  type DraftReceipt,
  getArticleWriteReceipt,
  getWritingArticle,
  getWritingDraft,
  type SaveReceipt,
  submitArticleWrite
} from '@/services/arte-article/writing';
import {
  articleOpeningRecovery,
  articleRecoveryEntries,
  type RecoveryEntry,
  useArticleWritingSession
} from './useArticleWritingSession';

vi.mock('@umijs/max', () => ({request: vi.fn()}));
vi.mock('@/services/arte-article/writing', () => ({
  getArticleWriteReceipt: vi.fn(),
  getWritingArticle: vi.fn(),
  getWritingDraft: vi.fn(),
  submitArticleWrite: vi.fn(),
}));

const doc = (text?: string) => ({
  type: 'doc', content: [{
    type: 'paragraph', attrs: {nodeId: 'p1'}, content: text ? [{type: 'text', text}] : undefined,
  }]
});
const detail: ArticleDetail = {
  article: {
    scope: {tenantId: 'tenant', workspaceId: 'workspace'},
    articleId: 'article',
    title: '',
    author: 'alice',
    updatedBy: 'alice',
    articleVersion: 1,
    revisionNo: 1,
    updatedAt: '2026-11-11T00:00:00Z',
    cover: null
  },
  document: {schemaVersion: 'article-tiptap-v1', canonicalJson: JSON.stringify(doc())},
  metadata: {summary: '', cover: null, articleType: 'generic'}, editable: true, characterCount: 0,
};
const target = {articleId: detail.article.articleId, scope: detail.article.scope};
const adoptBase = {articleVersion: 1, revisionNo: 1, draftId: null, draftRevision: null};
const adoption = {
  target, originalTarget: target, invocationId: 'answer', destination: 'EDITOR' as const,
  articleVersion: 2, revisionNo: 2, draftId: null, draftRevision: null,
};
const receipt = (version: number): CommandReceipt<SaveReceipt> => ({
  operationId: `operation-${version}`, status: 1, delivery: 0, resultVersion: version,
  acceptedAt: detail.article.updatedAt, completedAt: detail.article.updatedAt,
  value: {articleId: 'article', articleVersion: version, revisionNo: version, contentDigest: 'digest', noChange: false},
});
const send = vi.mocked(submitArticleWrite);
const lookup = vi.mocked(getArticleWriteReceipt);
const loadDocument = vi.fn();

describe('AC1 save and recovery', () => {
  beforeEach(() => {
    vi.resetAllMocks();
    const records = new Map<string, string>();
    vi.stubGlobal('localStorage', {
      get length() {
        return records.size;
      },
      key: (index: number) => [...records.keys()][index] ?? null,
      getItem: (key: string) => records.get(key) ?? null,
      setItem: (key: string, value: string) => records.set(key, value),
      removeItem: (key: string) => records.delete(key),
    });
  });
  afterEach(() => {
    cleanup();
    vi.unstubAllGlobals();
  });

  it('局域网 HTTP 缺少 randomUUID 时可以打开文章并保存正文', async () => {
    vi.stubGlobal('crypto', {getRandomValues: webcrypto.getRandomValues.bind(webcrypto)});
    send.mockResolvedValueOnce(receipt(2));
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    expect(result.current.model.instance).toMatch(/^[0-9a-f-]{36}$/);
    act(() => result.current.edit(doc('平板编辑正文')));
    await act(async () => result.current.save());
    expect(send).toHaveBeenCalledOnce();
    expect(result.current.status).toBe('saved');
  });

  it('附件引用超限时停住自动保存，减少引用后自动恢复保存', async () => {
    vi.useFakeTimers();
    try {
      const attachments = Array.from({length: 257}, (_, index) => ({
        type: 'fileAttachment', attrs: {nodeId: `attachment-${index}`, attachmentId: 'file', name: '资料.pdf'},
      }));
      send.mockResolvedValueOnce(receipt(2));
      const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
      act(() => result.current.edit({type: 'doc', content: attachments}));
      await act(async () => vi.advanceTimersByTimeAsync(6000));
      expect(send).not.toHaveBeenCalled();
      expect(result.current.model.dirty).toBe(true);

      act(() => result.current.edit({type: 'doc', content: attachments.slice(0, 256)}));
      await act(async () => vi.advanceTimersByTimeAsync(6000));
      expect(send).toHaveBeenCalledOnce();
      expect(result.current.status).toBe('saved');
    } finally {
      vi.useRealTimers();
    }
  });

  it('refreshes the formal document and metadata in the current editor session', async () => {
    const latest = doc('新版本正文');
    const fresh = {
      ...detail, article: {...detail.article, articleVersion: 4, revisionNo: 3, title: '新标题'},
      document: {...detail.document, canonicalJson: JSON.stringify(latest)},
      metadata: {...detail.metadata, summary: '新摘要'},
    };
    vi.mocked(getWritingArticle).mockResolvedValueOnce(fresh);
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    const instance = result.current.model.instance;
    const {signal} = new AbortController();

    await act(async () => result.current.refreshArticle(signal));

    expect(getWritingArticle).toHaveBeenCalledWith(target, signal);
    expect(loadDocument).toHaveBeenCalledWith(latest);
    expect(result.current.model).toMatchObject({
      instance,
      articleVersion: 4,
      revisionNo: 3,
      title: '新标题',
      dirty: false
    });
    expect(result.current.remoteDetail.current).toEqual(fresh);
    expect(result.current.status).toBe('saved');
    expect(send).not.toHaveBeenCalled();
  });

  it('keeps edits made while an article refresh is in flight', async () => {
    let finishRead!: (fresh: ArticleDetail) => void;
    vi.mocked(getWritingArticle).mockReturnValueOnce(new Promise(resolve => {
      finishRead = resolve;
    }));
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    const refreshing = result.current.refreshArticle(new AbortController().signal);
    const edited = doc('刷新期间输入的正文');
    act(() => result.current.edit(edited));

    finishRead({...detail, article: {...detail.article, articleVersion: 2, revisionNo: 2}});
    await expect(refreshing).rejects.toThrow('当前有未同步的修改或操作');
    expect(loadDocument).not.toHaveBeenCalled();
    expect(result.current.model).toMatchObject({articleVersion: 1, revisionNo: 1, json: edited, dirty: true});
  });

  it.each([true, false])('refreshes the draft if its formal base is still current (%s)', async currentBase => {
    const draft: DraftReceipt = {
      articleId: target.articleId, draftId: 'draft', draftRevision: 1,
      baseArticleVersion: 1, baseRevision: 1, state: 'EDITING',
    };
    const editorInstance = 'draft-editor';
    const latestDraft = doc('新版草稿');
    const latestFormal = doc('新版正式正文');
    const fresh = currentBase ? detail : {
      ...detail, article: {...detail.article, articleVersion: 2, revisionNo: 2},
      document: {...detail.document, canonicalJson: JSON.stringify(latestFormal)},
    };
    vi.mocked(getWritingArticle).mockResolvedValueOnce(fresh);
    vi.mocked(getWritingDraft).mockResolvedValueOnce({
      draft: {...draft, draftRevision: 2}, editorInstance,
      document: {...detail.document, canonicalJson: JSON.stringify(latestDraft)},
    });
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    act(() => {
      result.current.openDraft({draft, editorInstance, document: detail.document});
    });
    const {signal} = new AbortController();
    await act(async () => result.current.refreshArticle(signal));

    expect(getWritingDraft).toHaveBeenCalledWith(target, draft.draftId, signal);
    expect(loadDocument).toHaveBeenLastCalledWith(currentBase ? latestDraft : latestFormal);
    expect(result.current.model.draft?.draftRevision).toBe(currentBase ? 2 : undefined);
    expect(result.current.model.revisionNo).toBe(currentBase ? 1 : 2);
    expect(send).not.toHaveBeenCalled();
  });

  it('确认加载对比过的服务端草稿时，正式版前进也保留草稿分支', async () => {
    const draft: DraftReceipt = {
      articleId: target.articleId, draftId: 'draft', draftRevision: 1,
      baseArticleVersion: 1, baseRevision: 1, state: 'EDITING',
    };
    const serverDraft = {...draft, draftRevision: 2};
    const latestDraft = doc('对比过的服务端草稿');
    vi.mocked(getWritingArticle).mockResolvedValueOnce({
      ...detail,
      article: {...detail.article, articleVersion: 3, revisionNo: 3},
    });
    vi.mocked(getWritingDraft).mockResolvedValueOnce({
      draft: serverDraft, editorInstance: 'draft-editor',
      document: {...detail.document, canonicalJson: JSON.stringify(latestDraft)},
    });
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    act(() => result.current.openDraft({draft, editorInstance: 'draft-editor', document: detail.document}));
    act(() => result.current.edit(doc('草稿中未保存的改动')));
    const {instance, generation} = result.current.model;

    await act(async () => result.current.refreshArticle(new AbortController().signal, 3, {
      instance, generation, articleVersion: 3, revisionNo: 3, draft: serverDraft,
    }));

    expect(loadDocument).toHaveBeenLastCalledWith(latestDraft);
    expect(result.current.model).toMatchObject({draft: serverDraft, revisionNo: 1, dirty: false});
    expect(result.current.status).toBe('saved');
    expect(send).not.toHaveBeenCalled();
  });

  it.each([2, 3])('loads the adopted or newer formal revision %i without remounting the editor', async version => {
    const latest = doc('已采纳的正文');
    vi.mocked(getWritingArticle).mockResolvedValueOnce({
      ...detail, article: {...detail.article, articleVersion: version, revisionNo: version},
      document: {...detail.document, canonicalJson: JSON.stringify(latest)},
    });
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    const instance = result.current.model.instance;

    await act(async () => expect(await result.current.acceptAiAdoption(adoption, adoptBase)).toBe(true));

    expect(loadDocument).toHaveBeenCalledWith(latest, true);
    expect(result.current.model).toMatchObject({
      instance,
      articleVersion: version,
      revisionNo: version,
      json: latest,
      dirty: false
    });
    expect(result.current.status).toBe('saved');
    expect(send).not.toHaveBeenCalled();
  });

  it('does not overwrite typing while reading the adopted revision', async () => {
    let resolve!: (fresh: ArticleDetail) => void;
    vi.mocked(getWritingArticle).mockReturnValueOnce(new Promise(done => {
      resolve = done;
    }));
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    const syncing = result.current.acceptAiAdoption(adoption, adoptBase);
    act(() => result.current.edit(doc('同步期间输入的正文')));
    await act(async () => {
      resolve({...detail, article: {...detail.article, articleVersion: 2, revisionNo: 2}});
      expect(await syncing).toBe(false);
    });

    expect(loadDocument).not.toHaveBeenCalled();
    expect(result.current.model).toMatchObject({articleVersion: 1, json: doc('同步期间输入的正文'), dirty: true});
  });

  it('updates the official summary after adoption and keeps local editor input and its base', async () => {
    vi.mocked(getWritingArticle).mockResolvedValueOnce({
      ...detail, article: {...detail.article, articleVersion: 2, revisionNo: 2},
      metadata: {...detail.metadata, summary: 'AI 正式摘要'},
    });
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    act(() => result.current.edit(doc('后来输入的正文')));
    await act(async () => {
      expect(await result.current.acceptAiAdoption(adoption, adoptBase, true)).toBe(false);
    });
    expect(result.current.remoteDetail.current.metadata.summary).toBe('AI 正式摘要');
    expect(result.current.model.json).toEqual(doc('后来输入的正文'));
    expect(result.current.model.articleVersion).toBe(1);
    expect(loadDocument).not.toHaveBeenCalled();
  });

  it('keeps typing after the in-flight snapshot and sends it using the returned version', async () => {
    let resolve!: (result: CommandReceipt<SaveReceipt>) => void;
    send.mockReturnValueOnce(new Promise<CommandReceipt<SaveReceipt>>(done => {
      resolve = done;
    }))
      .mockResolvedValueOnce(receipt(3));
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    act(() => result.current.edit(doc('first')));
    act(() => {
      void result.current.save();
    });
    act(() => result.current.edit(doc('latest')));
    expect(send).toHaveBeenCalledTimes(1);
    await act(async () => {
      resolve(receipt(2));
    });
    expect(result.current.status).toBe('dirty');
    expect(result.current.model.json).toEqual(doc('latest'));
    await act(async () => {
      await result.current.save();
    });
    expect(send.mock.calls[1][0].body).toMatchObject({
      expectedVersion: 2, document: {json: doc('latest')},
    });
    expect(result.current.status).toBe('saved');
  });

  it('clears matching local records when a save finishes after editing and undoing', async () => {
    let resolve!: (result: CommandReceipt<SaveReceipt>) => void;
    send.mockReturnValueOnce(new Promise(done => {
      resolve = done;
    }));
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    const local = (instance: string, text: string) => ({
      instance, json: doc(text), title: '', articleVersion: 1, revisionNo: 1, generation: 1, dirty: true,
    });
    for (const record of [local('duplicate', '已保存正文'), local('other-tab', '另一标签页未保存的修改')]) {
      localStorage.setItem(articleRecoveryKey('alice', target.scope, target.articleId, record.instance), JSON.stringify(record));
    }
    act(() => result.current.edit(doc('已保存正文')));
    act(() => {
      void result.current.save();
    });
    act(() => result.current.edit(doc('临时修改')));
    act(() => result.current.edit(doc('已保存正文')));
    await act(async () => {
      resolve(receipt(2));
    });

    expect(result.current.status).toBe('saved');
    expect(result.current.model.dirty).toBe(false);
    expect(articleRecoveryEntries('alice', target).map(entry => entry.value.instance)).toEqual(['other-tab']);
  });

  it('supersedes the skipped snapshots once the formal save is applied and preserves concurrent changes and private drafts', async () => {
    const skipped = {
      instance: 'skipped',
      json: doc('旧本地正文'),
      title: '',
      articleVersion: 1,
      revisionNo: 1,
      generation: 1,
      dirty: true,
    };
    const changed = {...skipped, instance: 'changed'};
    const privateDraft = {
      ...skipped, instance: 'private-draft', draft: {
        articleId: target.articleId,
        draftId: 'draft',
        draftRevision: 1,
        baseArticleVersion: 1,
        baseRevision: 1,
        state: 'EDITING',
      }
    };
    const key = (record: typeof skipped, draftId?: string) =>
      articleRecoveryKey('alice', target.scope, target.articleId, record.instance, draftId);
    for (const record of [skipped, changed, privateDraft]) {
      localStorage.setItem(key(record, 'draft' in record ? privateDraft.draft.draftId : undefined), JSON.stringify(record));
    }
    const choice = articleRecoveryEntries('alice', target);
    send.mockResolvedValueOnce({...receipt(2), status: 0});
    lookup.mockResolvedValueOnce(receipt(2));
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument, undefined, false, choice));
    act(() => result.current.edit(doc('从服务端正文继续写')));
    await act(async () => {
      expect(await result.current.save()).toBe(false);
    });
    expect(result.current.status).toBe('uncertain');
    expect(localStorage.getItem(key(skipped))).toBe(JSON.stringify(skipped));

    const concurrent = {...changed, generation: 2, json: doc('另一标签页继续编辑')};
    localStorage.setItem(key(changed), JSON.stringify(concurrent));
    await act(async () => {
      expect(await result.current.save()).toBe(true);
    });
    expect(result.current.status).toBe('saved');
    expect(lookup).toHaveBeenCalledWith(target.scope, send.mock.calls[0][0]);
    expect(articleRecoveryEntries('alice', target).map(entry => entry.value.instance)).toEqual(['changed', 'private-draft']);
    expect(localStorage.getItem(key(skipped))).toBe(JSON.stringify(skipped));
    expect(localStorage.getItem(key(changed))).toBe(JSON.stringify(concurrent));
    localStorage.setItem(key(skipped), JSON.stringify({...skipped, generation: 2, json: doc('关闭提示后的新修改')}));
    expect(articleRecoveryEntries('alice', target).map(entry => entry.value.instance)).toEqual(['skipped', 'changed', 'private-draft']);
  });

  it('keeps a different title, pending snapshot or unapplied Markdown for recovery', () => {
    const local = {
      json: doc(), title: '', articleVersion: 1, revisionNo: 1, generation: 1, dirty: true,
    };
    const entries = [
      {instance: 'title', ...local, title: '未保存的新标题'},
      {instance: 'markdown', ...local, markdown: {text: '# 待应用', base: detail.document.canonicalJson}},
      {
        instance: 'pending', ...local, pending: {
          kind: 'save', path: 'articles/save', type: 'article:save', key: 'different-save', generation: 0,
          body: {...target, title: '', document: {json: doc('以前发出的正文')}},
        }
      },
    ];
    for (const entry of entries) {
      localStorage.setItem(articleRecoveryKey('alice', target.scope, target.articleId, entry.instance), JSON.stringify(entry));
    }
    const result = articleOpeningRecovery('alice', {...detail, article: {...detail.article, articleVersion: 2}});
    expect(result.confirmed).toEqual([]);
    expect(result.entries.map(entry => entry.value.instance)).toEqual(['title', 'markdown', 'pending']);
  });

  it.each([true, false])('reloads the frozen operation and resolves it using the original key (committed: %s)', async committed => {
    send.mockRejectedValueOnce(new TypeError('connection interrupted')).mockResolvedValueOnce(receipt(2));
    const initial = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    act(() => initial.result.current.edit(doc('original')));
    await act(async () => {
      await initial.result.current.save();
    });
    act(() => initial.result.current.edit(doc('new input')));
    expect(initial.result.current.status).toBe('uncertain');
    const sent = send.mock.calls[0][0];
    initial.unmount();
    expect(articleRecoveryEntries('bob', detail.article)).toHaveLength(0);
    const [recovered] = articleRecoveryEntries('alice', detail.article);
    if (committed) lookup.mockResolvedValueOnce(receipt(2));
    else lookup.mockRejectedValueOnce(new AiApiError(404, {}));
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, recovered, loadDocument));
    await waitFor(() => expect(result.current.status).toBe('dirty'));
    expect(lookup).toHaveBeenCalledWith(detail.article.scope, sent);
    expect(send).toHaveBeenCalledTimes(committed ? 1 : 2);
    if (!committed) expect(send.mock.calls[1][0]).toEqual(sent);
    expect(result.current.model.json).toEqual(doc('new input'));
    expect(result.current.model.articleVersion).toBe(2);
  });

  it('keeps unapplied Markdown as a local record without changing the formal document', () => {
    const {result, unmount} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    const markdown = {text: '# 待应用', base: detail.document.canonicalJson};
    act(() => result.current.setMarkdownRecovery(markdown));
    expect(result.current.model.dirty).toBe(false);
    unmount();
    expect(articleRecoveryEntries('alice', detail.article)[0].value.markdown).toEqual(markdown);
    expect(send).not.toHaveBeenCalled();
  });

  const recoveredContent = (): RecoveryEntry => ({
    key: 'local-record', value: {
      instance: 'recovered-editor', json: doc('恢复的本地正文'), title: '本地标题', articleVersion: 1, revisionNo: 1,
      generation: 3, dirty: true,
    }
  });
  const recoveryHead = (version = 5): ArticleDetail => ({
    ...detail, article: {...detail.article, articleVersion: version, revisionNo: 4, title: '服务端标题'},
    document: {...detail.document, canonicalJson: JSON.stringify(doc('服务端正文'))},
  });

  it('恢复过期基准后，确认按当前内容保存会提交本地正文和最新 CAS，保留媒体引用', async () => {
    const recovery = recoveredContent();
    recovery.value.json.content!.push({type: 'image', attrs: {nodeId: 'img', attachmentId: 'private-image', src: ''}});
    send.mockResolvedValueOnce(receipt(6));
    const {result} = renderHook(() => useArticleWritingSession('alice', recoveryHead(), recovery, loadDocument));
    expect(result.current.status).toBe('conflict');
    await act(async () => {
      await result.current.save();
    });
    expect(send).not.toHaveBeenCalled();
    await act(async () => {
      expect(await result.current.saveCurrentContent(recoveryHead())).toBe(true);
    });
    expect(send.mock.calls[0][0].body).toMatchObject({
      expectedVersion: 5, reason: 'MANUAL_SAVE', title: '本地标题', document: {json: recovery.value.json},
    });
    expect(result.current.status).toBe('saved');
    expect(result.current.model.articleVersion).toBe(6);
    expect(result.current.model.json.content!.some(node => node.attrs?.attachmentId === 'private-image')).toBe(true);
    expect(loadDocument).not.toHaveBeenCalled();
  });

  it('确认后又有并发更新时保持当前内容，不绕过版本校验；重新核对后可再次保存', async () => {
    send.mockRejectedValueOnce(new AiApiError(409, {message: '版本冲突'})).mockResolvedValueOnce(receipt(8));
    const {result} = renderHook(() => useArticleWritingSession('alice', recoveryHead(), recoveredContent(), loadDocument));
    await act(async () => {
      expect(await result.current.saveCurrentContent(recoveryHead())).toBe(false);
    });
    expect(result.current.status).toBe('conflict');
    expect(result.current.model.json).toEqual(doc('恢复的本地正文'));
    await act(async () => {
      expect(await result.current.saveCurrentContent(recoveryHead(7))).toBe(true);
    });
    expect(send.mock.calls[1][0].body).toMatchObject({expectedVersion: 7});
    expect(send.mock.calls[1][0].key).not.toBe(send.mock.calls[0][0].key);
    expect(result.current.status).toBe('saved');
  });

  it('当前内容保存丢失响应后仍核对原操作键，保留请求发出后的继续编辑', async () => {
    send.mockRejectedValueOnce(new TypeError('response lost'));
    lookup.mockResolvedValueOnce(receipt(6));
    const {result} = renderHook(() => useArticleWritingSession('alice', recoveryHead(), recoveredContent(), loadDocument));
    await act(async () => {
      await result.current.saveCurrentContent(recoveryHead());
    });
    const original = send.mock.calls[0][0];
    act(() => result.current.edit(doc('恢复后继续修改')));
    await act(async () => {
      expect(await result.current.saveCurrentContent(recoveryHead(7))).toBe(false);
    });
    await act(async () => {
      await result.current.retry();
    });
    expect(send).toHaveBeenCalledOnce();
    expect(lookup).toHaveBeenCalledWith(target.scope, original);
    expect(result.current.model.json).toEqual(doc('恢复后继续修改'));
    expect(result.current.status).toBe('dirty');
  });

  it.each(['scope', 'permission', 'offline'] as const)('核对结果不可用于保存时保留本地内容（%s）', async reason => {
    const fresh = recoveryHead();
    if (reason === 'scope') fresh.article = {...fresh.article, scope: {...fresh.article.scope, workspaceId: 'other'}};
    if (reason === 'permission') fresh.editable = false;
    if (reason === 'offline') vi.stubGlobal('navigator', {onLine: false});
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, recoveredContent(), loadDocument));
    await act(async () => {
      expect(await result.current.saveCurrentContent(fresh)).toBe(false);
    });
    expect(send).not.toHaveBeenCalled();
    expect(result.current.model.json).toEqual(doc('恢复的本地正文'));
    expect(result.current.model.articleVersion).toBe(1);
  });

  it.each([false, true])('checks the original private draft submission receipt and reloads formal content (no change: %s)', async noChange => {
    const draft: DraftReceipt = {
      draftId: 'draft-1', draftRevision: 2, baseRevision: 1, baseArticleVersion: 1,
      articleId: detail.article.articleId, state: 'EDITING'
    };
    const applied = receipt(noChange ? 1 : 2);
    applied.value.noChange = noChange;
    const fresh = {
      ...detail, article: {
        ...detail.article, revisionNo: applied.value.revisionNo,
        articleVersion: applied.value.articleVersion
      }, document: {...detail.document, canonicalJson: JSON.stringify(doc('formal'))}
    };
    send.mockRejectedValueOnce(new TypeError('response lost after commit'));
    lookup.mockResolvedValueOnce(applied);
    vi.mocked(getWritingArticle).mockResolvedValueOnce(fresh);
    const {result} = renderHook(() => useArticleWritingSession('alice', detail, undefined, loadDocument));
    act(() => {
      expect(result.current.openDraft({
        draft, editorInstance: 'draft-editor',
        document: {...detail.document, canonicalJson: JSON.stringify(doc('private'))}
      })).toBe(true);
    });
    await act(async () => {
      await result.current.finishDraft(true, draft);
    });
    expect(result.current.status).toBe('uncertain');
    expect(result.current.model.draft?.draftId).toBe(draft.draftId);
    await act(async () => {
      await result.current.retry();
    });
    expect(lookup).toHaveBeenCalledWith(detail.article.scope, send.mock.calls[0][0]);
    expect(send).toHaveBeenCalledTimes(1);
    expect(result.current.model.draft).toBeUndefined();
    expect(result.current.model.json).toEqual(doc('formal'));
    expect(result.current.draftCommitResult).toEqual(applied.value);
    expect(result.current.draftReceipt?.draft.state).toBe('COMMITTED');
  });
});
